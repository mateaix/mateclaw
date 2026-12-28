package vip.mate.agentgraph.chat;

import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import vip.mate.agentgraph.chat.ChatDtos.Event;
import vip.mate.agentgraph.chat.ChatDtos.Message;
import vip.mate.agentgraph.chat.ChatDtos.Transcript;
import vip.mate.agentgraph.chat.ChatJournal.Work;
import vip.mate.agentgraph.engine.GraphExecution.Hooks;
import vip.mate.agentgraph.engine.GraphExecution.Result;
import vip.mate.agentgraph.engine.GraphExecution.Status;
import vip.mate.agentgraph.engine.GraphExecution.Trace;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;

/** Only user-visible content crosses the event boundary. A detached reader cannot stall the engine. */
final class ChatStream implements Hooks {
    private final Work work;
    private final SseEmitter emitter;
    private final CompletableFuture<Void> committed = new CompletableFuture<>();
    private final ArrayBlockingQueue<Event> queue = new ArrayBlockingQueue<>(512);
    private final List<Message> messages;
    private int sequence;
    private boolean sealed;
    private volatile boolean detached;
    private boolean streamed;
    private String waitingNode;

    ChatStream(Work work, SseEmitter emitter) {
        this.work = work;
        this.emitter = emitter;
        messages = new ArrayList<>(work.log().messages());
        sequence = work.log().sequence();
        detached = emitter == null;
        if (emitter != null) {
            emitter.onCompletion(() -> detached = true);
            emitter.onTimeout(() -> detached = true);
            emitter.onError(error -> detached = true);
        }
    }

    void release() {
        if (emitter != null) Thread.startVirtualThread(this::deliver);
        if (work.prior() == null) offer("workflow_started", null, null);
        else emit("node_started", null);
        committed.complete(null);
    }

    void discard() {
        committed.cancel(false);
    }

    @Override
    public void admitted() {
        committed.join();
    }

    private record PublicEvent(String conversationId, String runId, int turn, int sequence,
                               String type, String text, String waitId, String nodeId, List<String> actions) {}

    private PublicEvent external(Event event) {
        var actions = switch (event.type()) {
            case "waiting_input" -> List.of("reply");
            case "waiting_approval" -> work.owner().mayApprove() ? List.of("yes", "no") : List.<String>of();
            default -> List.<String>of();
        };
        return new PublicEvent(Long.toString(work.chat()), event.runId(), event.turn(), event.sequence(),
                event.type(), event.text(), event.waitId(), event.waitId() == null ? null : waitingNode, actions);
    }

    private void deliver() {
        try {
            while (!detached) {
                var event = queue.poll(1, TimeUnit.SECONDS);
                if (event == null) continue;
                Object payload = work.owner().external() ? external(event) : event;
                emitter.send(SseEmitter.event().id(Integer.toString(event.sequence())).name(event.type()).data(payload));
                if (switch (event.type()) {
                    case "waiting_input", "waiting_approval", "workflow_finished", "workflow_cancelled", "error" -> true;
                    default -> false;
                }) break;
            }
            emitter.complete();
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            emitter.complete();
        } catch (IOException | IllegalStateException ignored) {
            // The client can reconnect via the conversation and message resources.
        } finally {
            detached = true;
        }
    }

    private void offer(String type, String text, String waitId) {
        if (!detached && !queue.offer(new Event(work.turn().runId(), work.turn().number(), sequence, type, text, waitId))) {
            detached = true;
        }
    }

    private synchronized void emit(String type, String text) {
        if (sealed) return;
        sequence++;
        offer(type, text, null);
    }

    @Override
    public void starting(String path, Step step) {
        emit("node_started", null);
    }

    @Override
    public void recorded(Trace trace) {
        emit("node_finished", null);
    }

    @Override
    public boolean streaming() {
        return true;
    }

    @Override
    public synchronized void delta(String path, String content) {
        // An intermediate model answer may be private input for a later step.
        var routes = work.plan().routes().get(path);
        if (routes == null || routes.get("") == null) return;
        var next = work.plan().steps().get(routes.get(""));
        if (next != null && next.type().equals("END") && next.option("input").isEmpty()) {
            streamed = true;
            emit("message_delta", content);
        }
    }

    @Override
    public synchronized void output(String path, String content) {
        if (sealed || path.contains("/")) return;
        messages.add(new Message("output", content));
        emit("message_output", content);
    }

    synchronized void finish(ChatJournal journal, Result result, long started) {
        sealed = true;
        String type = switch (result.status()) {
            case WAITING_INPUT -> "waiting_input";
            case WAITING_APPROVAL -> "waiting_approval";
            case SUCCEEDED -> "workflow_finished";
            case CANCELLED -> "workflow_cancelled";
            default -> "error";
        };
        boolean waiting = result.checkpoint() != null;
        if (waiting) waitingNode = result.checkpoint().nodeId();
        boolean success = result.status() == Status.SUCCEEDED;
        if (waiting) messages.add(new Message(type, result.output()));
        boolean delta = success && !streamed && !result.output().isEmpty();
        int last = sequence + (delta ? 2 : 1);
        try {
            String waitId = journal.finish(work, result, new Transcript(last, List.copyOf(messages)),
                    TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started));
            if (delta) {
                sequence++;
                offer("message_delta", result.output(), null);
            }
            sequence = last;
            offer(type, success || waiting ? result.output() : null, waitId);
        } catch (RuntimeException error) {
            sequence++;
            offer("error", null, null);
            throw error;
        }
    }
}
