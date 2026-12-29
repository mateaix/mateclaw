package vip.mate.agentgraph.model;

import com.baomidou.mybatisplus.annotation.TableLogic;
import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonFormat.Shape;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("mate_agent_graph")
public class AgentGraph extends AgentGraphRow {
    private String name;
    private String description;
    private String draftJson;
    @JsonFormat(shape = Shape.STRING)
    private Long latestRevisionId;
    private Boolean enabled;
    private Boolean archived;
    @TableLogic
    private Integer deleted;
}
