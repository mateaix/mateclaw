package vip.mate.agentgraph.engine;

import vip.mate.agentgraph.engine.GraphPlan.Step;
import vip.mate.agentgraph.engine.GraphPlan.Variable;

import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Function;

import static vip.mate.agentgraph.engine.GraphFault.require;

final class GraphReferences {
    private final GraphTopology graph;
    private final Map<String, Variable> variables;
    private final Map<String, String> legacyBindings = new HashMap<>();
    private final Map<String, Set<String>> possible = new HashMap<>();
    private final Map<String, Set<String>> guaranteed = new HashMap<>();
    private final Map<String, Set<String>> reads = new HashMap<>();
    private final Map<String, Set<String>> writes = new HashMap<>();
    final Map<String, String> environment = new HashMap<>();

    GraphReferences(GraphTopology graph, Map<String, Variable> variables) {
        this.graph = graph;
        this.variables = variables;
    }

    void check(Step step, Function<String, String> lookup) {
        String id = step.id();
        var any = new HashSet<String>();
        var all = new HashSet<String>();
        boolean first = true;
        for (String parent : graph.parents.get(id)) {
            any.addAll(possible.get(parent));
            any.add(parent);
            var path = new HashSet<>(guaranteed.get(parent));
            path.add(parent);
            if (first || step.type().equals("JOIN")) all.addAll(path);
            else all.retainAll(path);
            first = false;
        }
        possible.put(id, any);
        guaranteed.put(id, all);
        reads.put(id, new HashSet<>());
        writes.put(id, new HashSet<>());
        checkTemplate(step, "config.input", step.option("input"), lookup);
        checkTemplate(step, "value", step.value(), lookup);
        checkTemplate(step, "config.until", step.option("until"), lookup);
        if (step.type().equals("ASSIGN") && step.assignments().isEmpty()) {
            // Legacy ASSIGN.value captures the mapped input. It has no default before this step.
            String key = "vars." + step.value();
            require(GraphTopology.ID.matcher(step.value()).matches(), id, "assignments", "operation");
            require(!variables.containsKey(key) && legacyBindings.putIfAbsent(key, id) == null, id, "value", "variable");
            writes.get(id).add(key);
            return;
        }
        require(step.type().equals("ASSIGN") == !step.assignments().isEmpty(), id, "assignments", "operation");
        int i = 0;
        for (var rule : step.assignments()) {
            String field = "assignments." + i++;
            Variable def = variables.get(rule.target());
            require(def != null, id, field + ".target", "variable");
            boolean valid = switch (rule.operation()) {
                case "SET", "RESET", "CLEAR" -> true;
                case "ADD" -> def.type().equals("Number");
                case "APPEND" -> Set.of("String", "Array").contains(def.type());
                default -> false;
            };
            require(valid, id, field + ".operation", "operation");
            writes.get(id).add(rule.target());
            checkTemplate(step, field + ".value", rule.value(), lookup);
            if (!rule.value().contains("{{") && Set.of("SET", "ADD").contains(rule.operation())) {
                GraphVariables.normalize(def.type(), rule.value(), id, field + ".value");
            }
        }
    }

    private void checkTemplate(Step step, String field, String text, Function<String, String> lookup) {
        String id = step.id();
        GraphVariables.bound(text, id);
        var matcher = GraphVariables.REF.matcher(text);
        int offset = 0;
        while (matcher.find()) {
            require(!text.substring(offset, matcher.start()).contains("{{"), id, field, "reference");
            offset = matcher.end();
            String key = matcher.group(1);
            boolean optional = key.endsWith("?");
            if (optional) key = key.substring(0, key.length() - 1);
            String[] path = key.split("[.]", -1);
            require(path.length <= 64, id, field, "reference");
            for (String part : path) require(part.matches("[a-zA-Z0-9_-]+"), id, field, "reference");
            String source = path[0];
            if (source.equals("input")) continue;
            if (Set.of("item", "index", "previous").contains(source)) {
                require(step.repeats() && !field.equals("config.input"), id, field, "reference");
                continue;
            }
            require(path.length >= 2, id, field, "reference");
            String root = source + "." + path[1];
            switch (source) {
                case "sys" -> require(GraphVariables.SYSTEM.contains(root), id, field, "reference");
                case "env" -> {
                    String value = lookup.apply(path[1]);
                    require(value != null, id, field, "environment");
                    environment.put(root, GraphVariables.bound(value, id));
                }
                case "vars", "conversation" -> {
                    String binding = legacyBindings.get(root);
                    if (binding == null) require(variables.containsKey(root), id, field, "variable");
                    else {
                        require(possible.get(id).contains(binding), id, field, "reference");
                        require(optional || guaranteed.get(id).contains(binding), id, field, "optional");
                    }
                    reads.get(id).add(root);
                }
                default -> {
                    require(possible.get(id).contains(source) && Set.of("input", "output", "branch").contains(path[1]),
                            id, field, "reference");
                    require(optional || guaranteed.get(id).contains(source), id, field, "optional");
                }
            }
        }
        require(!text.substring(offset).contains("{{"), id, field, "reference");
    }

    void checkParallel() {
        graph.forks.forEach((id, fork) -> {
            checkWrites(id, fork.left(), fork.right());
            checkWrites(id, fork.right(), fork.left());
        });
    }

    private void checkWrites(String id, List<String> left, List<String> right) {
        var targets = new HashSet<String>();
        left.forEach(node -> targets.addAll(writes.get(node)));
        for (String node : right) {
            require(Collections.disjoint(targets, writes.get(node)) && Collections.disjoint(targets, reads.get(node)),
                    id, "assignments", "conflict");
        }
    }
}
