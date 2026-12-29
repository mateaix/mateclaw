package vip.mate.agentgraph.engine;

import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;

/** Safe diagnostics contain identifiers and translation keys only, never interpolated input. */
public final class GraphFault extends RuntimeException {
    private final Issue issue;

    public GraphFault(String id, String field, String code) {
        super(code);
        issue = new Issue(code, id, field, "graphCompiler." + code);
    }

    public Issue issue() {
        return issue;
    }

    public static void require(boolean valid, String id, String field, String code) {
        if (!valid) throw new GraphFault(id, field, code);
    }
}
