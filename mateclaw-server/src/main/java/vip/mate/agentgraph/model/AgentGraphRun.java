package vip.mate.agentgraph.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonFormat.Shape;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

import java.time.LocalDateTime;

@Getter
@Setter
@TableName("mate_agent_graph_run")
public class AgentGraphRun extends AgentGraphRow {
    @JsonFormat(shape = Shape.STRING)
    private Long graphId;
    @JsonFormat(shape = Shape.STRING)
    private Long revisionId;
    private String subjectKey;
    @JsonFormat(shape = Shape.STRING)
    private Long conversationId;
    private String sourceType;
    private String requestId;
    @JsonIgnore
    private String requestHash;
    private String inputJson;
    private String outputJson;
    private String status;
    private String errorMessage;
    private LocalDateTime startedAt;
    private LocalDateTime completedAt;
    private Long elapsedMs;
}
