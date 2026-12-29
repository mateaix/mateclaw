package vip.mate.agentgraph;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.context.ApplicationContext;
import vip.mate.MateClawApplication;
import vip.mate.agentgraph.chat.AgentGraphChatController;
import vip.mate.agentgraph.chat.ChatRuntime;
import vip.mate.agentgraph.openapi.KeyAdminController;
import vip.mate.agentgraph.openapi.OpenController;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(classes = MateClawApplication.class, webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "mateclaw.workspace.sandbox-root=target/agentgraph-test/${random.uuid}",
        "spring.ai.dashscope.api-key=test-key",
        "mateclaw.agent-graph.enabled=true", "mateclaw.agent-graph.chat-enabled=false",
        "mateclaw.agent-graph.open-api.enabled=true"
})
class AgentGraphOpenOnlyTest {
    @Autowired
    private ApplicationContext context;

    @Test
    void independentRuntimeAndNoInternalChatRoutes() {
        assertTrue(context.getBeansOfType(AgentGraphChatController.class).isEmpty());
        assertEquals(1, context.getBeansOfType(ChatRuntime.class).size());
        assertEquals(1, context.getBeansOfType(KeyAdminController.class).size());
        assertEquals(1, context.getBeansOfType(OpenController.class).size());
    }
}
