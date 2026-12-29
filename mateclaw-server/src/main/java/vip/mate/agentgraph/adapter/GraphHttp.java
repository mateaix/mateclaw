package vip.mate.agentgraph.adapter;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.json.JsonMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import vip.mate.agentgraph.adapter.GraphHttp.Policy;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.engine.GraphPlan.Step;
import vip.mate.system.service.SettingCrypto;

import java.io.InputStream;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.time.Duration;
import java.util.List;
import java.util.StringJoiner;

import static java.nio.charset.StandardCharsets.UTF_8;
import static vip.mate.agentgraph.engine.GraphFault.require;

@Component
@EnableConfigurationProperties(Policy.class)
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class GraphHttp {
    public record Target(long workspaceId, String url, String method, String credentialRef) {}
    @ConfigurationProperties("mateclaw.agent-graph.http")
    public record Policy(List<Target> targets) {}

    private final Policy policy;
    private final JdbcTemplate db;
    private final SettingCrypto crypto;
    private final HttpClient client;
    private final JsonMapper json = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS).build();

    @Autowired
    public GraphHttp(Policy policy, JdbcTemplate db, SettingCrypto crypto) {
        this(policy, db, crypto, HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5))
                .followRedirects(HttpClient.Redirect.NEVER).build());
    }

    GraphHttp(Policy policy, JdbcTemplate db, SettingCrypto crypto, HttpClient client) {
        this.policy = policy;
        this.db = db;
        this.crypto = crypto;
        this.client = client;
    }

    void check(long ws, Step step) {
        String url = step.option("url");
        String method = step.option("method");
        String ref = step.option("credentialRef");
        try {
            URI uri = URI.create(url);
            require(uri.getHost() != null && "https".equals(uri.getScheme()) && uri.getUserInfo() == null
                    && uri.getRawQuery() == null && uri.getFragment() == null && uri.normalize().equals(uri)
                    && (method.equals("GET") || method.equals("POST")) && policy.targets() != null
                    && policy.targets().stream().anyMatch(t -> t.workspaceId() == ws && url.equals(t.url())
                    && method.equals(t.method()) && ref.equals(t.credentialRef() == null ? "" : t.credentialRef())),
                    step.id(), "config.url", "target");
        } catch (IllegalArgumentException error) {
            throw new GraphFault(step.id(), "config.url", "target");
        }
        if (!ref.isEmpty()) encrypted(ws, step);
    }

    private String encrypted(long ws, Step step) {
        try {
            String ref = step.option("credentialRef");
            if (ref.matches("env[.][A-Za-z_][A-Za-z0-9_]{0,127}")) {
                String value = db.queryForObject("""
                        SELECT encrypted_value FROM mate_agent_graph_environment
                        WHERE workspace_id=? AND name=? AND sensitive_flag=true
                        """, String.class, ws, ref.substring(4));
                if (value != null && crypto.isEncrypted(value)) return value;
            }
        } catch (RuntimeException ignored) {
            // Credential existence and lookup errors have the same public diagnostic.
        }
        throw new GraphFault(step.id(), "config.credentialRef", "credential");
    }

    String send(long ws, Step step, String parameter) {
        check(ws, step);
        try {
            String url = step.option("url");
            var builder = HttpRequest.newBuilder().timeout(Duration.ofSeconds(12));
            var body = parameter.isBlank() ? json.createObjectNode() : json.readTree(parameter);
            if (step.option("method").equals("GET")) {
                require(body.isObject(), step.id(), "value", "type");
                var query = new StringJoiner("&");
                body.fields().forEachRemaining(e -> query.add(URLEncoder.encode(e.getKey(), UTF_8) + "="
                        + URLEncoder.encode(e.getValue().isTextual() ? e.getValue().textValue() : e.getValue().toString(), UTF_8)));
                if (query.length() > 0) url += "?" + query;
            } else {
                builder.header("Content-Type", "application/json").POST(HttpRequest.BodyPublishers.ofString(body.toString()));
            }
            String bearer = null;
            if (!step.option("credentialRef").isEmpty()) {
                bearer = crypto.decrypt(encrypted(ws, step));
                require(bearer != null && !bearer.isBlank() && !crypto.isEncrypted(bearer), step.id(), "config.credentialRef", "credential");
                builder.header("Authorization", "Bearer " + bearer);
            }
            var response = client.send(builder.uri(URI.create(url)).build(), HttpResponse.BodyHandlers.ofInputStream());
            try (InputStream stream = response.body()) {
                require(response.statusCode() / 100 == 2, step.id(), "config.url", "remote");
                byte[] bytes = stream.readNBytes(64001);
                require(bytes.length <= 64000, step.id(), "output", "outputLimit");
                String result = new String(bytes, UTF_8);
                require(bearer == null || !result.contains(bearer), step.id(), "output", "credential");
                return result;
            }
        } catch (GraphFault fault) {
            throw fault;
        } catch (HttpTimeoutException error) {
            throw new GraphFault(step.id(), "config.url", "timeout");
        } catch (InterruptedException error) {
            Thread.currentThread().interrupt();
            throw new GraphFault(step.id(), "run", "timeout");
        } catch (Exception error) {
            throw new GraphFault(step.id(), "config.url", "remote");
        }
    }
}
