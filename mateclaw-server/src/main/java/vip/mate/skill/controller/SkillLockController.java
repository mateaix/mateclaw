package vip.mate.skill.controller;

import lombok.RequiredArgsConstructor;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import vip.mate.audit.service.AuditEventService;
import vip.mate.common.result.R;
import vip.mate.exception.MateClawException;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.service.SkillEvolutionPolicy;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

@RestController
@RequestMapping("/api/v1/skills")
@RequiredArgsConstructor
public class SkillLockController {
    private final SkillEvolutionPolicy policy;
    private final AuditEventService audit;

    @Autowired
    private vip.mate.skill.service.SkillEvolutionSuggestionService suggestions;

    @GetMapping("/{id}/suggestions")
    @RequireWorkspaceRole("member")
    public R<java.util.List<vip.mate.skill.service.SkillEvolutionSuggestionService.Suggestion>> suggestions(@PathVariable Long id,
            @RequestHeader(value = "X-Workspace-Id", required = false) Long workspaceId) {
        return R.ok(suggestions.list(id, workspaceId == null ? 1L : workspaceId));
    }
    @PostMapping("/{id}/suggestions/{suggestionId}/dismiss")
    @RequireWorkspaceRole("admin")
    public R<vip.mate.skill.service.SkillEvolutionSuggestionService.Suggestion> dismiss(@PathVariable Long id, @PathVariable Long suggestionId,
            @RequestHeader(value = "X-Workspace-Id", required = false) Long workspaceId) {
        return R.ok(suggestions.decide(id, suggestionId, workspaceId == null ? 1L : workspaceId, false));
    }
    @PostMapping("/{id}/suggestions/{suggestionId}/apply")
    @RequireWorkspaceRole("admin")
    public R<vip.mate.skill.service.SkillEvolutionSuggestionService.Suggestion> apply(@PathVariable Long id, @PathVariable Long suggestionId,
            @RequestHeader(value = "X-Workspace-Id", required = false) Long workspaceId) {
        return R.ok(suggestions.decide(id, suggestionId, workspaceId == null ? 1L : workspaceId, true));
    }

    public record LockRequest(Boolean locked) {}

    @PutMapping("/{id}/lock")
    @RequireWorkspaceRole("admin")
    public R<SkillEntity> setLocked(@PathVariable Long id, @RequestBody LockRequest request,
            @RequestHeader(value = "X-Workspace-Id", required = false) Long workspaceId) {
        if (id <= 0 || request.locked() == null) {
            throw new MateClawException("err.skill.invalid_lock", 400, "A real skill and explicit lock state are required");
        }
        SkillEntity skill = policy.setLocked(id, workspaceId == null ? 1L : workspaceId, request.locked());
        audit.record(request.locked() ? "LOCK" : "UNLOCK", "SKILL", String.valueOf(id),
                skill.getName(), "{\"locked\":" + request.locked() + "}", skill.getWorkspaceId());
        return R.ok(skill);
    }
}
