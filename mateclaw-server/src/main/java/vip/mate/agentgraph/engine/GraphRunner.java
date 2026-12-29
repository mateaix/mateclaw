package vip.mate.agentgraph.engine;

import com.alibaba.cloud.ai.graph.CompileConfig;
import com.alibaba.cloud.ai.graph.CompiledGraph;
import com.alibaba.cloud.ai.graph.StateGraph;
import com.alibaba.cloud.ai.graph.exception.GraphStateException;
import vip.mate.agentgraph.engine.GraphExecution.Change;
import vip.mate.agentgraph.engine.GraphExecution.Checkpoint;
import vip.mate.agentgraph.engine.GraphExecution.Run;
import vip.mate.agentgraph.engine.GraphExecution.Status;
import vip.mate.agentgraph.engine.GraphExecution.Trace;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.math.BigDecimal;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executors;

import static com.alibaba.cloud.ai.graph.action.AsyncEdgeAction.edge_async;
import static vip.mate.agentgraph.engine.GraphFault.require;
import static vip.mate.agentgraph.engine.GraphVariables.bound;

final class GraphRunner {
    private final GraphPlan plan;
    private final Run run;
    private final Turn turn;
    private final String prefix;
    final GraphVariables variables;
    volatile Checkpoint waiting;

    GraphRunner(GraphPlan plan, Run run, Turn turn, String input, String prefix) {
        this.plan = plan;
        this.run = run;
        this.turn = turn;
        this.prefix = prefix;
        variables = new GraphVariables(plan, turn, input);
    }

    String invoke(String input) {
        var state = compile(plan, this).invoke(Map.of("text", (Object) input)).orElseThrow();
        require(state.<Boolean>value("finished").orElse(false), plan.start(), "run", "execution");
        return state.<String>value("text").orElseThrow();
    }

    static CompiledGraph compile(GraphPlan plan, GraphRunner runner) {
        var graph = new StateGraph();
        try {
            String start = runner != null && runner.resuming() ? runner.run.restored.nodeId() : plan.start();
            graph.addEdge(StateGraph.START, start);
            for (var step : plan.steps().values()) {
                String id = step.id();
                if (plan.arms().contains(id)) continue;
                graph.addNode(id, state -> CompletableFuture.supplyAsync(
                        () -> runner.next(step, state.<String>value("text").orElseThrow()), Thread::startVirtualThread));
            }
            for (var step : plan.steps().values()) {
                String id = step.id();
                if (plan.arms().contains(id)) continue;
                var routes = new HashMap<>(plan.routes().get(id));
                switch (step.type()) {
                    case "END" -> graph.addEdge(id, StateGraph.END);
                    case "PARALLEL" -> graph.addEdge(id, plan.forks().get(id).join());
                    case "INPUT", "APPROVAL", "CONDITION", "CLASSIFY" -> {
                        if (step.waits()) routes.put("wait", StateGraph.END);
                        if (step.type().equals("INPUT")) routes.put("next", routes.remove(""));
                        graph.addConditionalEdges(id, edge_async(state -> state.<String>value("branch").orElseThrow()), routes);
                    }
                    default -> graph.addEdge(id, routes.get(""));
                }
            }
            return graph.compile(CompileConfig.builder().recursionLimit(plan.steps().size() + 5).build());
        } catch (GraphStateException | RuntimeException error) {
            throw new GraphFault(plan.start(), "edges", "compile");
        }
    }

    private boolean resuming() {
        return prefix.isEmpty() && run.restored != null;
    }

    private Map<String, Object> next(Step step, String text) {
        if (resuming() && step.id().equals(run.restored.nodeId())) {
            String input = run.restored.values().get(step.id() + ".input");
            String branch = step.type().equals("APPROVAL") ? run.answer : "next";
            String output = step.type().equals("APPROVAL") ? input : run.answer;
            variables.publish(step.id(), input, output, branch);
            run.record(new Trace(step.id(), input, output, branch, List.of()));
            return Map.of("text", output, "branch", branch, "finished", false);
        }
        var trace = execute(step, text, variables);
        if (step.waits()) {
            waiting = new Checkpoint(turn.runId(), step.id(),
                    step.type().equals("INPUT") ? Status.WAITING_INPUT : Status.WAITING_APPROVAL,
                    variables.snapshot(false), run.steps(), run.remaining());
        }
        return Map.of("text", trace.output(), "branch", trace.branch(),
                "finished", step.type().equals("END") || step.waits());
    }

    private Trace execute(Step step, String text, GraphVariables vars) {
        String path = prefix + step.id();
        return run.execute(step, path, () -> {
            String input = step.option("input").isEmpty() ? text :
                    vars.render(step, "config.input", step.option("input"), text, Map.of());
            run.input(path, input);
            String output = input;
            String branch = "";
            List<Change> changes = List.of();
            switch (step.type()) {
                case "START", "END" -> { }
                case "TEMPLATE", "OUTPUT" -> output = vars.render(step, "value", step.value(), input, Map.of());
                case "ASSIGN" -> changes = vars.assign(step, input);
                case "CONDITION" -> branch = matches(step, input,
                        vars.render(step, "value", step.value(), input, Map.of())) ? "yes" : "no";
                case "INPUT", "APPROVAL" -> {
                    branch = "wait";
                    output = vars.render(step, "value", step.value(), input, Map.of());
                }
                case "PARALLEL" -> output = parallel(step, input, vars);
                case "JOIN" -> {
                    output = step.value().isEmpty() ? NodeActions.join(step, items(step, input)) :
                            vars.render(step, "value", step.value(), input, Map.of());
                }
                case "LIST", "AGGREGATE", "DOCUMENT", "KNOWLEDGE", "CODE" -> output = NodeActions.data(step, input, vars);
                case "AGENT", "LLM", "CLASSIFY", "EXTRACT", "MCP", "HTTP" -> {
                    var access = plan.access();
                    access.authorize(plan.workspaceId(), turn.userId());
                    access.check(plan.workspaceId(), step);
                    String parameter = NodeActions.parameter(step, input, vars);
                    try {
                        output = NodeActions.result(step, access.invoke(plan.workspaceId(), turn, step, input,
                                parameter, run.stream(path)));
                        if (step.type().equals("CLASSIFY")) {
                            branch = output.equals(NodeActions.fields(step).getFirst()) ? "yes" : "no";
                        }
                    } catch (GraphFault fault) {
                        if (!step.option("onError").equals("continue") || !fault.issue().code().equals("remote")
                                || step.type().equals("CLASSIFY")) throw fault;
                        output = "";
                        branch = "error";
                    }
                }
                case "LOOP", "ITERATE" -> output = repeat(step, input, vars);
                case "SUBFLOW" -> output = child(step, input, 1);
                default -> throw new GraphFault(step.id(), "type", "unsupported");
            }
            vars.publish(step.id(), input, bound(output, step.id()), branch);
            var trace = new Trace(path, input, output, branch, changes);
            run.record(trace);
            if (step.type().equals("OUTPUT")) run.output(path, output);
            return trace;
        });
    }

    private boolean matches(Step step, String input, String operand) {
        try {
            return switch (step.option("operator")) {
                case "equals" -> input.equals(operand);
                case "starts" -> input.startsWith(operand);
                case "gt" -> new BigDecimal(input).compareTo(new BigDecimal(operand)) > 0;
                case "lt" -> new BigDecimal(input).compareTo(new BigDecimal(operand)) < 0;
                default -> input.contains(operand);
            };
        } catch (NumberFormatException error) {
            throw new GraphFault(step.id(), "value", "type");
        }
    }

    private String parallel(Step step, String input, GraphVariables vars) throws Exception {
        var fork = plan.forks().get(step.id());
        var left = vars.fork();
        var right = vars.fork();
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var first = pool.submit(() -> arm(fork.left(), input, left));
            var second = pool.submit(() -> arm(fork.right(), input, right));
            var values = GraphVariables.JSON.createArrayNode().add(first.get()).add(second.get());
            vars.merge(left);
            vars.merge(right);
            return values.toString();
        }
    }

    private String arm(List<String> path, String input, GraphVariables vars) {
        for (String id : path) input = execute(plan.steps().get(id), input, vars).output();
        return input;
    }

    private String child(Step step, String input, int index) {
        var isolated = new Turn(turn.runId(), turn.userId(), turn.conversationId(), turn.number(), Map.of());
        return new GraphRunner(plan.children().get(step.id()), run, isolated, input,
                prefix + step.id() + "[" + index + "]/").invoke(input);
    }

    static List<String> items(Step step, String input) {
        if (!input.stripLeading().startsWith("[")) return input.lines().filter(line -> !line.isBlank()).toList();
        var list = GraphVariables.parse(input, step.id(), "input");
        var values = new ArrayList<String>();
        list.forEach(item -> values.add(item.isTextual() ? item.textValue() : item.toString()));
        return values;
    }

    private String repeat(Step step, String input, GraphVariables vars) {
        boolean loop = step.type().equals("LOOP");
        int limit = step.option("limit").isEmpty() ? (loop ? 3 : 50) : Integer.parseInt(step.option("limit"));
        var values = loop ? Collections.nCopies(limit, input) : items(step, input);
        require(values.size() <= limit, step.id(), "config.limit", "iterations");
        var results = GraphVariables.JSON.createArrayNode();
        String previous = input;
        String template = step.value().isEmpty() ? (loop ? "{{previous}}" : "{{item}}") : step.value();
        for (int i = 0; i < values.size(); i++) {
            run.iteration(step.id());
            var locals = Map.of("index", Integer.toString(i + 1), "item", values.get(i), "previous", previous);
            String mapped = vars.render(step, "value", template, input, locals);
            previous = plan.children().containsKey(step.id()) ? child(step, mapped, i + 1) : mapped;
            if (!loop) bound(results.add(previous).toString(), step.id());
            if (loop && !step.option("until").isEmpty()
                    && previous.contains(vars.render(step, "config.until", step.option("until"), input, locals))) break;
        }
        return loop ? previous : results.toString();
    }
}
