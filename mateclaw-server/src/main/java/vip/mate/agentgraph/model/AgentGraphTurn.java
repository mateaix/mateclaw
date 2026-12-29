package vip.mate.agentgraph.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonFormat.Shape;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("mate_agent_graph_turn")
public class AgentGraphTurn extends AgentGraphRow {
    @JsonFormat(shape = Shape.STRING)
    private Long conversationId;
    @JsonFormat(shape = Shape.STRING)
    private Long runId;
    private Integer turnNumber;
    private String question;
    private String answer;
    private String intermediateJson;
    private String status;
}
