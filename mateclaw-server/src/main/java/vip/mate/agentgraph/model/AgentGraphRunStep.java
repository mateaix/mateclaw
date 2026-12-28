package vip.mate.agentgraph.model;

import com.baomidou.mybatisplus.annotation.TableName;
import com.fasterxml.jackson.annotation.JsonFormat;
import com.fasterxml.jackson.annotation.JsonFormat.Shape;
import lombok.Getter;
import lombok.Setter;

@Getter
@Setter
@TableName("mate_agent_graph_run_step")
public class AgentGraphRunStep extends AgentGraphRow {
    @JsonFormat(shape = Shape.STRING)
    private Long runId;
    private String nodePath;
    private Integer iterationIndex;
    private String branchName;
    private String inputJson;
    private String outputJson;
    private String changesJson;
    private String status;
    private Long elapsedMs;
}
