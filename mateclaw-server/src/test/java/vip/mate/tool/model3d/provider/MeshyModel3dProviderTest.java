package vip.mate.tool.model3d.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.task.AsyncTaskService.TaskPollResult;
import vip.mate.tool.model3d.Model3dCapability;
import vip.mate.tool.model3d.Model3dGenerationRequest;
import vip.mate.tool.model3d.Model3dSubmitResult;

import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * Drives {@link MeshyModel3dProvider} against a local stand-in for the Meshy
 * API v2: which endpoint and body each request shape produces, how tasks are
 * read on the Tasks route, and how failures are reported. No request
 * leaves the machine and no Meshy credits are spent.
 */
@Tag("media-gen")
class MeshyModel3dProviderTest {

    private static final String API_KEY = "msy_test_key";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final SystemSettingsDTO config = new SystemSettingsDTO();

    private HttpServer server;
    private MeshyModel3dProvider provider;

    /** Requests the stub received, in order. */
    private final List<Recorded> requests = new ArrayList<>();
    /** Scripted responses per "METHOD path", consumed in order; the last one repeats. */
    private final Map<String, Deque<Stub>> stubs = new ConcurrentHashMap<>();

    private record Recorded(String method, String path, String authorization, JsonNode body) {}

    private record Stub(int status, String body) {}

    @BeforeEach
    void setUp() throws IOException {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String raw = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String method = exchange.getRequestMethod();
            String path = exchange.getRequestURI().getPath();
            synchronized (requests) {
                requests.add(new Recorded(method, path,
                        exchange.getRequestHeaders().getFirst("Authorization"),
                        raw.isBlank() ? null : objectMapper.readTree(raw)));
            }
            Deque<Stub> queue = stubs.get(method + " " + path);
            Stub stub = queue == null || queue.isEmpty()
                    ? new Stub(404, "{\"message\":\"no stub\"}")
                    : (queue.size() > 1 ? queue.poll() : queue.peek());
            byte[] bytes = stub.body().getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().add("Content-Type", "application/json");
            exchange.sendResponseHeaders(stub.status(), bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();

        ModelProviderEntity entity = new ModelProviderEntity();
        entity.setProviderId("meshy");
        entity.setApiKey(API_KEY);
        entity.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/");
        ModelProviderService providerService = mock(ModelProviderService.class);
        when(providerService.isProviderConfigured("meshy")).thenReturn(true);
        when(providerService.getProviderConfig("meshy")).thenReturn(entity);
        provider = new MeshyModel3dProvider(objectMapper, providerService);
    }

    @AfterEach
    void tearDown() {
        server.stop(0);
    }

    private void stub(String method, String path, int status, String body) {
        stubs.computeIfAbsent(method + " " + path, k -> new ArrayDeque<>()).add(new Stub(status, body));
    }

    private List<Recorded> posts(String path) {
        synchronized (requests) {
            return requests.stream()
                    .filter(r -> "POST".equals(r.method()) && path.equals(r.path()))
                    .toList();
        }
    }

    private JsonNode resultJson(TaskPollResult result) throws IOException {
        return objectMapper.readTree(result.resultJson());
    }

    @Test
    @DisplayName("Catalog: three modes, glb only, meshy-7.1 default, ranked after Hunyuan 3D")
    void capabilities() {
        assertEquals("meshy", provider.id());
        assertTrue(provider.autoDetectOrder() > 100, "auto-detect must keep preferring hunyuan-3d (100)");
        assertEquals(3, provider.capabilities().size());
        assertTrue(provider.capabilities().contains(Model3dCapability.MULTI_VIEW_TO_3D));
        assertEquals(List.of("glb"), provider.detailedCapabilities().getSupportedFormats());
        assertEquals("meshy-7.1", provider.detailedCapabilities().getDefaultModel());
        assertEquals(List.of("meshy-7.1", "meshy-6", "meshy-6-lite"),
                provider.detailedCapabilities().getModels());
        assertTrue(provider.isAvailable(config));
    }

    @Test
    @DisplayName("isAvailable: false without a configured provider row")
    void unavailableWithoutCredentials() {
        ModelProviderService unconfigured = mock(ModelProviderService.class);
        when(unconfigured.isProviderConfigured("meshy")).thenReturn(false);
        MeshyModel3dProvider bare = new MeshyModel3dProvider(objectMapper, unconfigured);

        assertFalse(bare.isAvailable(config));
        Model3dSubmitResult result = bare.submit(
                Model3dGenerationRequest.builder().prompt("a chair").build(), config);
        assertFalse(result.isAccepted());
        assertNotNull(bare.checkStatus("abc", config).errorMessage());
    }

    @Test
    @DisplayName("resolveModel: Meshy ids pass through, foreign or blank ids fall back to the default")
    void resolveModel() {
        assertEquals("meshy-6-lite", MeshyModel3dProvider.resolveModel("meshy-6-lite"));
        assertEquals("meshy-6", MeshyModel3dProvider.resolveModel(" Meshy-6 "));
        assertEquals("meshy-7.1", MeshyModel3dProvider.resolveModel("HY-3D-3.1"));
        assertEquals("meshy-7.1", MeshyModel3dProvider.resolveModel(null));
        assertEquals("meshy-7.1", MeshyModel3dProvider.resolveModel(""));
    }

    @Test
    @DisplayName("normalizeBaseUrl: default, trailing slash and /openapi suffix")
    void normalizeBaseUrl() {
        assertEquals("https://api.meshy.ai", MeshyModel3dProvider.normalizeBaseUrl(null));
        assertEquals("https://api.meshy.ai", MeshyModel3dProvider.normalizeBaseUrl("  "));
        assertEquals("https://api.meshy.ai", MeshyModel3dProvider.normalizeBaseUrl("https://api.meshy.ai/"));
        assertEquals("https://proxy.example", MeshyModel3dProvider.normalizeBaseUrl("https://proxy.example/openapi/"));
    }

    private static String created(String id) {
        return "{\"id\":\"" + id + "\",\"status\":\"PENDING\",\"progress\":0,\"output\":null}";
    }

    private static String succeeded(String glb) {
        return "{\"status\":\"SUCCEEDED\",\"progress\":100,\"consumed_credits\":30,"
                + "\"output\":{\"model_urls\":{\"glb\":\"" + glb + "\"}}}";
    }

    @Test
    @DisplayName("Text to 3D: one textured v2 call, no preview/refine, read on the Tasks route")
    void textFlow_oneCall() throws IOException {
        stub("POST", "/openapi/v2/text-to-3d", 202,
                "{\"id\":\"t-1\",\"result\":\"t-1\",\"status\":\"PENDING\",\"progress\":0}");
        stub("GET", "/openapi/v2/tasks/t-1", 200, "{\"status\":\"PENDING\",\"progress\":0}");
        stub("GET", "/openapi/v2/tasks/t-1", 200, "{\"status\":\"IN_PROGRESS\",\"progress\":60}");
        stub("GET", "/openapi/v2/tasks/t-1", 200, succeeded("https://cdn.example/t.glb"));

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .prompt("  a wooden chair ").model("meshy-6-lite").enablePbr(true).build(), config);

        assertTrue(submitted.isAccepted(), submitted.getErrorMessage());
        assertEquals("t-1", submitted.getProviderTaskId());
        assertEquals("meshy", submitted.getProviderName());
        List<Recorded> creates = posts("/openapi/v2/text-to-3d");
        assertEquals(1, creates.size());
        Recorded create = creates.get(0);
        assertEquals("Bearer " + API_KEY, create.authorization());
        JsonNode body = create.body();
        assertFalse(body.has("mode"), "preview/refine is retired");
        assertEquals("a wooden chair", body.path("prompt").asText());
        assertEquals("meshy-6-lite", body.path("ai_model").asText());
        assertTrue(body.path("should_texture").asBoolean());
        assertEquals("meshy-7", body.path("texture_model").asText());
        assertTrue(body.path("enable_pbr").asBoolean());
        assertEquals("glb", body.path("target_formats").get(0).asText());

        assertEquals("pending", provider.checkStatus("t-1", config).state());
        TaskPollResult running = provider.checkStatus("t-1", config);
        assertEquals("running", running.state());
        assertEquals(60, running.progress());
        TaskPollResult done = provider.checkStatus("t-1", config);
        assertTrue(done.succeeded());
        assertEquals("https://cdn.example/t.glb", resultJson(done).path("modelUrl").asText());
        assertEquals("glb", resultJson(done).path("format").asText());
        assertEquals(1, posts("/openapi/v2/text-to-3d").size(), "one create per generation");
    }

    @Test
    @DisplayName("Text to 3D with enableTexture=false: should_texture=false, no texture_model or enable_pbr")
    void textFlow_untextured() {
        stub("POST", "/openapi/v2/text-to-3d", 202, created("t-2"));

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .prompt("a gear").enableTexture(false).enablePbr(true).build(), config);

        assertEquals("t-2", submitted.getProviderTaskId());
        JsonNode body = posts("/openapi/v2/text-to-3d").get(0).body();
        assertFalse(body.path("should_texture").asBoolean());
        assertFalse(body.has("texture_model"));
        assertFalse(body.has("enable_pbr"));
        assertEquals("meshy-7.1", body.path("ai_model").asText());
    }

    @Test
    @DisplayName("Text to 3D: a create response with only the legacy `result` id is still accepted")
    void textFlow_legacyResultId() {
        stub("POST", "/openapi/v2/text-to-3d", 202, "{\"result\":\"t-3\"}");

        Model3dSubmitResult submitted = provider.submit(
                Model3dGenerationRequest.builder().prompt("a lamp").build(), config);

        assertEquals("t-3", submitted.getProviderTaskId());
    }

    @Test
    @DisplayName("Image to 3D: one textured task on /openapi/v2/image-to-3d")
    void imageFlow() throws IOException {
        stub("POST", "/openapi/v2/image-to-3d", 202, created("img-1"));
        stub("GET", "/openapi/v2/tasks/img-1", 200, "{\"status\":\"IN_PROGRESS\",\"progress\":42}");
        stub("GET", "/openapi/v2/tasks/img-1", 200, succeeded("https://cdn.example/img.glb"));

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .prompt("ignored when an image is given")
                .imageUrl("https://example.com/cat.png").enablePbr(true).build(), config);

        assertEquals("img-1", submitted.getProviderTaskId());
        JsonNode body = posts("/openapi/v2/image-to-3d").get(0).body();
        assertEquals("https://example.com/cat.png", body.path("image_url").asText());
        assertTrue(body.path("should_texture").asBoolean());
        assertEquals("meshy-7", body.path("texture_model").asText());
        assertTrue(body.path("enable_pbr").asBoolean());
        assertFalse(body.has("prompt"));
        assertEquals(42, provider.checkStatus("img-1", config).progress());
        TaskPollResult done = provider.checkStatus("img-1", config);
        assertEquals("https://cdn.example/img.glb", resultJson(done).path("modelUrl").asText());
    }

    @Test
    @DisplayName("Image to 3D with enableTexture=false: no texture_model, no enable_pbr")
    void imageFlow_untexturedDropsPbr() {
        stub("POST", "/openapi/v2/image-to-3d", 202, created("img-2"));

        provider.submit(Model3dGenerationRequest.builder()
                .imageUrl("https://example.com/cat.png")
                .enableTexture(false).enablePbr(true).build(), config);

        JsonNode body = posts("/openapi/v2/image-to-3d").get(0).body();
        assertFalse(body.path("should_texture").asBoolean());
        assertFalse(body.has("texture_model"));
        assertFalse(body.has("enable_pbr"));
    }

    @Test
    @DisplayName("Multi-view: primary image first, duplicates dropped, capped at four, v2 multi-image endpoint")
    void multiViewFlow() throws IOException {
        stub("POST", "/openapi/v2/multi-image-to-3d", 202, created("multi-1"));
        stub("GET", "/openapi/v2/tasks/multi-1", 200, succeeded("https://cdn.example/multi.glb"));

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .imageUrl("https://example.com/front.png")
                .imageUrls(List.of("https://example.com/front.png", "https://example.com/back.png",
                        " ", "https://example.com/left.png", "https://example.com/right.png",
                        "https://example.com/top.png"))
                .build(), config);

        assertEquals("multi-1", submitted.getProviderTaskId());
        JsonNode body = posts("/openapi/v2/multi-image-to-3d").get(0).body();
        JsonNode urls = body.path("image_urls");
        assertEquals(4, urls.size());
        assertEquals("https://example.com/front.png", urls.get(0).asText());
        assertEquals("https://example.com/back.png", urls.get(1).asText());
        assertEquals("https://example.com/right.png", urls.get(3).asText());
        assertEquals("meshy-7", body.path("texture_model").asText());
        TaskPollResult done = provider.checkStatus("multi-1", config);
        assertEquals("https://cdn.example/multi.glb", resultJson(done).path("modelUrl").asText());
    }

    @Test
    @DisplayName("Submit: an 801-character prompt is rejected locally, nothing is sent")
    void submit_promptTooLong() {
        Model3dSubmitResult result = provider.submit(
                Model3dGenerationRequest.builder().prompt("x".repeat(801)).build(), config);

        assertFalse(result.isAccepted());
        assertTrue(result.getErrorMessage().contains("800"));
        synchronized (requests) {
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    @DisplayName("Submit: neither prompt nor image is rejected locally")
    void submit_missingInput() {
        assertFalse(provider.submit(Model3dGenerationRequest.builder().build(), config).isAccepted());
        synchronized (requests) {
            assertTrue(requests.isEmpty());
        }
    }

    @Test
    @DisplayName("Submit: a v2 error reports its code and Meshy's message; a response without a task id fails")
    void submit_httpErrors() {
        stub("POST", "/openapi/v2/text-to-3d", 401,
                "{\"type\":\"authentication_error\",\"code\":\"api_key_invalid\",\"message\":\"Invalid API key\",\"doc_url\":null}");
        stub("POST", "/openapi/v2/text-to-3d", 202, "{}");

        Model3dSubmitResult unauthorized = provider.submit(
                Model3dGenerationRequest.builder().prompt("a chair").build(), config);
        assertFalse(unauthorized.isAccepted());
        assertTrue(unauthorized.getErrorMessage().contains("401"));
        assertTrue(unauthorized.getErrorMessage().contains("api_key_invalid"));
        assertTrue(unauthorized.getErrorMessage().contains("Invalid API key"));

        assertFalse(provider.submit(
                Model3dGenerationRequest.builder().prompt("a chair").build(), config).isAccepted());
    }

    @Test
    @DisplayName("Errors branch on the v2 code: 429 queue vs rate, 403 moderation only for moderation_blocked*")
    void httpErrorsBranchOnCode() {
        String queued = MeshyModel3dProvider.describeHttpError(429, "pending_task_limit_reached", "Too many");
        assertTrue(queued.contains("等已有任务完成"), queued);
        assertFalse(queued.contains("稍后重试"), queued);
        assertTrue(MeshyModel3dProvider.describeHttpError(429, "rate_limit_exceeded", "x").contains("稍后重试"));

        String moderated = MeshyModel3dProvider.describeHttpError(403, "moderation_blocked_nsfw", "blocked");
        assertTrue(moderated.contains("内容审核"), moderated);
        String ip = MeshyModel3dProvider.describeHttpError(403, "ip_not_authorized", "1.2.3.4 not allowed");
        assertTrue(ip.contains("白名单"), ip);
        assertTrue(ip.contains("1.2.3.4 not allowed"), ip);
        assertFalse(ip.contains("内容审核"), ip);
        assertFalse(MeshyModel3dProvider.describeHttpError(403, "access_denied", "x").contains("内容审核"));
        // Moderation can also come back as 400.
        assertTrue(MeshyModel3dProvider.describeHttpError(400, "moderation_blocked", "x").contains("内容审核"));

        assertTrue(MeshyModel3dProvider.describeHttpError(402, "insufficient_credits", "x").contains("积分不足"));
        assertTrue(MeshyModel3dProvider.describeHttpError(402, "credit_limit_reached", "x").contains("积分上限"));
    }

    @Test
    @DisplayName("Poll: FAILED carries task_error type and message, and says when a retry helps; CANCELED is terminal")
    void poll_taskFailure() {
        stub("GET", "/openapi/v2/tasks/img-f", 200,
                "{\"status\":\"FAILED\",\"task_error\":{\"type\":\"invalid_input\",\"code\":null,\"message\":\"image has no object\"}}");
        stub("GET", "/openapi/v2/tasks/img-s", 200,
                "{\"status\":\"FAILED\",\"task_error\":{\"type\":\"service_unavailable\",\"code\":null,\"message\":\"busy\"}}");
        stub("GET", "/openapi/v2/tasks/img-c", 200, "{\"status\":\"CANCELED\",\"task_error\":null}");

        TaskPollResult failed = provider.checkStatus("img-f", config);
        assertEquals("failed", failed.state());
        assertTrue(failed.errorMessage().contains("image has no object"));
        assertTrue(failed.errorMessage().contains("修改 prompt 或参考图"));
        assertTrue(provider.checkStatus("img-s", config).errorMessage().contains("可以直接重试"));
        assertEquals("failed", provider.checkStatus("img-c", config).state());
    }

    @Test
    @DisplayName("Poll: only 429 / 5xx / unparseable bodies are retried (null); 400 / 401 / 404 end the job at once")
    void poll_httpFailures() {
        stub("GET", "/openapi/v2/tasks/busy", 429,
                "{\"type\":\"rate_limited\",\"code\":\"rate_limit_exceeded\",\"message\":\"slow down\"}");
        stub("GET", "/openapi/v2/tasks/down", 503, "<html>bad gateway</html>");
        stub("GET", "/openapi/v2/tasks/garbage", 200, "not json");
        stub("GET", "/openapi/v2/tasks/denied", 401,
                "{\"type\":\"authentication_error\",\"code\":\"api_key_invalid\",\"message\":\"Invalid API key\"}");
        stub("GET", "/openapi/v2/tasks/bad-id", 400,
                "{\"type\":\"invalid_input\",\"code\":\"request_invalid\",\"message\":\"Invalid ID\"}");

        assertNull(provider.checkStatus("busy", config));
        assertNull(provider.checkStatus("down", config));
        assertNull(provider.checkStatus("garbage", config));
        assertEquals("failed", provider.checkStatus("denied", config).state());
        TaskPollResult badId = provider.checkStatus("bad-id", config);
        assertEquals("failed", badId.state());
        assertTrue(badId.errorMessage().contains("request_invalid"), badId.errorMessage());
        assertTrue(badId.errorMessage().contains("bad-id"), badId.errorMessage());
        assertEquals("failed", provider.checkStatus("unknown", config).state());
    }

    @Test
    @DisplayName("Poll: SUCCEEDED without output.model_urls.glb is a failure, not an empty success")
    void poll_successWithoutGlb() {
        stub("GET", "/openapi/v2/tasks/img-n", 200,
                "{\"status\":\"SUCCEEDED\",\"output\":{\"model_urls\":{\"fbx\":\"https://cdn.example/a.fbx\"}}}");
        // A v1-shaped body (model_urls at the top level) is not read either.
        stub("GET", "/openapi/v2/tasks/img-v1", 200,
                "{\"status\":\"SUCCEEDED\",\"model_urls\":{\"glb\":\"https://cdn.example/a.glb\"}}");

        assertEquals("failed", provider.checkStatus("img-n", config).state());
        assertEquals("failed", provider.checkStatus("img-v1", config).state());
    }
}
