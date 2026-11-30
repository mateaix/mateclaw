package vip.mate.skill.controller;

import lombok.RequiredArgsConstructor;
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
