package vip.mate.agentgraph.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonIgnore;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("mate_agent_graph_environment")
public class AgentGraphEnvironment extends AgentGraphRow {
    private String name;
    private String valueType;
    private Boolean sensitiveFlag;
    @JsonIgnore
    private String plainValue;
    @JsonIgnore
    private String encryptedValue;
}
