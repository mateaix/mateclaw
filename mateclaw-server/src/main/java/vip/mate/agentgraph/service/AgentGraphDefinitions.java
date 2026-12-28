package vip.mate.agentgraph.service;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import vip.mate.agentgraph.exception.AgentGraphProblem;

import java.nio.charset.StandardCharsets;
import java.util.Set;
import java.util.regex.Pattern;

/** Portable v1 data only. Resource references never contain credentials or grant access. */
@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
class AgentGraphDefinitions {
    private static final Set<String> ROOT = Set.of("version", "name", "nodes", "edges", "variables");
    private static final Set<String> NODE = Set.of("id", "type", "label", "description", "value", "x", "y", "config",
            "agentId", "modelId", "mcpTools", "skillIds", "assignments");
    private static final Set<String> CONFIG = Set.of("input", "limit", "method", "mode", "operator", "revision",
            "separator", "until", "url", "workflowId", "credentialRef", "agentWorkspaceId", "timeoutSeconds",
            "onError", "needsCredential");
    private static final Set<String> VARIABLE = Set.of("name", "scope", "description", "type", "defaultValue");
    private static final Set<String> EDGE = Set.of("source", "target", "branch");
    private static final Set<String> ASSIGNMENT = Set.of("target", "operation", "value");
    private static final Set<String> TOOL = Set.of("serverId", "name");
    private static final Pattern SECRET = Pattern.compile(
            "(?i)authorization\\s*[:=]|bearer\\s+\\S+|enc:v1:|-----BEGIN .*PRIVATE KEY|"
                    + "(?:api[-_]?key|password|token|secret|cookie)[\"'\\s]*[:=]|https?://[^/\\s]*@");
    private static final Pattern SECRET_NAME = Pattern.compile(
            "(?i).*(?:api[-_]?key|password|token|secret|authorization|cookie).*");
    private final ObjectMapper json;

    ObjectNode imported(JsonNode input) {
        ObjectNode graph = check(input);
        // A portable reference is never evidence of local resource selection.
        for (JsonNode node : graph.path("nodes")) {
            if (node.path("config") instanceof ObjectNode config) {
                config.remove("agentWorkspaceId");
            }
        }
        return graph;
    }

    ObjectNode empty(String name) {
        ObjectNode graph = json.createObjectNode().put("version", 1).put("name", name);
        graph.putArray("nodes");
        graph.putArray("edges");
        graph.putArray("variables");
        return graph;
    }

    ObjectNode read(String data) {
        try {
            return check(json.readTree(data));
        } catch (JsonProcessingException e) {
            throw AgentGraphProblem.invalid("definition");
        }
    }

    ObjectNode check(JsonNode graph) {
        if (graph == null || !graph.isObject() || !graph.path("version").isInt() || graph.path("version").intValue() != 1
                || !graph.path("nodes").isArray() || !graph.path("edges").isArray()
                || graph.path("nodes").size() > 1000 || graph.path("edges").size() > 4000) {
            throw AgentGraphProblem.invalid("definition");
        }
        fields(graph, ROOT, null, "definition", Set.of("nodes", "edges", "variables"));
        if (graph.has("name") && !graph.get("name").isTextual()) throw AgentGraphProblem.invalid("name");
        for (JsonNode node : graph.path("nodes")) {
            String id = text(node, "id");
            if (id.length() > 160 || secret(node.get("id"))) throw AgentGraphProblem.invalid("id");
            text(node, "type");
            fields(node, NODE, id, "node", Set.of("config", "assignments", "mcpTools", "skillIds"));
            for (String key : Set.of("agentId", "modelId")) {
                if (node.hasNonNull(key)) text(node, key);
            }
            if (node.hasNonNull("config")) {
                JsonNode config = node.get("config");
                fields(config, CONFIG, id, "config", Set.of());
                if (config.has("needsCredential") && (!"HTTP".equals(node.path("type").asText())
                        || !"true".equals(config.path("needsCredential").textValue()) || config.has("credentialRef"))) {
                    throw invalid(id, "config.credentialRef");
                }
                if (config.has("agentWorkspaceId") && !text(config, "agentWorkspaceId").matches("[1-9][0-9]{0,18}")) {
                    throw invalid(id, "config.agentWorkspaceId");
                }
                if (config.has("timeoutSeconds") && !config.path("timeoutSeconds").asText().matches("[1-9][0-9]{0,4}")) {
                    throw AgentGraphProblem.invalid("config.timeoutSeconds");
                }
                if (config.has("onError") && !Set.of("stop", "continue").contains(config.path("onError").asText())) {
                    throw AgentGraphProblem.invalid("config.onError");
                }
                if (config.has("workflowId")) text(config, "workflowId");
                if (config.has("credentialRef") && !text(config, "credentialRef").matches("env[.][A-Za-z_][A-Za-z0-9_]{0,127}")) {
                    throw invalid(id, "config.credentialRef");
                }
                if (config.path("url").asText().contains("?")) throw invalid(id, "config.url");
            }
            for (JsonNode tool : array(node, "mcpTools", id)) {
                fields(tool, TOOL, id, "mcpTools", Set.of());
                text(tool, "serverId");
                text(tool, "name");
            }
            for (JsonNode skill : array(node, "skillIds", id)) {
                if (!skill.isTextual() || secret(skill)) throw invalid(id, "skillIds");
            }
            for (JsonNode assignment : array(node, "assignments", id)) {
                fields(assignment, ASSIGNMENT, id, "assignments", Set.of());
                if (SECRET_NAME.matcher(text(assignment, "target")).matches()) throw invalid(id, "assignments.target");
            }
        }
        for (JsonNode edge : graph.path("edges")) {
            fields(edge, EDGE, null, "edges", Set.of());
            text(edge, "source");
            text(edge, "target");
        }
        for (JsonNode variable : array(graph, "variables", null)) {
            fields(variable, VARIABLE, null, "variables", Set.of());
            if (SECRET_NAME.matcher(text(variable, "name")).matches()
                    || !Set.of("vars", "conversation").contains(variable.path("scope").asText())) {
                throw invalid(null, "variables");
            }
        }
        ObjectNode data = (ObjectNode) graph;
        if (!data.has("variables")) data.putArray("variables");
        if (data.toString().getBytes(StandardCharsets.UTF_8).length > 1_048_576) {
            throw AgentGraphProblem.invalid("definition");
        }
        return data;
    }

    private JsonNode array(JsonNode parent, String field, String id) {
        JsonNode items = parent.path(field);
        if (!items.isMissingNode() && !items.isArray()) throw invalid(id, field);
        return items;
    }

    private String text(JsonNode parent, String field) {
        JsonNode item = parent.path(field);
        if (!item.isTextual() || item.asText().isBlank()) throw AgentGraphProblem.invalid(field);
        return item.asText();
    }

    private void fields(JsonNode item, Set<String> keys, String id, String path, Set<String> children) {
        if (!item.isObject()) throw invalid(id, path);
        item.fields().forEachRemaining(entry -> {
            String key = entry.getKey();
            JsonNode value = entry.getValue();
            if (!keys.contains(key)) throw invalid(id, path);
            if (!children.contains(key) && (value.isContainerNode() || secret(value))) {
                throw invalid(id, path + "." + key);
            }
        });
    }

    private boolean secret(JsonNode value) {
        return value.isTextual() && SECRET.matcher(value.asText()).find();
    }

    private AgentGraphProblem invalid(String id, String field) {
        return new AgentGraphProblem(422, "unsafeDefinition", id, field);
    }
}
