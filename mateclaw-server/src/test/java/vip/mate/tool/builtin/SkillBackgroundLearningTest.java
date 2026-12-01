package vip.mate.tool.builtin;

import org.junit.jupiter.api.*;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.context.ApplicationEventPublisher;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.skill.model.SkillOrigin;
import vip.mate.skill.runtime.*;
import vip.mate.skill.service.*;
import vip.mate.skill.workspace.SkillWorkspaceManager;
import java.util.Map;
import java.util.function.Supplier;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.mockito.ArgumentMatchers.*;

class SkillBackgroundLearningTest {
    SkillManageTool tool;
    SkillEvolutionPolicy policy;
    ToolContext context;
    @BeforeEach void setup() {
        tool=spy(new SkillManageTool(mock(SkillService.class),mock(SkillFileService.class),
                mock(SkillSecurityService.class),mock(SkillWorkspaceManager.class),
                mock(SkillRuntimeService.class),mock(ApplicationEventPublisher.class)));
        policy=mock(SkillEvolutionPolicy.class);tool.setEvolutionPolicy(policy);
        context=ChatOrigin.from(new ToolContext(Map.of())).withWorkspace(7L,null).toToolContext();
    }
    @Test void trustedBackgroundCreateUsesAdmissionAndReturnsTypedDeferralWithoutDispatch() {
        when(policy.executeBackgroundCreate(eq(7L),any())).thenReturn(new SkillLearningResult(SkillLearningResult.Status.DEFERRED,"capacity"));
        assertEquals(SkillLearningResult.Status.DEFERRED,tool.learnAs(SkillOrigin.ROUTINE,"create","sample","content",null,null,context).status());
        verify(tool,never()).skillManageAs(any(),any(),any(),any(),any(),any(),any(),any());
    }
    @Test void patchesRemainAvailableAtCapacityButUseExistingProtection() {
        doReturn("Skill 'sample' patched successfully (security scan: PASSED).").when(tool)
                .skillManageAs(eq(SkillOrigin.AGENT),eq("patch"),eq("sample"),any(),any(),any(),any(),eq(context));
        assertTrue(tool.learnAs(SkillOrigin.AGENT,"patch","sample",null,"old","new",context).applied());
        verify(policy,never()).executeBackgroundCreate(any(),any());
    }
    @Test void rejectedAndSuggestedResponsesAreNeverApplied() {
        for(String response: new String[]{"Suggestion saved","Error: suggestion saved","Security scan BLOCKED","Skill 'other' created successfully (security scan: PASSED)."}) {
            assertFalse(SkillLearningResult.fromToolResponse("create","sample",response).applied());
        }
        assertFalse(SkillLearningResult.fromToolResponse("create","sample",null).applied());
    }
    @Test void successfulCreateRunsInsideBudgetCallbackAndUnsupportedBackgroundActionsFailClosed() {
        when(policy.executeBackgroundCreate(eq(7L),any())).thenAnswer(c->((Supplier<?>)c.getArgument(1)).get());
        doReturn("Skill 'sample' created successfully (security scan: PASSED).").when(tool)
                .skillManageAs(eq(SkillOrigin.ROUTINE),eq("create"),eq("sample"),any(),any(),any(),any(),eq(context));
        assertTrue(tool.learnAs(SkillOrigin.ROUTINE,"create","sample","content",null,null,context).applied());
        assertFalse(tool.learnAs(SkillOrigin.USER,"create","sample","content",null,null,context).applied());
        assertFalse(tool.learnAs(SkillOrigin.AGENT,"delete","sample",null,null,null,context).applied());
    }
}
