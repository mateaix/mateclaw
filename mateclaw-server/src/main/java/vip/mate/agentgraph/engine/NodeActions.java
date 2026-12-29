package vip.mate.agentgraph.engine;

import com.fasterxml.jackson.databind.JsonNode;
import org.jsoup.Jsoup;
import org.springframework.expression.spel.SpelNode;
import org.springframework.expression.spel.standard.SpelExpressionParser;
import org.springframework.expression.spel.support.SimpleEvaluationContext;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.util.Arrays;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.stream.Collectors;

import static vip.mate.agentgraph.engine.GraphFault.require;
import static vip.mate.agentgraph.engine.GraphVariables.JSON;
import static vip.mate.agentgraph.engine.GraphVariables.parse;

final class NodeActions {
    private static final Set<String> REMOTE = Set.of("AGENT", "LLM", "EXTRACT", "CLASSIFY", "MCP", "HTTP");
    private static final Set<String> SAFE = Set.of("VariableReference", "IntLiteral", "RealLiteral", "LongLiteral",
            "BooleanLiteral", "OpPlus", "OpMinus", "OpDivide", "OpModulus", "OpMultiply", "OpGT", "OpLT",
            "OpEQ", "OpNE", "OpGE", "OpLE", "OpAnd", "OpOr", "OperatorNot", "Ternary", "StringLiteral");

    static boolean external(Step step) {
        return REMOTE.contains(step.type());
    }

    static List<String> fields(Step step) {
        return Arrays.stream(step.value().split("[,，\\n]", -1)).map(String::strip).toList();
    }

    static void validate(Step step) {
        String id = step.id();
        String text = step.value();
        switch (step.type()) {
            case "LLM", "KNOWLEDGE", "AGGREGATE", "INPUT", "APPROVAL" -> require(!text.isBlank(), id, "value", "required");
            case "AGENT" -> require(text.isEmpty(), id, "value", "binding");
            case "CLASSIFY", "EXTRACT" -> {
                var fields = fields(step);
                require(new HashSet<>(fields).size() == fields.size() && fields.size() <= 64
                        && fields.stream().noneMatch(String::isBlank), id, "value", "fields");
                require(step.type().equals("CLASSIFY") ? fields.size() == 2 :
                        fields.stream().allMatch(name -> name.matches("[\\p{L}_][\\p{L}\\d_-]{0,47}")), id, "value", "fields");
            }
            case "CODE" -> expression(step, null);
            case "MCP", "HTTP" -> {
                if (!text.isBlank() || step.type().equals("MCP")) {
                    var value = parse(GraphVariables.REF.matcher(text).replaceAll("sample"), id, "value");
                    require(value.isObject() || step.option("method").equals("POST") && step.type().equals("HTTP"),
                            id, "value", "type");
                }
            }
            case "LIST" -> require(Set.of("", "unique", "sort", "count", "join", "first", "last", "reverse", "filter")
                    .contains(step.option("mode")), id, "config.mode", "mode");
            default -> { }
        }
        if (step.type().equals("AGGREGATE")) {
            require(Set.of("", "first", "join").contains(step.option("mode")), id, "config.mode", "mode");
        }
    }

    static String parameter(Step step, String input, GraphVariables vars) {
        return switch (step.type()) {
            case "CLASSIFY" -> "仅返回以下两个意图之一的原名。" + step.value();
            case "EXTRACT" -> "仅返回包含以下全部字段的 JSON 对象，缺失值填 null。" + step.value();
            case "MCP", "HTTP", "LLM" -> vars.render(step, "value", step.value(), input, Map.of());
            default -> "";
        };
    }

    static String result(Step step, String raw) {
        String answer = GraphVariables.bound(raw, step.id()).strip();
        if (step.type().equals("CLASSIFY")) {
            require(fields(step).contains(answer), step.id(), "value", "classification");
            return answer;
        }
        if (!step.type().equals("EXTRACT")) return raw;
        JsonNode object = parse(answer.replaceFirst("^```(?:json)?", "").replaceFirst("```$", ""), step.id(), "value");
        var result = JSON.createObjectNode();
        for (String field : fields(step)) {
            require(object.isObject() && object.has(field), step.id(), "value", "fields");
            result.set(field, object.get(field));
        }
        return result.toString();
    }

    static String data(Step step, String input, GraphVariables vars) {
        return switch (step.type()) {
            case "DOCUMENT" -> document(step, step.value().isBlank() ? input : step.value());
            case "KNOWLEDGE" -> retrieve(step, input);
            case "CODE" -> expression(step, input);
            case "AGGREGATE" -> {
                var lines = step.value().lines().map(line -> vars.render(step, "value", line, input, Map.of()))
                        .filter(s -> !s.isBlank());
                yield step.option("mode").equals("first") ? lines.findFirst().orElse("") :
                        join(step, lines.toList());
            }
            case "LIST" -> {
                var items = GraphRunner.items(step, input);
                yield switch (step.option("mode")) {
                    case "count" -> Integer.toString(items.size());
                    case "first" -> items.isEmpty() ? "" : items.getFirst();
                    case "last" -> items.isEmpty() ? "" : items.getLast();
                    case "join" -> join(step, items);
                    case "reverse" -> JSON.valueToTree(items.reversed()).toString();
                    case "sort" -> JSON.valueToTree(items.stream().sorted().toList()).toString();
                    case "filter" -> {
                        String term = vars.render(step, "value", step.value(), input, Map.of());
                        yield JSON.valueToTree(items.stream().filter(s -> s.contains(term)).toList()).toString();
                    }
                    default -> JSON.valueToTree(items.stream().distinct().toList()).toString();
                };
            }
            default -> throw new GraphFault(step.id(), "type", "unsupported");
        };
    }

    static String join(Step step, List<String> items) {
        String separator = step.option("separator");
        separator = separator.isEmpty() ? "\n" : separator.replace("\\n", "\n");
        long size = (long) Math.max(items.size() - 1, 0) * separator.length();
        for (String item : items) size += item.length();
        require(size <= GraphVariables.MAX_LENGTH, step.id(), "output", "outputLimit");
        return String.join(separator, items);
    }

    private static String document(Step step, String input) {
        String text = input.strip().replace("\r\n", "\n");
        if (text.startsWith("{") || text.startsWith("[")) return parse(text, step.id(), "input").toString();
        if (text.startsWith("<")) text = Jsoup.parse(text).text();
        return text.replaceAll("(?m)^#{1,6} +", "").replace("**", "").strip();
    }

    private static Set<String> tokens(String text) {
        var result = new HashSet<String>();
        for (String word : text.toLowerCase(Locale.ROOT).split("[^\\p{L}\\d]+")) {
            if (word.isEmpty()) continue;
            result.add(word);
            for (int i = 1; i < word.length(); i++) {
                if (Character.isIdeographic(word.charAt(i))) result.add(word.substring(i - 1, i + 1));
            }
        }
        return result;
    }

    private static String retrieve(Step step, String input) {
        record Hit(String text, long score) {}
        var query = tokens(input);
        int limit = step.option("limit").isEmpty() ? 3 : Integer.parseInt(step.option("limit"));
        return step.value().lines().map(line -> new Hit(line, tokens(line).stream().filter(query::contains).count()))
                .filter(hit -> hit.score() > 0).sorted(Comparator.comparingLong(Hit::score).reversed())
                .limit(limit).map(Hit::text).collect(Collectors.joining("\n"));
    }

    private static String expression(Step step, String input) {
        try {
            require(step.value().length() <= 256, step.id(), "value", "expression");
            var expr = new SpelExpressionParser().parseRaw(step.value());
            check(expr.getAST(), step.id(), false);
            if (input == null) return "";
            var ctx = SimpleEvaluationContext.forReadOnlyDataBinding().build();
            ctx.setVariable("input", input);
            ctx.setVariable("length", input.length());
            if (step.value().contains("#number")) ctx.setVariable("number", Double.parseDouble(input));
            Object value = expr.getValue(ctx);
            require(!(value instanceof Double d) || Double.isFinite(d), step.id(), "value", "expression");
            return String.valueOf(value);
        } catch (RuntimeException error) {
            throw new GraphFault(step.id(), "value", "expression");
        }
    }

    private static void check(SpelNode node, String id, boolean numeric) {
        String kind = node.getClass().getSimpleName();
        require(SAFE.contains(kind) && !(numeric && kind.equals("StringLiteral")), id, "value", "expression");
        if (kind.equals("VariableReference")) {
            String name = node.toStringAST();
            require(Set.of("#length", "#number").contains(name) || !numeric && name.equals("#input"),
                    id, "value", "expression");
        }
        for (int i = 0; i < node.getChildCount(); i++) {
            check(node.getChild(i), id, numeric || kind.equals("OpMultiply"));
        }
    }
}
