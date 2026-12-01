package vip.mate.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.memory.MemoryProperties;
import vip.mate.memory.event.ConversationCompletedEvent;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.model.MessageEntity;
import vip.mate.workspace.document.WorkspaceFileService;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class MemorySummarizationOwnerSafetyTest {
    private final ConversationService conversations = mock(ConversationService.class);
    private final WorkspaceFileService files = mock(WorkspaceFileService.class);
    private final ChatModel model = mock(ChatModel.class);
    private final ModelConfigService models = mock(ModelConfigService.class);
    private final AgentGraphBuilder builder = mock(AgentGraphBuilder.class);
    private final StructuredMemoryService structured = mock(StructuredMemoryService.class);
    private final MemoryProperties properties = new MemoryProperties();
    private MemorySummarizationService service;

    @BeforeEach
    void setUp() {
        service = new MemorySummarizationService(conversations, files, models, builder, properties,
                new ObjectMapper(), structured);
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void manualExtractionUsesPersistedPersonalOwnerRegardlessOfInjectionFlag(boolean lifecycle) {
        properties.setLifecycleMediatorEnabled(lifecycle);
        source("alice", "console-session");
        enableExtraction("console-session");
        service.analyzeAndUpdateMemory(7L, "console-session");
        assertPersonalWrite("user:alice");
    }

    @ParameterizedTest
    @ValueSource(strings = {"user:alice", "system", ""})
    void consoleBackgroundExtractionCannotDowngradeToShared(String owner) {
        source("alice", "console-session");
        enableExtraction("console-session");
        service.analyzeAndUpdateMemory(7L, "console-session", owner);
        assertPersonalWrite("user:alice");
    }

    @Test
    void missingBackgroundOwnerIsRecoveredForConsoleConversation() {
        source("alice", "console-session");
        enableExtraction("console-session");
        service.analyzeAndUpdateMemory(7L, "console-session", null);
        assertPersonalWrite("user:alice");
    }

    @Test
    void foreignExplicitConsoleOwnerIsRejectedBeforeReadingMessages() {
        source("alice", "console-session");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "console-session", "user:bob"));
        assertNoTranscriptOrMemoryAccess("console-session");
    }

    @Test
    void missingSourceIsRejectedBeforeReadingMessages() {
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "missing"));
        assertNoTranscriptOrMemoryAccess("missing");
    }

    @ParameterizedTest
    @ValueSource(booleans = {true, false})
    void wrongAgentIsRejectedForBothEntryPoints(boolean background) {
        source("alice", "console-session").setAgentId(99L);
        assertThrows(IllegalArgumentException.class, () -> {
            if (background) {
                service.analyzeAndUpdateMemory(7L, "console-session", "user:alice");
            } else {
                service.analyzeAndUpdateMemory(7L, "console-session");
            }
        });
        assertNoTranscriptOrMemoryAccess("console-session");
    }

    @ParameterizedTest
    @ValueSource(strings = {"system", "anonymous", "", "webchat:visitor", "api:visitor"})
    void ambiguousManualOwnerIsRejected(String username) {
        source(username, "console-session");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "console-session"));
        assertNoTranscriptOrMemoryAccess("console-session");
    }

    @Test
    void missingManualOwnerIsRejected() {
        source(null, "console-session");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "console-session"));
        assertNoTranscriptOrMemoryAccess("console-session");
    }

    @ParameterizedTest
    @ValueSource(strings = {"feishu:42:group", "team-task-worker"})
    void manualChannelOrWorkerSourceIsRejected(String conversationId) {
        source("alice", conversationId);
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, conversationId));
        assertNoTranscriptOrMemoryAccess(conversationId);
    }

    @Test
    void manualChildSourceIsRejected() {
        source("alice", "child").setParentConversationId("parent");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "child"));
        assertNoTranscriptOrMemoryAccess("child");
    }

    @Test
    void manualWebchatSourceIsRejectedEvenWithConsoleLikeUsername() {
        source("alice", "visitor-session").setWebchatSessionId("visitor-session");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "visitor-session"));
        assertNoTranscriptOrMemoryAccess("visitor-session");
    }

    @Test
    void channelBackgroundKeepsTrustedSenderOwnerWhenInjectionIsOff() {
        source("system", "feishu:42:group");
        enableExtraction("feishu:42:group");
        service.analyzeAndUpdateMemory(7L, "feishu:42:group", "feishu:sender-a");
        assertPersonalWrite("feishu:sender-a");
    }

    @Test
    void explicitSystemBackgroundStillWritesSharedMemory() {
        source("system", "tasks_daily");
        enableExtraction("tasks_daily");
        service.analyzeAndUpdateMemory(7L, "tasks_daily", "system");
        verify(files).saveFile(7L, "MEMORY.md", "synthetic-private-fact");
        verify(files, never()).saveMemoryFile(any(), anyString(), anyString(), anyString());
    }

    @Test
    void unattributedChannelBackgroundIsRejected() {
        source("system", "feishu:42:group");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "feishu:42:group", null));
        assertNoTranscriptOrMemoryAccess("feishu:42:group");
    }

    @Test
    void everyExtractionOutputRetainsSourceOwnerWhenInjectionIsOff() {
        source("alice", "console-session");
        enableExtraction("console-session");
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("""
                        {"should_update":true,"memory_update":"synthetic-private-fact",
                         "profile_update":"synthetic-private-profile","daily_entry":"synthetic-private-day",
                         "structured_entries":[{"type":"user","key":"output_format","content":"Use tables",
                         "scope":"user","stability":"durable","confidence":0.95,"evidence_count":1,
                         "expires_at":null,"explicitly_persistent":true}]}
                        """)))));
        service.analyzeAndUpdateMemory(7L, "console-session");
        assertPersonalWrite("user:alice");
        verify(files).saveMemoryFile(7L, "PROFILE.md", "synthetic-private-profile", "user:alice");
        verify(files).saveMemoryFile(eq(7L), argThat(name -> name.startsWith("memory/")),
                argThat(content -> content.contains("synthetic-private-day")), eq("user:alice"));
        verify(structured).remember(eq(7L), argThat(candidate -> "output_format".equals(candidate.key())),
                eq("auto-summary"), eq("user:alice"));
        verify(files, never()).getFile(eq(7L), anyString());
    }

    @Test
    void explicitWorkerClassificationIsRejectedWithoutLegacyIdPrefix() {
        source("alice", "opaque-worker-id").setConversationKind("team_worker");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "opaque-worker-id"));
        assertNoTranscriptOrMemoryAccess("opaque-worker-id");
    }

    @Test
    void apiIdentityIsNotRejectedAsForeignConsoleOwner() {
        source("integration-account", "api-session");
        enableExtraction("api-session");
        service.analyzeAndUpdateMemory(7L, "api-session", "api:visitor-a");
        assertPersonalWrite("api:visitor-a");
    }

    @Test
    void manualExtractionRejectsMissingDurableTurnOwnership() {
        source("alice", "console-session");
        enableExtraction("console-session");
        conversations.listMessages("console-session").get(0).setMetadata(null);
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "console-session"));
    }

    @Test
    void manualApiConversationIsRejectedInsteadOfCopiedToAccountMemory() {
        source("alice", "console-session");
        enableExtraction("console-session");
        conversations.listMessages("console-session").get(0).setMetadata("{\"memoryOwnerKey\":\"api:visitor-a\"}");
        assertThrows(IllegalArgumentException.class,
                () -> service.analyzeAndUpdateMemory(7L, "console-session"));
        verifyNoInteractions(files, model);
    }

    @Test
    void apiCompletionUsesOnlyCurrentTurnAndTrustedOwner() {
        source("integration-account", "api-session");
        enableExtraction("api-session");
        service.analyzeCompletedTurn(new ConversationCompletedEvent(7L, "api-session",
                "Remember this personal preference", "Preference acknowledged", 10, "web", "api:visitor-a"));
        assertPersonalWrite("api:visitor-a");
        verify(conversations, never()).listMessages("api-session");
        verify(model).call(argThat((Prompt prompt) -> {
            assertFalse(prompt.getContents().contains("synthetic-private-fact"));
            return true;
        }));
    }

    @Test
    void cronAggregateUsesItsWorkspaceAndCurrentTurnEvenWithoutAgentBinding() {
        var aggregate = source("system", "tasks_1");
        aggregate.setAgentId(null);
        aggregate.setWorkspaceId(1L);
        when(conversations.isAgentInWorkspace(7L, 1L)).thenReturn(true);
        enableExtraction("tasks_1");
        service.analyzeCompletedTurn(new ConversationCompletedEvent(7L, "tasks_1",
                "Remember this scheduled operational fact", "Verified", 10, "cron", "system"));
        verify(files).saveFile(7L, "MEMORY.md", "synthetic-private-fact");
        verify(conversations, never()).listMessages("tasks_1");
    }

    @Test
    void foreignWorkspaceCronAggregateIsRejected() {
        var aggregate = source("system", "tasks_1");
        aggregate.setAgentId(null);
        aggregate.setWorkspaceId(1L);
        assertThrows(IllegalArgumentException.class, () -> service.analyzeCompletedTurn(
                new ConversationCompletedEvent(7L, "tasks_1", "Remember this", "ok", 10, "cron", "system")));
        assertNoTranscriptOrMemoryAccess("tasks_1");
    }

    @Test
    void consoleCompletionDoesNotReadEarlierApiHistory() {
        source("alice", "console-session");
        enableExtraction("console-session");
        service.analyzeCompletedTurn(new ConversationCompletedEvent(7L, "console-session",
                "Remember this new console preference", "Acknowledged", 10, "web", "user:alice"));
        assertPersonalWrite("user:alice");
        verify(conversations, never()).listMessages("console-session");
        verify(model).call(argThat((Prompt prompt) -> !prompt.getContents().contains("synthetic-private-fact")));
    }

    @Test
    void manualExtractionAcceptsH2EncodedDurableOwnership() throws Exception {
        source("alice", "console-session");
        enableExtraction("console-session");
        conversations.listMessages("console-session").get(0).setMetadata(
                new ObjectMapper().writeValueAsString("{\"memoryOwnerKey\":\"user:alice\"}"));
        service.analyzeAndUpdateMemory(7L, "console-session");
        assertPersonalWrite("user:alice");
    }

    private ConversationEntity source(String username, String conversationId) {
        var source = new ConversationEntity();
        source.setConversationId(conversationId);
        source.setAgentId(7L);
        source.setUsername(username);
        when(conversations.findByConversationId(conversationId)).thenReturn(source);
        return source;
    }

    private void enableExtraction(String conversationId) {
        var message = new MessageEntity();
        message.setRole("user");
        message.setMetadata("{\"memoryOwnerKey\":\"user:alice\"}");
        message.setContent("Remember this personal preference: synthetic-private-fact");
        when(conversations.listMessages(conversationId)).thenReturn(List.of(message));
        when(models.getDefaultModel()).thenReturn(new ModelConfigEntity());
        when(builder.buildRuntimeChatModel(any())).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("{\"should_update\":true,\"memory_update\":\"synthetic-private-fact\"}")))));
    }

    private void assertPersonalWrite(String owner) {
        verify(files).saveMemoryFile(7L, "MEMORY.md", "synthetic-private-fact", owner);
        verify(files, never()).saveFile(eq(7L), anyString(), anyString());
    }

    private void assertNoTranscriptOrMemoryAccess(String conversationId) {
        verify(conversations, never()).listMessages(conversationId);
        verifyNoInteractions(files, models, builder, model, structured);
    }
}
