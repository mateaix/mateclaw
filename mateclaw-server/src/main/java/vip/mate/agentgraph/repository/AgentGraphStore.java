package vip.mate.agentgraph.repository;

import com.baomidou.mybatisplus.core.conditions.query.QueryWrapper;
import com.baomidou.mybatisplus.core.mapper.BaseMapper;
import lombok.Getter;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Repository;
import vip.mate.agentgraph.model.AgentGraph;
import vip.mate.agentgraph.model.AgentGraphRevision;
import vip.mate.agentgraph.model.AgentGraphConversation;
import vip.mate.agentgraph.model.AgentGraphRun;
import vip.mate.agentgraph.model.AgentGraphTurn;
import vip.mate.agentgraph.model.AgentGraphRunStep;
import vip.mate.agentgraph.model.AgentGraphCheckpoint;
import vip.mate.agentgraph.model.AgentGraphEnvironment;
import vip.mate.agentgraph.model.AgentGraphApiKey;
import vip.mate.agentgraph.model.AgentGraphApiBinding;
import vip.mate.agentgraph.model.AgentGraphRow;

import java.util.Optional;

/** Only this scoped facade is public. The raw MyBatis mappers stay inside this package. */
@Getter
@Repository
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class AgentGraphStore {
    private final Table<AgentGraph> graph;
    private final Table<AgentGraphRevision> revision;
    private final Table<AgentGraphConversation> conversation;
    private final Table<AgentGraphRun> run;
    private final Table<AgentGraphTurn> turn;
    private final Table<AgentGraphRunStep> runStep;
    private final Table<AgentGraphCheckpoint> checkpoint;
    private final Table<AgentGraphEnvironment> environment;
    private final Table<AgentGraphApiKey> apiKey;
    private final Table<AgentGraphApiBinding> apiBinding;

    AgentGraphStore(
            AgentGraphMapper graph,
            AgentGraphRevisionMapper revision,
            AgentGraphConversationMapper conversation,
            AgentGraphRunMapper run,
            AgentGraphTurnMapper turn,
            AgentGraphRunStepMapper runStep,
            AgentGraphCheckpointMapper checkpoint,
            AgentGraphEnvironmentMapper environment,
            AgentGraphApiKeyMapper apiKey,
            AgentGraphApiBindingMapper apiBinding) {
        this.graph = new Table<>(graph);
        this.revision = new Table<>(revision);
        this.conversation = new Table<>(conversation);
        this.run = new Table<>(run);
        this.turn = new Table<>(turn);
        this.runStep = new Table<>(runStep);
        this.checkpoint = new Table<>(checkpoint);
        this.environment = new Table<>(environment);
        this.apiKey = new Table<>(apiKey);
        this.apiBinding = new Table<>(apiBinding);
    }

    public static final class Table<T extends AgentGraphRow> {
        private final BaseMapper<T> mapper;

        private Table(BaseMapper<T> mapper) {
            this.mapper = mapper;
        }

        public Optional<T> find(long workspaceId, long id) {
            return Optional.ofNullable(mapper.selectOne(new QueryWrapper<T>()
                    .eq("workspace_id", workspaceId).eq("id", id)));
        }

        /** Workspace and actor must come from the authenticated context, never the request body. */
        public long insert(long workspaceId, long actorId, T row) {
            if (workspaceId <= 0 || actorId <= 0 || row.getId() != null
                    || (row.getWorkspaceId() != null && row.getWorkspaceId() != workspaceId)) {
                throw new IllegalArgumentException("Invalid AgentGraph row identity");
            }
            row.setWorkspaceId(workspaceId);
            row.setCreatedBy(actorId);
            mapper.insert(row);
            return row.getId();
        }
    }
}

interface AgentGraphMapper extends BaseMapper<AgentGraph> {}
interface AgentGraphRevisionMapper extends BaseMapper<AgentGraphRevision> {}
interface AgentGraphConversationMapper extends BaseMapper<AgentGraphConversation> {}
interface AgentGraphRunMapper extends BaseMapper<AgentGraphRun> {}
interface AgentGraphTurnMapper extends BaseMapper<AgentGraphTurn> {}
interface AgentGraphRunStepMapper extends BaseMapper<AgentGraphRunStep> {}
interface AgentGraphCheckpointMapper extends BaseMapper<AgentGraphCheckpoint> {}
interface AgentGraphEnvironmentMapper extends BaseMapper<AgentGraphEnvironment> {}
interface AgentGraphApiKeyMapper extends BaseMapper<AgentGraphApiKey> {}
interface AgentGraphApiBindingMapper extends BaseMapper<AgentGraphApiBinding> {}
