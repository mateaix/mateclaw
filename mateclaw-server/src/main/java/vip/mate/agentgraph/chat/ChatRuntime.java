package vip.mate.agentgraph.chat;

import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import vip.mate.agentgraph.chat.ChatDtos.Actor;
import vip.mate.agentgraph.chat.ChatDtos.Create;
import vip.mate.agentgraph.chat.ChatDtos.Reply;
import vip.mate.agentgraph.chat.ChatDtos.Send;
import vip.mate.agentgraph.chat.ChatJournal.Work;
import vip.mate.agentgraph.engine.GraphExecution;
import vip.mate.agentgraph.engine.GraphExecution.Run;
import vip.mate.agentgraph.exception.AgentGraphProblem;

import java.util.Map;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.function.Supplier;

import static vip.mate.agentgraph.chat.ChatDtos.conflict;

@Slf4j
@Service
@RequiredArgsConstructor
@ConditionalOnExpression("${mateclaw.agent-graph.enabled:false} && "
        + "(${mateclaw.agent-graph.chat-enabled:false} || ${mateclaw.agent-graph.open-api.enabled:false})")
public class ChatRuntime {
    private final PlatformTransactionManager transactions;
    private final GraphExecution engine;
    private final ChatJournal journal;
    private final ChatConversations chats;
    private final Map<Long, Live> active = new ConcurrentHashMap<>();

    public SseEmitter start(Actor actor, long chat, Send request) {
        var emitter = new SseEmitter(0L);
        submit(() -> journal.start(actor, chat, request), emitter, Map.of());
        return emitter;
    }

    public SseEmitter resume(Actor actor, long chat, Reply reply, boolean review) {
        var emitter = review ? null : new SseEmitter(0L);
        submit(() -> journal.resume(actor, chat, reply, review), emitter, Map.of());
        return emitter;
    }

    public record Ticket(long run, CompletionStage<Void> persisted) {}

    public Ticket open(Actor actor, String graph, String conversation, Send request, String fingerprint,
                       Map<String, String> inputs, SseEmitter emitter, Runnable authorize) {
        return submit(() -> {
            authorize.run();
            String id = conversation == null ? chats.create(actor, new Create(graph, null)).id() : conversation;
            var work = journal.start(actor, ChatDtos.id(id), request, fingerprint);
            if (!graph.equals(Long.toString(work.plan().graphId()))) throw AgentGraphProblem.missing();
            return work;
        }, emitter, inputs);
    }

    public Ticket continueOpen(Actor actor, long chat, Reply reply, Runnable authorize) {
        return submit(() -> {
            authorize.run();
            return journal.resume(actor, chat, reply, false);
        }, null, Map.of());
    }

    private Ticket submit(Supplier<Work> claim, SseEmitter emitter, Map<String, String> inputs) {
        var live = new Live();
        try {
            // Admission failure rolls back the claim. No node may run before commit.
            new TransactionTemplate(transactions).executeWithoutResult(tx -> {
                var work = claim.get();
                live.stream = new ChatStream(work, emitter);
                live.id = work.run();
                live.handle = work.prior() == null
                        ? engine.start(work.plan(), work.turn(), work.question(), live.stream, inputs)
                        : engine.restore(work.plan(), work.turn(), work.question(), live.stream, work.prior(), work.answer());
            });
        } catch (RuntimeException error) {
            if (live.stream != null) live.stream.discard();
            if (error instanceof DuplicateKeyException) throw conflict("duplicateRequest");
            if (error instanceof RejectedExecutionException) throw new AgentGraphProblem(429, "busy", null, "run");
            throw error;
        }
        active.put(live.id, live);
        live.stream.release();
        var persisted = live.handle.completion().thenAccept(result -> {
            try {
                live.stream.finish(journal, result, live.started);
            } catch (RuntimeException error) {
                log.error("AgentGraph chat run {} requires reconciliation ({})", live.id, error.getClass().getSimpleName());
                throw error;
            } finally {
                active.remove(live.id, live);
            }
        });
        return new Ticket(live.id, persisted);
    }

    public void stop(Actor actor, long chat, long run) {
        var summary = chats.get(actor, chat);
        if (!Long.toString(run).equals(summary.runId())) throw conflict("staleRun");
        if (summary.status().startsWith("WAITING_")) {
            journal.stopWaiting(actor, chat, run);
            return;
        }
        var live = active.get(run);
        if (live == null || !live.handle.cancel()) throw conflict("checkStatus");
    }

    public void confirmInterrupted(Actor actor, long chat, long run) {
        if (active.containsKey(run)) throw conflict("busy");
        journal.confirmInterrupted(actor, chat, run);
    }

    private static final class Live {
        final long started = System.nanoTime();
        long id;
        Run handle;
        ChatStream stream;
    }
}
