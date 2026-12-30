package vip.mate.tool.video.provider;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import org.springframework.util.StringUtils;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.task.AsyncTaskService.TaskPollResult;
import vip.mate.tool.video.VideoCapability;
import vip.mate.tool.video.VideoGenerationProvider;
import vip.mate.tool.video.VideoGenerationRequest;
import vip.mate.tool.video.VideoProviderCapabilities;
import vip.mate.tool.video.VideoSubmitResult;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.IntStream;

/**
 * MartLLM video provider: one API key for video models from several makers
 * (Seedance, Kling, Veo, Wan and others) on one OpenAI-style route.
 * <p>
 * {@code POST /v1/video/generations} starts a job, {@code GET /v1/video/generations/{id}}
 * reports it, and {@code GET /v1/media/artifacts/{id}/0} streams the MP4 from the
 * API host itself, with the same key (see {@link #downloadHeaders}).
 * API docs: https://martllm.com/docs/media
 * <p>
 * The model is either the default family, whose text-to-video or image-to-video
 * model is picked by the request mode, or any full model id from
 * {@code GET https://api.martllm.com/v1/models?type=video}. The API refuses a
 * duration or ratio the model does not take before anything is charged, and a
 * job that fails costs nothing.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class MartLLMVideoProvider implements VideoGenerationProvider {

    private final ObjectMapper objectMapper;

    /** Not configurable, so the API key is only ever sent to this host. */
    static final String API_BASE = "https://api.martllm.com/v1";
    static final String DEFAULT_MODEL = "bytedance/seedance-2-6-flash";
    private static final String TEXT_TO_VIDEO_MODEL = "bytedance/seedance-2-6-flash-text-to-video-basic";
    private static final String IMAGE_TO_VIDEO_MODEL = "bytedance/seedance-2-6-flash-image-to-video-basic";

    /** Package-private so tests can point it at a local server. */
    String baseUrl() {
        return API_BASE;
    }

    @Override
    public String id() {
        return "martllm";
    }

    @Override
    public String label() {
        return "MartLLM (Seedance/Kling/Veo/Wan)";
    }

    @Override
    public boolean requiresCredential() {
        return true;
    }

    @Override
    public int autoDetectOrder() {
        // After every existing provider, so installs that already have a key keep their choice.
        return 400;
    }

    @Override
    public Set<VideoCapability> capabilities() {
        return Set.of(VideoCapability.GENERATE, VideoCapability.IMAGE_TO_VIDEO);
    }

    @Override
    public VideoProviderCapabilities detailedCapabilities() {
        // The default family's own lists (GET /v1/models/<id>): 4-30 s, these six shapes.
        return VideoProviderCapabilities.builder()
                .modes(capabilities())
                .aspectRatios(List.of("16:9", "9:16", "1:1", "4:3", "3:4", "21:9"))
                .supportedDurations(IntStream.rangeClosed(4, 30).boxed().toList())
                .maxDurationSeconds(30)
                .supportsAudio(true)
                .defaultModel(DEFAULT_MODEL)
                .models(List.of(DEFAULT_MODEL))
                .build();
    }

    @Override
    public boolean isAvailable(SystemSettingsDTO config) {
        return StringUtils.hasText(config.getMartllmApiKey());
    }

    /** The model that serves this request: the family's pick for the mode, else the id given. */
    String modelFor(VideoGenerationRequest request) {
        String model = StringUtils.hasText(request.getModel()) ? request.getModel().trim() : DEFAULT_MODEL;
        if (!DEFAULT_MODEL.equals(model)) {
            return model;
        }
        return request.getMode() == VideoCapability.IMAGE_TO_VIDEO ? IMAGE_TO_VIDEO_MODEL : TEXT_TO_VIDEO_MODEL;
    }

    @Override
    public VideoSubmitResult submit(VideoGenerationRequest request, SystemSettingsDTO config) {
        try {
            ObjectNode body = objectMapper.createObjectNode();
            body.put("model", modelFor(request));
            body.put("prompt", request.getPrompt());
            if (request.getDurationSeconds() != null) {
                body.put("duration_seconds", request.getDurationSeconds());
            }
            if (request.getMode() == VideoCapability.IMAGE_TO_VIDEO && StringUtils.hasText(request.getImageUrl())) {
                // The first frame decides the shape, so no aspect_ratio is sent with it.
                body.put("image_url", request.getImageUrl());
            } else if (StringUtils.hasText(request.getAspectRatio())) {
                body.put("aspect_ratio", request.getAspectRatio());
            }

            HttpResponse response = HttpRequest.post(baseUrl() + "/video/generations")
                    .header("Authorization", "Bearer " + config.getMartllmApiKey())
                    .header("Content-Type", "application/json")
                    .body(body.toString())
                    .setFollowRedirects(false)
                    .timeout(60_000)
                    .execute();

            JsonNode result = readJson(response.body());
            String jobId = result.path("id").asText("");
            if (response.isOk() && !jobId.isEmpty()) {
                log.info("[MartLLM] Submitted video job {} (model={})", jobId, body.get("model").asText());
                return VideoSubmitResult.success(jobId, id());
            }
            String errMsg = errorMessage(result, "HTTP " + response.getStatus());
            log.warn("[MartLLM] Submit failed: {}", errMsg);
            return VideoSubmitResult.failure(id(), errMsg);
        } catch (Exception e) {
            log.error("[MartLLM] Submit error: {}", e.getMessage(), e);
            return VideoSubmitResult.failure(id(), e.getMessage());
        }
    }

    @Override
    public TaskPollResult checkStatus(String providerTaskId, SystemSettingsDTO config) {
        try {
            HttpResponse response = HttpRequest.get(baseUrl() + "/video/generations/" + providerTaskId)
                    .header("Authorization", "Bearer " + config.getMartllmApiKey())
                    .setFollowRedirects(false)
                    .timeout(15_000)
                    .execute();
            int httpStatus = response.getStatus();
            // A busy or restarting API: poll again on the next tick.
            if (httpStatus == 408 || httpStatus == 429 || httpStatus >= 500) {
                return null;
            }
            JsonNode job = readJson(response.body());
            if (!response.isOk()) {
                return TaskPollResult.failed(errorMessage(job, "MartLLM job HTTP " + httpStatus));
            }

            String status = job.path("status").asText("");
            return switch (status) {
                case "succeeded" -> TaskPollResult.succeeded(
                        baseUrl() + "/media/artifacts/" + providerTaskId + "/0", null, job.toString());
                case "failed", "canceled", "cancelled", "expired" ->
                        TaskPollResult.failed(errorMessage(job, "MartLLM job " + status + ", not charged"));
                case "running" -> TaskPollResult.running(
                        job.has("progress") ? job.get("progress").asInt() : null);
                default -> TaskPollResult.pending(null);
            };
        } catch (Exception e) {
            log.error("[MartLLM] Poll error for job {}: {}", providerTaskId, e.getMessage());
            return null;
        }
    }

    /** The finished clip is served by the API host, so it is fetched with the same key, and only from there. */
    @Override
    public Map<String, String> downloadHeaders(String videoUrl, SystemSettingsDTO config) {
        if (videoUrl == null || !videoUrl.startsWith(baseUrl() + "/media/artifacts/")
                || !StringUtils.hasText(config.getMartllmApiKey())) {
            return Map.of();
        }
        return Map.of("Authorization", "Bearer " + config.getMartllmApiKey());
    }

    private JsonNode readJson(String body) {
        try {
            return body == null || body.isBlank() ? objectMapper.createObjectNode() : objectMapper.readTree(body);
        } catch (Exception e) {
            // A proxy's HTML page is not the API's answer.
            return objectMapper.createObjectNode();
        }
    }

    /** The API's own words ({"error": {"message": ...}}), or the fallback. */
    private static String errorMessage(JsonNode body, String fallback) {
        String message = body.path("error").path("message").asText("");
        return message.isBlank() ? fallback : message;
    }
}
