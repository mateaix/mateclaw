package vip.mate.agentgraph.chat;

import vip.mate.agentgraph.exception.AgentGraphProblem;

import java.time.LocalDateTime;
import java.util.List;

public final class ChatDtos {
    private ChatDtos() {}

    public record Actor(long workspace, long user, String subject, boolean mayApprove) {
        public Actor(long workspace, long user) {
            this(workspace, user, "user:" + user, false);
        }

        boolean external() {
            return subject.startsWith("api:");
        }
    }
    public record Create(String graphId, String title) {}
    public record Edit(String title, Boolean pinned, Boolean archived) {}
    public record Send(String message, String requestId) {}
    public record Reply(String runId, int turn, String waitId, String answer) {}
    public record Target(String runId) {}
    public record Conversation(String id, String graphId, String name, int revision, String title,
                               boolean pinned, boolean archived, LocalDateTime lastActiveAt,
                               String status, String runId, boolean available) {}
    public record Message(String type, String text) {}
    public record Transcript(int sequence, List<Message> messages) {}
    public record History(String runId, int turn, String question, String answer, List<Message> intermediate,
                          String status, String waitId, int sequence, LocalDateTime createdAt) {}
    public record Approval(String conversationId, String runId, int turn, String waitId, String prompt) {}
    public record Event(String runId, int turn, int sequence, String type, String text, String waitId) {}

    public static long id(String text) {
        try {
            long value = Long.parseLong(text);
            if (value > 0 && Long.toString(value).equals(text)) return value;
        } catch (NumberFormatException ignored) {
            // Reject malformed identifiers before querying.
        }
        throw AgentGraphProblem.invalid("id");
    }

    static AgentGraphProblem conflict(String code) {
        return new AgentGraphProblem(409, code, null, "run");
    }
}
