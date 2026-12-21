package vip.mate.tts.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import okhttp3.WebSocket;
import okhttp3.WebSocketListener;
import okhttp3.mockwebserver.MockResponse;
import okhttp3.mockwebserver.MockWebServer;
import org.junit.jupiter.api.Test;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.tts.TtsRequest;
import vip.mate.tts.TtsResult;

import java.io.ByteArrayInputStream;
import java.util.ArrayList;
import java.util.List;
import javax.sound.sampled.AudioSystem;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.RETURNS_DEEP_STUBS;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static vip.mate.tts.provider.OpenAiTtsProvider.route;

class OpenAiTtsTransportTest {
    private final ObjectMapper mapper = new ObjectMapper();
    private final ModelProviderService models = mock(ModelProviderService.class, RETURNS_DEEP_STUBS);
    private final OpenAiTtsProvider provider = new OpenAiTtsProvider(models, mapper);
    private final SystemSettingsDTO settings = new SystemSettingsDTO();
    private final List<String> messages = new ArrayList<>();

    @Test
    void routesByExactHostAndPreservesProxyPaths() {
        for (String suffix : List.of("", "/", "/v1", "/v1/")) {
            var official = route("https://api.openai.com" + suffix, "auto", "");
            assertEquals("https://api.openai.com/v1", official.base());
            assertTrue(official.realtime());
            assertEquals("gpt-realtime-2.1-mini", official.model());
        }
        var proxy = route("https://api.openai.com.example/proxy/v1/", null, null);
        assertFalse(proxy.realtime());
        assertEquals("tts-1", proxy.model());
        assertEquals("https://api.openai.com.example/proxy/v1", proxy.base());
        assertFalse(route(null, "speech", "").realtime());
        assertFalse(route(null, "auto", "tts-1").realtime());
        assertTrue(route("https://example.org", "realtime", "custom").realtime());
    }

    private void configure(MockWebServer server) {
        when(models.getProviderConfig("openai").getBaseUrl()).thenReturn(server.url("/proxy/v1/").toString());
        when(models.getProviderConfig("openai").getApiKey()).thenReturn("test-key");
    }

    @Test
    void speechUsesCustomModelAndRequestOverride() throws Exception {
        try (var server = new MockWebServer()) {
            configure(server);
            settings.setTtsOpenaiModel("custom-voice-model");
            for (String id : List.of("", "override")) {
                server.enqueue(new MockResponse().setBody("audio"));
                var result = provider.synthesize(TtsRequest.builder().text("Hello").model(id).build(), settings);
                assertTrue(result.isSuccess(), result.getErrorMessage());
                var request = server.takeRequest();
                assertEquals("/proxy/v1/audio/speech", request.getPath());
                assertEquals("Bearer test-key", request.getHeader("Authorization"));
                assertEquals(id.isEmpty() ? "custom-voice-model" : id,
                        mapper.readTree(request.getBody().readUtf8()).path("model").asText());
            }
        }
    }

    private TtsResult realtime(String... events) throws Exception {
        try (var server = new MockWebServer()) {
            configure(server);
            settings.setTtsOpenaiProtocol("realtime");
            server.enqueue(new MockResponse().withWebSocketUpgrade(new WebSocketListener() {
                @Override
                public void onMessage(WebSocket ws, String text) {
                    messages.add(text);
                    if (messages.size() == 2) {
                        for (String event : events) ws.send(event);
                    }
                }

                @Override
                public void onClosing(WebSocket ws, int code, String reason) {
                    ws.close(code, reason);
                }
            }));
            var result = provider.synthesize(TtsRequest.builder().text("Hello").speed(2.0).build(), settings);
            assertEquals("/proxy/v1/realtime?model=gpt-realtime-2.1-mini", server.takeRequest().getPath());
            return result;
        }
    }

    @Test
    void combinesAudioDeltasIntoPlayableWav() throws Exception {
        var result = realtime("{\"type\":\"response.output_audio.delta\",\"delta\":\"AQI=\"}",
                "{\"type\":\"response.output_audio.delta\",\"delta\":\"AwQ=\"}",
                "{\"type\":\"response.done\",\"response\":{\"status\":\"completed\"}}");
        assertTrue(result.isSuccess(), result.getErrorMessage());
        assertEquals(1.5, mapper.readTree(messages.getFirst()).at("/session/audio/output/speed").asDouble());
        assertEquals("Hello", mapper.readTree(messages.getLast()).at("/response/input/0/content/0/text").asText());
        assertEquals("audio/wav", result.getContentType());
        try (var audio = AudioSystem.getAudioInputStream(new ByteArrayInputStream(result.getAudioData()))) {
            assertEquals(24000f, audio.getFormat().getSampleRate());
            assertArrayEquals(new byte[]{1, 2, 3, 4}, audio.readAllBytes());
        }
    }

    @Test
    void rejectsPartialAudio() throws Exception {
        assertFalse(realtime("{\"type\":\"response.output_audio.delta\",\"delta\":\"AQI=\"}",
                "{\"type\":\"response.done\",\"response\":{\"status\":\"incomplete\"}}").isSuccess());
    }

    @Test
    void rejectsEmptyAudio() throws Exception {
        assertFalse(realtime("{\"type\":\"response.done\",\"response\":{\"status\":\"completed\"}}").isSuccess());
    }

    @Test
    void reportsRealtimeFailure() throws Exception {
        assertTrue(realtime("{\"type\":\"error\",\"error\":{\"message\":\"unsupported model\"}}")
                .getErrorMessage().contains("unsupported model"));
    }
}
