package vip.mate.tts.provider;

import cn.hutool.http.HttpRequest;
import cn.hutool.http.HttpResponse;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import vip.mate.tts.TtsRequest;
import vip.mate.tts.TtsResponseDiagnostics;
import vip.mate.tts.TtsResult;

@RequiredArgsConstructor
final class OpenAiSpeechTransport {
    private final ObjectMapper objectMapper;

    TtsResult synthesize(String url, String apiKey, String model, String voice, TtsRequest request) {
        ObjectNode body = objectMapper.createObjectNode();
        body.put("model", model);
        body.put("input", request.getText());
        body.put("voice", voice);
        body.put("response_format", "mp3");
        if (request.getSpeed() != null && request.getSpeed() != 1.0) {
            body.put("speed", request.getSpeed());
        }

        try (HttpResponse response = HttpRequest.post(url)
                .header("Authorization", "Bearer " + apiKey)
                .header("Content-Type", "application/json")
                .body(body.toString())
                .timeout(60_000)
                .execute()) {

            if (response.getStatus() != 200) {
                return TtsResult.failure(TtsResponseDiagnostics.failureMessage(
                        "OpenAI TTS", url, response.getStatus(), response.body()));
            }
            byte[] data = response.bodyBytes();
            return data == null || data.length == 0 ? TtsResult.failure("Empty Speech response")
                    : TtsResult.success(data, "audio/mpeg", "mp3");
        }
    }
}
