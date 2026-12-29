package vip.mate.agentgraph.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.agentgraph.config.AgentGraphProperties;
import vip.mate.common.result.R;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

/** Discovery only. No workflow definitions, credentials or execution parameters are exposed. */
@RestController
@RequiredArgsConstructor
public class AgentGraphFeaturesController {
    private final AgentGraphProperties properties;

    public record Features(boolean enabled, boolean chatEnabled, boolean openApiEnabled) {}

    @GetMapping("/api/v1/agent-graph-features")
    @RequireWorkspaceRole("viewer")
    public R<Features> features() {
        return R.ok(new Features(properties.enabled(), properties.chatAvailable(), properties.openApiAvailable()));
    }
}
