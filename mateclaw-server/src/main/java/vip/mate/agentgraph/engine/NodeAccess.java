package vip.mate.agentgraph.engine;

import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.engine.GraphPlan.Step;

import java.util.function.Consumer;

/** No service objects or credentials are serialized into a workflow definition. */
public interface NodeAccess {
    interface Stream extends Consumer<String> {
        void tool(String name);
    }

    void check(long workspace, Step step);

    default void authorize(long workspace, String userId) {}

    default String invoke(long workspace, Turn turn, Step step, String input, String parameter,
                          Consumer<String> delta) {
        throw new GraphFault(step.id(), "type", "unsupported");
    }
}
