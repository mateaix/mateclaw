package vip.mate.agentgraph.service;

import jakarta.annotation.PreDestroy;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;
import vip.mate.agentgraph.dto.PreviewDtos.Detail;
import vip.mate.agentgraph.dto.PreviewDtos.Info;
import vip.mate.agentgraph.dto.PreviewDtos.Reply;
import vip.mate.agentgraph.dto.PreviewDtos.Request;
import vip.mate.agentgraph.engine.GraphExecution;
import vip.mate.agentgraph.engine.GraphExecution.Result;
import vip.mate.agentgraph.engine.GraphExecution.Run;
import vip.mate.agentgraph.engine.GraphExecution.Status;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.service.PreviewHistory.Start;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;

@Service
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class PreviewService {
    private final PreviewHistory history;
    private final AgentGraphCatalog catalog;
    private final GraphExecution execution;
    private final Map<Key, Session> active = new ConcurrentHashMap<>();

    private final Semaphore slots;
    private final long waitNanos;

    public PreviewService(PreviewHistory history, AgentGraphCatalog catalog, GraphExecution execution,
                          @Value("${mateclaw.agent-graph.preview.max-sessions:64}") int maxSessions,
                          @Value("${mateclaw.agent-graph.preview.wait-timeout:30m}") Duration waitTimeout) {
        if (maxSessions < 1 || !waitTimeout.isPositive()) throw new IllegalArgumentException("Invalid preview limits");
        this.history = history;
        this.catalog = catalog;
        this.execution = execution;
        this.slots = new Semaphore(maxSessions);
        this.waitNanos = waitTimeout.toNanos();
    }

    @Scheduled(fixedDelay = 30000)
    void expireWaiting() {
        expireWaiting(System.nanoTime());
    }

    void expireWaiting(long now) {
        active.values().forEach(session -> session.expire(now));
    }

    private record Key(long workspace, long graph, long run) {}

    public Detail start(long ws, long graph, long actor, Request request) {
        if (!slots.tryAcquire()) throw new AgentGraphProblem(429, "busy", null, "run");
        Start start;
        try {
            start = history.begin(ws, graph, actor, request);
        } catch (RuntimeException error) {
            slots.release();
            throw error;
        }
        var key = new Key(ws, graph, start.id());
        var session = new Session(key, actor, start);
        synchronized (session) {
            active.put(key, session);
            try {
                var turn = new Turn(start.info().id(), Long.toString(actor), "", 1, Map.of());
                session.watch(execution.preview(start.plan(), turn, request.input(), start.variables(), start.trace()));
                return session.view(actor);
            } catch (RejectedExecutionException error) {
                session.fail();
                throw new AgentGraphProblem(429, "busy", null, "run");
            } catch (RuntimeException error) {
                session.fail();
                throw error;
            }
        }
    }

    public Detail detail(long ws, long graph, long actor, long id) {
        var session = active.get(new Key(ws, graph, id));
        if (session == null) return history.stored(ws, graph, id);
        catalog.detail(ws, graph);
        return session.view(actor);
    }

    private Session owned(long ws, long graph, long actor, long id) {
        var session = active.get(new Key(ws, graph, id));
        if (session == null || session.actor != actor) throw AgentGraphProblem.missing();
        return session;
    }

    public Detail resume(long ws, long graph, long actor, long id, Reply reply) {
        var session = owned(ws, graph, actor, id);
        if (catalog.detail(ws, graph).graph().archived()) throw new AgentGraphProblem(409, "archived", null, "graph");
        return session.resume(reply);
    }

    public Detail stop(long ws, long graph, long actor, long id) {
        return owned(ws, graph, actor, id).stop();
    }

    @PreDestroy
    void close() {
        active.values().forEach(Session::stop);
    }

    // Run handles stay on the execution host. Snapshots and terminal traces live in the scoped tables.
    private final class Session {
        private final Key key;
        private final long actor;
        private final Info info;
        private final PreviewTrace trace;
        private Run handle;
        private int saved;
        private long started;
        private long elapsed;
        private String status = "RUNNING";
        private String waitId;
        private long waitingSince;
        private String output = "";
        private Issue failure;
        private boolean done;

        Session(Key key, long actor, Start start) {
            this.key = key;
            this.actor = actor;
            this.info = start.info();
            this.trace = start.trace();
        }

        private void watch(Run next) {
            handle = next;
            started = System.nanoTime();
            status = "RUNNING";
            waitId = null;
            output = "";
            next.completion().thenAcceptAsync(result -> finish(next, result), Thread::startVirtualThread);
        }

        private long duration() {
            return elapsed + (started == 0 ? 0 : TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
        }

        synchronized Detail view(long viewer) {
            boolean owner = !done && actor == viewer;
            var current = new Info(info.id(), status, info.source(), info.revision(), info.startedAt(), duration());
            return new Detail(current, trace.snapshot, trace.view(), output, failure, owner, owner ? waitId : null);
        }

        synchronized void expire(long now) {
            if (!done && waitId != null && now - waitingSince >= waitNanos) {
                waitId = null;
                status = "TIMEOUT";
                output = "";
                persist();
            }
        }

        synchronized Detail resume(Reply reply) {
            expire(System.nanoTime());
            if (done || waitId == null || !waitId.equals(reply.waitId())) {
                throw new AgentGraphProblem(409, "staleWait", null, "waitId");
            }
            trace.resume();
            try {
                var next = execution.resume(handle, reply.answer(), trace);
                watch(next);
                history.save(key.workspace(), actor, key.run(), status, elapsed, output, null, List.of());
                return view(actor);
            } catch (RejectedExecutionException error) {
                throw new AgentGraphProblem(429, "busy", null, "run");
            }
        }

        synchronized Detail stop() {
            if (!done && waitId == null) {
                handle.cancel();
                finish(handle, handle.completion().toCompletableFuture().join());
            }
            if (!done && waitId != null) {
                waitId = null;
                status = "CANCELLED";
                output = "";
                persist();
            }
            return view(actor);
        }

        private synchronized void finish(Run source, Result result) {
            if (done || source != handle || waitId != null) return;
            elapsed = duration();
            started = 0;
            trace.finish(result);
            output = trace.safe(result.output());
            status = result.status().name();
            failure = result.failure();
            if (result.checkpoint() != null) {
                waitingSince = System.nanoTime();
                waitId = UUID.randomUUID().toString();
            }
            persist();
        }

        private void persist() {
            var frames = trace.view();
            try {
                history.save(key.workspace(), actor, key.run(), status, elapsed, output, failure,
                        frames.subList(saved, frames.size()));
                saved = frames.size();
            } catch (RuntimeException error) {
                fail();
                return;
            }
            if (waitId == null) {
                done = true;
                release();
            }
        }

        private void release() {
            if (active.remove(key, this)) slots.release();
        }

        private void fail() {
            done = true;
            status = Status.FAILED.name();
            failure = new Issue("execution", null, "run", "graphCompiler.execution");
            release();
            history.save(key.workspace(), actor, key.run(), status, elapsed, "", failure, List.of());
        }
    }
}
