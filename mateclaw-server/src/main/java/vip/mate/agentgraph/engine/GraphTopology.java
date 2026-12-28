package vip.mate.agentgraph.engine;

import com.fasterxml.jackson.databind.JsonNode;
import vip.mate.agentgraph.engine.GraphPlan.Assignment;
import vip.mate.agentgraph.engine.GraphPlan.Fork;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static vip.mate.agentgraph.engine.GraphFault.require;

final class GraphTopology {
    static final Pattern ID = Pattern.compile("[a-zA-Z][a-zA-Z0-9_-]{0,47}");
    private static final Set<String> RESERVED = Set.of("sys", "env", "vars", "conversation", "input", "item", "previous", "index");
    private static final Set<String> SUPPORTED = Set.of("START", "END", "TEMPLATE", "OUTPUT", "ASSIGN",
            "CONDITION", "PARALLEL", "JOIN", "LOOP", "ITERATE", "SUBFLOW", "INPUT", "APPROVAL",
            "AGENT", "LLM", "CLASSIFY", "EXTRACT", "KNOWLEDGE", "DOCUMENT", "LIST", "AGGREGATE", "MCP", "HTTP", "CODE");

    final Map<String, Step> steps = new LinkedHashMap<>();
    final Map<String, Map<String, String>> routes = new HashMap<>();
    final Map<String, Fork> forks = new HashMap<>();
    final Set<String> arms = new HashSet<>();
    final List<String> order = new ArrayList<>();
    final Map<String, List<String>> parents = new HashMap<>();
    final String start;

    GraphTopology(JsonNode graph) {
        require(graph.path("nodes").size() <= 1000, null, "nodes", "size");
        for (var node : graph.path("nodes")) {
            String id = node.path("id").asText("");
            String type = node.path("type").asText("");
            require(ID.matcher(id).matches() && !RESERVED.contains(id) && !steps.containsKey(id), id, "id", "id");
            require(SUPPORTED.contains(type), id, "type", "unsupported");
            var config = new HashMap<String, String>();
            node.path("config").fields().forEachRemaining(e -> config.put(e.getKey(), e.getValue().asText("")));
            require(node.path("skillIds").isEmpty(), id, "skillIds", "binding");
            require(!node.hasNonNull("agentId") || type.equals("AGENT"), id, "agentId", "binding");
            require(!node.hasNonNull("modelId") || Set.of("LLM", "CLASSIFY", "EXTRACT").contains(type), id, "modelId", "binding");
            require(type.equals("HTTP") || !config.containsKey("credentialRef"), id, "config.credentialRef", "binding");
            require(!config.containsKey("needsCredential"), id, "config.credentialRef", "credential");
            require(node.path("mcpTools").size() == (type.equals("MCP") ? 1 : 0), id, "mcpTools", "binding");
            config.put("agentId", node.path("agentId").asText(""));
            config.put("label", node.path("label").asText(id));
            config.put("modelId", node.path("modelId").asText(""));
            config.put("serverId", node.at("/mcpTools/0/serverId").asText(""));
            config.put("tool", node.at("/mcpTools/0/name").asText(""));
            var rules = new ArrayList<Assignment>();
            for (var rule : node.path("assignments")) {
                rules.add(new Assignment(rule.path("target").asText(""), rule.path("operation").asText(""),
                        rule.path("value").asText("")));
            }
            steps.put(id, new Step(id, type, node.path("value").asText(""), Map.copyOf(config), List.copyOf(rules)));
            routes.put(id, new HashMap<>());
            parents.put(id, new ArrayList<>());
        }
        start = unique("START");
        unique("END");
        for (var edge : graph.path("edges")) {
            String from = edge.path("source").asText("");
            String to = edge.path("target").asText("");
            String port = edge.path("branch").asText("");
            require(steps.containsKey(from) && steps.containsKey(to) && !to.equals(start), from, "edges", "edge");
            require(ports(steps.get(from)).contains(port) && routes.get(from).putIfAbsent(port, to) == null,
                    from, "edges.branch", "port");
            parents.get(to).add(from);
        }
        var counts = new LinkedHashMap<String, Integer>();
        steps.forEach((id, step) -> {
            require(routes.get(id).keySet().equals(ports(step)), id, "edges", "incomplete");
            require(id.equals(start) || !parents.get(id).isEmpty(), id, "edges", "orphan");
            counts.put(id, parents.get(id).size());
        });
        // A single source, a single sink and no cycles imply every path reaches END.
        var queue = new ArrayDeque<String>();
        queue.add(start);
        while (!queue.isEmpty()) {
            String id = queue.remove();
            order.add(id);
            for (String next : routes.get(id).values()) {
                if (counts.merge(next, -1, Integer::sum) == 0) queue.add(next);
            }
        }
        counts.forEach((id, count) -> require(count == 0, id, "edges", "cycle"));
        routes.replaceAll((key, value) -> Map.copyOf(value));
        var joins = new HashSet<String>();
        for (String id : order) {
            if (steps.get(id).type().equals("PARALLEL")) {
                var left = new ArrayList<String>();
                var right = new ArrayList<String>();
                String join = arm(id, "yes", left);
                require(join.equals(arm(id, "no", right)) && joins.add(join) && parents.get(join).size() == 2,
                        id, "edges", "parallel");
                forks.put(id, new Fork(List.copyOf(left), List.copyOf(right), join));
            }
            if (steps.get(id).type().equals("JOIN")) require(joins.contains(id), id, "edges", "parallel");
        }
    }

    private String unique(String type) {
        var ids = steps.values().stream().filter(s -> type.equals(s.type())).map(Step::id).toList();
        require(ids.size() == 1, ids.isEmpty() ? null : ids.getLast(), "nodes", "terminal");
        return ids.getFirst();
    }

    private Set<String> ports(Step step) {
        return switch (step.type()) {
            case "END" -> Set.of();
            case "CONDITION", "APPROVAL", "PARALLEL", "CLASSIFY" -> Set.of("yes", "no");
            default -> Set.of("");
        };
    }

    private String arm(String id, String port, List<String> path) {
        String next = routes.get(id).get(port);
        while (!steps.get(next).type().equals("JOIN")) {
            require(parents.get(next).size() == 1 && !steps.get(next).waits()
                    && routes.get(next).containsKey("") && arms.add(next), next, "edges", "parallel");
            path.add(next);
            next = routes.get(next).get("");
        }
        require(!path.isEmpty(), id, "edges", "parallel");
        return next;
    }
}
