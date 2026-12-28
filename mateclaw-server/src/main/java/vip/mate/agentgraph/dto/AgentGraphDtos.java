package vip.mate.agentgraph.dto;

import com.fasterxml.jackson.databind.JsonNode;

import java.time.LocalDateTime;
import java.util.List;

public final class AgentGraphDtos {
    private AgentGraphDtos() {}

    public record Metadata(String name, String description) {}
    public record Page<T>(List<T> items, long total) {}
    public record Summary(String id, String name, String description, boolean enabled, boolean archived,
                          Integer revision, int nodeCount, LocalDateTime updateTime) {}
    public record RunnableGraph(String id, String name, Integer revision) {}
    public record Detail(Summary graph, JsonNode definition, List<Issue> diagnostics) {}
    public record Version(int revision, String note, String createdBy, LocalDateTime createTime) {}
    public record Issue(String code, String nodeId, String field, String hint) {}
}
