package vip.mate.observability;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.Map;
import java.util.Set;

/** One encrypted, versioned document per workspace. Never expose it through the API. */
record LangfuseSettings(long workspaceId, String version, boolean enabled, String host,
                        String publicKey, String secretKey, boolean privateHost,
                        Scope agentScope, Set<Long> agentIds, Content content) {
    enum Scope { ALL, SELECTED }

    record Content(boolean title, boolean chat, boolean llm, boolean reasoning, boolean tools, boolean mcp) {
        static final Content NONE = new Content(false, false, false, false, false, false);
    }

    record Request(long workspaceId, String version, boolean enabled, String host,
                   String publicKey, String secretKey, Scope agentScope, Set<Long> agentIds, Content content) {
        @Override public String toString() { return "Tracing request for workspace " + workspaceId; }
    }

    record View(long workspaceId, String version, boolean enabled, String host, String publicKey,
                boolean hasSecret, Scope agentScope, Set<Long> agentIds, Content content) {}

    static LangfuseSettings disabled(long workspaceId) {
        return new LangfuseSettings(workspaceId, "", false, "", "", "", false, Scope.ALL, Set.of(), Content.NONE);
    }

    View view() {
        return new View(workspaceId, version, enabled, host, publicKey, !secretKey.isBlank(),
                agentScope, agentIds, content);
    }

    boolean allows(long agentId) {
        return enabled && (agentScope == Scope.ALL || agentScope == Scope.SELECTED && agentIds.contains(agentId));
    }

    String endpoint() {
        return host + "/api/public/otel/v1/traces";
    }

    Map<String, String> headers() {
        if (publicKey.startsWith("pk-")) {
            String basic = Base64.getEncoder().encodeToString(
                    (publicKey + ":" + secretKey).getBytes(StandardCharsets.UTF_8));
            return Map.of("Authorization", "Basic " + basic, "x-langfuse-ingestion-version", "4");
        }
        return Map.of("Authorization", "Bearer " + secretKey, "langfuse-project-id", publicKey,
                "x-langfuse-ingestion-version", "4");
    }

    @Override public String toString() { return "LangfuseSettings[workspaceId=" + workspaceId + "]"; }
}
