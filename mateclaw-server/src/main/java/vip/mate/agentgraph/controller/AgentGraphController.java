package vip.mate.agentgraph.controller;

import com.fasterxml.jackson.databind.JsonNode;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.format.annotation.DateTimeFormat;
import org.springframework.format.annotation.DateTimeFormat.ISO;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.DeleteMapping;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.PutMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestHeader;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import vip.mate.agentgraph.adapter.GraphResourceAccess;
import vip.mate.agentgraph.adapter.GraphResourceAccess.Options;
import vip.mate.agentgraph.dto.AgentGraphDtos.Detail;
import vip.mate.agentgraph.dto.AgentGraphDtos.Issue;
import vip.mate.agentgraph.dto.AgentGraphDtos.Metadata;
import vip.mate.agentgraph.dto.AgentGraphDtos.Page;
import vip.mate.agentgraph.dto.AgentGraphDtos.RunnableGraph;
import vip.mate.agentgraph.dto.AgentGraphDtos.Summary;
import vip.mate.agentgraph.dto.AgentGraphDtos.Version;
import vip.mate.agentgraph.dto.PreviewDtos;
import vip.mate.agentgraph.dto.PreviewDtos.Info;
import vip.mate.agentgraph.dto.PreviewDtos.Reply;
import vip.mate.agentgraph.dto.PreviewDtos.Request;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.exception.AgentGraphProblem;
import vip.mate.agentgraph.service.AgentGraphCatalog;
import vip.mate.agentgraph.service.PreviewHistory;
import vip.mate.agentgraph.service.PreviewService;
import vip.mate.common.result.R;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import java.time.LocalDateTime;
import java.util.List;

@RestController
@RequestMapping("/api/v1/agent-graphs")
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class AgentGraphController {
    private final AgentGraphCatalog catalog;
    private final GraphResourceAccess resources;
    private final PreviewService previews;
    private final PreviewHistory history;

    // Match the role interceptor's decimal workspace header without accepting its fallback.
    private long scope(String workspace) {
        try {
            long id = Long.parseLong(workspace);
            if (id > 0) return id;
        } catch (NumberFormatException ignored) {
            // Reject malformed identifiers.
        }
        throw AgentGraphProblem.invalid("workspaceId");
    }

    private long actor(Authentication auth) {
        if (auth != null && auth.getDetails() instanceof Long id) return id;
        throw new AgentGraphProblem(403, "forbidden", null, "actor");
    }

    @ExceptionHandler(AgentGraphProblem.class)
    public ResponseEntity<R<Issue>> problem(AgentGraphProblem error) {
        var issue = new Issue(error.getMessage(), error.getNodeId(), error.getField(),
                "agentGraph.errors." + error.getMessage());
        R<Issue> response = R.fail(error.getStatus(), error.getMessage());
        response.setData(issue);
        return ResponseEntity.status(error.getStatus()).body(response);
    }

    @GetMapping
    @RequireWorkspaceRole("admin")
    public R<Page<Summary>> list(@RequestHeader("X-Workspace-Id") String workspace,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "active") String status,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "12") int size) {
        return R.ok(catalog.list(scope(workspace), q, status, page, size));
    }

    @GetMapping("/runnable")
    @RequireWorkspaceRole("member")
    public R<Page<RunnableGraph>> runnable(@RequestHeader("X-Workspace-Id") String workspace,
            @RequestParam(defaultValue = "") String q,
            @RequestParam(defaultValue = "1") int page,
            @RequestParam(defaultValue = "12") int size) {
        return R.ok(catalog.runnable(scope(workspace), q, page, size));
    }

    @PostMapping
    @RequireWorkspaceRole("admin")
    public R<Detail> create(@RequestHeader("X-Workspace-Id") String workspace,
            Authentication auth,
            @RequestBody Metadata meta) {
        return R.ok(catalog.create(scope(workspace), actor(auth), meta));
    }

    @PostMapping("/import")
    @RequireWorkspaceRole("admin")
    public R<Detail> importDefinition(@RequestHeader("X-Workspace-Id") String workspace,
            Authentication auth,
            @RequestBody JsonNode input) {
        return R.ok(catalog.importDefinition(scope(workspace), actor(auth), input));
    }

    @GetMapping("/{id}")
    @RequireWorkspaceRole("admin")
    public R<Detail> detail(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        return R.ok(catalog.detail(scope(workspace), id));
    }

    @GetMapping("/{id}/export")
    @RequireWorkspaceRole("admin")
    public R<JsonNode> exportDefinition(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        return R.ok(catalog.detail(scope(workspace), id).definition());
    }

    @PutMapping("/{id}")
    @RequireWorkspaceRole("admin")
    public R<Detail> edit(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id,
            @RequestBody Metadata meta) {
        return R.ok(catalog.edit(scope(workspace), id, meta));
    }

    @PutMapping("/{id}/draft")
    @RequireWorkspaceRole("admin")
    public R<Detail> draft(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id,
            @RequestBody JsonNode input) {
        return R.ok(catalog.saveDraft(scope(workspace), id, input));
    }

    @PostMapping("/{id}/copy")
    @RequireWorkspaceRole("admin")
    public R<Detail> copy(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id,
            Authentication auth,
            @RequestBody Metadata meta) {
        return R.ok(catalog.copy(scope(workspace), actor(auth), id, meta));
    }

    @ExceptionHandler(GraphFault.class)
    public ResponseEntity<R<Issue>> compilation(GraphFault fault) {
        R<Issue> response = R.fail(422, fault.issue().code());
        response.setData(fault.issue());
        return ResponseEntity.unprocessableEntity().body(response);
    }

    @GetMapping("/resources")
    @RequireWorkspaceRole("admin")
    public R<Options> resources(@RequestHeader("X-Workspace-Id") String workspace) {
        return R.ok(resources.options(scope(workspace)));
    }

    @PostMapping("/{id}/preview")
    @RequireWorkspaceRole("admin")
    public R<PreviewDtos.Detail> preview(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id, Authentication auth, @RequestBody Request request) {
        return R.ok(previews.start(scope(workspace), id, actor(auth), request));
    }

    @GetMapping("/{id}/runs")
    @RequireWorkspaceRole("admin")
    public R<Page<Info>> runs(@RequestHeader("X-Workspace-Id") String workspace, @PathVariable long id,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) LocalDateTime from,
            @RequestParam(required = false) @DateTimeFormat(iso = ISO.DATE_TIME) LocalDateTime to,
            @RequestParam(defaultValue = "") String status, @RequestParam(defaultValue = "") String source,
            @RequestParam(required = false) Integer revision,
            @RequestParam(defaultValue = "1") int page, @RequestParam(defaultValue = "12") int size) {
        return R.ok(history.list(scope(workspace), id, from, to, status, source, revision, page, size));
    }

    @GetMapping("/{id}/runs/{runId}")
    @RequireWorkspaceRole("admin")
    public R<PreviewDtos.Detail> run(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id, @PathVariable long runId, Authentication auth) {
        return R.ok(previews.detail(scope(workspace), id, actor(auth), runId));
    }

    @PostMapping("/{id}/runs/{runId}/resume")
    @RequireWorkspaceRole("admin")
    public R<PreviewDtos.Detail> resume(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id, @PathVariable long runId, Authentication auth, @RequestBody Reply reply) {
        return R.ok(previews.resume(scope(workspace), id, actor(auth), runId, reply));
    }

    @PostMapping("/{id}/runs/{runId}/stop")
    @RequireWorkspaceRole("admin")
    public R<PreviewDtos.Detail> stop(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id, @PathVariable long runId, Authentication auth) {
        return R.ok(previews.stop(scope(workspace), id, actor(auth), runId));
    }

    @PostMapping("/{id}/publish")
    @RequireWorkspaceRole("admin")
    public R<Integer> publish(@RequestHeader("X-Workspace-Id") String workspace, @PathVariable long id,
            Authentication auth, @RequestParam(required = false) String note) {
        return R.ok(catalog.snapshot(scope(workspace), id, actor(auth), note));
    }

    @PostMapping("/{id}/validate")
    @RequireWorkspaceRole("admin")
    public R<List<Issue>> validate(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        return R.ok(catalog.validate(scope(workspace), id));
    }

    @PostMapping("/{id}/enable")
    @RequireWorkspaceRole("admin")
    public R<Void> enable(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        catalog.enable(scope(workspace), id, true);
        return R.ok();
    }

    @PostMapping("/{id}/disable")
    @RequireWorkspaceRole("admin")
    public R<Void> disable(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        catalog.enable(scope(workspace), id, false);
        return R.ok();
    }

    @PostMapping("/{id}/archive")
    @RequireWorkspaceRole("admin")
    public R<Void> archive(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        catalog.archive(scope(workspace), id, true);
        return R.ok();
    }

    @PostMapping("/{id}/unarchive")
    @RequireWorkspaceRole("admin")
    public R<Void> unarchive(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        catalog.archive(scope(workspace), id, false);
        return R.ok();
    }

    @DeleteMapping("/{id}")
    @RequireWorkspaceRole("admin")
    public R<Void> delete(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        catalog.delete(scope(workspace), id);
        return R.ok();
    }

    @GetMapping("/{id}/versions")
    @RequireWorkspaceRole("admin")
    public R<List<Version>> versions(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id) {
        return R.ok(catalog.versions(scope(workspace), id));
    }

    @GetMapping("/{id}/versions/{revision}")
    @RequireWorkspaceRole("admin")
    public R<JsonNode> version(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id,
            @PathVariable int revision) {
        return R.ok(catalog.version(scope(workspace), id, revision));
    }

    @PostMapping("/{id}/versions/{revision}/restore")
    @RequireWorkspaceRole("admin")
    public R<Detail> restore(@RequestHeader("X-Workspace-Id") String workspace,
            @PathVariable long id,
            @PathVariable int revision) {
        return R.ok(catalog.restore(scope(workspace), id, revision));
    }
}
