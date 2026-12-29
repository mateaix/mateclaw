package vip.mate.agentgraph.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;
import vip.mate.agentgraph.dto.AgentGraphDtos.Page;
import vip.mate.agentgraph.dto.PreviewDtos.Detail;
import vip.mate.agentgraph.dto.PreviewDtos.Frame;
import vip.mate.agentgraph.dto.PreviewDtos.Info;
import vip.mate.agentgraph.dto.PreviewDtos.Node;
import vip.mate.agentgraph.dto.PreviewDtos.Request;
import vip.mate.agentgraph.dto.PreviewDtos.Snapshot;
import vip.mate.agentgraph.engine.GraphCompiler;
import vip.mate.agentgraph.engine.GraphExecution.Change;
import vip.mate.agentgraph.engine.GraphPlan;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.model.AgentGraphRun;
import vip.mate.agentgraph.model.AgentGraphRunStep;
import vip.mate.agentgraph.repository.AgentGraphStore;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class PreviewHistory {
    private static final String FROM = """
             FROM mate_agent_graph_run r JOIN mate_agent_graph g
               ON g.workspace_id=r.workspace_id AND g.id=r.graph_id AND g.deleted=0
             LEFT JOIN mate_agent_graph_revision v
               ON v.workspace_id=r.workspace_id AND v.graph_id=r.graph_id AND v.id=r.revision_id
             WHERE r.workspace_id=? AND r.graph_id=?
            """;
    private static final String SELECT = "SELECT r.id,r.status,r.source_type,v.revision,r.started_at,r.elapsed_ms ";
    private static final Pattern ITERATION = Pattern.compile("\\[(\\d+)]");
    private static final Set<String> EXTERNAL = Set.of("AGENT", "LLM", "EXTRACT", "CLASSIFY", "HTTP", "MCP");

    private final AgentGraphStore store;
    private final AgentGraphCatalog catalog;
    private final AgentGraphDefinitions definitions;
    private final GraphCompiler compiler;
    private final JdbcTemplate db;
    private final ObjectMapper json;

    record Start(long id, GraphPlan plan, PreviewTrace trace, Info info, Map<String, String> variables) {}
    private record Metadata(List<Change> changes, List<String> tools) {}

    @Transactional
    public Start begin(long ws, long graph, long actor, Request request) {
        catalog.lock(ws, graph, false);
        var saved = catalog.detail(ws, graph);
        JsonNode frozen = request.definition() == null ? saved.definition() : definitions.check(request.definition());
        var plan = compiler.compile(ws, graph, frozen);
        plan.authorize(Long.toString(actor));
        if (request.input() == null || request.input().length() > 16000) throw AgentGraphProblem.invalid("input");
        var variables = plan.previewVariables(request.variables() == null ? Map.of() : request.variables());
        var trace = new PreviewTrace(plan, request.input());
        if (!request.confirmed() && trace.snapshot.nodes().stream().map(Node::type).anyMatch(EXTERNAL::contains)) {
            throw new AgentGraphProblem(409, "confirmation", null, "confirmed");
        }
        var row = new AgentGraphRun();
        Integer revision = saved.graph().revision();
        if (revision != null && frozen.equals(catalog.version(ws, graph, revision))) {
            row.setRevisionId(db.queryForObject("""
                    SELECT id FROM mate_agent_graph_revision WHERE workspace_id=? AND graph_id=? AND revision=?
                    """, Long.class, ws, graph, revision));
        } else {
            revision = null;
        }
        row.setGraphId(graph);
        row.setSourceType("PREVIEW");
        row.setSubjectKey("admin:" + actor);
        row.setStatus("RUNNING");
        row.setInputJson(encode(trace.snapshot));
        row.setStartedAt(LocalDateTime.now());
        long id = store.getRun().insert(ws, actor, row);
        return new Start(id, plan, trace, new Info(Long.toString(id), "RUNNING", "PREVIEW",
                revision, row.getStartedAt(), 0L), variables);
    }

    @Transactional
    public void save(long ws, long actor, long id, String status, long elapsed, String output, Issue failure,
                     List<Frame> frames) {
        for (var frame : frames) {
            var step = new AgentGraphRunStep();
            step.setRunId(id);
            step.setNodePath(frame.path());
            var iteration = ITERATION.matcher(frame.path());
            while (iteration.find()) step.setIterationIndex(Integer.valueOf(iteration.group(1)));
            step.setBranchName(frame.branch());
            step.setInputJson(encode(frame.input()));
            step.setOutputJson(encode(frame.output()));
            step.setChangesJson(encode(new Metadata(frame.changes(), frame.tools())));
            step.setStatus(frame.status());
            step.setElapsedMs(frame.elapsedMs());
            store.getRunStep().insert(ws, actor, step);
        }
        boolean active = status.startsWith("WAITING_") || "RUNNING".equals(status);
        int changed = db.update("""
                UPDATE mate_agent_graph_run SET status=?,elapsed_ms=?,output_json=?,error_message=?,
                       completed_at=?,update_time=CURRENT_TIMESTAMP
                WHERE workspace_id=? AND id=? AND created_by=? AND source_type='PREVIEW'
                """, status, elapsed, encode(output), failure == null ? null : encode(failure),
                active ? null : LocalDateTime.now(), ws, id, actor);
        if (changed != 1) throw AgentGraphProblem.missing();
    }

    private Info info(ResultSet rs) throws SQLException {
        return new Info(rs.getString("id"), rs.getString("status"), rs.getString("source_type"),
                rs.getObject("revision", Integer.class), rs.getObject("started_at", LocalDateTime.class),
                rs.getObject("elapsed_ms", Long.class));
    }

    @Transactional(readOnly = true)
    public Page<Info> list(long ws, long graph, LocalDateTime from, LocalDateTime to, String status,
                           String source, Integer revision, int page, int size) {
        if (page < 1 || size < 1 || size > 100 || revision != null && revision < 0
                || from != null && to != null && from.isAfter(to)) throw AgentGraphProblem.invalid("filter");
        catalog.detail(ws, graph);
        String where = FROM;
        List<Object> args = new ArrayList<>(List.of(ws, graph));
        if (from != null) {
            where += " AND r.create_time>=?";
            args.add(from);
        }
        if (to != null) {
            where += " AND r.create_time<=?";
            args.add(to);
        }
        if (!status.isBlank()) {
            where += " AND r.status=?";
            args.add(status);
        }
        if (!source.isBlank()) {
            where += " AND r.source_type=?";
            args.add(source);
        }
        if (revision != null) {
            if (revision == 0) where += " AND r.revision_id IS NULL";
            else {
                where += " AND v.revision=?";
                args.add(revision);
            }
        }
        long total = db.queryForObject("SELECT count(*) " + where, Long.class, args.toArray());
        args.add(size);
        args.add((long) (page - 1) * size);
        return new Page<>(db.query(SELECT + where + " ORDER BY r.create_time DESC,r.id DESC LIMIT ? OFFSET ?",
                (rs, i) -> info(rs), args.toArray()), total);
    }

    @Transactional(readOnly = true)
    public Detail stored(long ws, long graph, long id) {
        var run = db.query(SELECT + FROM + " AND r.id=? AND r.source_type='PREVIEW'",
                (rs, i) -> info(rs), ws, graph, id).stream().findFirst().orElseThrow(AgentGraphProblem::missing);
        var row = store.getRun().find(ws, id).orElseThrow(AgentGraphProblem::missing);
        var frames = db.query("""
                SELECT node_path,status,branch_name,elapsed_ms,input_json,output_json,changes_json
                FROM mate_agent_graph_run_step WHERE workspace_id=? AND run_id=? ORDER BY create_time,id
                """, (rs, i) -> {
            var meta = decode(rs.getString("changes_json"), Metadata.class);
            return new Frame(rs.getString("node_path"), rs.getString("status"), rs.getString("branch_name"),
                    rs.getLong("elapsed_ms"), decode(rs.getString("input_json"), String.class),
                    decode(rs.getString("output_json"), String.class), meta.changes(), meta.tools());
        }, ws, id);
        return new Detail(run, decode(row.getInputJson(), Snapshot.class), frames,
                decode(row.getOutputJson(), String.class), decode(row.getErrorMessage(), Issue.class), false, null);
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (JsonProcessingException error) {
            throw AgentGraphProblem.invalid("trace");
        }
    }

    private <T> T decode(String value, Class<T> type) {
        if (value == null) return null;
        try {
            return json.readValue(value, type);
        } catch (JsonProcessingException error) {
            throw AgentGraphProblem.invalid("trace");
        }
    }
}
