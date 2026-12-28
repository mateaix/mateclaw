package vip.mate.agentgraph.openapi;

import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.CacheControl;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.openapi.OpenKeys.Create;
import vip.mate.agentgraph.openapi.OpenKeys.Issued;
import vip.mate.agentgraph.openapi.OpenKeys.Settings;
import vip.mate.common.result.R;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import static vip.mate.agentgraph.chat.ChatDtos.id;

@RestController
@RequiredArgsConstructor
@RequestMapping("/api/v1/agent-graphs/{graph}/api")
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = {"enabled", "open-api.enabled"}, havingValue = "true")
public class KeyAdminController {
    private final OpenKeys keys;
    public record Switch(Boolean enabled) {}

    @ExceptionHandler(AgentGraphProblem.class)
    public ResponseEntity<R<Void>> problem(AgentGraphProblem error) {
        return ResponseEntity.status(error.getStatus()).body(R.fail(error.getStatus(), error.getMessage()));
    }

    @GetMapping
    @RequireWorkspaceRole("admin")
    public R<Settings> settings(@RequestHeader("X-Workspace-Id") String ws, @PathVariable String graph) {
        return R.ok(keys.settings(id(ws), id(graph)));
    }

    @PutMapping
    @RequireWorkspaceRole("admin")
    public R<Void> toggle(@RequestHeader("X-Workspace-Id") String ws, @PathVariable String graph,
                          @RequestBody Switch body) {
        if (body.enabled() == null) throw AgentGraphProblem.invalid("enabled");
        keys.service(id(ws), id(graph), body.enabled());
        return R.ok();
    }

    @PostMapping("/keys")
    @RequireWorkspaceRole("admin")
    public ResponseEntity<R<Issued>> issue(@RequestHeader("X-Workspace-Id") String ws, @PathVariable String graph,
                                           @RequestBody Create body, Authentication auth) {
        if (auth == null || !(auth.getDetails() instanceof Long owner)) throw OpenKeys.unauthorized();
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(R.ok(keys.issue(id(ws), id(graph), owner, body)));
    }

    @PostMapping("/keys/{key}/{action}")
    @RequireWorkspaceRole("admin")
    public R<Void> change(@RequestHeader("X-Workspace-Id") String ws, @PathVariable String graph,
                          @PathVariable String key, @PathVariable String action) {
        keys.change(id(ws), id(graph), id(key), action);
        return R.ok();
    }
}
