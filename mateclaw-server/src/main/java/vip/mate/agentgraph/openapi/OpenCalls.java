package vip.mate.agentgraph.openapi;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import vip.mate.agentgraph.chat.ChatConversations;
import vip.mate.agentgraph.chat.ChatDtos.Actor;
import vip.mate.agentgraph.chat.ChatDtos.Reply;
import vip.mate.agentgraph.chat.ChatDtos.Send;
import vip.mate.agentgraph.chat.ChatDtos.Transcript;
import vip.mate.agentgraph.chat.ChatRuntime;
import vip.mate.agentgraph.chat.ChatRuntime.Ticket;
import vip.mate.agentgraph.config.AgentGraphProperties;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.openapi.OpenKeys.Client;
import vip.mate.kbopen.auth.TokenHashUtil;

import java.io.IOException;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static vip.mate.agentgraph.chat.ChatDtos.id;
import static vip.mate.agentgraph.exception.AgentGraphProblem.invalid;
import static vip.mate.agentgraph.exception.AgentGraphProblem.missing;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = {"enabled", "open-api.enabled"}, havingValue = "true")
public class OpenCalls {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final OpenKeys keys;
    private final TokenHashUtil tokens;
    private final ChatRuntime runtime;
    private final ChatConversations chats;
    private final AgentGraphProperties properties;

    public record Summary(String workflowId, String name, int revision) {}
    public record Request(String user, String requestId, String conversationId, String message, Map<String, JsonNode> inputs) {}
    public record Resume(String user, String waitId, int turn, String answer) {}
    public record State(String workflowId, int revision, String conversationId, String runId, int turn, String status,
                        String answer, String waitId, String nodeId, String prompt, List<String> actions) {}
    public record Message(String runId, int turn, String question, String answer, String status) {}
    private record Existing(long run, String fingerprint) {}

    List<Summary> list(Client client) {
        return db.query("""
                SELECT g.id,g.name,r.revision FROM mate_agent_graph g JOIN mate_agent_graph_revision r
                ON r.workspace_id=g.workspace_id AND r.graph_id=g.id AND r.id=g.latest_revision_id
                WHERE g.workspace_id=? AND g.id=? AND g.api_enabled=TRUE AND g.enabled=TRUE AND g.archived=FALSE AND g.deleted=0
                """, (rs, i) -> new Summary(rs.getString(1), rs.getString(2), rs.getInt(3)), client.workspace(), client.graph());
    }

    private String prompt(String raw) {
        try {
            return json.readValue(raw, Transcript.class).messages().getLast().text();
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid waiting state");
        }
    }

    private State state(Client client, Actor actor, long run) {
        keys.verify(client, false);
        return db.query("""
                SELECT r.graph_id,v.revision,r.conversation_id,r.id,t.turn_number,t.status,t.answer,k.id,
                       k.waiting_node,t.intermediate_json
                FROM mate_agent_graph_run r JOIN mate_agent_graph_turn t ON t.workspace_id=r.workspace_id AND t.run_id=r.id
                JOIN mate_agent_graph_revision v ON v.workspace_id=r.workspace_id AND v.id=r.revision_id
                LEFT JOIN mate_agent_graph_checkpoint k ON k.workspace_id=r.workspace_id AND k.run_id=r.id AND k.status='WAITING'
                WHERE r.workspace_id=? AND r.graph_id=? AND r.subject_key=? AND r.id=? AND r.source_type='API'
                """, (rs, i) -> {
            String status = rs.getString(6);
            String wait = rs.getString(8);
            var actions = switch (status) {
                case "WAITING_APPROVAL" -> client.scopes().contains("approve") ? List.of("yes", "no") : List.<String>of();
                case "WAITING_INPUT" -> client.scopes().contains("run") ? List.of("reply") : List.<String>of();
                default -> List.<String>of();
            };
            return new State(rs.getString(1), rs.getInt(2), rs.getString(3), rs.getString(4), rs.getInt(5),
                    status, rs.getString(7), wait, rs.getString(9), wait == null ? null : prompt(rs.getString(10)), actions);
        }, actor.workspace(), client.graph(), actor.subject(), run).stream().findFirst().orElseThrow(AgentGraphProblem::missing);
    }

    State query(Client client, String user, String run) {
        client.require("query");
        return state(client, keys.actor(client, user), id(run));
    }

    List<Message> history(Client client, String user, String conversation, int page, int size) {
        client.require("query");
        keys.verify(client, false);
        var actor = keys.actor(client, user);
        long chat = id(conversation);
        if (!chats.get(actor, chat).graphId().equals(Long.toString(client.graph()))) throw missing();
        if (size > 20) throw invalid("size");
        return chats.history(actor, chat, page, size).items().stream()
                .map(m -> new Message(m.runId(), m.turn(), m.question(), m.answer(), m.status())).toList();
    }

    private Map<String, String> variables(Map<String, JsonNode> inputs) {
        var result = new TreeMap<String, String>();
        if (inputs == null) return result;
        if (inputs.size() > 32) throw invalid("inputs");
        inputs.forEach((name, value) -> {
            if (name.contains(".") || name.isBlank() || value == null || value.isNull()) throw invalid("inputs");
            String raw = value.isTextual() ? value.textValue() : value.toString();
            if (raw.length() > 16000) throw invalid("inputs");
            result.put("vars." + name, raw);
        });
        return result;
    }

    private String fingerprint(Request req, Map<String, String> variables) {
        try {
            return tokens.hash(json.writeValueAsString(new Object[]{req.conversationId(), req.message(), variables}));
        } catch (JsonProcessingException error) {
            throw invalid("inputs");
        }
    }

    private State existing(Client client, Actor actor, String request, String fingerprint) {
        var rows = db.query("""
                SELECT id,request_hash FROM mate_agent_graph_run WHERE workspace_id=? AND graph_id=?
                AND subject_key=? AND request_id=? AND source_type='API'
                """, (rs, i) -> new Existing(rs.getLong(1), rs.getString(2)), actor.workspace(),
                client.graph(), actor.subject(), request);
        if (rows.isEmpty()) return null;
        var existing = rows.getFirst();
        if (!fingerprint.equals(existing.fingerprint())) throw new AgentGraphProblem(409, "requestConflict", null, "requestId");
        return state(client, actor, existing.run());
    }

    private State result(Client client, Actor actor, Ticket ticket, boolean sync) {
        if (sync) {
            try {
                ticket.persisted().toCompletableFuture().get(30, TimeUnit.SECONDS);
            } catch (TimeoutException ignored) {
                // Return the durable running state. The engine still owns its independent timeout.
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (ExecutionException failure) {
                throw new AgentGraphProblem(503, "checkStatus", null, "run");
            }
        }
        return state(client, actor, ticket.run());
    }

    State start(Client client, String graph, Request req, boolean sync, SseEmitter emitter) {
        client.require("run");
        if (id(graph) != client.graph()) throw missing();
        keys.verify(client, false);
        var actor = keys.actor(client, req.user());
        if (req.message() == null || req.message().isBlank() || req.message().length() > 16000) throw invalid("message");
        if (req.requestId() == null || !req.requestId().matches("[a-zA-Z0-9_-]{1,96}")) throw invalid("requestId");
        var inputs = variables(req.inputs());
        String hash = fingerprint(req, inputs);
        State prior = existing(client, actor, req.requestId(), hash);
        if (prior != null) return prior;
        Ticket ticket;
        try {
            ticket = runtime.open(actor, graph, req.conversationId(), new Send(req.message(), req.requestId()),
                    hash, inputs, emitter, () -> keys.verify(client, true));
        } catch (AgentGraphProblem error) {
            if (error.getStatus() != 409) throw error;
            // A racing writer can win either the busy check or the unique constraint.
            prior = existing(client, actor, req.requestId(), hash);
            if (prior != null) return prior;
            throw error;
        }
        return emitter == null ? result(client, actor, ticket, sync) : null;
    }

    SseEmitter stream(Client client, String graph, Request req) throws IOException {
        var emitter = new SseEmitter((properties.execution().timeoutSeconds() + 5L) * 1000L);
        var prior = start(client, graph, req, false, emitter);
        if (prior != null) {
            emitter.send(SseEmitter.event().name("run_status").id("0").data(prior));
            emitter.complete();
        }
        return emitter;
    }

    State resume(Client client, String run, Resume req) {
        var actor = keys.actor(client, req.user());
        var current = state(client, actor, id(run));
        client.require(current.status().equals("WAITING_APPROVAL") ? "approve" : "run");
        if (current.waitId() == null || !current.waitId().equals(req.waitId()) || current.turn() != req.turn()) {
            throw new AgentGraphProblem(409, "staleWait", null, "waitId");
        }
        var ticket = runtime.continueOpen(actor, id(current.conversationId()),
                new Reply(run, req.turn(), req.waitId(), req.answer()), () -> keys.verify(client, true));
        return result(client, actor, ticket, true);
    }

    State stop(Client client, String run, String user) {
        client.require("stop");
        var actor = keys.actor(client, user);
        var current = state(client, actor, id(run));
        runtime.stop(actor, id(current.conversationId()), id(run));
        return state(client, actor, id(run));
    }
}
