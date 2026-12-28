package vip.mate.agentgraph.model;

import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonFormat.Shape;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("mate_agent_graph_conversation")
public class AgentGraphConversation extends AgentGraphRow {
    @JsonFormat(shape = Shape.STRING)
    private Long graphId;
    @JsonFormat(shape = Shape.STRING)
    private Long revisionId;
    private String subjectKey;
    private String title;
    @JsonIgnore
    private String variablesJson;
    @JsonFormat(shape = Shape.STRING)
    private Long currentRunId;
    private String status;
    private Boolean pinned;
    private Boolean archived;
    @TableLogic
    private Integer deleted;
}
