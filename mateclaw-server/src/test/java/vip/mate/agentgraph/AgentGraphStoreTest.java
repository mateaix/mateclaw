package vip.mate.agentgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import vip.mate.MateClawApplication;
import vip.mate.agentgraph.model.AgentGraph;
import vip.mate.agentgraph.model.AgentGraphApiBinding;
import vip.mate.agentgraph.model.AgentGraphApiKey;
import vip.mate.agentgraph.model.AgentGraphCheckpoint;
import vip.mate.agentgraph.model.AgentGraphConversation;
import vip.mate.agentgraph.model.AgentGraphEnvironment;
import vip.mate.agentgraph.model.AgentGraphRevision;
import vip.mate.agentgraph.model.AgentGraphRow;
import vip.mate.agentgraph.model.AgentGraphRun;
import vip.mate.agentgraph.model.AgentGraphRunStep;
import vip.mate.agentgraph.model.AgentGraphTurn;
import vip.mate.agentgraph.repository.AgentGraphStore;
import vip.mate.agentgraph.repository.AgentGraphStore.Table;
import vip.mate.agentgraph.security.AgentGraphSecrets;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(classes = MateClawApplication.class, webEnvironment = WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "mateclaw.workspace.sandbox-root=target/agentgraph-test/${random.uuid}",
        "spring.ai.dashscope.api-key=test-key",
        "mateclaw.agent-graph.enabled=true"
})
class AgentGraphStoreTest {
    private static final long A = 9007199254740993L;
    private static final long B = 9007199254740995L;

    @Autowired
    private AgentGraphStore store;
    @Autowired
    private AgentGraphSecrets secrets;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private JdbcTemplate db;

    private <T extends AgentGraphRow> T save(Table<T> table, T row) {
        long id = table.insert(A, 11, row);
        assertTrue(id > 9007199254740991L);
        assertTrue(table.find(B, id).isEmpty());
        T saved = table.find(A, id).orElseThrow();
        assertEquals(11L, saved.getCreatedBy());
        assertNotNull(saved.getCreateTime());
        assertNotNull(saved.getUpdateTime());
        return saved;
    }

    @Test
    void scopesEveryChildToItsWorkspaceAndParent() throws Exception {
        var graph = new AgentGraph();
        graph.setName("test");
        long graphId = save(store.getGraph(), graph).getId();
        var other = new AgentGraph();
        other.setWorkspaceId(A);
        other.setName("other");
        assertThrows(IllegalArgumentException.class, () -> store.getGraph().insert(B, 22, other));
        other.setWorkspaceId(null);
        long otherId = store.getGraph().insert(B, 22, other);
        assertTrue(store.getGraph().find(A, otherId).isEmpty());

        var rev = new AgentGraphRevision();
        rev.setGraphId(graphId);
        rev.setRevision(1);
        rev.setDefinitionJson("{}");
        long revisionId = save(store.getRevision(), rev).getId();
        rev.setId(null);
        assertThrows(DataIntegrityViolationException.class, () -> store.getRevision().insert(A, 11, rev));
        assertThrows(DataIntegrityViolationException.class, () -> db.update(
                "update mate_agent_graph set latest_revision_id=? where id=?", revisionId, otherId));

        var chat = new AgentGraphConversation();
        chat.setGraphId(graphId);
        chat.setRevisionId(revisionId);
        chat.setSubjectKey("user:11");
        chat.setStatus("ACTIVE");
        long chatId = save(store.getConversation(), chat).getId();
        var run = new AgentGraphRun();
        run.setGraphId(graphId);
        run.setRevisionId(revisionId);
        run.setConversationId(chatId);
        run.setSubjectKey("user:11");
        run.setSourceType("CHAT");
        run.setStatus("RUNNING");
        var saved = save(store.getRun(), run);
        var tree = json.readTree(json.writeValueAsString(saved));
        for (String key : new String[]{"id", "workspaceId", "createdBy", "graphId", "revisionId", "conversationId"}) {
            assertTrue(tree.get(key).isTextual(), key);
        }
        var restored = json.treeToValue(tree, AgentGraphRun.class);
        assertEquals(A, restored.getWorkspaceId());
        assertEquals(chatId, restored.getConversationId());
        assertEquals(saved.getId(), restored.getId());
        run.setId(null);
        run.setSubjectKey("user:22");
        assertThrows(DataIntegrityViolationException.class, () -> store.getRun().insert(A, 11, run));
        run.setId(null);
        run.setSubjectKey("user:11");
        long second = save(store.getRun(), run).getId();
        var turn = new AgentGraphTurn();
        turn.setConversationId(chatId);
        turn.setRunId(saved.getId());
        turn.setTurnNumber(1);
        turn.setQuestion("question");
        turn.setStatus("RUNNING");
        save(store.getTurn(), turn);
        turn.setId(null);
        turn.setRunId(second);
        assertThrows(DataIntegrityViolationException.class, () -> store.getTurn().insert(A, 11, turn));

        var step = new AgentGraphRunStep();
        step.setRunId(saved.getId());
        step.setNodePath("start");
        step.setStatus("WAITING");
        long stepId = save(store.getRunStep(), step).getId();
        var checkpoint = new AgentGraphCheckpoint();
        checkpoint.setStepId(stepId);
        checkpoint.setWaitingNode("start");
        checkpoint.setContextJson("{}");
        checkpoint.setCompletedStepsJson("[]");
        checkpoint.setVariablesJson("{}");
        checkpoint.setResumeVersion(1);
        checkpoint.setStatus("WAITING");
        checkpoint.setRunId(saved.getId());
        save(store.getCheckpoint(), checkpoint);
        checkpoint.setId(null);
        checkpoint.setRunId(second);
        assertThrows(DataIntegrityViolationException.class, () -> store.getCheckpoint().insert(A, 11, checkpoint));

        var key = new AgentGraphApiKey();
        key.setName("test");
        key.setScopes("chat");
        secrets.setKeyDigest(key, "test-token");
        var savedKey = save(store.getApiKey(), key);
        assertTrue(savedKey.getKeyHash().matches("[0-9a-f]{64}"));
        assertFalse(json.writeValueAsString(savedKey).contains(savedKey.getKeyHash()));
        var binding = new AgentGraphApiBinding();
        binding.setApiKeyId(savedKey.getId());
        binding.setGraphId(graphId);
        binding.setScopes("chat");
        save(store.getApiBinding(), binding);
        binding.setId(null);
        binding.setGraphId(otherId);
        assertThrows(DataIntegrityViolationException.class, () -> store.getApiBinding().insert(A, 11, binding));
    }

    @Test
    void protectsEnvironmentSecretsAtRestAndInJson() throws Exception {
        var variable = new AgentGraphEnvironment();
        variable.setName("token");
        variable.setValueType("STRING");
        variable.setPlainValue("old value");
        secrets.setSecret(variable, "test-secret");
        var saved = save(store.getEnvironment(), variable);
        assertTrue(saved.getEncryptedValue().startsWith("enc:v1:"));
        assertFalse(saved.getEncryptedValue().contains("test-secret"));
        assertFalse(json.writeValueAsString(saved).contains(saved.getEncryptedValue()));
        assertNull(saved.getPlainValue());
    }
}
