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
@TableName("mate_agent_graph_checkpoint")
public class AgentGraphCheckpoint extends AgentGraphRow {
    @JsonFormat(shape = Shape.STRING)
    private Long runId;
    @JsonFormat(shape = Shape.STRING)
    private Long stepId;
    private String waitingNode;
    @JsonIgnore
    private String contextJson;
    @JsonIgnore
    private String completedStepsJson;
    @JsonIgnore
    private String variablesJson;
    private Integer resumeVersion;
    private String status;
    private LocalDateTime resumedAt;
}
