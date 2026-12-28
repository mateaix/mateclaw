package vip.mate.agentgraph.service;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import vip.mate.agentgraph.engine.GraphCompiler.Resources;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
class CatalogResources implements Resources {
    private final JdbcTemplate db;
    private final AgentGraphDefinitions definitions;

    @Override
    public JsonNode revision(long ws, long id, int revision) {
        return db.query("""
                SELECT r.definition_json FROM mate_agent_graph_revision r JOIN mate_agent_graph g
                  ON r.workspace_id=g.workspace_id AND r.graph_id=g.id
                WHERE g.workspace_id=? AND g.id=? AND r.revision=?
                  AND g.enabled=true AND g.archived=false AND g.deleted=0
                """, (rs, i) -> definitions.read(rs.getString(1)), ws, id, revision)
                .stream().findFirst().orElse(null);
    }

    @Override
    public String environment(long ws, String name) {
        return db.query("""
                SELECT plain_value FROM mate_agent_graph_environment
                WHERE workspace_id=? AND name=? AND sensitive_flag=false AND plain_value IS NOT NULL
                """, (rs, i) -> rs.getString(1), ws, name).stream().findFirst().orElse(null);
    }
}
