package vip.mate.agentgraph.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonFormat.Shape;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("mate_agent_graph_revision")
public class AgentGraphRevision extends AgentGraphRow {
    @JsonFormat(shape = Shape.STRING)
    private Long graphId;
    private Integer revision;
    private String definitionJson;
    private String noteText;
}
