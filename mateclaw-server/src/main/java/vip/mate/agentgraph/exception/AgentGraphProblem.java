package vip.mate.agentgraph.exception;

import lombok.Getter;

@Getter
public final class AgentGraphProblem extends RuntimeException {
    private final int status;
    private final String nodeId;
    private final String field;

    public AgentGraphProblem(int status, String code, String nodeId, String field) {
        super(code);
        this.status = status;
        this.nodeId = nodeId;
        this.field = field;
    }

    public static AgentGraphProblem invalid(String field) {
        return new AgentGraphProblem(422, "invalidField", null, field);
    }

    public static AgentGraphProblem missing() {
        return new AgentGraphProblem(404, "notFound", null, "id");
    }
}
