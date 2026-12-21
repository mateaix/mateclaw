package vip.mate.tts.provider;

import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.stereotype.Component;
import vip.mate.llm.service.ModelProviderService;
import vip.mate.system.model.SystemSettingsDTO;
import vip.mate.tts.TtsProvider;
import vip.mate.tts.TtsRequest;
import vip.mate.tts.TtsResult;

import java.net.URI;
import java.util.List;
import java.util.Set;

@Slf4j
@Component
@RequiredArgsConstructor
public class OpenAiTtsProvider implements TtsProvider {

    private final ModelProviderService modelProviderService;
    private final ObjectMapper objectMapper;

    static final String REALTIME_MODEL = "gpt-realtime-2.1-mini";
    static final List<String> REALTIME_VOICES = List.of("alloy", "ash", "ballad", "coral", "echo",
            "sage", "shimmer", "verse", "marin", "cedar");
    private static final String DEFAULT_VOICE = "alloy";

    @Override
    public String id() {
        return "openai";
    }

    @Override
    public String label() {
        return "OpenAI TTS";
    }

    @Override
    public boolean requiresCredential() {
        return true;
    }

    @Override
    public int autoDetectOrder() {
        return 200;
    }

    @Override
    public boolean isAvailable(SystemSettingsDTO config) {
        try {
            return modelProviderService.isProviderConfigured("openai");
        } catch (Exception e) {
            return false;
        }
    }

    @Override
    public List<String> availableVoices() {
        return List.of("alloy", "ash", "coral", "echo", "fable", "onyx", "nova", "sage", "shimmer",
                "ballad", "verse", "marin", "cedar");
    }

    @Override
    public String defaultVoice() {
        return DEFAULT_VOICE;
    }

    @Override
    public TtsResult synthesize(TtsRequest request, SystemSettingsDTO config) {
        try {
            var provider = modelProviderService.getProviderConfig("openai");
            String key = provider.getApiKey();
            if (key == null || key.isBlank()) return TtsResult.failure("OpenAI API Key 未配置");
            String model = value(request.getModel(), config.getTtsOpenaiModel());
            Route route = route(provider.getBaseUrl(), config.getTtsOpenaiProtocol(), model);
            String saved = value(config.getTtsDefaultVoice(), DEFAULT_VOICE);
            String voice = value(request.getVoice(), availableVoices().contains(saved) ? saved : DEFAULT_VOICE);
            if (route.realtime()) {
                if (!REALTIME_VOICES.contains(voice) && route.official()) {
                    if (request.getVoice() != null && !request.getVoice().isBlank()) {
                        return TtsResult.failure("Unsupported Realtime voice: " + voice);
                    }
                    voice = DEFAULT_VOICE;
                }
                return new OpenAiRealtimeTtsTransport(objectMapper).synthesize(route, key, voice, request);
            }
            return new OpenAiSpeechTransport(objectMapper).synthesize(route.base() + "/audio/speech",
                    key, route.model(), voice, request);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return TtsResult.failure("OpenAI TTS interrupted");
        } catch (Exception e) {
            log.warn("OpenAI TTS failed: {}", e.getClass().getSimpleName());
            return TtsResult.failure("OpenAI TTS: " + e.getMessage());
        }
    }

    private static String value(String text, String fallback) {
        return text == null || text.isBlank() ? fallback : text.strip();
    }

    record Route(String base, String model, boolean realtime, boolean official) {}

    static Route route(String baseUrl, String protocol, String model) {
        String base = value(baseUrl, "https://api.openai.com").replaceFirst("/+$", "");
        URI uri = URI.create(base);
        if (uri.getHost() == null || !Set.of("https", "http").contains(uri.getScheme())
                || uri.getQuery() != null || uri.getFragment() != null || uri.getUserInfo() != null) {
            throw new IllegalArgumentException("Invalid OpenAI TTS base URL");
        }
        boolean official = "api.openai.com".equalsIgnoreCase(uri.getHost());
        if (!base.matches(".*/v[0-9]+(?:beta[0-9]*)?")) base += "/v1";
        String selected = value(model, "");
        boolean realtime = switch (value(protocol, "auto")) {
            case "realtime" -> true;
            case "speech" -> false;
            case "auto" -> selected.isEmpty() ? official : selected.startsWith("gpt-realtime");
            default -> throw new IllegalArgumentException("Unknown OpenAI TTS protocol");
        };
        return new Route(base, value(selected, realtime ? REALTIME_MODEL : "tts-1"), realtime, official);
    }
}
