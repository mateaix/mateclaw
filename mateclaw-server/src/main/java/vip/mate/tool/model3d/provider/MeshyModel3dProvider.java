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
import java.util.Set;

/**
 * Meshy provider — async submit/poll against Meshy API v2
 * (<a href="https://docs.meshy.ai/api/v2">docs.meshy.ai/api/v2</a>).
 *
 * <h3>Credentials</h3>
 * Resolved from the {@code mate_model_provider} entry {@code provider_id='meshy'}.
 * The {@code api_key} column stores the Meshy API key ({@code msy_...}), sent as
 * a bearer token. The {@code base_url} column may override the API origin
 * (default {@code https://api.meshy.ai}).
 *
 * <h3>API surface</h3>
 * Every mode is one Meshy task:
 * <ul>
 *   <li>Text to 3D — {@code POST /openapi/v2/text-to-3d} with
 *       {@code should_texture} (no {@code mode}: Meshy retires preview/refine
 *       on March 15, 2027).</li>
 *   <li>Image to 3D — {@code POST /openapi/v2/image-to-3d}.</li>
 *   <li>Multi-image to 3D — {@code POST /openapi/v2/multi-image-to-3d}, 2 to 4
 *       views of the same object.</li>
 *   <li>A create returns {@code 202} with the task object ({@code id});
 *       {@code GET /openapi/v2/tasks/{id}} reads every task type: {@code status}
 *       in {PENDING, IN_PROGRESS, SUCCEEDED, FAILED, CANCELED}, {@code progress}
 *       0-100, the GLB in {@code output.model_urls.glb} and a failure in
 *       {@code task_error} ({@code type}, {@code code}, {@code message}).</li>
 *   <li>A textured task needs {@code texture_model}; this provider sends
 *       {@code meshy-7} (PBR maps, any geometry model). A rejected request
 *       returns {@code {type, code, message}}, and errors branch on {@code code}.</li>
 * </ul>
 *
 * <h3>Result delivery contract</h3>
 * Same as {@link HunyuanModel3dProvider}: on success {@link #checkStatus} returns
 * {@code TaskPollResult.succeeded(null, null, <json>)} where {@code <json>} is
 * {@code {"modelUrl": "<glb-url>", "format": "glb"}}. Meshy keeps the files for
 * 3 days.
 */
@Slf4j
@Component
public class MeshyModel3dProvider implements Model3dGenerationProvider {

    static final String PROVIDER_ID = "meshy";
    static final String DEFAULT_BASE_URL = "https://api.meshy.ai";
    static final String TEXT_PATH = "/openapi/v2/text-to-3d";
    static final String IMAGE_PATH = "/openapi/v2/image-to-3d";
    static final String MULTI_IMAGE_PATH = "/openapi/v2/multi-image-to-3d";
    static final String TASKS_PATH = "/openapi/v2/tasks";

    static final String DEFAULT_MODEL = "meshy-7.1";
    static final List<String> MODELS = List.of("meshy-7.1", "meshy-6", "meshy-6-lite");
    /**
     * Texture model for every textured task. Meshy 7 takes any geometry model,
     * makes PBR maps, and costs the same as the other texture models.
     */
    static final String TEXTURE_MODEL = "meshy-7";

    /** Meshy rejects longer prompts with HTTP 400. */
    static final int MAX_PROMPT_LENGTH = 800;
    /** Meshy rejects more than four views with HTTP 400. */
    static final int MAX_VIEWS = 4;

    private final ObjectMapper objectMapper;
    private final ModelProviderService modelProviderService;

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

    /** One HTTP exchange: status code plus parsed JSON body (never null). */
    private record ApiResponse(int status, JsonNode body) {
        boolean ok() {
            return status >= 200 && status < 300;
        }

        String code() {
            return body.path("code").asText("");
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

    /** Model, texture and output fields shared by every create call. */
    private void putGenerationOptions(ObjectNode body, Model3dGenerationRequest request) {
        body.put("ai_model", resolveModel(request.getModel()));
        boolean texture = !Boolean.FALSE.equals(request.getEnableTexture());
        body.put("should_texture", texture);
        if (texture) {
            // Required on every textured v2 task; Meshy ignores it without textures.
            body.put("texture_model", TEXTURE_MODEL);
            body.put("enable_pbr", Boolean.TRUE.equals(request.getEnablePbr()));
        }
        body.putArray("target_formats").add("glb");
    }

    ObjectNode buildTextBody(Model3dGenerationRequest request) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("prompt", request.getPrompt().trim());
        putGenerationOptions(body, request);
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
        putGenerationOptions(body, request);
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
            ObjectNode body;
            if (!images.isEmpty()) {
                path = images.size() > 1 ? MULTI_IMAGE_PATH : IMAGE_PATH;
                body = buildImageBody(request, images);
            } else if (StringUtils.hasText(request.getPrompt())) {
                if (request.getPrompt().trim().length() > MAX_PROMPT_LENGTH) {
                    return Model3dSubmitResult.failure(id(),
                            "Meshy 的 prompt 最长 " + MAX_PROMPT_LENGTH + " 个字符，请精简后重试");
                }
                path = TEXT_PATH;
                body = buildTextBody(request);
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
            // v2 returns the task object; Text to 3D also repeats the id in `result`.
            String taskId = resp.body().path("id").asText(null);
            if (!StringUtils.hasText(taskId)) {
                taskId = resp.body().path("result").asText(null);
            }
            if (!StringUtils.hasText(taskId)) {
                return Model3dSubmitResult.failure(id(), "Meshy 未返回任务 ID");
            }
            log.info("[Meshy] Submitted {} task {} (model={})",
                    path, taskId, body.path("ai_model").asText());
            return Model3dSubmitResult.success(taskId, id());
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
            ApiResponse resp = call(creds, "GET", TASKS_PATH + "/" + providerTaskId, null);
            if (!resp.ok()) {
                return pollHttpFailure(resp, providerTaskId);
            }
            JsonNode task = resp.body();
            return switch (task.path("status").asText("")) {
                case "SUCCEEDED" -> success(task);
                case "FAILED", "CANCELED" -> TaskPollResult.failed(describeTaskFailure(task));
                case "IN_PROGRESS" -> TaskPollResult.running(progressOf(task));
                default -> TaskPollResult.pending(progressOf(task));
            };
        } catch (Exception e) {
            // Transient failure (network, malformed body): returning null makes
            // AsyncTaskService retry on the next tick.
            log.error("[Meshy] Poll error for task {}: {}", providerTaskId, e.getMessage());
            return null;
        }
    }

    private TaskPollResult success(JsonNode task) {
        String glb = task.path("output").path("model_urls").path("glb").asText(null);
        if (!StringUtils.hasText(glb)) {
            return TaskPollResult.failed("Meshy 任务完成但未返回 GLB 模型 URL");
        }
        ObjectNode result = objectMapper.createObjectNode();
        result.put("modelUrl", glb);
        result.put("format", "glb");
        return TaskPollResult.succeeded(null, null, result.toString());
    }

    /**
     * A poll that came back non-2xx. Only rate limits (429) and server errors
     * (5xx) are retried; any other status will not heal, so it ends the task.
     */
    private TaskPollResult pollHttpFailure(ApiResponse resp, String taskId) {
        int status = resp.status();
        if (status == 429 || status >= 500) {
            log.warn("[Meshy] Poll of task {} returned HTTP {}, will retry", taskId, status);
            return null;
        }
        return TaskPollResult.failed(describeHttpError(resp)
                + "（查询 Meshy 任务 " + taskId + " 时出错，任务本身可能仍会完成并计费）");
    }

    private static int progressOf(JsonNode task) {
        return Math.max(0, Math.min(100, task.path("progress").asInt(0)));
    }

    /** A task that ended FAILED or CANCELED, with Meshy's reason and whether a retry helps. */
    static String describeTaskFailure(JsonNode task) {
        String status = task.path("status").asText("FAILED");
        JsonNode error = task.path("task_error");
        String reason = error.path("message").asText("");
        String type = error.path("type").asText("");
        StringBuilder message = new StringBuilder(
                "CANCELED".equals(status) ? "Meshy 任务已取消" : "Meshy 任务失败");
        if (StringUtils.hasText(type)) {
            message.append(" (").append(type).append(")");
        }
        if (StringUtils.hasText(reason)) {
            message.append("：").append(reason);
        }
        if ("timeout".equals(type) || "service_unavailable".equals(type) || "server_error".equals(type)) {
            message.append("。这是 Meshy 侧的临时故障，可以直接重试");
        } else if ("invalid_input".equals(type)) {
            message.append("。请修改 prompt 或参考图后重试");
        }
        return message.toString();
    }

    /** Map a non-2xx Meshy response to a message. Branches on the v2 error {@code code}. */
    private static String describeHttpError(ApiResponse resp) {
        return describeHttpError(resp.status(), resp.code(), resp.body().path("message").asText(""));
    }

    static String describeHttpError(int status, String code, String detail) {
        String tag = "HTTP " + status + (StringUtils.hasText(code) ? " " + code : "");
        String suffix = StringUtils.hasText(detail) ? "：" + detail : "";
        if (code.startsWith("moderation_blocked") && !"moderation_blocked_ip_filtering".equals(code)) {
            return "Meshy 内容审核拦截了 prompt 或参考图 (" + tag + ")" + suffix + "，请修改输入后重试";
        }
        return switch (status) {
            case 401 -> "Meshy API Key 无效 (" + tag + ")" + suffix;
            case 402 -> switch (code) {
                case "insufficient_credits" -> "Meshy 账号积分不足 (" + tag + ")" + suffix;
                case "credit_limit_reached" -> "Meshy 成员、工作区或 API Key 的积分上限已到 (" + tag + ")" + suffix;
                case "plan_upgrade_required" -> "Meshy 当前套餐不支持这个请求 (" + tag + ")" + suffix;
                default -> "Meshy 账号积分不足、达到积分上限，或当前套餐不含 API 访问 (" + tag + ")" + suffix;
            };
            case 403 -> switch (code) {
                case "ip_not_authorized" -> "请求来源 IP 不在这个 Meshy API Key 的白名单里 (" + tag + ")" + suffix;
                case "moderation_blocked_ip_filtering" -> "Meshy 组织的 IP 过滤拦截了输入 (" + tag + ")" + suffix;
                case "plan_upgrade_required" -> "Meshy 当前套餐不支持这个请求 (" + tag + ")" + suffix;
                default -> "Meshy 拒绝了请求 (" + tag + ")" + suffix;
            };
            case 429 -> switch (code) {
                case "pending_task_limit_reached" ->
                        "Meshy 排队或运行中的任务太多 (" + tag + ")" + suffix + "，请等已有任务完成后再提交";
                case "concurrent_task_limit_reached" ->
                        "Meshy 无积分时可同时运行的任务数已满 (" + tag + ")" + suffix + "，请等任务完成或充值";
                default -> "Meshy 请求过于频繁 (" + tag + ")" + suffix + "，请稍后重试";
            };
            default -> "Meshy 返回 " + tag + suffix;
        };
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
