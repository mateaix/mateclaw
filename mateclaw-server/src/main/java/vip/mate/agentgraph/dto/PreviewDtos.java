package vip.mate.agentgraph.dto;

import com.fasterxml.jackson.databind.JsonNode;
import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;
import vip.mate.agentgraph.engine.GraphExecution.Change;

import java.time.LocalDateTime;
import java.util.List;
import java.util.Map;

public final class PreviewDtos {
    private PreviewDtos() {}

    public record Request(String input, Map<String, String> variables, JsonNode definition, boolean confirmed) {}
    public record Reply(String waitId, String answer) {}
    public record Info(String id, String status, String source, Integer revision,
                       LocalDateTime startedAt, Long elapsedMs) {}
    public record Node(String path, String type, String label, Map<String, String> routes) {}
    public record Snapshot(String input, List<Node> nodes) {}
    public record Frame(String path, String status, String branch, long elapsedMs, String input, String output,
                        List<Change> changes, List<String> tools) {}
    public record Detail(Info run, Snapshot snapshot, List<Frame> steps, String output, Issue failure,
                         boolean controllable, String waitId) {}
}
