package vip.mate.agentgraph.service;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestInstance;
import org.junit.jupiter.api.TestInstance.Lifecycle;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.SpringBootTest.WebEnvironment;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.bean.override.mockito.MockitoSpyBean;
import org.springframework.web.client.HttpClientErrorException;
import org.springframework.web.client.RestClient;
import reactor.core.publisher.Flux;
import vip.mate.MateClawApplication;
import vip.mate.agent.AgentService;
import vip.mate.agent.AgentService.StreamDelta;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agentgraph.config.AgentGraphProperties;
import vip.mate.agentgraph.openapi.OpenController;
import vip.mate.auth.model.UserEntity;
import vip.mate.auth.service.AuthService;
import vip.mate.trigger.dispatch.WorkflowCompletionEventBridge;
import vip.mate.workflow.compiler.WorkflowCompiler;
import vip.mate.workflow.runtime.WorkflowRunner;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.verifyNoInteractions;

@TestInstance(Lifecycle.PER_CLASS)
@SpringBootTest(classes = MateClawApplication.class, webEnvironment = WebEnvironment.RANDOM_PORT, properties = {
        "server.address=127.0.0.1",
        "spring.datasource.url=jdbc:h2:mem:${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "mateclaw.workspace.sandbox-root=target/agentgraph-test/${random.uuid}",
        "spring.ai.dashscope.api-key=test-key",
        "mateclaw.agent-graph.enabled=true", "mateclaw.agent-graph.chat-enabled=true",
        "mateclaw.agent-graph.execution.max-concurrent-runs=1"
})
class AgentGraphChatTest {
    static final String API = "/agent-graphs";
    static final String CHATS = "/agent-graph-chats";
    @MockitoSpyBean
    private WorkflowCompiler oldCompiler;
    @MockitoSpyBean
    private WorkflowRunner oldRunner;
    @MockitoSpyBean
    private WorkflowCompletionEventBridge oldCompletion;
    @MockitoSpyBean
    AgentService agents;
    @Autowired
    JdbcTemplate db;
    @Autowired
    private AuthService auth;
    @Autowired
    ObjectMapper json;
    @LocalServerPort
    int port;
    RestClient admin;
    RestClient member;
    RestClient viewer;
    RestClient other;

    @Autowired
    private AgentGraphProperties switches;
    @Autowired(required = false)
    private OpenController external;

    @Test
    void openEndpointsFollowTheirOwnSwitchWhileInternalConversationsWork() throws Exception {
        assertEquals(switches.openApiAvailable(), external != null);
        assertTrue(get(member, CHATS).has("items"));
    }

    @BeforeAll
    void identities() {
        admin = client("admin", 781);
        member = client("member", 781);
        viewer = client("viewer", 781);
        other = client("admin", 782);
    }

    private RestClient client(String role, int ws) {
        var user = new UserEntity();
        user.setUsername("graph-" + role + ws);
        user.setPassword(UUID.randomUUID().toString());
        auth.createUser(user);
        if (role.equals("admin")) {
            db.update("insert into mate_workspace(id,name,slug,owner_id,base_path,create_time,update_time) "
                    + "values(?,?,?,?,?,current_timestamp,current_timestamp)", ws, "graph" + ws, "graph" + ws,
                    user.getId(), "graph" + ws);
        }
        db.update("insert into mate_workspace_member(id,workspace_id,user_id,role,create_time,update_time) "
                + "values(?,?,?,?,current_timestamp,current_timestamp)", user.getId(), ws, user.getId(), role);
        return RestClient.builder().baseUrl("http://127.0.0.1:" + port + "/api/v1")
                .defaultHeaders(h -> {
                    h.setBearerAuth(auth.generateToken(user));
                    h.set("X-Workspace-Id", String.valueOf(ws));
                }).build();
    }

    JsonNode call(RestClient client, HttpMethod method, String path, String body) throws Exception {
        var req = client.method(method).uri(path);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).body(body);
        var result = json.readTree(req.retrieve().body(String.class));
        assertEquals(200, result.path("code").asInt(), result.path("msg").asText());
        return result.path("data");
    }

    JsonNode get(RestClient client, String path) throws Exception {
        return call(client, HttpMethod.GET, path, null);
    }

    JsonNode post(String path, String body) throws Exception {
        return call(admin, HttpMethod.POST, API + path, body);
    }

    void denied(int expected, RestClient client, HttpMethod method, String path, String body) {
        var error = assertThrows(HttpClientErrorException.class, () -> call(client, method, path, body));
        assertEquals(expected, error.getStatusCode().value());
    }

    static final String APPROVAL = """
            {"version":1,"name":"approval demo","variables":[
            {"name":"count","type":"Number","scope":"conversation","defaultValue":"0"}],
            "nodes":[{"id":"start","type":"START"},{"id":"assign","type":"ASSIGN",
            "assignments":[{"operation":"ADD","target":"conversation.count","value":"1"}]},
            {"id":"ask","type":"INPUT","value":"city?"},{"id":"review","type":"APPROVAL","value":"{{input}}?"},
            {"id":"pass","type":"OUTPUT","label":"Original","value":"{{ask.output}}:{{conversation.count}}"},
            {"id":"fail","type":"OUTPUT","value":"rejected"},{"id":"end","type":"END"}],
            "edges":[{"source":"start","target":"assign"},{"source":"assign","target":"ask"},
            {"source":"ask","target":"review"},{"source":"review","target":"pass","branch":"yes"},
            {"source":"review","target":"fail","branch":"no"},{"source":"pass","target":"end"},
            {"source":"fail","target":"end"}]}
            """;

    static final String CITY = """
            {"version":1,"name":"city","variables":[
            {"name":"city","type":"String","scope":"conversation","defaultValue":""},
            {"name":"count","type":"Number","scope":"conversation","defaultValue":"0"}],
            "nodes":[{"id":"start","type":"START"},{"id":"inc","type":"ASSIGN",
            "assignments":[{"operation":"ADD","target":"conversation.count","value":"1"}]},
            {"id":"bad","type":"CONDITION","value":"FAIL"},
            {"id":"errorStep","type":"CODE","value":"#number + 1"},
            {"id":"follow","type":"CONDITION","value":"again"},
            {"id":"remember","type":"ASSIGN","assignments":[
            {"operation":"SET","target":"conversation.city","value":"{{sys.query}}"}]},
            {"id":"show","type":"OUTPUT","value":"v1:{{conversation.city}}:{{conversation.count}}"},
            {"id":"end","type":"END"}],
            "edges":[{"source":"start","target":"inc"},{"source":"inc","target":"bad"},
            {"source":"bad","target":"errorStep","branch":"yes"},{"source":"errorStep","target":"end"},
            {"source":"bad","target":"follow","branch":"no"},{"source":"follow","target":"remember","branch":"no"},
            {"source":"remember","target":"show"},{"source":"follow","target":"show","branch":"yes"},
            {"source":"show","target":"end"}]}
            """;

    String publish(String definition) throws Exception {
        String graph = post("/import", definition).at("/graph/id").asText();
        call(admin, HttpMethod.PUT, API + "/" + graph + "/draft", definition);
        post("/" + graph + "/publish", null);
        post("/" + graph + "/enable", null);
        return graph;
    }

    String create(RestClient client, String graph) throws Exception {
        return CHATS + "/" + call(client, HttpMethod.POST, CHATS,
                json.createObjectNode().put("graphId", graph).toString()).path("id").asText();
    }

    private String request(String input) {
        return json.createObjectNode().put("message", input).put("requestId", UUID.randomUUID().toString()).toString();
    }

    private String reply(JsonNode wait, String answer) {
        return json.createObjectNode().put("runId", wait.path("runId").asText()).put("turn", wait.path("turn").asInt())
                .put("waitId", wait.path("waitId").asText()).put("answer", answer).toString();
    }

    JsonNode send(RestClient client, String path, String body) throws Exception {
        var data = client.post().uri(path).contentType(MediaType.APPLICATION_JSON).body(body).retrieve().body(String.class);
        assertFalse(data.contains("variablesJson") || data.contains("checkpoint") || data.contains("nodePath"), data);
        var events = new ArrayList<JsonNode>();
        for (var line : data.lines().toList()) {
            if (!line.startsWith("data:")) continue;
            var event = json.readTree(line.substring(5));
            if (!events.isEmpty()) {
                assertEquals(events.getLast().path("sequence").asInt() + 1, event.path("sequence").asInt());
                assertEquals(events.getLast().path("runId"), event.path("runId"));
            }
            events.add(event);
        }
        assertFalse(events.isEmpty(), data);
        if (path.endsWith("/stream")) {
            assertEquals("workflow_started", events.getFirst().path("type").asText());
            assertEquals(1, events.getFirst().path("sequence").asInt());
        }
        if (events.getLast().path("type").asText().equals("workflow_finished")) {
            assertTrue(data.contains("node_started") && data.contains("node_finished") && data.contains("message_delta"));
        }
        return events.getLast();
    }

    private JsonNode latest(RestClient client, String chat) throws Exception {
        return get(client, chat + "/messages?size=1").at("/items/0");
    }

    @Test
    void isolatesVariablesVersionsAndHistoryAndExcludesFailedTurns() throws Exception {
        String graph = publish(CITY);
        String a = create(member, graph);
        String b = create(member, graph);
        String request = request("广州");
        assertEquals("v1:广州:1", send(member, a + "/stream", request).path("text").asText());
        denied(409, member, HttpMethod.POST, a + "/stream", request);
        assertEquals("v1:深圳:1", send(member, b + "/stream", request("深圳")).path("text").asText());
        assertEquals("error", send(member, a + "/stream", request("FAIL")).path("type").asText());
        call(admin, HttpMethod.PUT, API + "/" + graph + "/draft", CITY.replace("v1:", "v2:"));
        post("/" + graph + "/publish", null);
        String c = create(member, graph);
        assertEquals("v1:广州:2", send(member, a + "/stream", request("again")).path("text").asText());
        assertEquals("v1:深圳:2", send(member, b + "/stream", request("again")).path("text").asText());
        assertEquals("v2:天津:1", send(member, c + "/stream", request("天津")).path("text").asText());
        assertEquals("FAILED", get(member, a + "/messages?size=1&page=2").at("/items/0/status").asText());
        assertEquals("v1:广州:2", latest(member, a).at("/intermediate/0/text").asText());
        post("/" + graph + "/disable", null);
        for (String path : List.of(a, b, c)) {
            assertFalse(get(member, path).path("available").asBoolean());
            assertTrue(latest(member, path).path("answer").asText().contains(":"));
            denied(409, member, HttpMethod.POST, path + "/stream", request("blocked"));
        }
        verifyNoInteractions(oldCompiler, oldRunner, oldCompletion);
    }

    @Test
    void scopesChatManagementAndPaginates() throws Exception {
        String graph = publish(CITY.replace("\"name\":\"city\",\"variables", "\"name\":\"list\",\"variables"));
        String path = create(member, graph);
        denied(403, viewer, HttpMethod.GET, CHATS, null);
        denied(404, admin, HttpMethod.GET, path + "/messages", null);
        denied(404, other, HttpMethod.GET, path, null);
        call(member, HttpMethod.PUT, path, "{\"title\":\"renamed\",\"pinned\":true}");
        assertEquals("renamed", get(member, CHATS + "?size=1").at("/items/0/title").asText());
        call(member, HttpMethod.PUT, path, "{\"archived\":true}");
        assertTrue(get(member, CHATS + "?archived=true").at("/items/0/pinned").asBoolean());
        denied(409, member, HttpMethod.POST, path + "/stream", request("test"));
        call(member, HttpMethod.PUT, path, "{\"archived\":false}");
        call(member, HttpMethod.DELETE, path, null);
        denied(404, member, HttpMethod.GET, path, null);
    }

    String withAgent(long agent) {
        db.update("""
                INSERT INTO mate_agent(id,name,workspace_id,enabled,create_time,update_time)
                VALUES(?,?,781,true,current_timestamp,current_timestamp)
                """, agent, "controlled-" + agent);
        return APPROVAL.replace("approval demo", "test" + agent)
                .replace("{\"id\":\"ask\",\"type\":\"INPUT\"",
                        "{\"id\":\"tool\",\"type\":\"AGENT\",\"agentId\":\"" + agent
                                + "\",\"config\":{\"agentWorkspaceId\":\"781\"}},{\"id\":\"ask\",\"type\":\"INPUT\"")
                .replace("\"target\":\"ask\"", "\"target\":\"tool\"},{\"source\":\"tool\",\"target\":\"ask\"");
    }

    @Test
    void authorizesApprovalsAndClaimsWaitExactlyOnceWithoutReplayingTools() throws Exception {
        var calls = new AtomicInteger();
        var controlled = Flux.defer(() -> {
            calls.incrementAndGet();
            return Flux.just(StreamDelta.finalAnswer("private-step", false));
        });
        String graph = publish(withAgent(91601L));
        doReturn(controlled).when(agents).chatStructuredStream(eq(91601L), eq("task"),
                any(String.class), any(String.class), any(ChatOrigin.class));
        String path = create(member, graph);
        var start = send(member, path + "/stream", request("task"));
        assertEquals("waiting_input", start.path("type").asText());
        var wait = latest(member, path);
        assertEquals(start.path("waitId"), wait.path("waitId"));
        assertFalse(wait.toString().contains("private-step"));
        denied(409, member, HttpMethod.POST, path + "/stream", request("busy"));
        denied(409, member, HttpMethod.DELETE, path, null);
        denied(404, admin, HttpMethod.POST, path + "/resume", reply(wait, "bad"));
        denied(409, member, HttpMethod.POST, path + "/resume", reply(wait, "bad").replace("\"turn\":1", "\"turn\":2"));
        var approval = send(member, path + "/resume", reply(wait, "广州"));
        assertEquals("waiting_approval", approval.path("type").asText());
        assertTrue(approval.path("sequence").asInt() > start.path("sequence").asInt());
        denied(403, member, HttpMethod.POST, path + "/resume", reply(approval, "yes"));
        denied(403, member, HttpMethod.GET, CHATS + "/approvals", null);
        assertTrue(get(admin, CHATS + "/approvals").toString().contains("广州?"));
        denied(404, other, HttpMethod.POST, path + "/approve", reply(approval, "yes"));
        denied(409, admin, HttpMethod.POST, path + "/approve", reply(wait, "yes"));
        String second = create(admin, graph);
        var prompt = send(admin, second + "/stream", request("task"));
        var secondWait = send(admin, second + "/resume", reply(prompt, "深圳"));
        assertEquals("rejected", send(admin, second + "/resume", reply(secondWait, "no")).path("text").asText());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var go = new CountDownLatch(1);
            var results = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++) {
                results.add(pool.submit(() -> {
                    go.await();
                    try {
                        call(admin, HttpMethod.POST, path + "/approve", reply(approval, "yes"));
                        return 200;
                    } catch (HttpClientErrorException e) {
                        return e.getStatusCode().value();
                    }
                }));
            }
            go.countDown();
            var codes = List.of(results.getFirst().get(10, TimeUnit.SECONDS), results.getLast().get(10, TimeUnit.SECONDS));
            assertEquals(List.of(200, 409), codes.stream().sorted().toList());
        }
        for (int i = 0; i < 80 && !latest(member, path).path("status").asText().equals("SUCCEEDED"); i++) Thread.sleep(50);
        assertEquals("广州:1", latest(member, path).path("answer").asText());
        assertEquals(2, calls.get());
        denied(409, admin, HttpMethod.POST, path + "/approve", reply(approval, "yes"));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM mate_conversation WHERE workspace_id=781", Integer.class));
        verifyNoInteractions(oldCompiler, oldRunner, oldCompletion);
    }

    @Test
    void cancelsLiveAndWaitingTurnsAndDoesNotScheduleDownstream() throws Exception {
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        String graph = publish(withAgent(91602L));
        var slow = Flux.<StreamDelta>never().doOnSubscribe(s -> started.countDown()).doOnCancel(cancelled::countDown);
        doReturn(slow, Flux.just(StreamDelta.finalAnswer("ok", false))).when(agents)
                .chatStructuredStream(eq(91602L), eq("task"), any(String.class), any(String.class), any(ChatOrigin.class));
        String path = create(member, graph);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = pool.submit(() -> send(member, path + "/stream", request("task")));
            assertTrue(started.await(10, TimeUnit.SECONDS));
            var running = get(member, path);
            String target = json.createObjectNode().set("runId", running.path("runId")).toString();
            denied(404, admin, HttpMethod.POST, path + "/stop", target);
            denied(409, member, HttpMethod.POST, path + "/stream", request("again"));
            call(member, HttpMethod.POST, path + "/stop", target);
            assertTrue(cancelled.await(5, TimeUnit.SECONDS));
            assertEquals("workflow_cancelled", result.get(5, TimeUnit.SECONDS).path("type").asText());
        }
        assertTrue(latest(member, path).path("intermediate").isEmpty());
        var wait = send(member, path + "/stream", request("task"));
        call(member, HttpMethod.POST, path + "/stop", json.createObjectNode().set("runId", wait.path("runId")).toString());
        denied(409, member, HttpMethod.POST, path + "/resume", reply(wait, "bad"));
        assertEquals("CANCELLED", latest(member, path).path("status").asText());
    }

    @Test
    void rejectsResumeWhenGraphOrBoundResourceUnavailable() throws Exception {
        String graph = publish(withAgent(91603L));
        doReturn(Flux.just(StreamDelta.finalAnswer("ok", false))).when(agents)
                .chatStructuredStream(eq(91603L), eq("task"), any(String.class), any(String.class), any(ChatOrigin.class));
        String path = create(member, graph);
        var wait = send(member, path + "/stream", request("task"));
        db.update("UPDATE mate_agent SET enabled=false WHERE workspace_id=781 AND id=91603");
        denied(409, member, HttpMethod.POST, path + "/resume", reply(wait, "bad"));
        db.update("UPDATE mate_agent SET enabled=true WHERE workspace_id=781 AND id=91603");
        post("/" + graph + "/archive", null);
        denied(409, member, HttpMethod.POST, path + "/resume", reply(wait, "bad"));
        call(admin, HttpMethod.DELETE, API + "/" + graph, null);
        denied(409, member, HttpMethod.POST, path + "/resume", reply(wait, "bad"));
        assertEquals(wait.path("waitId"), latest(member, path).path("waitId"));
        call(member, HttpMethod.POST, path + "/stop", json.createObjectNode().set("runId", wait.path("runId")).toString());
    }

    @Test
    void requiresManualConfirmationForAnInterruptedDispatchInsteadOfReplaying() throws Exception {
        String graph = publish(APPROVAL.replace("approval demo", "interrupt"));
        String path = create(member, graph);
        var first = request("side-effect");
        var wait = send(member, path + "/stream", first);
        long run = wait.path("runId").asLong();
        String target = json.createObjectNode().set("runId", wait.path("runId")).toString();
        // Simulate a process exit just after accepting a continuation, before its outcome is known.
        db.update("UPDATE mate_agent_graph_checkpoint SET status='RESUMED' WHERE run_id=?", run);
        db.update("UPDATE mate_agent_graph_conversation SET status='RUNNING' WHERE current_run_id=?", run);
        db.update("UPDATE mate_agent_graph_turn SET status='RUNNING' WHERE run_id=?", run);
        db.update("UPDATE mate_agent_graph_run SET status='RUNNING' WHERE id=?", run);
        denied(409, admin, HttpMethod.POST, path + "/confirm-interrupted", target);
        db.update("UPDATE mate_agent_graph_run SET update_time=DATEADD('HOUR',-1,CURRENT_TIMESTAMP) WHERE id=?", run);
        denied(409, member, HttpMethod.POST, path + "/resume", reply(wait, "bad"));
        denied(409, member, HttpMethod.POST, path + "/stream", request("new"));
        denied(403, member, HttpMethod.POST, path + "/confirm-interrupted", target);
        call(admin, HttpMethod.POST, path + "/confirm-interrupted", target);
        assertEquals("FAILED", latest(member, path).path("status").asText());
        denied(409, member, HttpMethod.POST, path + "/stream", first);
    }

    @Test
    void suppliesOnlyBoundedSuccessfulHistory() throws Exception {
        String graph = publish(CITY.replace("\"name\":\"city\",\"variables", "\"name\":\"context\",\"variables")
                .replace("v1:{{conversation.city}}:{{conversation.count}}", "{{sys.history}}"));
        String path = create(member, graph);
        assertEquals("[]", send(member, path + "/stream", request("kept")).path("text").asText());
        send(member, path + "/stream", request("FAIL"));
        String history = send(member, path + "/stream", request("next")).path("text").asText();
        assertTrue(history.contains("kept"));
        assertFalse(history.contains("FAIL"));
    }

    @Test
    void limitsHistoryByPairsAndEncodedCharacters() throws Exception {
        String graph = publish("""
                {"version":1,"name":"window","nodes":[{"id":"start","type":"START"},
                {"id":"check","type":"CONDITION","value":"history"},
                {"id":"window","type":"TEMPLATE","value":"{{sys.history}}"},{"id":"end","type":"END"}],
                "edges":[{"source":"start","target":"check"},{"source":"check","target":"window","branch":"yes"},
                {"source":"check","target":"end","branch":"no"},{"source":"window","target":"end"}]}
                """);
        String path = create(member, graph);
        for (int i = 0; i < 10; i++) send(member, path + "/stream", request("q" + i));
        var window = json.readTree(send(member, path + "/stream", request("history")).path("text").asText());
        assertEquals(8, window.size());
        assertEquals("q2", window.get(0).path("question").asText());
        send(member, path + "/stream", request("x".repeat(4100)));
        assertEquals("[]", send(member, path + "/stream", request("history")).path("text").asText());
    }
}
