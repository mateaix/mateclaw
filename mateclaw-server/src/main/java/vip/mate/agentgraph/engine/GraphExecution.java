package vip.mate.agentgraph.engine;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Service;
import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;
import vip.mate.agentgraph.engine.AgentGraphExecutor.Budget;
import vip.mate.agentgraph.engine.AgentGraphExecutor.Remaining;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

@Service
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public final class GraphExecution {
    public enum Status { PENDING, RUNNING, WAITING_INPUT, WAITING_APPROVAL, SUCCEEDED, FAILED, CANCELLED, TIMEOUT }

    public record Turn(String runId, String userId, String conversationId, int number,
                       Map<String, String> conversation, String history) {
        public Turn(String runId, String userId, String conversationId, int number, Map<String, String> conversation) {
            this(runId, userId, conversationId, number, conversation, "");
        }

        public Turn {
            conversation = Map.copyOf(conversation);
        }
    }
    public record Change(String key, String type, String operation, String before, String after) {}
    public record Trace(String path, String input, String output, String branch, List<Change> changes) {}
    public record Checkpoint(String runId, String nodeId, Status status, Map<String, String> values,
                             List<Trace> steps, Remaining remaining) {}
    public record Result(Status status, String output, List<Trace> steps, Map<String, String> conversation,
                         Issue failure, Checkpoint checkpoint) {}

    public interface Hooks {
        default void admitted() {}
        default void starting(String path, Step step) {}
        default void input(String path, String input) {}
        default void recorded(Trace trace) {}
        default void tool(String path, String name) {}
        default void beforeStep(String path) throws InterruptedException {}
        default void checkpoint(Checkpoint checkpoint) {}
        default boolean streaming() { return false; }
        default void delta(String path, String content) {}
        default void output(String path, String content) {}
    }

    private final AgentGraphExecutor executor;

    public GraphExecution(AgentGraphExecutor executor) {
        this.executor = executor;
    }

    public Run start(GraphPlan plan, Turn turn, String input, Hooks hooks) {
        return submit(plan, turn, input, hooks, false, null, null, Map.of());
    }

    public Run start(GraphPlan plan, Turn turn, String input, Hooks hooks, Map<String, String> variables) {
        return submit(plan, turn, input, hooks, false, null, null, GraphVariables.temporary(plan, variables));
    }

    public Run preview(GraphPlan plan, Turn turn, String input) {
        return preview(plan, turn, input, Map.of(), new Hooks() {});
    }

    public Run preview(GraphPlan plan, Turn turn, String input, Map<String, String> variables, Hooks hooks) {
        GraphVariables.bound(input, plan.start());
        var initial = GraphVariables.temporary(plan, variables);
        return submit(plan, turn, input, hooks, true, null, null, initial);
    }

    public Run resume(Run prior, String answer, Hooks hooks) {
        var result = prior.result.getNow(null);
        GraphFault.require(result != null && result.checkpoint() != null, null, "run", "resume");
        var checkpoint = result.checkpoint();
        GraphFault.require(answer != null && !answer.isBlank() && (checkpoint.status() != Status.WAITING_APPROVAL
                || answer.equals("yes") || answer.equals("no")), checkpoint.nodeId(), "answer", "resume");
        GraphVariables.bound(answer, checkpoint.nodeId());
        prior.plan.authorize(prior.turn.userId());
        GraphFault.require(prior.resumed.compareAndSet(false, true), checkpoint.nodeId(), "run", "resume");
        try {
            return submit(prior.plan, prior.turn, prior.input, hooks, prior.preview, checkpoint, answer, Map.of());
        } catch (RuntimeException error) {
            prior.resumed.set(false);
            throw error;
        }
    }

    // The conversation store claims a persisted checkpoint once before calling this entry point.
    public Run restore(GraphPlan plan, Turn turn, String input, Hooks hooks, Checkpoint prior, String answer) {
        var step = plan.steps().get(prior.nodeId());
        GraphFault.require(step != null && step.waits() && turn.runId().equals(prior.runId())
                && (step.type().equals("INPUT") ? prior.status() == Status.WAITING_INPUT
                : prior.status() == Status.WAITING_APPROVAL && ("yes".equals(answer) || "no".equals(answer)))
                && answer != null && !answer.isBlank(), prior.nodeId(), "answer", "resume");
        GraphVariables.bound(answer, prior.nodeId());
        return submit(plan, turn, input, hooks, false, prior, answer, Map.of());
    }

    private Run submit(GraphPlan plan, Turn turn, String input, Hooks hooks, boolean preview, Checkpoint prior,
                       String answer, Map<String, String> initial) {
        var run = new Run(plan, turn, input, hooks, preview);
        if (prior != null) {
            run.restored = prior;
            run.trace.addAll(run.restored.steps());
            run.answer = answer;
        }
        run.worker = executor.submit(prior == null ? null : prior.remaining(), budget -> {
            run.begin(budget);
            hooks.admitted();
            run.check();
            plan.authorize(turn.userId());
            var runner = new GraphRunner(plan, run, turn, GraphVariables.bound(input, plan.start()), "");
            if (run.restored != null) runner.variables.restore(run.restored.values());
            else runner.variables.restore(initial);
            String output = runner.invoke(input);
            Checkpoint wait = runner.waiting;
            if (wait != null) hooks.checkpoint(wait);
            var committed = wait == null && !preview ? runner.variables.snapshot(true) : turn.conversation();
            return new Result(wait == null ? Status.SUCCEEDED : wait.status(), output, run.steps(), committed, null, wait);
        });
        run.worker.whenComplete(run::complete);
        return run;
    }

    public static final class Run {
        private final GraphPlan plan;
        private final String input;
        private final boolean preview;
        private final AtomicBoolean resumed = new AtomicBoolean();
        Checkpoint restored;
        String answer;
        private final Turn turn;
        private final Hooks hooks;
        private final List<Trace> trace = new ArrayList<>();
        private final Set<FutureTask<?>> active = new HashSet<>();
        private final CompletableFuture<Result> result = new CompletableFuture<>();
        private CompletableFuture<Result> worker;
        private volatile Status status = Status.PENDING;
        private Budget budget;
        private GraphFault fault;

        private Run(GraphPlan plan, Turn turn, String input, Hooks hooks, boolean preview) {
            this.plan = plan;
            this.input = input;
            this.preview = preview;
            this.turn = turn;
            this.hooks = hooks;
        }

        Consumer<String> stream(String path) {
            if (!hooks.streaming()) return null;
            return new NodeAccess.Stream() {
                public void accept(String content) {
                    check();
                    hooks.delta(path, content);
                }

                public void tool(String name) {
                    check();
                    hooks.tool(path, name);
                }
            };
        }

        void input(String path, String input) {
            check();
            hooks.input(path, input);
        }

        void output(String path, String text) {
            check();
            hooks.output(path, text);
        }

        public Status status() {
            return status;
        }

        public CompletionStage<Result> completion() {
            return result.minimalCompletionStage();
        }

        public boolean cancel() {
            return worker.cancel(true);
        }

        private synchronized void begin(Budget budget) {
            if (status != Status.PENDING) throw new CancellationException();
            this.budget = budget;
            status = Status.RUNNING;
        }

        private synchronized void complete(Result value, Throwable error) {
            if (error != null) {
                if (fault == null && error instanceof GraphFault problem) fault = problem;
                if (fault == null) {
                    fault = new GraphFault(null, "run", error instanceof TimeoutException ? "timeout" : "execution");
                }
                Status terminal = error instanceof CancellationException ? Status.CANCELLED :
                        error instanceof TimeoutException || fault.issue().code().equals("timeout") ? Status.TIMEOUT : Status.FAILED;
                value = new Result(terminal, "", steps(), turn.conversation(),
                        terminal == Status.CANCELLED ? null : fault.issue(), null);
            }
            status = value.status();
            active.forEach(task -> task.cancel(true));
            result.complete(value);
        }

        synchronized void record(Trace step) {
            check();
            trace.add(step);
            hooks.recorded(step);
        }

        synchronized List<Trace> steps() {
            return List.copyOf(trace);
        }

        private synchronized void check() {
            if (status != Status.RUNNING || Thread.currentThread().isInterrupted()) throw new CancellationException();
            if (fault != null) throw fault;
        }

        private synchronized GraphFault fail(GraphFault error) {
            if (fault == null) fault = error;
            return fault;
        }

        Remaining remaining() {
            return budget.snapshot();
        }

        void iteration(String id) {
            reserve(id);
        }

        private long reserve(String id) {
            check();
            try {
                return budget.reserveStep().toNanos();
            } catch (TimeoutException error) {
                throw fail(new GraphFault(id, "run", "timeout"));
            } catch (IllegalStateException error) {
                throw fail(new GraphFault(id, "run", "steps"));
            }
        }

        <T> T execute(Step step, String path, Callable<T> action) {
            check();
            hooks.starting(path, step);
            long nanos = reserve(step.id());
            if (!step.option("timeoutSeconds").isEmpty()) {
                nanos = Math.min(nanos, TimeUnit.SECONDS.toNanos(Integer.parseInt(step.option("timeoutSeconds"))));
            }
            var task = new FutureTask<>(() -> {
                check();
                hooks.beforeStep(path);
                check();
                return action.call();
            });
            synchronized (this) {
                check();
                active.add(task);
                Thread.startVirtualThread(task);
            }
            try {
                return task.get(nanos, TimeUnit.NANOSECONDS);
            } catch (TimeoutException error) {
                throw fail(new GraphFault(step.id(), "run", "timeout"));
            } catch (InterruptedException error) {
                Thread.currentThread().interrupt();
                throw new CancellationException();
            } catch (ExecutionException error) {
                throw fail(error.getCause() instanceof GraphFault problem ? problem :
                        new GraphFault(step.id(), "run", "execution"));
            } finally {
                task.cancel(true);
                synchronized (this) {
                    active.remove(task);
                }
            }
        }
    }
}
