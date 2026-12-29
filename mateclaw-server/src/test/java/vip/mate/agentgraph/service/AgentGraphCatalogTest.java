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
import org.springframework.web.servlet.mvc.method.annotation.RequestMappingHandlerMapping;
import reactor.core.publisher.Flux;
import vip.mate.MateClawApplication;
import vip.mate.agent.AgentService;
import vip.mate.agent.AgentService.StreamDelta;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agentgraph.dto.AgentGraphDtos.Metadata;
import vip.mate.agentgraph.dto.AgentGraphDtos.Version;
import vip.mate.agentgraph.engine.GraphExecution.Status;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.auth.model.UserEntity;
import vip.mate.auth.service.AuthService;
import vip.mate.trigger.dispatch.WorkflowCompletionEventBridge;
import vip.mate.workflow.compiler.WorkflowCompiler;
import vip.mate.workflow.runtime.WorkflowRunner;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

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
        "mateclaw.agent-graph.enabled=true",
        "mateclaw.agent-graph.chat-enabled=false",
        "mateclaw.agent-graph.preview.max-sessions=2",
        "mateclaw.agent-graph.open-api.enabled=false"
})
class AgentGraphCatalogTest {
    private static final String API = "/agent-graphs";
    private static final String SAMPLE = """
            {"version":1,"name":"shared","nodes":[{"type":"START","id":"start","x":5,"y":15},
            {"type":"AGENT","id":"review","agentId":"9007199254740993","config":{"input":"{{sys.query}}"}}],
            "edges":[{"source":"start","target":"review"}],"variables":[]}
            """;
    @Autowired
    private AgentGraphCatalog catalog;
    @Autowired
    private PreviewService previews;
    @MockitoSpyBean
    private WorkflowCompiler oldCompiler;
    @MockitoSpyBean
    private WorkflowRunner oldRunner;
    @MockitoSpyBean
    private WorkflowCompletionEventBridge oldCompletion;
    @MockitoSpyBean
    private AgentService agents;
    @Autowired
    private JdbcTemplate db;
    @Autowired
    private AuthService auth;
    @Autowired
    private ObjectMapper json;
    @Autowired
    private RequestMappingHandlerMapping requestMappingHandlerMapping;
    @LocalServerPort
    private int port;
    private RestClient admin;
    private RestClient member;
    private RestClient viewer;
    private RestClient other;
    private long actor;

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
            if (ws == 781) actor = user.getId();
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

    private JsonNode call(RestClient client, HttpMethod method, String path, String body) throws Exception {
        var req = client.method(method).uri(path);
        if (body != null) req.contentType(MediaType.APPLICATION_JSON).body(body);
        var result = json.readTree(req.retrieve().body(String.class));
        assertEquals(200, result.path("code").asInt(), result.path("msg").asText());
        return result.path("data");
    }

    private JsonNode get(RestClient client, String path) throws Exception {
        return call(client, HttpMethod.GET, path, null);
    }

    private JsonNode post(String path, String body) throws Exception {
        return call(admin, HttpMethod.POST, API + path, body);
    }

    private void denied(int expected, RestClient client, HttpMethod method, String path, String body) {
        var error = assertThrows(HttpClientErrorException.class, () -> call(client, method, API + path, body));
        assertEquals(expected, error.getStatusCode().value());
    }

    @Test
    void separatesLibrariesAndRejectsInvalidPreviews() throws Exception {
        db.update("insert into mate_workflow(id,workspace_id,name,draft_json,create_time,update_time) "
                + "values(7801,781,'shared','{}',current_timestamp,current_timestamp)");
        var imported = post("/import", SAMPLE);
        var id = imported.at("/graph/id");
        assertTrue(id.isTextual());
        String path = "/" + id.asText();
        assertEquals(json.readTree(SAMPLE), get(admin, API + path + "/export"));
        var old = get(admin, "/workflows");
        assertEquals(1, old.size());
        assertEquals("7801", old.get(0).path("id").asText());
        var graphs = get(admin, API + "?q=SHARED&status=draft&size=1");
        assertEquals(1, graphs.path("total").asInt());
        assertEquals(id, graphs.at("/items/0/id"));
        assertEquals(2, graphs.at("/items/0/nodeCount").asInt());
        assertEquals(0, get(admin, API + "?q=SHARED&page=2&size=1").path("items").size());
        assertTrue(requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(m -> m.getPatternValues().stream()).noneMatch(p -> p.startsWith("/api/v1/agent-graph-chats")));
        assertTrue(requestMappingHandlerMapping.getHandlerMethods().keySet().stream()
                .flatMap(m -> m.getPatternValues().stream()).noneMatch(p -> p.startsWith("/api/v1" + API)
                        && p.endsWith("/run")));
        denied(422, admin, HttpMethod.POST, path + "/preview", "{\"input\":\"demo\"}");
        denied(422, admin, HttpMethod.POST, path + "/publish", null);
        denied(409, admin, HttpMethod.POST, path + "/enable", null);
        call(admin, HttpMethod.PUT, API + path, "{\"name\":\"renamed\"}");
        post(path + "/archive", null);
        assertTrue(get(admin, API + path).at("/graph/archived").asBoolean());
        denied(409, admin, HttpMethod.PUT, path + "/draft", SAMPLE);
        post(path + "/unarchive", null);
        assertEquals("renamed", get(admin, API + path).at("/definition/name").asText());
        call(admin, HttpMethod.DELETE, API + path, null);
        denied(404, admin, HttpMethod.GET, path, null);
        assertEquals("{}", get(admin, "/workflows/7801").path("draftJson").asText());
    }

    @Test
    void deniesDraftAccessAndCrossWorkspaceMutations() throws Exception {
        String path = "/" + post("", "{\"name\":\"private\"}").at("/graph/id").asText();
        for (var client : List.of(viewer, member, other)) {
            int status = client == other ? 404 : 403;
            for (String suffix : List.of("", "/export", "/versions", "/versions/1")) {
                denied(status, client, HttpMethod.GET, path + suffix, null);
            }
            denied(status, client, HttpMethod.PUT, path, "{\"name\":\"no\"}");
            denied(status, client, HttpMethod.PUT, path + "/draft", SAMPLE);
            denied(status, client, HttpMethod.POST, path + "/validate", null);
            denied(status, client, HttpMethod.POST, path + "/publish", null);
            denied(status, client, HttpMethod.POST, path + "/preview", "{\"input\":\"demo\"}");
            denied(status, client, HttpMethod.GET, path + "/runs", null);
            denied(status, client, HttpMethod.POST, path + "/copy", "{\"name\":\"no\"}");
            denied(status, client, HttpMethod.POST, path + "/versions/1/restore", null);
            denied(status, client, HttpMethod.DELETE, path, null);
        }
        denied(403, member, HttpMethod.GET, "", null);
        denied(403, viewer, HttpMethod.GET, "/runnable", null);
        denied(403, other.mutate().defaultHeader("X-Workspace-Id", "781").build(), HttpMethod.GET, path, null);
        assertEquals("private", get(admin, API + path).at("/graph/name").asText());
    }

    private static final String APPROVAL = """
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

    private JsonNode awaitStatus(String runPath, String status) throws Exception {
        JsonNode result = null;
        for (int i = 0; i < 150; i++) {
            result = get(admin, API + runPath);
            if (!"RUNNING".equals(result.at("/run/status").asText())) break;
            Thread.sleep(40);
        }
        assertEquals(status, result.at("/run/status").asText(), result.toString());
        return result;
    }

    private String reply(JsonNode detail, String answer) {
        return "{\"waitId\":\"" + detail.path("waitId").asText() + "\",\"answer\":\"" + answer + "\"}";
    }

    @Test
    void waitingPreviewsConsumeSlotsUntilStoppedOrExpired() throws Exception {
        String path = "/" + post("/import", APPROVAL).at("/graph/id").asText();
        String preview = path + "/preview";
        String runs = path + "/runs/";
        String body = "{\"input\":\"x\"}";
        String first = runs + post(preview, body).at("/run/id").asText();
        String second = runs + post(preview, body).at("/run/id").asText();
        var waiting = awaitStatus(first, "WAITING_INPUT");
        awaitStatus(second, "WAITING_INPUT");
        denied(429, admin, HttpMethod.POST, preview, body);
        post(second + "/stop", null);
        previews.expireWaiting(System.nanoTime() + TimeUnit.HOURS.toNanos(1));
        assertFalse(awaitStatus(first, "TIMEOUT").get("controllable").asBoolean());
        denied(404, admin, HttpMethod.POST, first + "/resume", reply(waiting, "late"));
        String third = runs + post(preview, body).at("/run/id").asText();
        String fourth = runs + post(preview, body).at("/run/id").asText();
        denied(429, admin, HttpMethod.POST, preview, body);
        post(third + "/stop", null);
        post(fourth + "/stop", null);
    }

    @Test
    void frozenDraftSurvivesDisconnectAndMultipleWaitsWithoutCreatingConversations() throws Exception {
        String path = "/" + post("/import", APPROVAL).at("/graph/id").asText();
        denied(422, admin, HttpMethod.POST, path + "/preview", """
                {"input":"x","variables":{"sys.query":"forbidden"}}
                """);
        String runs = path + "/runs/";
        String first = runs + post(path + "/preview", """
                {"input":"x","variables":{"conversation.count":"7"}}
                """).at("/run/id").asText();
        String second = runs + post(path + "/preview", "{\"input\":\"y\"}").at("/run/id").asText();
        var waiting = awaitStatus(first, "WAITING_INPUT");
        assertTrue(waiting.at("/run/revision").isNull() || waiting.at("/run/revision").isMissingNode());
        assertEquals("8", waiting.at("/steps/1/changes/0/after").asText());
        assertEquals("1", awaitStatus(second, "WAITING_INPUT").at("/steps/1/changes/0/after").asText());
        for (var client : List.of(member, viewer, other)) {
            int status = client == other ? 404 : 403;
            denied(status, client, HttpMethod.GET, first, null);
            denied(status, client, HttpMethod.POST, first + "/stop", null);
            denied(status, client, HttpMethod.POST, first + "/resume", reply(waiting, "foo"));
        }
        call(admin, HttpMethod.PUT, API + path + "/draft", APPROVAL.replace("Original", "Edited").replace("{{ask.output}}", "new"));
        post(first + "/resume", reply(waiting, "Paris"));
        var approval = awaitStatus(first, "WAITING_APPROVAL");
        assertEquals("Paris?", approval.path("output").asText());
        denied(409, admin, HttpMethod.POST, first + "/resume", reply(waiting, "yes"));
        post(first + "/resume", reply(approval, "yes"));
        var complete = awaitStatus(first, "SUCCEEDED");
        assertEquals("Paris:8", complete.path("output").asText());
        assertTrue(complete.path("snapshot").toString().contains("Original"));
        assertFalse(complete.path("snapshot").toString().contains("Edited"));
        assertFalse(complete.path("steps").toString().contains("\"path\":\"fail\""));
        assertTrue(complete.path("steps").toString().contains("\"branch\":\"yes\""));
        post(second + "/stop", null);
        awaitStatus(second, "CANCELLED");
        assertEquals(1, get(admin, API + path + "/runs?source=PREVIEW&revision=0&status=SUCCEEDED&size=1")
                .path("total").asInt());
        assertEquals(0, get(admin, API + path + "/runs?from=2099-01-01T00:00:00").path("total").asInt());
        assertEquals(0, db.queryForObject("select count(*) from mate_agent_graph_conversation where graph_id=?",
                Integer.class, Long.valueOf(path.substring(1))));
        assertEquals(0, db.queryForObject("select count(*) from mate_agent_graph_turn where workspace_id=781", Integer.class));
        verifyNoInteractions(oldCompiler, oldRunner, oldCompletion);
    }

    @Test
    void failedPreviewKeepsChangesRedactsInputAndLocatesExactRevision() throws Exception {
        String data = APPROVAL.replace("approval demo", "preview failure")
                .replace("\"type\":\"INPUT\",\"value\":\"city?\"", "\"type\":\"CODE\",\"value\":\"#number + 1\"");
        String path = "/" + post("/import", data).at("/graph/id").asText();
        post(path + "/publish", null);
        String id = post(path + "/preview", "{\"input\":\"Bearer private-test-value\"}").at("/run/id").asText();
        var result = awaitStatus(path + "/runs/" + id, "FAILED");
        assertEquals("ask", result.at("/failure/nodeId").asText());
        assertEquals("expression", result.at("/failure/code").asText());
        assertEquals("FAILED", result.at("/steps/2/status").asText());
        assertEquals("1", result.at("/steps/1/changes/0/after").asText());
        assertEquals(1, result.at("/run/revision").asInt());
        assertFalse(result.toString().contains("private-test-value"));
        assertEquals(1, get(admin, API + path + "/runs?revision=1&status=FAILED").path("total").asInt());
        assertEquals(0, get(admin, API + path + "/runs?source=CHAT").path("total").asInt());
        assertEquals(0, db.queryForObject("""
                SELECT count(*) FROM mate_agent_graph_run_step WHERE run_id=?
                AND (input_json LIKE '%private-test-value%' OR output_json LIKE '%private-test-value%')
                """, Integer.class, Long.valueOf(id)));
    }

    @Test
    void externalEffectsRequireConfirmationAndToolArgumentsStayOutOfHistory() throws Exception {
        db.update("""
                INSERT INTO mate_agent(id,name,workspace_id,enabled,create_time,update_time)
                VALUES(96301,'preview agent',781,true,current_timestamp,current_timestamp)
                """);
        var definition = json.readTree("""
                {"version":1,"name":"agent test","nodes":[{"type":"START","id":"s"},
                {"type":"AGENT","id":"a","agentId":"96301","config":{"agentWorkspaceId":"781"}},
                {"type":"END","id":"e"}],"edges":[{"source":"s","target":"a"},{"source":"a","target":"e"}]}
                """);
        String path = "/" + post("", "{\"name\":\"external demo\"}").at("/graph/id").asText();
        String body = "{\"input\":\"task\",\"confirmed\":true,\"definition\":" + definition + "}";
        denied(409, admin, HttpMethod.POST, path + "/preview", body.replace("true", "false"));
        var started = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var slow = Flux.<StreamDelta>never().doOnSubscribe(s -> started.countDown()).doOnCancel(cancelled::countDown);
        var successful = Flux.just(StreamDelta.event("tool_call_started",
                Map.of("toolName", "lookup", "arguments", "hidden-argument")), StreamDelta.finalAnswer("answer", false));
        doReturn(slow, successful).when(agents).chatStructuredStream(eq(96301L), eq("task"),
                any(String.class), any(String.class), any(ChatOrigin.class));
        String run = path + "/runs/" + post(path + "/preview", body).at("/run/id").asText();
        assertTrue(started.await(8, TimeUnit.SECONDS));
        assertEquals("RUNNING", get(admin, API + run).at("/steps/1/status").asText());
        post(run + "/stop", null);
        assertTrue(cancelled.await(5, TimeUnit.SECONDS));
        assertEquals("CANCELLED", awaitStatus(run, "CANCELLED").at("/steps/1/status").asText());
        String otherRun = path + "/runs/" + post(path + "/preview", body).at("/run/id").asText();
        var result = awaitStatus(otherRun, "SUCCEEDED");
        assertEquals("lookup", result.at("/steps/1/tools/0").asText());
        assertFalse(result.toString().contains("hidden-argument"));
        assertEquals("answer", result.path("output").asText());
        assertEquals(0, get(admin, API + path).at("/definition/nodes").size());
    }

    @Test
    void environmentReferencesNeverReadSecretsOrAnotherWorkspace() throws Exception {
        long id = Long.parseLong(catalog.create(781, actor, new Metadata("environment", null)).graph().id());
        db.update("""
                INSERT INTO mate_agent_graph_environment
                    (id,workspace_id,name,value_type,sensitive_flag,plain_value,encrypted_value,created_by)
                VALUES (5001,781,'city','String',false,'local',null,?),
                       (5002,782,'remote','String',false,'other workspace',null,?),
                       (5003,781,'restricted','String',true,null,'enc:v1:opaque',?)
                """, actor, actor, actor);
        var data = json.readTree("""
                {"version":1,"nodes":[{"type":"START","id":"s"},{"type":"OUTPUT","id":"o","value":"{{env.city}}"},
                {"type":"END","id":"e"}],"edges":[{"source":"s","target":"o"},{"source":"o","target":"e"}]}
                """);
        assertTrue(catalog.saveDraft(781, id, data).diagnostics().isEmpty());
        assertEquals("local", catalog.preview(781, id, actor, "").completion().toCompletableFuture()
                .get(10, TimeUnit.SECONDS).output());
        for (String name : List.of("remote", "restricted")) {
            var draft = json.readTree(data.toString().replace("env.city", "env." + name + "?"));
            var issue = catalog.saveDraft(781, id, draft).diagnostics().getFirst();
            assertEquals("environment", issue.code());
            assertFalse(issue.toString().contains("opaque"));
            assertThrows(GraphFault.class, () -> catalog.snapshot(781, id, actor, "invalid"));
        }
    }

    @Test
    void snapshotsSerializeAndOnlyPublishedSummariesAreVisible() throws Exception {
        String publishable = """
                {"version":1,"name":"shared","nodes":[{"type":"START","id":"start"},
                {"type":"TEMPLATE","id":"review","value":"{{sys.query}}!"},{"type":"END","id":"end"}],
                "edges":[{"source":"start","target":"review"},{"source":"review","target":"end"}],"variables":[]}
                """;
        String path = "/" + post("", "{\"name\":\"snapshots\"}").at("/graph/id").asText();
        long id = Long.parseLong(path.substring(1));
        call(admin, HttpMethod.PUT, API + path + "/draft", publishable);
        assertTrue(post(path + "/validate", null).isEmpty());
        var preview = catalog.preview(781, id, actor, "ok").completion().toCompletableFuture().get(10, TimeUnit.SECONDS);
        assertEquals(Status.SUCCEEDED, preview.status());
        assertEquals("ok!", preview.output());
        var gate = new CountDownLatch(1);
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(() -> { gate.await(); return catalog.snapshot(781, id, actor, "first"); });
            var second = pool.submit(() -> { gate.await(); return catalog.snapshot(781, id, actor, "second"); });
            gate.countDown();
            assertEquals(Set.of(1, 2), Set.of(first.get(10, TimeUnit.SECONDS), second.get(10, TimeUnit.SECONDS)));
        }
        var versions = catalog.versions(781, id);
        assertEquals(List.of(2, 1), versions.stream().map(Version::revision).toList());
        assertEquals(Set.of("first", "second"), Set.of(versions.get(0).note(), versions.get(1).note()));
        post(path + "/enable", null);
        call(admin, HttpMethod.PUT, API + path + "/draft", publishable.replace("review", "changed"));
        var list = get(member, API + "/runnable?q=snapshots");
        assertEquals(1, list.path("total").asInt());
        assertEquals(3, list.at("/items/0").size());
        assertFalse(list.toString().contains("changed"));
        assertEquals("review", get(admin, API + path + "/versions/1").at("/nodes/1/id").asText());
        assertEquals(3, post(path + "/publish?note=third", null).asInt());
        post(path + "/versions/1/restore", null);
        assertEquals("review", get(admin, API + path).at("/definition/nodes/1/id").asText());
        assertEquals("changed", get(admin, API + path + "/versions/3").at("/nodes/1/id").asText());
        assertEquals(3, get(admin, API + path + "/versions").size());
        String parent = publishable.replace("\"TEMPLATE\"", "\"SUBFLOW\"")
                .replace("\"value\":\"{{sys.query}}!\"", "\"config\":{\"workflowId\":\"" + id + "\",\"revision\":\"1\"}");
        long local = Long.parseLong(catalog.create(781, actor, new Metadata("parent", null)).graph().id());
        assertTrue(catalog.saveDraft(781, local, json.readTree(parent)).diagnostics().isEmpty());
        long foreign = Long.parseLong(catalog.create(782, actor, new Metadata("foreign", null)).graph().id());
        assertEquals("revision", catalog.saveDraft(782, foreign, json.readTree(parent)).diagnostics().getFirst().code());
        var invalid = call(admin, HttpMethod.PUT, API + path + "/draft", SAMPLE);
        assertEquals("terminal", invalid.at("/diagnostics/0/code").asText());
        assertEquals("nodes", invalid.at("/diagnostics/0/field").asText());
        assertEquals(invalid.path("diagnostics"), post(path + "/validate", null));
        assertThrows(GraphFault.class, () -> catalog.preview(781, id, actor, "blocked"));
        assertThrows(GraphFault.class, () -> catalog.snapshot(781, id, actor, "blocked"));
        assertEquals(3, catalog.versions(781, id).size());
        verifyNoInteractions(oldCompiler, oldRunner, oldCompletion);
        db.update("insert into mate_agent_graph_api_key(id,workspace_id,name,key_hash,scopes,created_by) "
                + "values(901,781,'key',?,'chat',?)", "a".repeat(64), actor);
        db.update("insert into mate_agent_graph_api_binding(id,workspace_id,api_key_id,graph_id,scopes,created_by) "
                + "values(902,781,901,?,'chat',?)", id, actor);
        db.update("insert into mate_agent_graph_conversation(id,workspace_id,graph_id,revision_id,subject_key,status,created_by) "
                + "select 903,781,id,latest_revision_id,'member','ACTIVE',? from mate_agent_graph where id=?", actor, id);
        db.update("insert into mate_agent_graph_run(id,workspace_id,graph_id,revision_id,conversation_id,subject_key,"
                + "source_type,status,created_by) select 904,781,id,latest_revision_id,903,'member','CHAT','SUCCEEDED',? "
                + "from mate_agent_graph where id=?", actor, id);
        var exported = get(admin, API + path + "/export");
        assertEquals(json.readTree(SAMPLE.replace("shared", "snapshots")), exported);
        var copy = post(path + "/copy", "{\"name\":\"copy\"}");
        String copied = copy.at("/graph/id").asText();
        assertFalse(copy.at("/graph/enabled").asBoolean());
        assertEquals(0, get(admin, API + "/" + copied + "/versions").size());
        assertEquals("9007199254740993", copy.at("/definition/nodes/1/agentId").asText());
        for (String table : List.of("api_binding", "conversation", "run")) {
            assertEquals(0, db.queryForObject("select count(*) from mate_agent_graph_" + table
                    + " where workspace_id=781 and graph_id=?", Integer.class, Long.parseLong(copied)));
        }
        post(path + "/disable", null);
        assertEquals(0, get(member, API + "/runnable?q=snapshots").path("total").asInt());
    }

    @Test
    void publishingRequiresLocalAgentBindingAndRechecksTheExactId() throws Exception {
        db.update("""
                INSERT INTO mate_agent(id,name,workspace_id,enabled,create_time,update_time)
                VALUES(92001,'reviewer',781,true,current_timestamp,current_timestamp),
                      (92002,'reviewer',782,true,current_timestamp,current_timestamp)
                """);
        String source = """
                {"version":1,"name":"review process","nodes":[{"type":"START","id":"s"},
                {"type":"AGENT","id":"review","agentId":"92001","config":{"agentWorkspaceId":"781"}},
                {"type":"END","id":"e"}],"edges":[{"source":"s","target":"review"},{"source":"review","target":"e"}]}
                """;
        String path = "/" + post("/import", source).at("/graph/id").asText();
        assertEquals("binding", post(path + "/validate", null).at("/0/code").asText());
        denied(422, admin, HttpMethod.POST, path + "/publish", null);
        call(admin, HttpMethod.PUT, API + path + "/draft", source.replace("92001", "92002"));
        denied(422, admin, HttpMethod.POST, path + "/publish", null);
        call(admin, HttpMethod.PUT, API + path + "/draft", source);
        db.update("UPDATE mate_agent SET name='renamed reviewer' WHERE id=92001");
        assertEquals(1, post(path + "/publish", null).asInt());
        db.update("UPDATE mate_agent SET enabled=false WHERE id=92001");
        denied(422, admin, HttpMethod.POST, path + "/publish", null);
        db.update("UPDATE mate_agent SET enabled=true, deleted=1 WHERE id=92001");
        denied(422, admin, HttpMethod.POST, path + "/publish", null);
        assertEquals(1, get(admin, API + path + "/versions").size());
        denied(403, member, HttpMethod.GET, "/resources", null);
        assertTrue(get(admin, API + "/resources").has("tools"));
    }

    @Test
    void preservesEditorFieldsButNeverTrustsAnImportedBinding() throws Exception {
        var source = json.readTree(SAMPLE.replace("shared", "editorBinding").replace("\"input\":", """
                "agentWorkspaceId":"781","timeoutSeconds":"60","onError":"stop","input":""")
                .replace("\"type\":\"AGENT\"", "\"type\":\"AGENT\",\"description\":\"review task\""));
        var imported = post("/import", source.toString());
        String path = "/" + imported.at("/graph/id").asText();
        assertTrue(imported.at("/definition/nodes/1/config/agentWorkspaceId").isMissingNode());
        assertEquals("60", imported.at("/definition/nodes/1/config/timeoutSeconds").asText());
        call(admin, HttpMethod.PUT, API + path + "/draft", source.toString());
        assertEquals(source, get(admin, API + path + "/export"));
        denied(422, admin, HttpMethod.PUT, path + "/draft", source.toString().replace("\"60\"", "\"0\""));
        assertEquals(source, get(admin, API + path).path("definition"));
    }

    @Test
    void rejectsCredentialFieldsAndNonPortableResources() {
        denied(422, admin, HttpMethod.POST, "/import", SAMPLE.replace("\"input\"", "\"needsCredential\""));
        for (String bad : List.of("\"bearer\":\"credential\"", "\"headers\":{\"Authorization\":\"credential\"}",
                "\"input\":\"Bearer credential\"", "\"apiKey\":\"credential\"")) {
            String payload = SAMPLE.replace("\"input\":\"{{sys.query}}\"", bad);
            var error = assertThrows(HttpClientErrorException.class, () -> post("/import", payload));
            assertEquals(422, error.getStatusCode().value());
            assertTrue(error.getResponseBodyAsString().contains("review"));
            assertFalse(error.getResponseBodyAsString().contains("credential"));
        }
        denied(422, admin, HttpMethod.POST, "/import", SAMPLE.replace("\"9007199254740993\"", "9007199254740993"));
        denied(422, admin, HttpMethod.POST, "/import", "{\"steps\":[]}");
    }
}
