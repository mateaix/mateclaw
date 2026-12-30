package vip.mate.agent.graph.plan.node;

import org.junit.jupiter.api.Test;
import org.mockito.ArgumentCaptor;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.core.io.ByteArrayResource;
import org.springframework.util.MimeTypeUtils;
import vip.mate.agent.AgentService;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agent.graph.NodeStreamingChatHelper;
import vip.mate.agent.graph.plan.state.PlanStateAccessor;
import vip.mate.agent.graph.plan.state.PlanStateKeys;
import vip.mate.agent.graph.state.MateClawStateKeys;
import vip.mate.agent.runtime.state.RunState;
import vip.mate.planning.model.PlanEntity;
import vip.mate.planning.service.PlanningService;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyList;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

/**
 * Plan-Execute rebuilds the planning and step prompts from plain text. Both calls must forward
 * the media attached to the current turn's user message, otherwise a vision-capable model never
 * sees an attached image and falls back to file/OCR tools.
 */
class PlanExecuteMediaForwardingTest {

    private static final Media IMAGE = new Media(MimeTypeUtils.IMAGE_PNG,
            new ByteArrayResource(new byte[]{1, 2, 3}));

    private static Map<String, Object> baseValues(boolean withImage) {
        var values = new HashMap<String, Object>();
        values.put(PlanStateKeys.GOAL, "what is in this image");
        values.put(MateClawStateKeys.AGENT_ID, "1");
        values.put(MateClawStateKeys.CONVERSATION_ID, "conversation");
        values.put(MateClawStateKeys.CHAT_ORIGIN, ChatOrigin.web("conversation", "admin", 10L, null).withAgent(1L));
        Message current = withImage
                ? UserMessage.builder().text("what is in this image").media(List.of(IMAGE)).build()
                : new UserMessage("what is in this image");
        values.put(MateClawStateKeys.MESSAGES, new ArrayList<>(List.of(new UserMessage("previous question"), current)));
        return values;
    }

    private static PlanStateAccessor stepAccessor(boolean withImage) {
        Map<String, Object> values = baseValues(withImage);
        values.put(PlanStateKeys.PLAN_STEPS, new ArrayList<>(List.of("describe the image")));
        values.put(PlanStateKeys.CURRENT_STEP_INDEX, 0);
        values.put(PlanStateKeys.COMPLETED_RESULTS, new ArrayList<String>());
        values.put(PlanStateKeys.WORKING_CONTEXT, "");
        values.put(MateClawStateKeys.LOADED_SKILLS, Set.of());
        return new PlanStateAccessor(new RunState(values));
    }

    @Test
    void currentTurnMediaReturnsLatestUserMediaOnly() {
        assertEquals(List.of(IMAGE), stepAccessor(true).currentTurnMedia());
        assertTrue(stepAccessor(false).currentTurnMedia().isEmpty(),
                "text-only turn must not invent media");
    }

    @Test
    @SuppressWarnings("unchecked")
    void stepMessagesCarryCurrentTurnMedia() throws Exception {
        StepExecutionNode node = new StepExecutionNode(
                null, null, null, null, null, null, null, null, 1_000L);
        Method method = StepExecutionNode.class.getDeclaredMethod(
                "buildStepMessages",
                PlanStateAccessor.class, String.class, String.class,
                String.class, String.class, String.class);
        method.setAccessible(true);

        List<Message> messages = (List<Message>) method.invoke(node,
                stepAccessor(true), "describe the image", "system", "/tmp/workspace", "qwen3-vl-plus", "dashscope");

        Message last = messages.get(messages.size() - 1);
        UserMessage stepInstruction = assertInstanceOf(UserMessage.class, last);
        assertTrue(stepInstruction.getText().contains("当前需要执行的步骤"));
        assertEquals(1, stepInstruction.getMedia().size(), "step executor must receive the current-turn image");
        assertEquals(IMAGE, stepInstruction.getMedia().getFirst());

        List<Message> textOnly = (List<Message>) method.invoke(node,
                stepAccessor(false), "describe the image", "system", "/tmp/workspace", "qwen-plus", "dashscope");
        UserMessage plain = assertInstanceOf(UserMessage.class, textOnly.get(textOnly.size() - 1));
        assertTrue(plain.getMedia().isEmpty(), "text-only turn must keep the step message text-only");
    }

    @Test
    void planGenerationPromptCarriesCurrentTurnMedia() throws Exception {
        PlanningService planning = mock(PlanningService.class);
        NodeStreamingChatHelper streaming = mock(NodeStreamingChatHelper.class);
        AgentService agents = mock(AgentService.class);
        PlanEntity plan = new PlanEntity();
        plan.setId(50L);
        when(planning.createPlan(anyString(), anyString(), anyString(), anyList(), any())).thenReturn(plan);
        when(planning.createPlan(anyString(), anyString(), anyString(), anyList(), any(), any())).thenReturn(plan);
        when(streaming.streamCallSilent(any(), any(), any(), any())).thenReturn(
                new NodeStreamingChatHelper.StreamResult(
                        "{\"needs_planning\":true,\"steps\":[\"describe image\"]}", "", null, List.of(), false, 0, 0));
        PlanGenerationNode node = new PlanGenerationNode(null, planning, streaming, null, null, null, null, agents);

        node.apply(new RunState(baseValues(true)));

        ArgumentCaptor<Prompt> promptCaptor = ArgumentCaptor.forClass(Prompt.class);
        verify(streaming).streamCallSilent(any(), promptCaptor.capture(), any(), any());
        UserMessage goalMessage = promptCaptor.getValue().getInstructions().stream()
                .filter(UserMessage.class::isInstance)
                .map(UserMessage.class::cast)
                .filter(m -> m.getText() != null && m.getText().startsWith("用户目标："))
                .findFirst()
                .orElseThrow();
        assertEquals(1, goalMessage.getMedia().size(), "planner must receive the current-turn image");
        assertEquals(IMAGE, goalMessage.getMedia().getFirst());
    }
}
