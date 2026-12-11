package vip.mate.agent.runtime.dsh;

import com.fasterxml.jackson.databind.JsonNode;
import java.io.IOException;
import java.util.Map;

/** Validates the wire protocol independently of the installed package release. */
public final class DshSdkCompatibility {
    private DshSdkCompatibility() { }

    public static Map<String, Object> inspect(JsonNode result) throws IOException {
        JsonNode server = result.path("serverInfo");
        if (!"deepseek-harness-sdk-runtime".equals(server.path("name").asText()))
            throw new IOException("DSH_HANDSHAKE_IDENTITY_MISMATCH");
        String version = server.path("version").asText("");
        if (version.isBlank()) return Map.of("status", "LEGACY_UNVERIFIED", "protocolVersion", "unknown", "sessionResume", "UNVERIFIED");
        // The reviewed SDK protocol has its own version, not the npm package version.
        if (!"0.0.1".equals(version)) throw new IOException("DSH_PROTOCOL_UNSUPPORTED: " + version);
        return Map.of("status", "COMPATIBLE", "protocolVersion", version,
                "sessionResume", "PROBE_ON_USE", "releaseValidation", "HANDSHAKE_ONLY");
    }
}
