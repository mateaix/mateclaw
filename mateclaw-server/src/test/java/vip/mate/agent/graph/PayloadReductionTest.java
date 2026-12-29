package vip.mate.agent.graph;

import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.http.HttpHeaders;
import org.springframework.web.client.RestClientResponseException;
import reactor.core.publisher.Flux;
import vip.mate.channel.web.ChatStreamTracker;
import vip.mate.llm.failover.FallbackEntry;
import vip.mate.llm.failover.ProviderHealthTracker;
import java.lang.reflect.Method;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class PayloadReductionTest {
    private String classify(Throwable error) throws Exception {
        Method method = NodeStreamingChatHelper.class.getDeclaredMethod("classifyError", Throwable.class);
        method.setAccessible(true);
        return method.invoke(null, error).toString();
    }
    @Test void structuredNested413WinsOverMisleadingBody() throws Exception {
        assertEquals("PAYLOAD_TOO_LARGE", classify(new RuntimeException("wrapper", new RestClientResponseException(
                "context length exceeded", 413, "too large", HttpHeaders.EMPTY, null, null))));
    }
    @Test void narrowPayloadTextAndIncidentalNumber() throws Exception {
        assertEquals("PAYLOAD_TOO_LARGE", classify(new RuntimeException("Bad request: 请求体过大（HTTP 413）")));
        assertNotEquals("PAYLOAD_TOO_LARGE", classify(new RuntimeException("invalid field value 413")));
    }
    @Test void localReductionPreservesMandatoryMessagesAndCanonicalHistory() throws Exception {
        List<Message> history = List.of(new SystemMessage("skill"), new UserMessage("original goal"),
                new AssistantMessage("old".repeat(100)), new UserMessage("continue"),
                new AssistantMessage("recent1"), new AssistantMessage("recent2"),
                new AssistantMessage("recent3"), new AssistantMessage("recent4"));
        Class<?> helper = Class.forName("vip.mate.agent.graph.PayloadReduction");
        @SuppressWarnings("unchecked") List<Message> reduced = (List<Message>) helper.getMethod("reduce", List.class).invoke(null, history);
        assertNotNull(reduced);
        assertTrue(reduced.contains(history.get(0)));
        assertTrue(reduced.contains(history.get(1)));
        assertTrue(reduced.contains(history.get(3)));
        assertFalse(reduced.contains(history.get(2)));
        assertEquals(8, history.size());
    }
    @Test void crossingToolPairRemainsTogether() {
        var call = AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("id", "function", "tool", "{}"))).build();
        var response = ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("id", "tool", "result"))).build();
        List<Message> history = List.of(new UserMessage("goal"), new AssistantMessage("old"), call,
                response,new AssistantMessage("r1"),new AssistantMessage("r2"),new AssistantMessage("r3"));
        List<Message> reduced = PayloadReduction.reduce(history);
        assertNotNull(reduced);
        assertTrue(reduced.contains(call)); assertTrue(reduced.contains(response));
    }
    @Test void payloadNeverRetriesOrFallsOverOrCountsAgainstHealth() throws Exception {
        var primary = mock(ChatModel.class);
        var fallback = mock(ChatModel.class);
        var health = mock(ProviderHealthTracker.class);
        var tracker = mock(ChatStreamTracker.class);
        when(health.acquireRequest(anyString(), any(BooleanSupplier.class), anyString()))
                .thenReturn(mock(ProviderHealthTracker.RequestPermit.class));
        when(primary.stream(any(Prompt.class)))
                .thenReturn(Flux.error(new RuntimeException("HTTP 413")));
        var helper = new NodeStreamingChatHelper(tracker,
                List.of(new FallbackEntry("fallback",fallback)),null,health,"primary");
        var result = helper.streamCall(primary,new Prompt("goal"),"payload","test");
        assertTrue(result.isPayloadTooLarge());
        verify(primary,times(1)).stream(any(Prompt.class));
        verifyNoInteractions(fallback);
        verify(health,never()).recordFailure(anyString());
    }
    @Test void loadedSkillBodyAndItsCallAreMandatory() {
        var call = AssistantMessage.builder().content("").toolCalls(List.of(new AssistantMessage.ToolCall("skill", "function", "load_skill", "{}"), new AssistantMessage.ToolCall("other", "function", "execute_code", "{}"))).build();
        var response = ToolResponseMessage.builder().responses(List.of(new ToolResponseMessage.ToolResponse("skill", "load_skill", "required instructions"), new ToolResponseMessage.ToolResponse("other", "execute_code", "output"))).build();
        List<Message> history = List.of(new UserMessage("goal"), call, response, new AssistantMessage("old"),
                new AssistantMessage("r1"),new AssistantMessage("r2"),new AssistantMessage("r3"),new AssistantMessage("r4"));
        List<Message> reduced=PayloadReduction.reduce(history);
        assertNotNull(reduced); assertTrue(reduced.contains(call)); assertTrue(reduced.contains(response));
    }
    @Test void mandatoryOnlyPayloadCannotBeReduced() throws Exception {
        Class<?> helper = Class.forName("vip.mate.agent.graph.PayloadReduction");
        assertNull(helper.getMethod("reduce", List.class).invoke(null, List.of(new SystemMessage("skill"), new UserMessage("goal"))));
    }
}
