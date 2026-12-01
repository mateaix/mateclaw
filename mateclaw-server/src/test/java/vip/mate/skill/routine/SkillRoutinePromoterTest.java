package vip.mate.skill.routine;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.NullSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.skill.model.SkillOrigin;
import vip.mate.skill.routine.model.SkillRoutineCandidateEntity;
import vip.mate.skill.routine.repository.SkillRoutineCandidateMapper;
import vip.mate.tool.builtin.SkillManageTool;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.model.MessageEntity;

import java.util.List;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

class SkillRoutinePromoterTest {
    private SkillRoutineCandidateMapper mapper;
    private ConversationService conversations;
    private SkillManageTool tool;
    private ChatModel model;
    private SkillRoutinePromoter promoter;
    private SkillRoutineCandidateEntity candidate;

    @BeforeEach
    void setUp() {
        mapper = mock(SkillRoutineCandidateMapper.class);
        conversations = mock(ConversationService.class);
        tool = mock(SkillManageTool.class);
        model = mock(ChatModel.class);
        AgentGraphBuilder builder = mock(AgentGraphBuilder.class);
        when(builder.buildRuntimeChatModel(any())).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("{\"name\":\"sample\",\"content\":\"Reusable workflow\"}")))));
        promoter = new SkillRoutinePromoter(mapper, conversations, tool,
                mock(ModelConfigService.class), builder, new SkillRoutineProperties(), new ObjectMapper());
        candidate = new SkillRoutineCandidateEntity();
        candidate.setId(1L);
        candidate.setWorkspaceId(7L);
        candidate.setAgentId(2L);
        candidate.setSignature("weekly report");
        candidate.setStatus(SkillRoutineCandidateEntity.STATUS_OBSERVING);
        candidate.setOccurrenceCount(5);
        candidate.setDistinctDayCount(3);
        candidate.setSampleConversations("[\"conversation\"]");
        ConversationEntity conversation = new ConversationEntity();
        conversation.setWorkspaceId(7L);
        when(conversations.findByConversationId("conversation")).thenReturn(conversation);
        MessageEntity message = new MessageEntity();
        message.setRole("user");
        message.setContent("Prepare my weekly report");
        when(conversations.listMessages("conversation")).thenReturn(List.of(message));
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {
            "Error: skill 'sample' already exists.",
            "Error: creation rejected",
            "Security scan BLOCKED: unsafe content",
            "Error: EVOLUTION_SUGGESTED pending approval",
            "Suggestion recorded for review",
            ""
    })
    void unsuccessfulCreationLeavesCandidateObserving(String result) {
        creationReturns(result);
        assertFalse(promoter.promoteCandidate(candidate));
        verify(mapper, never()).updateById(any(SkillRoutineCandidateEntity.class));
        assertObserving();
    }

    @Test
    void successfulCreationPersistsPromotionOnce() {
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.updateById(any(SkillRoutineCandidateEntity.class))).thenReturn(1);
        assertTrue(promoter.promoteCandidate(candidate));
        ArgumentCaptor<SkillRoutineCandidateEntity> written = ArgumentCaptor.forClass(SkillRoutineCandidateEntity.class);
        verify(mapper).updateById(written.capture());
        assertEquals(SkillRoutineCandidateEntity.STATUS_PROMOTED, written.getValue().getStatus());
        assertEquals("sample", written.getValue().getPromotedSkillName());
        assertNotNull(written.getValue().getPromotedAt());
        assertEquals(SkillRoutineCandidateEntity.STATUS_PROMOTED, candidate.getStatus());
        verify(tool).skillManageAs(eq(SkillOrigin.ROUTINE), eq("create"), eq("sample"),
                eq("Reusable workflow"), isNull(), isNull(), isNull(), any(ToolContext.class));
    }

    @Test
    void zeroRowUpdateDoesNotReportOrMutatePromotion() {
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.updateById(any(SkillRoutineCandidateEntity.class))).thenReturn(0);
        assertFalse(promoter.promoteCandidate(candidate));
        assertObserving();
    }

    @Test
    void thrownCreationDoesNotPersistPromotion() {
        when(tool.skillManageAs(any(), anyString(), anyString(), anyString(), isNull(), isNull(), isNull(), any()))
                .thenThrow(new IllegalStateException("write failed"));
        assertThrows(IllegalStateException.class, () -> promoter.promoteCandidate(candidate));
        verify(mapper, never()).updateById(any(SkillRoutineCandidateEntity.class));
        assertObserving();
    }

    @Test
    void thrownCandidateUpdateDoesNotMutateCandidate() {
        creationReturns("Skill 'sample' created successfully (security scan: PASSED).");
        when(mapper.updateById(any(SkillRoutineCandidateEntity.class))).thenThrow(new IllegalStateException("write failed"));
        assertThrows(IllegalStateException.class, () -> promoter.promoteCandidate(candidate));
        assertObserving();
    }

    @Test
    void foreignWorkspaceEvidenceNeverReachesModelOrTool() {
        ConversationEntity foreign = new ConversationEntity();
        foreign.setWorkspaceId(8L);
        when(conversations.findByConversationId("conversation")).thenReturn(foreign);
        assertFalse(promoter.promoteCandidate(candidate));
        verify(conversations, never()).listMessages(anyString());
        verifyNoInteractions(model, tool, mapper);
        assertObserving();
    }

    private void creationReturns(String result) {
        when(tool.skillManageAs(any(), anyString(), anyString(), anyString(), isNull(), isNull(), isNull(), any()))
                .thenReturn(result);
    }

    private void assertObserving() {
        assertEquals(SkillRoutineCandidateEntity.STATUS_OBSERVING, candidate.getStatus());
        assertNull(candidate.getPromotedSkillName());
        assertNull(candidate.getPromotedAt());
    }
}
