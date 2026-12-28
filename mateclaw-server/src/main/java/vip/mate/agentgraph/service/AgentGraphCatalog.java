package vip.mate.agentgraph.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowMapper;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.agentgraph.dto.AgentGraphDtos.Detail;
import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;
import vip.mate.agentgraph.dto.AgentGraphDtos.Metadata;
import vip.mate.agentgraph.dto.AgentGraphDtos.Page;
import vip.mate.agentgraph.dto.AgentGraphDtos.RunnableGraph;
import vip.mate.agentgraph.dto.AgentGraphDtos.Summary;
import vip.mate.agentgraph.dto.AgentGraphDtos.Version;
import vip.mate.agentgraph.engine.GraphCompiler;
import vip.mate.agentgraph.engine.GraphExecution;
import vip.mate.agentgraph.engine.GraphExecution.Run;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.model.AgentGraph;
import vip.mate.agentgraph.model.AgentGraphRevision;
import vip.mate.agentgraph.repository.AgentGraphStore;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;

@Service
@RequiredArgsConstructor
@Transactional
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class AgentGraphCatalog {
    private static final String FROM = """
             FROM mate_agent_graph g LEFT JOIN mate_agent_graph_revision r
               ON r.workspace_id=g.workspace_id AND r.graph_id=g.id AND r.id=g.latest_revision_id
             WHERE g.workspace_id=? AND g.deleted=0
            """;
    private static final String SELECT = "SELECT g.id,g.name,g.description,g.enabled,g.archived,g.update_time,"
            + "g.draft_json,r.revision " + FROM;
    private static final String OWNED = " WHERE workspace_id=? AND id=? AND deleted=0";
    private final JdbcTemplate db;
    private final AgentGraphDefinitions definitions;
    private final AgentGraphStore store;
    private final GraphCompiler compiler;
    private final GraphExecution execution;

    @Transactional(readOnly = true)
    public Page<Summary> list(long ws, String q, String status, int page, int size) {
        String filter = switch (status) {
            case "active" -> " AND g.archived=false";
            case "draft" -> " AND g.archived=false AND g.latest_revision_id IS NULL";
            case "published" -> " AND g.archived=false AND g.latest_revision_id IS NOT NULL";
            case "archived" -> " AND g.archived=true";
            default -> throw AgentGraphProblem.invalid("status");
        };
        return page(ws, q, page, size, SELECT, filter, (rs, i) ->
                summary(rs, definitions.read(rs.getString("draft_json"))));
    }

    @Transactional(readOnly = true)
    public Page<RunnableGraph> runnable(long ws, String q, int page, int size) {
        return page(ws, q, page, size, "SELECT g.id,g.name,r.revision " + FROM,
                " AND g.archived=false AND g.enabled=true AND r.id IS NOT NULL",
                (rs, i) -> new RunnableGraph(rs.getString("id"), rs.getString("name"), rs.getInt("revision")));
    }

    private <T> Page<T> page(long ws, String q, int page, int size, String sql, String filter, RowMapper<T> mapper) {
        if (page < 1 || size < 1 || size > 100 || q.length() > 160) throw AgentGraphProblem.invalid("page");
        String term = "%" + q.strip().toLowerCase(Locale.ROOT).replace("!", "!!")
                .replace("%", "!%").replace("_", "!_") + "%";
        String where = filter + " AND lower(g.name) LIKE ? ESCAPE '!'";
        long count = db.queryForObject("SELECT count(*) " + FROM + where, Long.class, ws, term);
        var rows = db.query(sql + where + " ORDER BY g.update_time DESC,g.id DESC LIMIT ? OFFSET ?",
                mapper, ws, term, size, (long) (page - 1) * size);
        return new Page<>(rows, count);
    }

    private Summary summary(ResultSet rs, JsonNode draft) throws SQLException {
        return new Summary(rs.getString("id"), rs.getString("name"), rs.getString("description"),
                rs.getBoolean("enabled"), rs.getBoolean("archived"), rs.getObject("revision", Integer.class),
                draft.path("nodes").size(), rs.getTimestamp("update_time").toLocalDateTime());
    }

    @Transactional(readOnly = true)
    public Detail detail(long ws, long id) {
        return db.query(SELECT + " AND g.id=?", (rs, i) -> {
            var draft = definitions.read(rs.getString("draft_json"));
            return new Detail(summary(rs, draft), draft, List.of());
        }, ws, id).stream().findFirst().orElseThrow(AgentGraphProblem::missing);
    }

    private String name(Metadata meta) {
        if (meta.name() == null || meta.name().isBlank() || meta.name().length() > 160) {
            throw AgentGraphProblem.invalid("name");
        }
        if (meta.description() != null && meta.description().length() > 2000) {
            throw AgentGraphProblem.invalid("description");
        }
        return meta.name().strip();
    }

    public Detail create(long ws, long actor, Metadata meta) {
        return insert(ws, actor, meta, definitions.empty(name(meta)));
    }

    public Detail importDefinition(long ws, long actor, JsonNode input) {
        var draft = definitions.imported(input);
        return insert(ws, actor, new Metadata(draft.path("name").asText(), null), draft);
    }

    public Detail copy(long ws, long actor, long id, Metadata meta) {
        var source = detail(ws, id);
        return insert(ws, actor, new Metadata(meta.name(), source.graph().description()),
                (ObjectNode) source.definition());
    }

    private Detail insert(long ws, long actor, Metadata meta, ObjectNode draft) {
        AgentGraph row = new AgentGraph();
        row.setName(name(meta));
        row.setDescription(meta.description());
        row.setDraftJson(definitions.check(draft.put("name", row.getName())).toString());
        long id = store.getGraph().insert(ws, actor, row);
        return detail(ws, id);
    }

    // Serialize every writer on the same parent before reading its current draft or revision.
    void lock(long ws, long id, boolean allowArchived) {
        boolean archived = db.query("SELECT archived FROM mate_agent_graph" + OWNED + " FOR UPDATE",
                (rs, i) -> rs.getBoolean(1), ws, id).stream().findFirst().orElseThrow(AgentGraphProblem::missing);
        if (archived && !allowArchived) throw new AgentGraphProblem(409, "archived", null, "archived");
    }

    public Detail edit(long ws, long id, Metadata meta) {
        lock(ws, id, false);
        String title = name(meta);
        var draft = (ObjectNode) detail(ws, id).definition();
        draft.put("name", title);
        db.update("UPDATE mate_agent_graph SET name=?,description=?,draft_json=?,update_time=CURRENT_TIMESTAMP" + OWNED,
                title, meta.description(), definitions.check(draft).toString(), ws, id);
        return detail(ws, id);
    }

    public Detail saveDraft(long ws, long id, JsonNode input) {
        lock(ws, id, false);
        var draft = definitions.check(input);
        draft.put("name", detail(ws, id).graph().name());
        db.update("UPDATE mate_agent_graph SET draft_json=?,update_time=CURRENT_TIMESTAMP" + OWNED,
                draft.toString(), ws, id);
        var saved = detail(ws, id);
        return new Detail(saved.graph(), saved.definition(), compiler.diagnose(ws, id, saved.definition()));
    }

    @Transactional(readOnly = true)
    public List<Issue> validate(long ws, long id) {
        return compiler.diagnose(ws, id, detail(ws, id).definition());
    }

    Run preview(long ws, long id, long actor, String input) {
        lock(ws, id, false);
        var plan = compiler.compile(ws, id, detail(ws, id).definition());
        var turn = new Turn(UUID.randomUUID().toString(), Long.toString(actor), "", 1, Map.of());
        return execution.preview(plan, turn, input);
    }

    public void enable(long ws, long id, boolean enabled) {
        lock(ws, id, false);
        if (enabled && detail(ws, id).graph().revision() == null) {
            throw new AgentGraphProblem(409, "unpublished", null, "revision");
        }
        db.update("UPDATE mate_agent_graph SET enabled=?,update_time=CURRENT_TIMESTAMP" + OWNED, enabled, ws, id);
    }

    public void archive(long ws, long id, boolean archived) {
        lock(ws, id, true);
        db.update("UPDATE mate_agent_graph SET archived=?,enabled=false,update_time=CURRENT_TIMESTAMP" + OWNED,
                archived, ws, id);
    }

    public void delete(long ws, long id) {
        lock(ws, id, true);
        db.update("UPDATE mate_agent_graph SET deleted=1,enabled=false,update_time=CURRENT_TIMESTAMP" + OWNED, ws, id);
    }

    public int snapshot(long ws, long id, long actor, String note) {
        lock(ws, id, false);
        if (note != null && note.length() > 512) throw AgentGraphProblem.invalid("note");
        var current = detail(ws, id);
        compiler.compile(ws, id, current.definition()).authorize(Long.toString(actor));
        var next = new AgentGraphRevision();
        next.setGraphId(id);
        next.setRevision(current.graph().revision() == null ? 1 : current.graph().revision() + 1);
        next.setNoteText(note);
        next.setDefinitionJson(current.definition().toString());
        long revisionId = store.getRevision().insert(ws, actor, next);
        db.update("UPDATE mate_agent_graph SET latest_revision_id=?,update_time=CURRENT_TIMESTAMP" + OWNED,
                revisionId, ws, id);
        return next.getRevision();
    }

    @Transactional(readOnly = true)
    public List<Version> versions(long ws, long id) {
        detail(ws, id);
        return db.query("""
                SELECT revision,note_text,created_by,create_time FROM mate_agent_graph_revision
                WHERE workspace_id=? AND graph_id=? ORDER BY revision DESC
                """, (rs, i) -> new Version(rs.getInt(1), rs.getString(2), rs.getString(3),
                rs.getTimestamp(4).toLocalDateTime()), ws, id);
    }

    @Transactional(readOnly = true)
    public JsonNode version(long ws, long id, int revision) {
        detail(ws, id);
        return db.query("""
                SELECT definition_json FROM mate_agent_graph_revision
                WHERE workspace_id=? AND graph_id=? AND revision=?
                """, (rs, i) -> definitions.read(rs.getString(1)), ws, id, revision)
                .stream().findFirst().orElseThrow(AgentGraphProblem::missing);
    }

    public Detail restore(long ws, long id, int revision) {
        lock(ws, id, false);
        return saveDraft(ws, id, version(ws, id, revision));
    }
}
