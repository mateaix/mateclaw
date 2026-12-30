package vip.mate.tool.video.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.task.AsyncTaskService.TaskPollResult;

import java.io.IOException;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Tag("media-gen")
class FalVideoProviderTest {

    private final MockWebServer server = new MockWebServer();
    private final FalVideoProvider provider = new FalVideoProvider(new ObjectMapper()) {
        @Override
        String requestUrl(String model, String requestId) {
            return server.url(URI.create(super.requestUrl(model, requestId)).getPath()).toString();
        }
    };

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @ParameterizedTest
    @CsvSource({
            "fal-ai/kling-video/v1.6/pro/text-to-video, /fal-ai/kling-video",
            "fal-ai/luma-dream-machine, /fal-ai/luma-dream-machine",
            "workflows/me/clip/run, /workflows/me/clip"
    })
    void readsARequestUnderItsAppWithoutTheEndpointPath(String model, String app) throws Exception {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\"}"));
        server.enqueue(new MockResponse().setBody("{\"video\":{\"url\":\"https://v3.fal.media/clip.mp4\"}}"));

        TaskPollResult result = provider.checkStatus(model + "|r1", new SystemSettingsDTO());

        assertEquals(app + "/requests/r1/status", server.takeRequest().getPath());
        assertEquals(app + "/requests/r1", server.takeRequest().getPath());
        assertEquals("https://v3.fal.media/clip.mp4", result.videoUrl());
    }

    @Test
    void completedResultRequiresAMediaUrl() {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\"}"));
        server.enqueue(new MockResponse().setBody("{\"video\":{\"url\":null}}"));

        TaskPollResult result = provider.checkStatus("fal-ai/luma-dream-machine|r1", new SystemSettingsDTO());

        assertEquals("failed", result.state());
    }

    @Test
    void temporaryResultFailureCanBePolledAgain() {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\"}"));
        server.enqueue(new MockResponse().setResponseCode(503));

        assertNull(provider.checkStatus("fal-ai/luma-dream-machine|r1", new SystemSettingsDTO()));
    }

    @Test
    void reportsARequestThatCompletedWithAnError() {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\",\"error\":\"Content policy\"}"));
        server.enqueue(new MockResponse().setBody("{\"detail\":\"Content policy\"}"));

        TaskPollResult result = provider.checkStatus("fal-ai/luma-dream-machine|r1", new SystemSettingsDTO());

        assertEquals("failed", result.state());
        assertEquals("Content policy", result.errorMessage());
    }
}
