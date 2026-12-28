package vip.mate.agentgraph.engine;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.TextNode;
import vip.mate.agentgraph.engine.GraphExecution.Change;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.engine.GraphPlan.Step;
import vip.mate.agentgraph.engine.GraphPlan.Variable;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

import static vip.mate.agentgraph.engine.GraphFault.require;

final class GraphVariables {
    static final int MAX_LENGTH = 16_000;
    static final Pattern REF = Pattern.compile("\\{\\{\\s*([^{}]*?)\\s*}}");
    static final Set<String> SYSTEM = Set.of("sys.query", "sys.user_id", "sys.conversation_id",
            "sys.workflow_id", "sys.run_id", "sys.turn_number", "sys.history");
    static final JsonMapper JSON = JsonMapper.builder().enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
            .enable(DeserializationFeature.USE_BIG_DECIMAL_FOR_FLOATS).build();

    private final GraphPlan plan;
    private final Map<String, String> values;
    private final Set<String> written = new HashSet<>();

    GraphVariables(GraphPlan plan, Turn turn, String input) {
        this.plan = plan;
        values = new HashMap<>(plan.environment());
        values.put("sys.query", input);
        values.put("sys.history", turn.history());
        values.put("sys.user_id", turn.userId());
        values.put("sys.conversation_id", turn.conversationId());
        values.put("sys.workflow_id", Long.toString(plan.graphId()));
        values.put("sys.run_id", turn.runId());
        values.put("sys.turn_number", Integer.toString(turn.number()));
        plan.variables().forEach((name, def) -> {
            String raw = name.startsWith("conversation.") ? turn.conversation().get(name) : null;
            values.put(name, raw == null ? def.initial() : normalize(def.type(), raw, null, name));
        });
    }

    private GraphVariables(GraphVariables parent) {
        plan = parent.plan;
        values = new HashMap<>(parent.values);
    }

    static Map<String, String> temporary(GraphPlan plan, Map<String, String> overrides) {
        var initial = new HashMap<String, String>();
        overrides.forEach((key, value) -> {
            var variable = plan.variables().get(key);
            require(variable != null && value != null, null, "variables", "variable");
            initial.put(key, normalize(variable.type(), value, null, key));
        });
        return Map.copyOf(initial);
    }

    void restore(Map<String, String> saved) {
        values.putAll(saved);
    }

    GraphVariables fork() {
        return new GraphVariables(this);
    }

    void merge(GraphVariables branch) {
        for (String key : branch.written) write(key, branch.values.get(key));
    }

    private void write(String key, String value) {
        values.put(key, value);
        written.add(key);
    }

    void publish(String id, String input, String output, String branch) {
        write(id + ".input", input);
        write(id + ".output", output);
        write(id + ".branch", branch);
    }

    Map<String, String> snapshot(boolean conversationOnly) {
        var snapshot = new HashMap<String, String>();
        values.forEach((key, value) -> {
            if (key.startsWith("conversation.") || (!conversationOnly && !key.startsWith("env."))) {
                snapshot.put(key, value);
            }
        });
        return Map.copyOf(snapshot);
    }

    static String bound(String value, String id) {
        require(value != null && value.length() <= MAX_LENGTH, id, "output", "outputLimit");
        return value;
    }

    static JsonNode parse(String raw, String id, String field) {
        try {
            JsonNode value = JSON.readTree(raw);
            if (value != null && !value.isMissingNode()) return value;
        } catch (JsonProcessingException ignored) {
            // Jackson diagnostics may include user-supplied values.
        }
        throw new GraphFault(id, field, "type");
    }

    static String normalize(String type, String raw, String id, String field) {
        bound(raw, id);
        try {
            return switch (type) {
                case "String" -> raw;
                case "Number" -> {
                    var number = new BigDecimal(raw.strip()).stripTrailingZeros();
                    require(Math.abs((long) number.scale()) + number.precision() <= MAX_LENGTH, id, field, "type");
                    yield bound(number.toPlainString(), id);
                }
                case "Boolean" -> {
                    require(raw.equals("true") || raw.equals("false"), id, field, "type");
                    yield raw;
                }
                case "Object", "Array" -> {
                    var node = parse(raw, id, field);
                    require(type.equals("Array") ? node.isArray() : node.isObject(), id, field, "type");
                    yield bound(node.toString(), id);
                }
                default -> throw new GraphFault(id, field, "type");
            };
        } catch (NumberFormatException | ArithmeticException ex) {
            throw new GraphFault(id, field, "type");
        }
    }

    private static String append(String before, String operand, String id, String field) {
        ArrayNode list = (ArrayNode) parse(before, id, field);
        try {
            list.add(parse(operand, id, field));
        } catch (GraphFault ex) {
            list.add(operand);
        }
        return list.toString();
    }

    List<Change> assign(Step step, String input) {
        if (step.assignments().isEmpty()) {
            String key = "vars." + step.value();
            write(key, bound(input, step.id()));
            return List.of(new Change(key, "String", "SET", "", input));
        }
        GraphVariables pending = fork();
        List<Change> changes = new ArrayList<>();
        for (var rule : step.assignments()) {
            String key = rule.target();
            Variable variable = plan.variables().get(key);
            String field = "assignments." + changes.size();
            String before = pending.values.get(key);
            String op = rule.operation();
            String operand = op.equals("CLEAR") || op.equals("RESET") ? "" :
                    pending.render(step, field, rule.value(), input, Map.of());
            String raw = switch (op) {
                case "SET" -> operand;
                case "RESET" -> variable.initial();
                case "CLEAR" -> switch (variable.type()) {
                    case "Number" -> "0";
                    case "Boolean" -> "false";
                    case "Array" -> "[]";
                    case "Object" -> "{}";
                    default -> "";
                };
                case "ADD" -> new BigDecimal(before).add(new BigDecimal(normalize("Number", operand, step.id(), field))).toString();
                case "APPEND" -> variable.type().equals("Array") ? append(before, operand, step.id(), field) : before + operand;
                default -> throw new GraphFault(step.id(), field, "operation");
            };
            String after = normalize(variable.type(), raw, step.id(), field);
            pending.write(key, after);
            changes.add(new Change(key, variable.type(), op, before, after));
        }
        merge(pending);
        return List.copyOf(changes);
    }

    String render(Step step, String field, String template, String input, Map<String, String> locals) {
        var result = new StringBuilder();
        var matcher = REF.matcher(template);
        int start = 0;
        while (matcher.find()) {
            String key = matcher.group(1);
            boolean optional = key.endsWith("?");
            if (optional) key = key.substring(0, key.length() - 1);
            String value = resolve(key, input, locals);
            require(value != null || optional, step.id(), field, "missingValue");
            if (value != null && field.equals("value") && (step.type().equals("MCP") || step.type().equals("HTTP"))) {
                String quoted = TextNode.valueOf(value).toString();
                value = quoted.substring(1, quoted.length() - 1);
            }
            result.append(template, start, matcher.start()).append(value == null ? "" : value);
            require(result.length() <= MAX_LENGTH, step.id(), field, "outputLimit");
            start = matcher.end();
        }
        return bound(result.append(template, start, template.length()).toString(), step.id());
    }

    private String resolve(String key, String input, Map<String, String> locals) {
        String[] path = key.split("\\.");
        boolean local = path[0].equals("input") || locals.containsKey(path[0]);
        int offset = local ? 1 : 2;
        String raw = local ? (path[0].equals("input") ? input : locals.get(path[0])) : values.get(path[0] + "." + path[1]);
        if (raw == null || path.length == offset) return raw;
        try {
            JsonNode node = parse(raw, null, "path");
            for (int i = offset; i < path.length; i++) {
                node = node.isArray() ? node.path(Integer.parseInt(path[i])) : node.path(path[i]);
            }
            if (node.isMissingNode() || node.isNull()) return null;
            return node.isTextual() ? node.textValue() : node.toString();
        } catch (GraphFault | NumberFormatException ex) {
            return null;
        }
    }
}
