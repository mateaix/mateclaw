package vip.mate.tool.model3d.provider;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import vip.mate.llm.model.ModelProviderEntity;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.task.AsyncTaskService.TaskPollResult;
import vip.mate.tool.model3d.Model3dCapability;
import vip.mate.tool.model3d.Model3dGenerationProvider;
import vip.mate.tool.model3d.Model3dGenerationRequest;
import vip.mate.tool.model3d.Model3dProviderCapabilities;
import vip.mate.tool.model3d.Model3dSubmitResult;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Meshy provider — async submit/poll against the Meshy OpenAPI
 * (<a href="https://docs.meshy.ai/en/api">docs.meshy.ai</a>).
 *
 * <h3>Credentials</h3>
 * Resolved from the {@code mate_model_provider} entry {@code provider_id='meshy'}.
 * The {@code api_key} column stores the Meshy API key ({@code msy_...}), sent as
 * a bearer token. The {@code base_url} column may override the API origin
 * (default {@code https://api.meshy.ai}).
 *
 * <h3>API surface</h3>
 * <ul>
 *   <li>Text to 3D — {@code POST /openapi/v2/text-to-3d}. Meshy splits this into
 *       two tasks: {@code mode=preview} builds the untextured mesh, then
 *       {@code mode=refine} textures it. {@link #submit} creates the preview;
 *       {@link #checkStatus} creates the refine task once the preview succeeds
 *       and keeps polling it under the same provider task id.</li>
 *   <li>Image to 3D — {@code POST /openapi/v1/image-to-3d}, one textured task.</li>
 *   <li>Multi-image to 3D — {@code POST /openapi/v1/multi-image-to-3d}, 2 to 4
 *       views of the same object, one textured task.</li>
 *   <li>Every create call returns {@code {"result": "<task id>"}};
 *       {@code GET <same path>/<task id>} reports {@code status} in
 *       {PENDING, IN_PROGRESS, SUCCEEDED, FAILED, CANCELED}, {@code progress}
 *       0-100, the GLB in {@code model_urls.glb} and a failure reason in
 *       {@code task_error.message}.</li>
 * </ul>
 *
 * <h3>Result delivery contract</h3>
 * Same as {@link HunyuanModel3dProvider}: on success {@link #checkStatus} returns
 * {@code TaskPollResult.succeeded(null, null, <json>)} where {@code <json>} is
 * {@code {"modelUrl": "<glb-url>", "format": "glb"}}.
 */
@Slf4j
@Component
public class MeshyModel3dProvider implements Model3dGenerationProvider {

    static final String PROVIDER_ID = "meshy";
    static final String DEFAULT_BASE_URL = "https://api.meshy.ai";
    static final String TEXT_PATH = "/openapi/v2/text-to-3d";
    static final String IMAGE_PATH = "/openapi/v1/image-to-3d";
    static final String MULTI_IMAGE_PATH = "/openapi/v1/multi-image-to-3d";

    static final String DEFAULT_MODEL = "meshy-7.1";
    static final List<String> MODELS = List.of("meshy-7.1", "meshy-6", "meshy-6-lite");

    /** Meshy rejects longer prompts with HTTP 400. */
    static final int MAX_PROMPT_LENGTH = 800;
    /** Meshy rejects more than four views with HTTP 400. */
    static final int MAX_VIEWS = 4;

    // The provider task id carries the endpoint family, so checkStatus polls the
    // right path without re-reading the serialized request.
    private static final String TEXT_PREFIX = "text:";
    private static final String IMAGE_PREFIX = "image:";
    private static final String MULTI_PREFIX = "multi:";

    /** Forget text jobs that were never polled to a terminal state. */
    private static final long TEXT_JOB_TTL_MS = 2 * 60 * 60 * 1000L;

    private final ObjectMapper objectMapper;
    private final ModelProviderService modelProviderService;

    /**
     * Text jobs in flight, keyed by preview task id. AsyncTaskService fixes the
     * provider task id at submission and fails every unfinished task on restart,
     * so the preview-to-refine link only has to live as long as this process.
     */
    private final Map<String, TextJob> textJobs = new ConcurrentHashMap<>();

    public MeshyModel3dProvider(ObjectMapper objectMapper,
                                ModelProviderService modelProviderService) {
        this.objectMapper = objectMapper;
        this.modelProviderService = modelProviderService;
    }

    @Override public String id() { return PROVIDER_ID; }
    @Override public String label() { return "Meshy"; }
    @Override public boolean requiresCredential() { return true; }
    // Ranked after Hunyuan 3D (100), so auto-detect keeps picking Hunyuan on
    // installs that already have it configured.
    @Override public int autoDetectOrder() { return 200; }

    @Override
    public Set<Model3dCapability> capabilities() {
        return Set.of(Model3dCapability.TEXT_TO_3D,
                Model3dCapability.IMAGE_TO_3D,
                Model3dCapability.MULTI_VIEW_TO_3D);
    }

    @Override
    public Model3dProviderCapabilities detailedCapabilities() {
        return Model3dProviderCapabilities.builder()
                .modes(capabilities())
                .supportedFormats(List.of("glb"))
                .supportsTexture(true)
                .supportsPbr(true)
                .defaultModel(DEFAULT_MODEL)
                .models(MODELS)
                .build();
    }

    @Override
    public boolean isAvailable(SystemSettingsDTO config) {
        return resolveCredentials() != null;
    }

    private record Credentials(String apiKey, String baseUrl) {}

    private record TextJob(boolean texture, boolean pbr, String refineTaskId, long createdAt) {
        TextJob withRefine(String id) {
            return new TextJob(texture, pbr, id, createdAt);
        }
    }

    /** One HTTP exchange: status code plus parsed JSON body (never null). */
    private record ApiResponse(int status, JsonNode body) {
        boolean ok() {
            return status >= 200 && status < 300;
        }
    }

    private Credentials resolveCredentials() {
        try {
            if (!modelProviderService.isProviderConfigured(PROVIDER_ID)) {
                return null;
            }
            ModelProviderEntity entity = modelProviderService.getProviderConfig(PROVIDER_ID);
            if (entity == null || !StringUtils.hasText(entity.getApiKey())) {
                return null;
            }
            return new Credentials(entity.getApiKey().trim(), normalizeBaseUrl(entity.getBaseUrl()));
        } catch (Exception e) {
            return null;
        }
    }

    /** Reduce a configured base_url to an origin without a trailing slash. */
    static String normalizeBaseUrl(String baseUrl) {
        if (!StringUtils.hasText(baseUrl)) {
            return DEFAULT_BASE_URL;
        }
        String trimmed = baseUrl.trim();
        while (trimmed.endsWith("/")) {
            trimmed = trimmed.substring(0, trimmed.length() - 1);
        }
        // Tolerate a base URL saved with the API prefix already appended.
        if (trimmed.endsWith("/openapi")) {
            trimmed = trimmed.substring(0, trimmed.length() - "/openapi".length());
        }
        return trimmed.isEmpty() ? DEFAULT_BASE_URL : trimmed;
    }

    /**
     * Map the requested model onto a Meshy model id. The tool is shared with
     * other providers, so an agent may pass a foreign id (for example
     * {@code HY-3D-3.1}); anything Meshy does not serve falls back to the default.
     */
    static String resolveModel(String requested) {
        if (!StringUtils.hasText(requested)) {
            return DEFAULT_MODEL;
        }
        String lower = requested.trim().toLowerCase();
        for (String model : MODELS) {
            if (model.equals(lower)) {
                return model;
            }
        }
        return DEFAULT_MODEL;
    }

    /** Reference views in order: the primary image first, then the extra views. */
    static List<String> collectImages(Model3dGenerationRequest request) {
        Set<String> images = new LinkedHashSet<>();
        if (StringUtils.hasText(request.getImageUrl())) {
            images.add(request.getImageUrl().trim());
        }
        if (request.getImageUrls() != null) {
            for (String url : request.getImageUrls()) {
                if (StringUtils.hasText(url)) {
                    images.add(url.trim());
                }
            }
        }
        List<String> ordered = new ArrayList<>(images);
        return ordered.size() > MAX_VIEWS ? ordered.subList(0, MAX_VIEWS) : ordered;
    }

    ObjectNode buildPreviewBody(Model3dGenerationRequest request) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("mode", "preview");
        body.put("prompt", request.getPrompt().trim());
        body.put("ai_model", resolveModel(request.getModel()));
        body.putArray("target_formats").add("glb");
        return body;
    }

    ObjectNode buildRefineBody(String previewTaskId, boolean pbr) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("mode", "refine");
        body.put("preview_task_id", previewTaskId);
        body.put("enable_pbr", pbr);
        body.putArray("target_formats").add("glb");
        return body;
    }

    ObjectNode buildImageBody(Model3dGenerationRequest request, List<String> images) {
        ObjectNode body = objectMapper.createObjectNode();
        if (images.size() == 1) {
            body.put("image_url", images.get(0));
        } else {
            ArrayNode urls = body.putArray("image_urls");
            images.forEach(urls::add);
        }
        body.put("ai_model", resolveModel(request.getModel()));
        boolean texture = !Boolean.FALSE.equals(request.getEnableTexture());
        body.put("should_texture", texture);
        // Meshy rejects enable_pbr without textures.
        body.put("enable_pbr", texture && Boolean.TRUE.equals(request.getEnablePbr()));
        body.putArray("target_formats").add("glb");
        return body;
    }

    @Override
    public Model3dSubmitResult submit(Model3dGenerationRequest request, SystemSettingsDTO config) {
        Credentials creds = resolveCredentials();
        if (creds == null) {
            return Model3dSubmitResult.failure(id(),
                    "Meshy 凭据未配置（在「模型与凭据」中把 API Key 保存到 meshy）");
        }
        try {
            List<String> images = collectImages(request);
            String path;
            String prefix;
            ObjectNode body;
            if (!images.isEmpty()) {
                boolean multi = images.size() > 1;
                path = multi ? MULTI_IMAGE_PATH : IMAGE_PATH;
                prefix = multi ? MULTI_PREFIX : IMAGE_PREFIX;
                body = buildImageBody(request, images);
            } else if (StringUtils.hasText(request.getPrompt())) {
                if (request.getPrompt().trim().length() > MAX_PROMPT_LENGTH) {
                    return Model3dSubmitResult.failure(id(),
                            "Meshy 的 prompt 最长 " + MAX_PROMPT_LENGTH + " 个字符，请精简后重试");
                }
                path = TEXT_PATH;
                prefix = TEXT_PREFIX;
                body = buildPreviewBody(request);
            } else {
                return Model3dSubmitResult.failure(id(),
                        "缺少必要参数：请提供 prompt（文生 3D）或 imageUrl（图生 3D）");
            }

            ApiResponse resp = call(creds, "POST", path, body.toString());
            if (!resp.ok()) {
                String error = describeHttpError(resp);
                log.warn("[Meshy] Submit to {} failed: {}", path, error);
                return Model3dSubmitResult.failure(id(), error);
            }
            String taskId = resp.body().path("result").asText(null);
            if (!StringUtils.hasText(taskId)) {
                return Model3dSubmitResult.failure(id(), "Meshy 未返回任务 ID");
            }
            if (TEXT_PREFIX.equals(prefix)) {
                evictStaleTextJobs();
                textJobs.put(taskId, new TextJob(
                        !Boolean.FALSE.equals(request.getEnableTexture()),
                        Boolean.TRUE.equals(request.getEnablePbr()),
                        null, System.currentTimeMillis()));
            }
            log.info("[Meshy] Submitted {} task {} (model={})",
                    path, taskId, body.path("ai_model").asText());
            return Model3dSubmitResult.success(prefix + taskId, id());
        } catch (Exception e) {
            log.error("[Meshy] Submit error: {}", e.getMessage(), e);
            return Model3dSubmitResult.failure(id(), e.getMessage());
        }
    }

    @Override
    public TaskPollResult checkStatus(String providerTaskId, SystemSettingsDTO config) {
        Credentials creds = resolveCredentials();
        if (creds == null) {
            return TaskPollResult.failed("Meshy 凭据未配置");
        }
        if (!StringUtils.hasText(providerTaskId)) {
            return TaskPollResult.failed("Meshy 任务 ID 为空");
        }
        try {
            if (providerTaskId.startsWith(IMAGE_PREFIX)) {
                return pollSingleTask(creds, IMAGE_PATH,
                        providerTaskId.substring(IMAGE_PREFIX.length()));
            }
            if (providerTaskId.startsWith(MULTI_PREFIX)) {
                return pollSingleTask(creds, MULTI_IMAGE_PATH,
                        providerTaskId.substring(MULTI_PREFIX.length()));
            }
            String previewId = providerTaskId.startsWith(TEXT_PREFIX)
                    ? providerTaskId.substring(TEXT_PREFIX.length())
                    : providerTaskId;
            return pollTextJob(creds, previewId);
        } catch (Exception e) {
            // Transient failure (network, malformed body): returning null makes
            // AsyncTaskService retry on the next tick.
            log.error("[Meshy] Poll error for task {}: {}", providerTaskId, e.getMessage());
            return null;
        }
    }

    private TaskPollResult pollSingleTask(Credentials creds, String path, String taskId) throws Exception {
        ApiResponse resp = call(creds, "GET", path + "/" + taskId, null);
        if (!resp.ok()) {
            return pollHttpFailure(resp);
        }
        JsonNode task = resp.body();
        return switch (task.path("status").asText("")) {
            case "SUCCEEDED" -> success(task);
            case "FAILED", "CANCELED" -> TaskPollResult.failed(describeTaskFailure(task));
            case "IN_PROGRESS" -> TaskPollResult.running(progressOf(task));
            default -> TaskPollResult.pending(progressOf(task));
        };
    }

    /**
     * Text to 3D spans two Meshy tasks. Progress is reported as 0-50 for the
     * preview and 50-100 for the refine step so the bar does not jump back.
     */
    private TaskPollResult pollTextJob(Credentials creds, String previewId) throws Exception {
        TextJob job = textJobs.get(previewId);

        if (job != null && job.refineTaskId() != null) {
            ApiResponse resp = call(creds, "GET", TEXT_PATH + "/" + job.refineTaskId(), null);
            if (!resp.ok()) {
                TaskPollResult failure = pollHttpFailure(resp);
                if (failure != null) {
                    textJobs.remove(previewId);
                    return TaskPollResult.failed(withPreviewHint(failure.errorMessage(), previewId));
                }
                return null;
            }
            JsonNode task = resp.body();
            switch (task.path("status").asText("")) {
                case "SUCCEEDED":
                    textJobs.remove(previewId);
                    return success(task);
                case "FAILED":
                case "CANCELED":
                    textJobs.remove(previewId);
                    return TaskPollResult.failed(
                            withPreviewHint(describeTaskFailure(task), previewId));
                default:
                    return TaskPollResult.running(50 + progressOf(task) / 2);
            }
        }

        ApiResponse resp = call(creds, "GET", TEXT_PATH + "/" + previewId, null);
        if (!resp.ok()) {
            TaskPollResult failure = pollHttpFailure(resp);
            if (failure != null) {
                textJobs.remove(previewId);
            }
            return failure;
        }
        JsonNode task = resp.body();
        boolean texture = job != null && job.texture();
        switch (task.path("status").asText("")) {
            case "SUCCEEDED":
                // Untextured request, or a job this process no longer tracks:
                // deliver the preview mesh rather than pay for a refine twice.
                if (!texture) {
                    textJobs.remove(previewId);
                    return success(task);
                }
                return startRefine(creds, previewId, job);
            case "FAILED":
            case "CANCELED":
                textJobs.remove(previewId);
                return TaskPollResult.failed(describeTaskFailure(task));
            case "IN_PROGRESS":
                return TaskPollResult.running(scalePreview(task, texture));
            default:
                return TaskPollResult.pending(scalePreview(task, texture));
        }
    }

    private TaskPollResult startRefine(Credentials creds, String previewId, TextJob job) throws Exception {
        ApiResponse resp = call(creds, "POST", TEXT_PATH,
                buildRefineBody(previewId, job.pbr()).toString());
        if (!resp.ok()) {
            textJobs.remove(previewId);
            String error = describeHttpError(resp);
            log.warn("[Meshy] Refine for preview {} failed: {}", previewId, error);
            return TaskPollResult.failed(withPreviewHint(error, previewId));
        }
        String refineId = resp.body().path("result").asText(null);
        if (!StringUtils.hasText(refineId)) {
            textJobs.remove(previewId);
            return TaskPollResult.failed(withPreviewHint("Meshy 未返回贴图任务 ID", previewId));
        }
        textJobs.put(previewId, job.withRefine(refineId));
        log.info("[Meshy] Preview {} succeeded, refine task {} submitted", previewId, refineId);
        return TaskPollResult.running(50);
    }

    private TaskPollResult success(JsonNode task) {
        String glb = task.path("model_urls").path("glb").asText(null);
        if (!StringUtils.hasText(glb)) {
            return TaskPollResult.failed("Meshy 任务完成但未返回 GLB 模型 URL");
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.put("modelUrl", glb);
        result.put("format", "glb");
        return TaskPollResult.succeeded(null, null, result.toString());
    }

    /**
     * A poll that came back non-2xx. Credential, quota and not-found errors will
     * not heal, so they end the task; anything else (429, 5xx) is retried.
     */
    private TaskPollResult pollHttpFailure(ApiResponse resp) {
        int status = resp.status();
        if (status == 401 || status == 402 || status == 403 || status == 404) {
            return TaskPollResult.failed(describeHttpError(resp));
        }
        log.warn("[Meshy] Poll returned HTTP {}, will retry", status);
        return null;
    }

    private static int progressOf(JsonNode task) {
        return Math.max(0, Math.min(100, task.path("progress").asInt(0)));
    }

    private static int scalePreview(JsonNode task, boolean textureFollows) {
        int progress = progressOf(task);
        return textureFollows ? progress / 2 : progress;
    }

    private static String describeTaskFailure(JsonNode task) {
        String status = task.path("status").asText("FAILED");
        String reason = task.path("task_error").path("message").asText("");
        String base = "CANCELED".equals(status) ? "Meshy 任务已取消" : "Meshy 任务失败";
        return StringUtils.hasText(reason) ? base + "：" + reason : base;
    }

    /**
     * The preview is billed even when texturing fails. Keep its task id in the
     * error so the mesh can still be fetched from the Meshy account.
     */
    private static String withPreviewHint(String message, String previewId) {
        return message + "（白模已生成并已计费，可在 Meshy 账号中找到，preview 任务 ID：" + previewId + "）";
    }

    private static String describeHttpError(ApiResponse resp) {
        int status = resp.status();
        String detail = resp.body().path("message").asText("");
        String suffix = StringUtils.hasText(detail) ? "：" + detail : "";
        return switch (status) {
            case 401 -> "Meshy API Key 无效 (HTTP 401)" + suffix;
            case 402 -> "Meshy 账号积分不足，或当前套餐不含 API 访问 (HTTP 402)" + suffix;
            case 403 -> "Meshy 拒绝了请求 (HTTP 403)" + suffix;
            case 429 -> "Meshy 请求过于频繁 (HTTP 429)，请稍后重试" + suffix;
            default -> "Meshy 返回 HTTP " + status + suffix;
        };
    }

    private void evictStaleTextJobs() {
        long cutoff = System.currentTimeMillis() - TEXT_JOB_TTL_MS;
        textJobs.values().removeIf(job -> job.createdAt() < cutoff);
    }

    private ApiResponse call(Credentials creds, String method, String path, String payload) throws Exception {
        String url = creds.baseUrl() + path;
        HttpRequest req = "POST".equals(method) ? HttpRequest.post(url) : HttpRequest.get(url);
        req.header("Authorization", "Bearer " + creds.apiKey())
                .header("Accept", "application/json")
                .timeout(60_000);
        if (payload != null) {
            req.header("Content-Type", "application/json; charset=utf-8").body(payload);
        }
        try (HttpResponse response = req.execute()) {
            String raw = response.body();
            JsonNode body;
            try {
                body = StringUtils.hasText(raw) ? objectMapper.readTree(raw) : objectMapper.createObjectNode();
            } catch (Exception parseError) {
                if (response.isOk()) {
                    throw parseError;
                }
                // Error pages are not always JSON; the status code is enough.
                body = objectMapper.createObjectNode();
            }
            return new ApiResponse(response.getStatus(), body);
        }
    }
}
