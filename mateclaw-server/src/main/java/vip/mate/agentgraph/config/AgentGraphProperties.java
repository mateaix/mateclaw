package vip.mate.agentgraph.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("mateclaw.agent-graph")
public record AgentGraphProperties(
        boolean enabled,
        boolean chatEnabled,
        @DefaultValue OpenApi openApi,
        @DefaultValue Execution execution) {

    public record OpenApi(boolean enabled) {}

    public record Execution(
            @DefaultValue("10") int maxConcurrentRuns,
            @DefaultValue("256") int maxSteps,
            @DefaultValue("300") int timeoutSeconds,
            @DefaultValue("120") int nodeTimeoutSeconds) {
        public Execution {
            if (maxConcurrentRuns < 1 || maxSteps < 1 || timeoutSeconds < 1 || nodeTimeoutSeconds < 1) {
                throw new IllegalArgumentException("AgentGraph execution limits must be positive");
            }
        }
    }

    public boolean chatAvailable() {
        return enabled && chatEnabled;
    }

    public boolean openApiAvailable() {
        return enabled && openApi.enabled();
    }
}
