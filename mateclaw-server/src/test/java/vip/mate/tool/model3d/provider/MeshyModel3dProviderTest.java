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
 * API: which endpoint and body each request shape produces, how the two-task
 * text flow is stitched together, and how failures are reported. No request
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
        assertNotNull(bare.checkStatus("text:abc", config).errorMessage());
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

    @Test
    @DisplayName("Text to 3D: preview, then refine with PBR, one task id, progress never moves back")
    void textFlow_previewThenRefine() throws IOException {
        stub("POST", "/openapi/v2/text-to-3d", 202, "{\"result\":\"prev-1\"}");
        stub("POST", "/openapi/v2/text-to-3d", 202, "{\"result\":\"ref-1\"}");
        stub("GET", "/openapi/v2/text-to-3d/prev-1", 200, "{\"status\":\"PENDING\",\"progress\":0}");
        stub("GET", "/openapi/v2/text-to-3d/prev-1", 200, "{\"status\":\"IN_PROGRESS\",\"progress\":60}");
        stub("GET", "/openapi/v2/text-to-3d/prev-1", 200,
                "{\"status\":\"SUCCEEDED\",\"progress\":100,\"model_urls\":{\"glb\":\"https://cdn.example/preview.glb\"}}");
        stub("GET", "/openapi/v2/text-to-3d/ref-1", 200, "{\"status\":\"IN_PROGRESS\",\"progress\":40}");
        stub("GET", "/openapi/v2/text-to-3d/ref-1", 200,
                "{\"status\":\"SUCCEEDED\",\"progress\":100,\"model_urls\":{\"glb\":\"https://cdn.example/refined.glb\"}}");

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .prompt("  a wooden chair ").model("meshy-6-lite").enablePbr(true).build(), config);

        assertTrue(submitted.isAccepted(), submitted.getErrorMessage());
        assertEquals("text:prev-1", submitted.getProviderTaskId());
        assertEquals("meshy", submitted.getProviderName());
        Recorded preview = posts("/openapi/v2/text-to-3d").get(0);
        assertEquals("Bearer " + API_KEY, preview.authorization());
        assertEquals("preview", preview.body().path("mode").asText());
        assertEquals("a wooden chair", preview.body().path("prompt").asText());
        assertEquals("meshy-6-lite", preview.body().path("ai_model").asText());
        assertEquals("glb", preview.body().path("target_formats").get(0).asText());

        String id = submitted.getProviderTaskId();
        TaskPollResult pending = provider.checkStatus(id, config);
        assertEquals("pending", pending.state());
        TaskPollResult previewRunning = provider.checkStatus(id, config);
        assertEquals("running", previewRunning.state());
        assertEquals(30, previewRunning.progress());

        // Preview done: the refine task is created and the job keeps running.
        TaskPollResult handoff = provider.checkStatus(id, config);
        assertEquals("running", handoff.state());
        assertEquals(50, handoff.progress());
        List<Recorded> creates = posts("/openapi/v2/text-to-3d");
        assertEquals(2, creates.size());
        assertEquals("refine", creates.get(1).body().path("mode").asText());
        assertEquals("prev-1", creates.get(1).body().path("preview_task_id").asText());
        assertTrue(creates.get(1).body().path("enable_pbr").asBoolean());

        TaskPollResult refineRunning = provider.checkStatus(id, config);
        assertEquals(70, refineRunning.progress());

        TaskPollResult done = provider.checkStatus(id, config);
        assertTrue(done.succeeded());
        assertEquals("https://cdn.example/refined.glb", resultJson(done).path("modelUrl").asText());
        assertEquals("glb", resultJson(done).path("format").asText());
        assertEquals(2, posts("/openapi/v2/text-to-3d").size(), "refine must be submitted exactly once");
    }

    @Test
    @DisplayName("Text to 3D with enableTexture=false: preview mesh is the result, no refine is billed")
    void textFlow_untextured() throws IOException {
        stub("POST", "/openapi/v2/text-to-3d", 202, "{\"result\":\"prev-2\"}");
        stub("GET", "/openapi/v2/text-to-3d/prev-2", 200,
                "{\"status\":\"SUCCEEDED\",\"progress\":100,\"model_urls\":{\"glb\":\"https://cdn.example/white.glb\"}}");

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .prompt("a gear").enableTexture(false).build(), config);
        TaskPollResult done = provider.checkStatus(submitted.getProviderTaskId(), config);

        assertTrue(done.succeeded());
        assertEquals("https://cdn.example/white.glb", resultJson(done).path("modelUrl").asText());
        assertEquals(1, posts("/openapi/v2/text-to-3d").size());
        assertEquals("meshy-7.1", posts("/openapi/v2/text-to-3d").get(0).body().path("ai_model").asText());
    }

    @Test
    @DisplayName("Text to 3D for a job this process does not track: deliver the preview, never re-submit a refine")
    void textFlow_untrackedPreview() throws IOException {
        stub("GET", "/openapi/v2/text-to-3d/prev-old", 200,
                "{\"status\":\"SUCCEEDED\",\"model_urls\":{\"glb\":\"https://cdn.example/old.glb\"}}");

        TaskPollResult done = provider.checkStatus("text:prev-old", config);

        assertTrue(done.succeeded());
        assertEquals("https://cdn.example/old.glb", resultJson(done).path("modelUrl").asText());
        assertTrue(posts("/openapi/v2/text-to-3d").isEmpty());
    }

    @Test
    @DisplayName("Refine rejected after a paid preview: the error keeps the preview task id")
    void textFlow_refineRejected() {
        stub("POST", "/openapi/v2/text-to-3d", 202, "{\"result\":\"prev-3\"}");
        stub("POST", "/openapi/v2/text-to-3d", 402, "{\"message\":\"Insufficient funds\"}");
        stub("GET", "/openapi/v2/text-to-3d/prev-3", 200,
                "{\"status\":\"SUCCEEDED\",\"model_urls\":{\"glb\":\"https://cdn.example/p.glb\"}}");

        Model3dSubmitResult submitted = provider.submit(
                Model3dGenerationRequest.builder().prompt("a lamp").build(), config);
        TaskPollResult failed = provider.checkStatus(submitted.getProviderTaskId(), config);

        assertEquals("failed", failed.state());
        assertTrue(failed.errorMessage().contains("402"), failed.errorMessage());
        assertTrue(failed.errorMessage().contains("Insufficient funds"), failed.errorMessage());
        assertTrue(failed.errorMessage().contains("prev-3"), failed.errorMessage());
    }

    @Test
    @DisplayName("Refine task fails: the error carries Meshy's reason and the preview task id")
    void textFlow_refineFails() {
        stub("POST", "/openapi/v2/text-to-3d", 202, "{\"result\":\"prev-4\"}");
        stub("POST", "/openapi/v2/text-to-3d", 202, "{\"result\":\"ref-4\"}");
        stub("GET", "/openapi/v2/text-to-3d/prev-4", 200,
                "{\"status\":\"SUCCEEDED\",\"model_urls\":{\"glb\":\"https://cdn.example/p.glb\"}}");
        stub("GET", "/openapi/v2/text-to-3d/ref-4", 200,
                "{\"status\":\"FAILED\",\"task_error\":{\"message\":\"texture worker crashed\"}}");

        Model3dSubmitResult submitted = provider.submit(
                Model3dGenerationRequest.builder().prompt("a lamp").build(), config);
        assertEquals("running", provider.checkStatus(submitted.getProviderTaskId(), config).state());
        TaskPollResult failed = provider.checkStatus(submitted.getProviderTaskId(), config);

        assertEquals("failed", failed.state());
        assertTrue(failed.errorMessage().contains("texture worker crashed"), failed.errorMessage());
        assertTrue(failed.errorMessage().contains("prev-4"), failed.errorMessage());
    }

    @Test
    @DisplayName("Image to 3D: one textured task on /openapi/v1/image-to-3d")
    void imageFlow() throws IOException {
        stub("POST", "/openapi/v1/image-to-3d", 202, "{\"result\":\"img-1\"}");
        stub("GET", "/openapi/v1/image-to-3d/img-1", 200, "{\"status\":\"IN_PROGRESS\",\"progress\":42}");
        stub("GET", "/openapi/v1/image-to-3d/img-1", 200,
                "{\"status\":\"SUCCEEDED\",\"model_urls\":{\"glb\":\"https://cdn.example/img.glb\"}}");

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .prompt("ignored when an image is given")
                .imageUrl("https://example.com/cat.png").enablePbr(true).build(), config);

        assertEquals("image:img-1", submitted.getProviderTaskId());
        JsonNode body = posts("/openapi/v1/image-to-3d").get(0).body();
        assertEquals("https://example.com/cat.png", body.path("image_url").asText());
        assertTrue(body.path("should_texture").asBoolean());
        assertTrue(body.path("enable_pbr").asBoolean());
        assertFalse(body.has("prompt"));
        assertEquals(42, provider.checkStatus("image:img-1", config).progress());
        TaskPollResult done = provider.checkStatus("image:img-1", config);
        assertEquals("https://cdn.example/img.glb", resultJson(done).path("modelUrl").asText());
    }

    @Test
    @DisplayName("Image to 3D with enableTexture=false: enable_pbr is forced off")
    void imageFlow_untexturedDropsPbr() {
        stub("POST", "/openapi/v1/image-to-3d", 202, "{\"result\":\"img-2\"}");

        provider.submit(Model3dGenerationRequest.builder()
                .imageUrl("https://example.com/cat.png")
                .enableTexture(false).enablePbr(true).build(), config);

        JsonNode body = posts("/openapi/v1/image-to-3d").get(0).body();
        assertFalse(body.path("should_texture").asBoolean());
        assertFalse(body.path("enable_pbr").asBoolean());
    }

    @Test
    @DisplayName("Multi-view: primary image first, duplicates dropped, capped at four, multi-image endpoint")
    void multiViewFlow() throws IOException {
        stub("POST", "/openapi/v1/multi-image-to-3d", 202, "{\"result\":\"multi-1\"}");
        stub("GET", "/openapi/v1/multi-image-to-3d/multi-1", 200,
                "{\"status\":\"SUCCEEDED\",\"model_urls\":{\"glb\":\"https://cdn.example/multi.glb\"}}");

        Model3dSubmitResult submitted = provider.submit(Model3dGenerationRequest.builder()
                .imageUrl("https://example.com/front.png")
                .imageUrls(List.of("https://example.com/front.png", "https://example.com/back.png",
                        " ", "https://example.com/left.png", "https://example.com/right.png",
                        "https://example.com/top.png"))
                .build(), config);

        assertEquals("multi:multi-1", submitted.getProviderTaskId());
        JsonNode urls = posts("/openapi/v1/multi-image-to-3d").get(0).body().path("image_urls");
        assertEquals(4, urls.size());
        assertEquals("https://example.com/front.png", urls.get(0).asText());
        assertEquals("https://example.com/back.png", urls.get(1).asText());
        assertEquals("https://example.com/right.png", urls.get(3).asText());
        TaskPollResult done = provider.checkStatus("multi:multi-1", config);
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
    @DisplayName("Submit: HTTP 401 and a response without a task id are reported as failures")
    void submit_httpErrors() {
        stub("POST", "/openapi/v2/text-to-3d", 401, "{\"message\":\"Invalid API key\"}");
        stub("POST", "/openapi/v2/text-to-3d", 202, "{}");

        Model3dSubmitResult unauthorized = provider.submit(
                Model3dGenerationRequest.builder().prompt("a chair").build(), config);
        assertFalse(unauthorized.isAccepted());
        assertTrue(unauthorized.getErrorMessage().contains("401"));
        assertTrue(unauthorized.getErrorMessage().contains("Invalid API key"));

        assertFalse(provider.submit(
                Model3dGenerationRequest.builder().prompt("a chair").build(), config).isAccepted());
    }

    @Test
    @DisplayName("Poll: task FAILED ends the job with Meshy's reason; CANCELED is terminal too")
    void poll_taskFailure() {
        stub("GET", "/openapi/v1/image-to-3d/img-f", 200,
                "{\"status\":\"FAILED\",\"task_error\":{\"message\":\"image has no object\"}}");
        stub("GET", "/openapi/v1/image-to-3d/img-c", 200, "{\"status\":\"CANCELED\",\"task_error\":null}");

        TaskPollResult failed = provider.checkStatus("image:img-f", config);
        assertEquals("failed", failed.state());
        assertTrue(failed.errorMessage().contains("image has no object"));
        assertEquals("failed", provider.checkStatus("image:img-c", config).state());
    }

    @Test
    @DisplayName("Poll: 429 / 5xx / garbage are retried (null); 401 / 404 end the job")
    void poll_httpFailures() {
        stub("GET", "/openapi/v1/image-to-3d/busy", 429, "{\"message\":\"slow down\"}");
        stub("GET", "/openapi/v1/image-to-3d/down", 503, "<html>bad gateway</html>");
        stub("GET", "/openapi/v1/image-to-3d/garbage", 200, "not json");
        stub("GET", "/openapi/v1/image-to-3d/denied", 401, "{\"message\":\"Invalid API key\"}");

        assertNull(provider.checkStatus("image:busy", config));
        assertNull(provider.checkStatus("image:down", config));
        assertNull(provider.checkStatus("image:garbage", config));
        assertEquals("failed", provider.checkStatus("image:denied", config).state());
        assertEquals("failed", provider.checkStatus("image:unknown", config).state());
    }

    @Test
    @DisplayName("Poll: SUCCEEDED without a GLB url is a failure, not an empty success")
    void poll_successWithoutGlb() {
        stub("GET", "/openapi/v1/image-to-3d/img-n", 200,
                "{\"status\":\"SUCCEEDED\",\"model_urls\":{\"fbx\":\"https://cdn.example/a.fbx\"}}");

        assertEquals("failed", provider.checkStatus("image:img-n", config).state());
    }
}
