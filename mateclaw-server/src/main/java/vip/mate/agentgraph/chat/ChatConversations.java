package vip.mate.agentgraph.chat;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.agentgraph.chat.ChatDtos.Actor;
import vip.mate.agentgraph.chat.ChatDtos.Approval;
import vip.mate.agentgraph.chat.ChatDtos.Conversation;
import vip.mate.agentgraph.chat.ChatDtos.Create;
import vip.mate.agentgraph.chat.ChatDtos.Edit;
import vip.mate.agentgraph.chat.ChatDtos.History;
import vip.mate.agentgraph.chat.ChatDtos.Transcript;
import vip.mate.agentgraph.dto.AgentGraphDtos.Page;
import vip.mate.agentgraph.engine.GraphCompiler;
import vip.mate.agentgraph.engine.GraphPlan;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.model.AgentGraphConversation;
import vip.mate.agentgraph.repository.AgentGraphStore;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.List;

import static vip.mate.agentgraph.chat.ChatDtos.conflict;
import static vip.mate.agentgraph.chat.ChatDtos.id;

@Service
@RequiredArgsConstructor
@ConditionalOnExpression("${mateclaw.agent-graph.enabled:false} && "
        + "(${mateclaw.agent-graph.chat-enabled:false} || ${mateclaw.agent-graph.open-api.enabled:false})")
public class ChatConversations {
    private static final String SELECT = """
            SELECT c.*,g.name,g.enabled,g.archived AS hidden,g.deleted AS removed,v.revision
            FROM mate_agent_graph_conversation c
            JOIN mate_agent_graph g ON g.workspace_id=c.workspace_id AND g.id=c.graph_id
            JOIN mate_agent_graph_revision v ON v.workspace_id=c.workspace_id AND v.graph_id=c.graph_id AND v.id=c.revision_id
            WHERE c.workspace_id=? AND c.subject_key=? AND c.deleted=0
            """;
    private final JdbcTemplate db;
    private final AgentGraphStore store;
    private final GraphCompiler compiler;
    private final ObjectMapper json;

    private Conversation summary(ResultSet rs) throws SQLException {
        return new Conversation(rs.getString("id"), rs.getString("graph_id"), rs.getString("name"),
                rs.getInt("revision"), rs.getString("title"), rs.getBoolean("pinned"), rs.getBoolean("archived"),
                rs.getObject("update_time", LocalDateTime.class), rs.getString("status"), rs.getString("current_run_id"),
                rs.getBoolean("enabled") && !rs.getBoolean("hidden") && rs.getInt("removed") == 0);
    }

    public Conversation get(Actor actor, long chat) {
        return db.query(SELECT + " AND c.id=?", (rs, i) -> summary(rs), actor.workspace(), actor.subject(), chat)
                .stream().findFirst().orElseThrow(AgentGraphProblem::missing);
    }

    private long offset(int page, int size) {
        if (page < 1 || size < 1 || size > 100) throw AgentGraphProblem.invalid("page");
        return (long) (page - 1) * size;
    }

    public Page<Conversation> list(Actor actor, boolean archived, int page, int size) {
        long skip = offset(page, size);
        long total = db.queryForObject("""
                SELECT COUNT(*) FROM mate_agent_graph_conversation
                WHERE workspace_id=? AND subject_key=? AND deleted=0 AND archived=?
                """, Long.class, actor.workspace(), actor.subject(), archived);
        var items = db.query(SELECT + " AND c.archived=? ORDER BY c.pinned DESC,c.update_time DESC,c.id DESC LIMIT ? OFFSET ?",
                (rs, i) -> summary(rs), actor.workspace(), actor.subject(), archived, size, skip);
        return new Page<>(items, total);
    }

    public Page<History> history(Actor actor, long chat, int page, int size) {
        long skip = offset(page, size);
        get(actor, chat);
        long total = db.queryForObject("""
                SELECT COUNT(*) FROM mate_agent_graph_turn WHERE workspace_id=? AND conversation_id=? AND created_by=?
                """, Long.class, actor.workspace(), chat, actor.user());
        var items = db.query("""
                SELECT t.*,k.id AS wait_id FROM mate_agent_graph_turn t
                LEFT JOIN mate_agent_graph_checkpoint k ON k.workspace_id=t.workspace_id AND k.run_id=t.run_id AND k.status='WAITING'
                WHERE t.workspace_id=? AND t.conversation_id=? AND t.created_by=?
                ORDER BY t.turn_number DESC LIMIT ? OFFSET ?
                """, (rs, i) -> {
            var log = decode(rs.getString("intermediate_json"), Transcript.class);
            return new History(rs.getString("run_id"), rs.getInt("turn_number"), rs.getString("question"),
                    rs.getString("answer"), log.messages(), rs.getString("status"), rs.getString("wait_id"),
                    log.sequence(), rs.getObject("create_time", LocalDateTime.class));
        }, actor.workspace(), chat, actor.user(), size, skip);
        return new Page<>(items, total);
    }

    public List<Approval> approvals(long workspace, int page, int size) {
        return db.query("""
                SELECT t.conversation_id,t.run_id,t.turn_number,k.id,t.intermediate_json
                FROM mate_agent_graph_turn t JOIN mate_agent_graph_checkpoint k
                ON k.workspace_id=t.workspace_id AND k.run_id=t.run_id AND k.status='WAITING'
                JOIN mate_agent_graph_run r ON r.workspace_id=t.workspace_id AND r.id=t.run_id
                WHERE t.workspace_id=? AND t.status='WAITING_APPROVAL' AND r.source_type='CHAT'
                ORDER BY t.update_time,t.id LIMIT ? OFFSET ?
                """, (rs, i) -> new Approval(rs.getString(1), rs.getString(2), rs.getInt(3), rs.getString(4),
                decode(rs.getString(5), Transcript.class).messages().getLast().text()), workspace, size, offset(page, size));
    }

    private String title(String value) {
        if (value == null || value.isBlank() || value.length() > 256) throw AgentGraphProblem.invalid("title");
        return value.strip();
    }

    @Transactional
    public Conversation create(Actor actor, Create body) {
        long graph = id(body.graphId());
        long revision = enabled(actor.workspace(), graph);
        var row = new AgentGraphConversation();
        row.setGraphId(graph);
        row.setRevisionId(revision);
        row.setSubjectKey(actor.subject());
        row.setStatus("IDLE");
        row.setVariablesJson("{}");
        plan(actor.workspace(), graph, revision, actor.user());
        row.setTitle(body.title() == null ? store.getGraph().find(actor.workspace(), graph).orElseThrow().getName()
                : title(body.title()));
        return get(actor, store.getConversation().insert(actor.workspace(), actor.user(), row));
    }

    private long enabled(long ws, long graph) {
        return db.query("""
                SELECT latest_revision_id FROM mate_agent_graph WHERE workspace_id=? AND id=? AND deleted=0
                AND enabled=TRUE AND archived=FALSE AND latest_revision_id IS NOT NULL FOR UPDATE
                """, (rs, i) -> rs.getLong(1), ws, graph).stream().findFirst().orElseThrow(() -> conflict("unavailable"));
    }

    GraphPlan plan(AgentGraphConversation row) {
        if (row.getArchived()) throw conflict("archived");
        enabled(row.getWorkspaceId(), row.getGraphId());
        return plan(row.getWorkspaceId(), row.getGraphId(), row.getRevisionId(), row.getCreatedBy());
    }

    private GraphPlan plan(long ws, long graph, long revision, long actor) {
        var version = store.getRevision().find(ws, revision).filter(v -> v.getGraphId() == graph)
                .orElseThrow(AgentGraphProblem::missing);
        var plan = compiler.compile(ws, graph, decode(version.getDefinitionJson(), JsonNode.class));
        plan.authorize(Long.toString(actor));
        return plan;
    }

    AgentGraphConversation lock(Actor actor, long chat, boolean review) {
        var row = lockInWorkspace(actor.workspace(), chat);
        String owner = row.getSubjectKey();
        if (review ? !owner.startsWith("user:") : !actor.subject().equals(owner)) throw AgentGraphProblem.missing();
        return row;
    }

    AgentGraphConversation lockInWorkspace(long workspace, long chat) {
        db.query("""
                SELECT id FROM mate_agent_graph_conversation WHERE workspace_id=? AND id=? AND deleted=0 FOR UPDATE
                """, (rs, i) -> rs.getLong(1), workspace, chat).stream().findFirst()
                .orElseThrow(AgentGraphProblem::missing);
        return store.getConversation().find(workspace, chat).orElseThrow(AgentGraphProblem::missing);
    }

    @Transactional
    public void edit(Actor actor, long chat, Edit body, boolean delete) {
        var row = lock(actor, chat, false);
        if (row.getCurrentRunId() != null && (delete || Boolean.TRUE.equals(body.archived()))) throw conflict("busy");
        db.update("""
                UPDATE mate_agent_graph_conversation SET title=?,pinned=?,archived=?,deleted=?,update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND id=? AND subject_key=?
                """, body.title() == null ? row.getTitle() : title(body.title()),
                body.pinned() == null ? row.getPinned() : body.pinned(),
                body.archived() == null ? row.getArchived() : body.archived(),
                delete ? 1 : 0, actor.workspace(), chat, actor.subject());
    }

    String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid chat state", error);
        }
    }

    <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw new IllegalStateException("Invalid chat state", error);
        }
    }
}
