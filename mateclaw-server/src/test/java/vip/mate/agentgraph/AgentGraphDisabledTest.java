package vip.mate.agentgraph;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.ApplicationContext;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.client.RestClient;
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import vip.mate.MateClawApplication;
import vip.mate.agentgraph.engine.AgentGraphExecutor;
import vip.mate.agentgraph.repository.AgentGraphStore;
import vip.mate.agentgraph.security.AgentGraphSecrets;
import vip.mate.auth.model.LoginRequest;
import vip.mate.auth.model.UserEntity;
import vip.mate.auth.service.AuthService;

import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(classes = MateClawApplication.class, webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "mateclaw.workspace.sandbox-root=target/agentgraph-test/${random.uuid}",
        "spring.ai.dashscope.api-key=test-key",
        "mateclaw.agent-graph.enabled=false",
        "mateclaw.agent-graph.chat-enabled=true",
        "mateclaw.agent-graph.open-api.enabled=true"
})
class AgentGraphDisabledTest {
    @Autowired
    private ApplicationContext context;
    @Autowired
    private JdbcTemplate db;
    @Autowired
    private AuthService auth;
    @Autowired
    private ObjectMapper json;
    @LocalServerPort
    private int port;

    @Test
    void schemaIsInstalledButBusinessRoutesAndWorkersAreAbsent() {
        assertEquals(0L, db.queryForObject("select count(*) from mate_agent_graph", Long.class));
        assertTrue(context.getBeansOfType(AgentGraphExecutor.class).isEmpty());
        assertTrue(context.getBeansOfType(AgentGraphStore.class).isEmpty());
        assertTrue(context.getBeansOfType(AgentGraphSecrets.class).isEmpty());
        var mappings = context.getBean("requestMappingHandlerMapping", RequestMappingHandlerMapping.class);
        var paths = mappings.getHandlerMethods().keySet().stream()
                .flatMap(m -> m.getPatternValues().stream()).collect(Collectors.toSet());
        assertTrue(paths.containsAll(Set.of("/api/v1/auth/login", "/api/v1/workflows", "/api/v1/chat/stream")));
        assertEquals(Set.of("/api/v1/agent-graph-features"), paths.stream()
                .filter(p -> p.contains("agent-graph")).collect(Collectors.toSet()));
    }

    @Test
    void loginAndOpenExistingWorkflowWithMasterSwitchOff() throws Exception {
        var user = new UserEntity();
        user.setUsername("p1-login");
        var request = new LoginRequest();
        request.setUsername(user.getUsername());
        request.setPassword(UUID.randomUUID().toString());
        user.setPassword(request.getPassword());
        auth.createUser(user);
        db.update("insert into mate_workspace(id,name,slug,owner_id,base_path,create_time,update_time) "
                + "values(8801,'p1','p1',?,'p1',current_timestamp,current_timestamp)", user.getId());
        db.update("insert into mate_workspace_member(id,workspace_id,user_id,role,create_time,update_time) "
                + "values(8801,8801,?,'admin',current_timestamp,current_timestamp)", user.getId());
        db.update("insert into mate_workflow(id,workspace_id,name,draft_json,create_time,update_time) "
                + "values(9001,8801,'existing','{}',current_timestamp,current_timestamp)");
        var client = RestClient.create("http://127.0.0.1:" + port + "/api/v1");
        var login = client.post().uri("/auth/login").contentType(MediaType.APPLICATION_JSON)
                .body(json.writeValueAsString(request)).retrieve().body(String.class);
        String token = json.readTree(login).path("data").path("token").asText();
        assertEquals(user.getUsername(), auth.parseToken(token));
        var signedIn = client.mutate().defaultHeaders(headers -> {
            headers.setBearerAuth(token);
            headers.set("X-Workspace-Id", "8801");
        }).build();
        var old = signedIn.get().uri("/workflows/9001").retrieve().body(String.class);
        assertEquals("{}", json.readTree(old).path("data").path("draftJson").asText());
        var discovery = signedIn.get().uri("/agent-graph-features").retrieve().body(String.class);
        var features = json.readTree(discovery).path("data");
        assertEquals(3, features.size());
        for (String key : new String[]{"enabled", "chatEnabled", "openApiEnabled"}) {
            assertFalse(features.path(key).asBoolean(true));
        }
    }
}
