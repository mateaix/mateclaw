package vip.mate.agentgraph.engine;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Frozen definition. No per-invocation state is shared by compiled plans. */
public record GraphPlan(long workspaceId, long graphId, String start, Map<String, Step> steps,
                        Map<String, Map<String, String>> routes, Map<String, Fork> forks, Set<String> arms,
                        Map<String, Variable> variables, Map<String, String> environment, Map<String, GraphPlan> children,
                        NodeAccess access, GraphCompiler.Resources resources) {
    public Map<String, String> previewVariables(Map<String, String> overrides) {
        return GraphVariables.temporary(this, overrides);
    }

    public void authorize(String userId) {
        access.authorize(workspaceId, userId);
        steps.values().forEach(step -> access.check(workspaceId, step));
        children.forEach((id, child) -> {
            int revision = Integer.parseInt(steps.get(id).option("revision"));
            GraphFault.require(resources.revision(workspaceId, child.graphId(), revision) != null,
                    id, "config.workflowId", "revision");
            child.authorize(userId);
        });
    }

    public record Variable(String type, String initial) {}
    public record Assignment(String target, String operation, String value) {}
    public record Step(String id, String type, String value, Map<String, String> config, List<Assignment> assignments) {
        public String option(String name) {
            return config.getOrDefault(name, "");
        }

        boolean repeats() {
            return type.equals("LOOP") || type.equals("ITERATE");
        }

        boolean waits() {
            return type.equals("INPUT") || type.equals("APPROVAL");
        }
    }
    public record Fork(List<String> left, List<String> right, String join) {}
}
