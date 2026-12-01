package vip.mate.memory.listener;

import org.junit.jupiter.api.Test;
import vip.mate.memory.MemoryProperties;
import vip.mate.memory.event.ConversationCompletedEvent;
import vip.mate.memory.nudge.MemoryNudgeService;
import vip.mate.memory.service.MemorySummarizationService;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;

class PostConversationMemoryListenerTest {
    @Test
    void apiCompletionKeepsTrustedEventAndUsesOwnerCheckedNudge() {
        var summaries = mock(MemorySummarizationService.class);
        var nudges = mock(MemoryNudgeService.class);
        var event = new ConversationCompletedEvent(7L, "session", "Remember this", "ok", 10, "web", "api:visitor");
        new PostConversationMemoryListener(properties(), summaries, nudges).onConversationCompleted(event);
        verify(summaries).analyzeCompletedTurn(event);
        verify(nudges).maybeNudge(7L, "session", 10, "api:visitor");
    }

    @Test
    void enabledCronAggregateUsesTurnExtractionWithoutCrossAgentNudge() {
        var summaries = mock(MemorySummarizationService.class);
        var nudges = mock(MemoryNudgeService.class);
        var event = new ConversationCompletedEvent(7L, "tasks_1", "Remember this", "ok", 10, "cron", "system");
        new PostConversationMemoryListener(properties(), summaries, nudges).onConversationCompleted(event);
        verify(summaries).analyzeCompletedTurn(event);
        verifyNoInteractions(nudges);
    }

    private MemoryProperties properties() {
        var properties = new MemoryProperties();
        properties.setAutoSummarizeEnabled(true);
        properties.setSkipCronConversations(false);
        return properties;
    }
}
