package vip.mate.memory.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.junit.jupiter.params.provider.NullSource;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.context.ApplicationEventPublisher;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.memory.MemoryProperties;
import vip.mate.memory.archive.MemoryArchiveService;
import vip.mate.memory.identity.MemoryScope;
import vip.mate.memory.repository.DreamReportMapper;
import vip.mate.workspace.document.WorkspaceFileService;
import vip.mate.workspace.document.model.WorkspaceFileEntity;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class DreamDailyNoteBoundaryTest {
    private final WorkspaceFileService files = mock(WorkspaceFileService.class);
    private final ChatModel model = mock(ChatModel.class);
    private final ModelConfigService models = mock(ModelConfigService.class);
    private final AgentGraphBuilder builder = mock(AgentGraphBuilder.class);
    private final MemoryProperties properties = new MemoryProperties();

    @ParameterizedTest
    @ValueSource(strings = {"TEAM", "GLOBAL"})
    void personalRowsCannotConsumeSharedDailyWindow(String sharedScope) {
        List<WorkspaceFileEntity> rows = new ArrayList<>();
        for (int i = 0; i < 10; i++) {
            rows.add(row("memory/2026-12-01.md", MemoryScope.PERSONAL));
        }
        var shared = row("memory/2026-11-30.md", sharedScope);
        rows.add(shared);
        when(files.listFiles(7L)).thenReturn(rows);
        when(files.getFile(7L, shared.getFilename())).thenReturn(shared);
        runDream();
        verify(files).getFile(7L, shared.getFilename());
        verify(files, never()).getFile(7L, "memory/2026-12-01.md");
        verify(model).call(any(Prompt.class));
    }

    @Test
    void deduplicatesBeforeLimitingAndExcludesArchivesAndInvalidDates() {
        var newest = row("memory/2026-11-30.md", MemoryScope.TEAM);
        var previous = row("memory/2026-11-29.md", MemoryScope.GLOBAL);
        var older = row("memory/2026-11-28.md", MemoryScope.TEAM);
        when(files.listFiles(7L)).thenReturn(List.of(
                row("memory/dreams/2026-12.md", MemoryScope.TEAM),
                row("memory/2026-99-99.md", MemoryScope.TEAM),
                row("memory/2026-02-30.md", MemoryScope.TEAM),
                row("memory/2026-12-01.md", "UNKNOWN"),
                newest, newest, previous, older));
        when(files.getFile(7L, newest.getFilename())).thenReturn(newest);
        when(files.getFile(7L, previous.getFilename())).thenReturn(previous);
        runDream();
        verify(files).getFile(7L, newest.getFilename());
        verify(files).getFile(7L, previous.getFilename());
        verify(files, never()).getFile(7L, older.getFilename());
        verify(files, never()).getFile(7L, "memory/dreams/2026-12.md");
        verify(files, never()).getFile(7L, "memory/2026-02-30.md");
        verify(files, never()).getFile(7L, "memory/2026-99-99.md");
        verify(files, never()).getFile(7L, "memory/2026-12-01.md");
        verify(model).call(argThat((Prompt prompt) -> {
            String text = prompt.getContents();
            assertTrue(text.indexOf(newest.getFilename()) < text.indexOf(previous.getFilename()));
            assertFalse(text.contains("memory/dreams/"));
            return true;
        }));
    }

    @Test
    void personalOnlyInputDoesNotInvokeModel() {
        when(files.listFiles(7L)).thenReturn(List.of(row("memory/2026-12-01.md", MemoryScope.PERSONAL)));
        runDream();
        verifyNoInteractions(model);
        verify(files, never()).getFile(7L, "memory/2026-12-01.md");
    }

    @ParameterizedTest
    @NullSource
    @ValueSource(strings = {"memory/2026-2-01.md", "memory/dreams/2026-12.md",
            "memory/2026-02-30.md", "memory/2026-13-01.md", "memory/notes.md"})
    void invalidDailyFilenameDoesNotInvokeModel(String filename) {
        when(files.listFiles(7L)).thenReturn(List.of(row(filename, MemoryScope.TEAM)));
        runDream();
        verifyNoInteractions(model);
    }

    private void runDream() {
        properties.setEmergenceEnabled(true);
        properties.setEmergenceDayRange(2);
        when(models.getDefaultModel()).thenReturn(new ModelConfigEntity());
        when(builder.buildRuntimeChatModel(any())).thenReturn(model);
        when(model.call(any(Prompt.class))).thenReturn(new ChatResponse(List.of(new Generation(
                new AssistantMessage("{\"should_update\":false,\"reason\":\"no change\"}")))));
        new MemoryEmergenceService(files, models, builder, properties, new ObjectMapper(),
                mock(MemoryRecallService.class), mock(DreamReportMapper.class), mock(MemoryArchiveService.class),
                mock(ApplicationEventPublisher.class), null).consolidate(7L, DreamMode.NIGHTLY, null);
    }

    private WorkspaceFileEntity row(String filename, String scope) {
        var row = new WorkspaceFileEntity();
        row.setFilename(filename);
        row.setScope(scope);
        row.setContent("Shared operational knowledge");
        return row;
    }
}
