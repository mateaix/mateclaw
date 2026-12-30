package vip.mate.tool.image.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.task.AsyncTaskService.TaskPollResult;

import java.io.IOException;
import java.net.URI;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

@Tag("media-gen")
class FalImageProviderTest {

    private final MockWebServer server = new MockWebServer();
    private final FalImageProvider provider = new FalImageProvider(new ObjectMapper()) {
        @Override
        String requestUrl(String model, String requestId) {
            return server.url(URI.create(super.requestUrl(model, requestId)).getPath()).toString();
        }
    };

    private final SystemSettingsDTO config = new SystemSettingsDTO();

    @BeforeEach
    void setUp() {
        config.setFalApiKey("test");
    }

    @AfterEach
    void tearDown() throws IOException {
        server.shutdown();
    }

    @Test
    void readsARequestUnderItsAppWithoutTheEndpointPath() throws Exception {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\"}"));
        server.enqueue(new MockResponse().setBody("{\"images\":[{\"url\":\"https://v3.fal.media/image.jpg\"}]}"));

        TaskPollResult result = provider.checkStatus("fal-ai/flux/dev|r1", config);

        assertEquals("/fal-ai/flux/requests/r1/status", server.takeRequest().getPath());
        assertEquals("/fal-ai/flux/requests/r1", server.takeRequest().getPath());
        assertEquals("https://v3.fal.media/image.jpg", result.imageUrl());
    }

    @Test
    void completedResultRequiresAMediaUrl() {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\"}"));
        server.enqueue(new MockResponse().setBody("{\"images\":[{\"url\":null}]}"));

        TaskPollResult result = provider.checkStatus("fal-ai/flux/dev|r1", config);

        assertEquals("failed", result.state());
    }

    @Test
    void temporaryResultFailureCanBePolledAgain() {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\"}"));
        server.enqueue(new MockResponse().setResponseCode(503));

        assertNull(provider.checkStatus("fal-ai/flux/dev|r1", config));
    }

    @Test
    void reportsARequestThatCompletedWithAnError() {
        server.enqueue(new MockResponse().setBody("{\"status\":\"COMPLETED\",\"error\":\"Content policy\"}"));
        server.enqueue(new MockResponse().setBody("{\"detail\":\"Content policy\"}"));

        TaskPollResult result = provider.checkStatus("fal-ai/flux/dev|r1", config);

        assertEquals("failed", result.state());
        assertEquals("Content policy", result.errorMessage());
    }
}
