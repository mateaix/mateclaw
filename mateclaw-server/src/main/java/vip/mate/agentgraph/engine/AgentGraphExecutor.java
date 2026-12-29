package vip.mate.agentgraph.engine;

import vip.mate.agentgraph.config.AgentGraphProperties.Execution;

import java.time.Duration;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.FutureTask;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Dedicated admission and deadline control. The run timeout includes time spent in the queue. */
public final class AgentGraphExecutor implements AutoCloseable {
    private final Execution limits;
    private final ThreadPoolExecutor workers;
    private final ScheduledThreadPoolExecutor deadlines;
    private final Set<CompletableFuture<?>> active = ConcurrentHashMap.newKeySet();

    public AgentGraphExecutor(Execution limits) {
        this.limits = limits;
        int size = limits.maxConcurrentRuns();
        workers = new ThreadPoolExecutor(size, size, 0, TimeUnit.SECONDS, new ArrayBlockingQueue<>(size),
                Thread.ofPlatform().daemon().name("agent-graph-run-", 1).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        deadlines = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("agent-graph-timeout-", 1).factory());
        deadlines.setRemoveOnCancelPolicy(true);
    }

    public synchronized <T> CompletableFuture<T> submit(Function<Budget, T> run) {
        return submit(null, run);
    }

    synchronized <T> CompletableFuture<T> submit(Remaining prior, Function<Budget, T> run) {
        var result = new CompletableFuture<T>();
        var budget = new Budget(limits, prior);
        var task = new FutureTask<Void>(() -> {
            try {
                result.complete(run.apply(budget));
            } catch (Throwable failure) {
                result.completeExceptionally(failure);
            }
            return null;
        });
        workers.execute(task);
        active.add(result);
        var timer = deadlines.schedule(() -> result.completeExceptionally(
                new TimeoutException("AgentGraph run timed out")), budget.deadline - System.nanoTime(), TimeUnit.NANOSECONDS);
        result.whenComplete((value, error) -> {
            timer.cancel(false);
            active.remove(result);
            if (result.isCancelled() || error instanceof TimeoutException) {
                task.cancel(true);
                workers.remove(task);
            }
        });
        return result;
    }

    @Override
    public synchronized void close() {
        workers.shutdownNow();
        deadlines.shutdownNow();
        active.forEach(result -> result.cancel(true));
    }

    public record Remaining(int steps, long nanos) {}

    public static final class Budget {
        private final Execution limits;
        private final AtomicInteger remaining;
        private final long deadline;

        private Budget(Execution limits, Remaining prior) {
            this.limits = limits;
            remaining = new AtomicInteger(prior == null ? limits.maxSteps() : Math.min(prior.steps(), limits.maxSteps()));
            long nanos = TimeUnit.SECONDS.toNanos(limits.timeoutSeconds());
            deadline = System.nanoTime() + (prior == null ? nanos : Math.min(nanos, prior.nanos()));
        }

        Remaining snapshot() {
            return new Remaining(remaining.get(), Math.max(0L, deadline - System.nanoTime()));
        }

        /** Reserve one step and return the maximum timeout for its downstream invocation. */
        public Duration reserveStep() throws TimeoutException {
            long nanos = deadline - System.nanoTime();
            if (nanos <= 0 || Thread.currentThread().isInterrupted()) {
                throw new TimeoutException("AgentGraph run expired");
            }
            if (remaining.getAndUpdate(n -> Math.max(0, n - 1)) == 0) {
                throw new IllegalStateException("AgentGraph step limit exceeded");
            }
            return Duration.ofNanos(Math.min(nanos, TimeUnit.SECONDS.toNanos(limits.nodeTimeoutSeconds())));
        }
    }
}
