package vip.mate.tool.video.provider;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import okhttp3.mockwebserver.RecordedRequest;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.task.AsyncTaskService.TaskPollResult;
import vip.mate.tool.video.VideoCapability;
import vip.mate.tool.video.VideoGenerationRequest;
import vip.mate.tool.video.VideoSubmitResult;

import java.io.IOException;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

@Tag("media-gen")
class MartLLMVideoProviderTest {

    private static final String JOB = "0b6c1f3e-2a4d-4e8f-9c1a-5d7e3f2b8a90";

    private final ObjectMapper objectMapper = new ObjectMapper();
    private final MockWebServer server = new MockWebServer();
    private final MartLLMVideoProvider provider = new MartLLMVideoProvider(objectMapper) {
        @Override
        String baseUrl() {
            return server.url("/v1").toString();
        }
    };

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    private static SystemSettingsDTO config() {
        SystemSettingsDTO config = new SystemSettingsDTO();
        config.setMartllmApiKey("mart_test");
        return config;
    }

    private JsonNode submitted(VideoGenerationRequest request) throws Exception {
        server.enqueue(new MockResponse().setResponseCode(202)
                .setBody("{\"id\":\"" + JOB + "\",\"object\":\"media.job\",\"status\":\"queued\"}"));
        VideoSubmitResult result = provider.submit(request, config());
        assertTrue(result.isAccepted());
        assertEquals(JOB, result.getProviderTaskId());
        RecordedRequest sent = server.takeRequest();
        assertEquals("/v1/video/generations", sent.getPath());
        assertEquals("Bearer mart_test", sent.getHeader("Authorization"));
        return objectMapper.readTree(sent.getBody().readUtf8());
    }

    @Test
    void isAvailableOnlyWithAKey() {
        assertFalse(provider.isAvailable(new SystemSettingsDTO()));
        assertTrue(provider.isAvailable(config()));
    }

    @Test
    void textToVideoUsesTheFamilysTextModelAndTheRatio() throws Exception {
        JsonNode body = submitted(VideoGenerationRequest.builder()
                .prompt("a red ball bouncing on green grass").mode(VideoCapability.GENERATE)
                .aspectRatio("9:16").durationSeconds(8).build());

        assertEquals("bytedance/seedance-2-6-flash-text-to-video-basic", body.get("model").asText());
        assertEquals("a red ball bouncing on green grass", body.get("prompt").asText());
        assertEquals(8, body.get("duration_seconds").asInt());
        assertEquals("9:16", body.get("aspect_ratio").asText());
        assertFalse(body.has("image_url"));
    }

    @Test
    void imageToVideoSendsTheFrameAndNoRatio() throws Exception {
        JsonNode body = submitted(VideoGenerationRequest.builder()
                .prompt("she turns and smiles").mode(VideoCapability.IMAGE_TO_VIDEO)
                .imageUrl("https://example.com/frame.png").build());

        assertEquals("bytedance/seedance-2-6-flash-image-to-video-basic", body.get("model").asText());
        assertEquals("https://example.com/frame.png", body.get("image_url").asText());
        assertFalse(body.has("aspect_ratio"));
        assertFalse(body.has("duration_seconds"));
    }

    @Test
    void aFullModelIdIsSentAsGiven() throws Exception {
        JsonNode body = submitted(VideoGenerationRequest.builder()
                .prompt("a city at night").mode(VideoCapability.GENERATE).model(" google/veo-3.1-lite ").build());

        assertEquals("google/veo-3.1-lite", body.get("model").asText());
    }

    @Test
    void aRefusedSubmissionKeepsTheApisWords() {
        server.enqueue(new MockResponse().setResponseCode(400).setBody(
                "{\"error\":{\"type\":\"invalid_request_error\",\"message\":\"duration_seconds must be one of 4-30.\"}}"));

        VideoSubmitResult result = provider.submit(VideoGenerationRequest.builder()
                .prompt("x").mode(VideoCapability.GENERATE).durationSeconds(60).build(), config());

        assertFalse(result.isAccepted());
        assertEquals("duration_seconds must be one of 4-30.", result.getErrorMessage());
    }

    @Test
    void pollMapsEveryJobState() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"id\":\"" + JOB + "\",\"status\":\"queued\"}"));
        server.enqueue(new MockResponse().setBody("{\"id\":\"" + JOB + "\",\"status\":\"running\",\"progress\":42.5}"));
        server.enqueue(new MockResponse().setBody("{\"id\":\"" + JOB + "\",\"status\":\"succeeded\",\"results\":"
                + "[{\"artifact_index\":0,\"url\":\"https://api.martllm.com/v1/media/artifacts/" + JOB + "/0\"}]}"));

        assertEquals("pending", provider.checkStatus(JOB, config()).state());
        TaskPollResult running = provider.checkStatus(JOB, config());
        assertEquals("running", running.state());
        assertEquals(Integer.valueOf(42), running.progress());
        TaskPollResult done = provider.checkStatus(JOB, config());
        assertTrue(done.succeeded());
        assertEquals(provider.baseUrl() + "/media/artifacts/" + JOB + "/0", done.videoUrl());

        RecordedRequest poll = server.takeRequest();
        assertEquals("/v1/video/generations/" + JOB, poll.getPath());
        assertEquals("Bearer mart_test", poll.getHeader("Authorization"));
    }

    @Test
    void aFailedJobReportsItsReason() {
        server.enqueue(new MockResponse().setBody("{\"id\":\"" + JOB + "\",\"status\":\"failed\","
                + "\"error\":{\"type\":\"invalid_request_error\",\"message\":\"The prompt was refused.\"}}"));

        TaskPollResult result = provider.checkStatus(JOB, config());

        assertEquals("failed", result.state());
        assertEquals("The prompt was refused.", result.errorMessage());
    }

    @Test
    void aBusyApiIsPolledAgain() {
        server.enqueue(new MockResponse().setResponseCode(503).setBody("<html>busy</html>"));

        assertNull(provider.checkStatus(JOB, config()));
    }

    @Test
    void theKeyGoesOnlyToTheApisOwnFileLinks() {
        String artifact = provider.baseUrl() + "/media/artifacts/" + JOB + "/0";

        assertEquals(Map.of("Authorization", "Bearer mart_test"), provider.downloadHeaders(artifact, config()));
        assertEquals(Map.of(), provider.downloadHeaders("https://cdn.example.com/clip.mp4", config()));
        assertEquals(Map.of(), provider.downloadHeaders(artifact, new SystemSettingsDTO()));
    }
}
