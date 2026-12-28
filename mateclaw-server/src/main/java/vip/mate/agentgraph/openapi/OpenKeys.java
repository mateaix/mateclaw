package vip.mate.agentgraph.openapi;

import com.baomidou.mybatisplus.core.toolkit.IdWorker;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.agentgraph.adapter.GraphResourceAccess;
import vip.mate.agentgraph.chat.ChatDtos.Actor;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.model.AgentGraphApiBinding;
import vip.mate.agentgraph.model.AgentGraphApiKey;
import vip.mate.agentgraph.repository.AgentGraphStore;
import vip.mate.agentgraph.security.AgentGraphSecrets;
import vip.mate.kbopen.auth.TokenHashUtil;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;

import static vip.mate.agentgraph.exception.AgentGraphProblem.invalid;
import static vip.mate.agentgraph.exception.AgentGraphProblem.missing;

@Service
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = {"enabled", "open-api.enabled"}, havingValue = "true")
public class OpenKeys {
    private static final Set<String> SCOPES = Set.of("run", "query", "stop", "approve");
    private final JdbcTemplate db;
    private final AgentGraphStore store;
    private final AgentGraphSecrets secrets;
    private final TokenHashUtil tokens;
    private final GraphResourceAccess resources;

    public record Create(String name, Set<String> scopes, int days, int rpm) {}
    public record Issued(String id, String token) {
        @Override
        public String toString() {
            return "Issued[id=" + id + "]";
        }
    }
    public record Key(String id, String name, List<String> scopes, boolean enabled, int rpm,
                      LocalDateTime expiresAt, LocalDateTime revokedAt, LocalDateTime lastUsedAt) {}
    public record Call(String keyId, String operation, int status, LocalDateTime time) {}
    public record Settings(boolean enabled, List<Key> keys, List<Call> calls) {}
    public record Client(long workspace, long owner, long key, long graph, Set<String> scopes) {
        void require(String scope) {
            if (!scopes.contains(scope)) throw new AgentGraphProblem(403, "scopeDenied", null, "scope");
        }
    }

    public Settings settings(long ws, long graph) {
        boolean enabled = db.query("SELECT api_enabled FROM mate_agent_graph WHERE workspace_id=? AND id=? AND deleted=0",
                (rs, i) -> rs.getBoolean(1), ws, graph).stream().findFirst().orElseThrow(AgentGraphProblem::missing);
        var keys = db.query("""
                SELECT k.id,k.name,b.scopes,k.enabled,k.requests_per_minute,k.expires_at,k.revoked_at,k.last_used_at
                FROM mate_agent_graph_api_binding b JOIN mate_agent_graph_api_key k
                ON k.workspace_id=b.workspace_id AND k.id=b.api_key_id
                WHERE b.workspace_id=? AND b.graph_id=? ORDER BY k.id DESC
                """, (rs, i) -> new Key(rs.getString(1), rs.getString(2), List.of(rs.getString(3).split(",")),
                rs.getBoolean(4), rs.getInt(5), rs.getObject(6, LocalDateTime.class),
                rs.getObject(7, LocalDateTime.class), rs.getObject(8, LocalDateTime.class)), ws, graph);
        var calls = db.query("""
                SELECT c.api_key_id,c.operation,c.http_status,c.create_time FROM mate_agent_graph_api_call c
                JOIN mate_agent_graph_api_binding b ON b.workspace_id=c.workspace_id AND b.api_key_id=c.api_key_id
                WHERE c.workspace_id=? AND b.graph_id=? ORDER BY c.create_time DESC,c.id DESC LIMIT 50
                """, (rs, i) -> new Call(rs.getString(1), rs.getString(2), rs.getInt(3),
                rs.getObject(4, LocalDateTime.class)), ws, graph);
        return new Settings(enabled, keys, calls);
    }

    public void service(long ws, long graph, boolean enabled) {
        if (db.update("UPDATE mate_agent_graph SET api_enabled=? WHERE workspace_id=? AND id=? AND deleted=0",
                enabled, ws, graph) != 1) throw missing();
    }

    @Transactional
    public Issued issue(long ws, long graph, long owner, Create body) {
        if (body.name() == null || body.name().isBlank() || body.name().length() > 128
                || body.scopes() == null || body.scopes().isEmpty() || body.scopes().stream().anyMatch(s -> s == null || !SCOPES.contains(s))
                || body.days() < 1 || body.days() > 365 || body.rpm() < 1 || body.rpm() > 600) throw invalid("key");
        store.getGraph().find(ws, graph).orElseThrow(AgentGraphProblem::missing);
        var key = new AgentGraphApiKey();
        key.setName(body.name().strip());
        key.setExpiresAt(LocalDateTime.now().plusDays(body.days()));
        key.setScopes(String.join(",", new TreeSet<>(body.scopes())));
        String token = tokens.generate("mag_", 32);
        secrets.setKeyDigest(key, token);
        long id = store.getApiKey().insert(ws, owner, key);
        var binding = new AgentGraphApiBinding();
        binding.setApiKeyId(id);
        binding.setGraphId(graph);
        binding.setScopes(key.getScopes());
        store.getApiBinding().insert(ws, owner, binding);
        db.update("UPDATE mate_agent_graph_api_key SET enabled=TRUE,requests_per_minute=? WHERE workspace_id=? AND id=?",
                body.rpm(), ws, id);
        return new Issued(Long.toString(id), token);
    }

    public void change(long ws, long graph, long key, String action) {
        String clause = switch (action) {
            case "revoke" -> "enabled=FALSE,revoked_at=CURRENT_TIMESTAMP";
            case "enable" -> "enabled=TRUE";
            case "disable" -> "enabled=FALSE";
            default -> throw invalid("action");
        };
        if (db.update("UPDATE mate_agent_graph_api_key SET " + clause + """
                ,update_time=CURRENT_TIMESTAMP WHERE workspace_id=? AND id=? AND revoked_at IS NULL
                AND EXISTS (SELECT 1 FROM mate_agent_graph_api_binding WHERE workspace_id=? AND graph_id=? AND api_key_id=?)
                """, ws, key, ws, graph, key) != 1) throw missing();
    }

    static AgentGraphProblem unauthorized() {
        return new AgentGraphProblem(401, "invalidKey", null, "authorization");
    }

    // One key per binding. The request never selects the workspace or the execution account.
    @Transactional(noRollbackFor = AgentGraphProblem.class)
    public Client authenticate(String header) {
        if (header == null || !header.matches("Bearer mag_[A-Za-z0-9_-]{43}")) throw unauthorized();
        var client = db.query("""
                SELECT k.workspace_id,k.created_by,k.id,b.graph_id,k.scopes,b.scopes
                FROM mate_agent_graph_api_key k JOIN mate_agent_graph_api_binding b
                ON k.workspace_id=b.workspace_id AND k.id=b.api_key_id
                WHERE k.key_hash=? AND k.enabled=TRUE AND k.revoked_at IS NULL AND k.expires_at>CURRENT_TIMESTAMP
                """, (rs, i) -> {
            var allowed = new TreeSet<>(List.of(rs.getString(5).split(",")));
            allowed.retainAll(List.of(rs.getString(6).split(",")));
            return new Client(rs.getLong(1), rs.getLong(2), rs.getLong(3), rs.getLong(4), Set.copyOf(allowed));
        }, tokens.hash(header.substring(7))).stream().findFirst().orElseThrow(OpenKeys::unauthorized);
        long minute = System.currentTimeMillis() / 60000;
        int updated = db.update("""
                UPDATE mate_agent_graph_api_key SET window_count=CASE WHEN window_minute=? THEN window_count+1 ELSE 1 END,
                window_minute=?,last_used_at=CURRENT_TIMESTAMP WHERE workspace_id=? AND id=?
                AND (window_minute<>? OR window_count<requests_per_minute)
                AND enabled=TRUE AND revoked_at IS NULL AND expires_at>CURRENT_TIMESTAMP
                """, minute, minute, client.workspace(), client.key(), minute);
        if (updated != 1) {
            audit(client, "rateLimit", 429);
            throw new AgentGraphProblem(429, "rateLimit", null, "key");
        }
        try {
            resources.authorize(client.workspace(), Long.toString(client.owner()));
        } catch (GraphFault denied) {
            throw unauthorized();
        }
        return client;
    }

    public void verify(Client client, boolean lock) {
        if (db.query("""
                SELECT k.id FROM mate_agent_graph_api_key k JOIN mate_agent_graph g ON g.workspace_id=k.workspace_id
                WHERE k.workspace_id=? AND k.id=? AND k.enabled=TRUE AND k.revoked_at IS NULL AND k.expires_at>CURRENT_TIMESTAMP
                AND g.id=? AND g.api_enabled=TRUE AND g.enabled=TRUE AND g.deleted=0 AND g.archived=FALSE
                AND g.latest_revision_id IS NOT NULL
                """ + (lock ? " FOR UPDATE" : ""), (rs, i) -> rs.getLong(1),
                client.workspace(), client.key(), client.graph()).isEmpty()) throw missing();
    }

    Actor actor(Client client, String user) {
        if (user == null || user.isBlank() || user.length() > 128) throw invalid("user");
        return new Actor(client.workspace(), client.owner(), "api:" + client.key() + ":" + tokens.hash(user),
                client.scopes().contains("approve"));
    }

    void audit(Client client, String operation, int status) {
        db.update("""
                INSERT INTO mate_agent_graph_api_call(id,workspace_id,api_key_id,operation,http_status) VALUES(?,?,?,?,?)
                """, IdWorker.getId(), client.workspace(), client.key(), operation, status);
    }
}
