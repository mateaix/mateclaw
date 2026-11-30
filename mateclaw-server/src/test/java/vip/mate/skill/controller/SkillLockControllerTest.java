package vip.mate.skill.controller;

import org.junit.jupiter.api.Test;
import vip.mate.audit.service.AuditEventService;
import vip.mate.exception.MateClawException;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.service.SkillEvolutionPolicy;
import vip.mate.workspace.core.annotation.RequireWorkspaceRole;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillLockControllerTest {
    @Test
    void lockManagementRequiresAdminAndUsesTrustedWorkspace() throws Exception {
        var policy = mock(SkillEvolutionPolicy.class);
        var audit = mock(AuditEventService.class);
        var controller = new SkillLockController(policy, audit);
        var skill = new SkillEntity(); skill.setId(7L); skill.setWorkspaceId(2L); skill.setName("sample"); skill.setLocked(true);
        when(policy.setLocked(7L, 2L, true)).thenReturn(skill);
        assertEquals(skill, controller.setLocked(7L, new SkillLockController.LockRequest(true), 2L).getData());
        verify(policy).setLocked(7L, 2L, true);
        verify(audit).record("LOCK", "SKILL", "7", "sample", "{\"locked\":true}", 2L);
        assertEquals("admin", SkillLockController.class.getMethod("setLocked", Long.class,
                SkillLockController.LockRequest.class, Long.class).getAnnotation(RequireWorkspaceRole.class).value());
    }

    @Test
    void missingStateAndVirtualSkillNeverReachSetter() {
        var policy = mock(SkillEvolutionPolicy.class);
        var controller = new SkillLockController(policy, mock(AuditEventService.class));
        assertThrows(MateClawException.class, () -> controller.setLocked(7L, new SkillLockController.LockRequest(null), 1L));
        assertThrows(MateClawException.class, () -> controller.setLocked(-1L, new SkillLockController.LockRequest(true), 1L));
        verifyNoInteractions(policy);
    }
}
