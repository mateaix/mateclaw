package vip.mate.agentgraph.engine;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;
import vip.mate.agentgraph.engine.GraphPlan.Step;
import vip.mate.agentgraph.engine.GraphPlan.Variable;

import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static vip.mate.agentgraph.engine.GraphFault.require;

@Component
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public final class GraphCompiler {
    public interface Resources {
        JsonNode revision(long workspace, long graphId, int revision);
        String environment(long workspace, String name);
    }

    private final Resources resources;
    private final NodeAccess access;

    public GraphCompiler(Resources resources) {
        this(resources, (ws, step) -> require(!NodeActions.external(step), step.id(), "type", "unsupported"));
    }

    @Autowired
    public GraphCompiler(Resources resources, NodeAccess access) {
        this.resources = resources;
        this.access = access;
    }

    public List<Issue> diagnose(long ws, long id, JsonNode definition) {
        try {
            compile(ws, id, definition);
            return List.of();
        } catch (GraphFault error) {
            return List.of(error.issue());
        }
    }

    public GraphPlan compile(long ws, long id, JsonNode definition) {
        return new Compilation(ws).build(id, definition);
    }

    private final class Compilation {
        final long ws;
        final Set<Long> path = new HashSet<>();
        final Map<String, String> environment = new HashMap<>();
        int references;

        Compilation(long ws) {
            this.ws = ws;
        }

        GraphPlan build(long id, JsonNode definition) {
            path.add(id);
            var graph = new GraphTopology(definition);
            var variables = new HashMap<String, Variable>();
            int index = 0;
            for (var v : definition.path("variables")) {
                String field = "variables." + index++;
                String scope = v.path("scope").asText();
                String name = v.path("name").asText();
                String key = scope + "." + name;
                require(Set.of("vars", "conversation").contains(scope) && GraphTopology.ID.matcher(name).matches()
                        && !variables.containsKey(key), null, field, "variable");
                String type = v.path("type").asText();
                variables.put(key, new Variable(type, GraphVariables.normalize(type,
                        v.path("defaultValue").asText(""), null, field)));
            }
            var children = new HashMap<String, GraphPlan>();
            var refs = new GraphReferences(graph, variables);
            for (String key : graph.order) {
                Step step = graph.steps.get(key);
                String timeout = step.option("timeoutSeconds");
                require(timeout.isEmpty() || timeout.matches("[1-9][0-9]{0,4}"), key, "config.timeoutSeconds", "type");
                require(!step.waits() || path.size() == 1, key, "type", "childWait");
                if (step.repeats() || step.type().equals("KNOWLEDGE")) {
                    String limit = step.option("limit");
                    require(limit.isEmpty() || limit.matches("[1-9][0-9]?") && Integer.parseInt(limit) <= 50,
                            key, "config.limit", "limit");
                }
                if (step.type().equals("CONDITION")) {
                    require(Set.of("", "contains", "equals", "starts", "gt", "lt").contains(step.option("operator")),
                            key, "config.operator", "operator");
                }
                if (Set.of("CONDITION", "TEMPLATE", "OUTPUT").contains(step.type())) {
                    require(!step.value().isBlank(), key, "value", "required");
                }
                NodeActions.validate(step);
                refs.check(step, name -> environment.computeIfAbsent(name, n -> resources.environment(ws, n)));
                access.check(ws, step);
                if (step.type().equals("SUBFLOW") || !step.option("workflowId").isEmpty()
                        || !step.option("revision").isEmpty()) {
                    children.put(key, child(step));
                }
            }
            refs.checkParallel();
            var plan = new GraphPlan(ws, id, graph.start, Map.copyOf(graph.steps), Map.copyOf(graph.routes),
                    Map.copyOf(graph.forks), Set.copyOf(graph.arms), Map.copyOf(variables),
                    Map.copyOf(refs.environment), Map.copyOf(children), access, resources);
            GraphRunner.compile(plan, null);
            path.remove(id);
            return plan;
        }

        GraphPlan child(Step step) {
            String key = step.id();
            String field = "config.workflowId";
            require(step.type().equals("SUBFLOW") || step.repeats(), key, field, "revision");
            long id;
            int revision;
            try {
                id = Long.parseLong(step.option("workflowId"));
                revision = Integer.parseInt(step.option("revision"));
            } catch (NumberFormatException ex) {
                throw new GraphFault(key, field, "revision");
            }
            require(id > 0 && revision > 0, key, field, "revision");
            require(!path.contains(id), key, field, "recursive");
            require(path.size() <= 4 && ++references <= 31, key, field, "subgraphLimit");
            JsonNode data = resources.revision(ws, id, revision);
            require(data != null, key, field, "revision");
            try {
                return build(id, data);
            } catch (GraphFault error) {
                var issue = error.issue();
                throw new GraphFault(key, field + "/" + id + "/" + issue.nodeId() + "." + issue.field(), issue.code());
            }
        }
    }
}
