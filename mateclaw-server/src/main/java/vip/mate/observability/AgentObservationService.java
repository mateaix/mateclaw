package vip.mate.observability;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import io.micrometer.observation.Observation;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.stereotype.Service;
import reactor.core.publisher.Flux;
import reactor.core.publisher.SignalType;
import vip.mate.agent.AgentService.StreamDelta;
import vip.mate.agent.ContentKind;
import vip.mate.agent.context.ChatOriginHolder;
import vip.mate.agent.delegation.SubagentRunContext;
import vip.mate.agent.graph.NodeStreamingChatHelper.StreamResult;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.llm.chatmodel.AssistantMessageParts;
import vip.mate.llm.chatmodel.ChatModelDefaults;
import vip.mate.observability.LangfuseObservationHandler.Activity;
import vip.mate.observability.LangfuseObservationHandler.Policy;
import vip.mate.tool.builtin.DelegationContext;
import vip.mate.tool.mcp.runtime.McpToolNameResolver;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.repository.ConversationMapper;

import java.time.Instant;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

@Service
@RequiredArgsConstructor
@Slf4j
public class AgentObservationService {
    private final ObservationRegistry registry;
    private final LangfuseSettingsService settings;
    private final AgentMapper agents;
    private final ConversationMapper conversations;

    private Policy resolve(Long agentId, String conversationId, SubagentRunContext delegation) {
        try {
            if (agentId == null) return null;
            if (delegation.isDelegated() && (conversationId == null || conversationId.isBlank())) return null;
            var origin = ChatOriginHolder.get();
            var agent = agents.selectById(agentId);
            if (agent == null || agent.getWorkspaceId() == null || Integer.valueOf(1).equals(agent.getDeleted())) return null;
            long workspace = agent.getWorkspaceId();
            if (workspace <= 0 || origin != null && origin.workspaceId() != null && origin.workspaceId() != workspace) return null;
            var config = settings.current(workspace);
            if (config.workspaceId() != workspace || !config.allows(agentId)) return null;
            String title = "agent.chat";
            String session = null;
            if (conversationId != null && !conversationId.isBlank()) {
                var row = conversations.selectOne(Wrappers.<ConversationEntity>lambdaQuery()
                        .eq(ConversationEntity::getConversationId, conversationId));
                if (delegation.isDelegated() && (row == null || !agentId.equals(row.getAgentId())
                        || !Objects.equals(delegation.parentConversationId(), row.getParentConversationId()))) return null;
                if (row != null) {
                    if (!agent.getWorkspaceId().equals(row.getWorkspaceId()) || Integer.valueOf(1).equals(row.getDeleted())
                            || row.getAgentId() != null && !row.getAgentId().equals(agentId)) return null;
                    if (config.content().title() && row.getTitle() != null && !row.getTitle().isBlank()) {
                        title = TraceContent.clean(row.getTitle());
                    }
                } else if (origin == null || origin.workspaceId() == null) return null;
                session = TraceContent.session(workspace, conversationId);
            }
            String name = agent.getName() == null ? "" : TraceContent.clean(agent.getName()).strip();
            return new Policy(workspace, agentId, name, config.version(), config.content(), session, title);
        } catch (RuntimeException e) {
            log.warn("Skipping agent tracing ({})", e.getClass().getSimpleName());
            return null;
        }
    }

    private Observation start(Activity activity) {
        return Observation.createNotStarted("mateclaw.agent." + activity.type, () -> activity, registry).start();
    }

    private Activity turn(Long agentId, String conversationId) {
        var delegation = DelegationContext.current();
        var policy = resolve(agentId, conversationId, delegation);
        String name = policy == null || policy.agentName().isBlank() ? "agent.chat" : policy.agentName();
        if (policy == null || !delegation.isDelegated()) return new Activity(policy, null, "agent", name);

        var detached = DetachedTrace.current(delegation.currentSubagentId());
        String parentSession = delegation.parentConversationId() == null ? null
                : TraceContent.session(policy.workspace(), delegation.parentConversationId());
        if (detached != null) {
            return new Activity(detached.matches(policy, parentSession) ? policy : null, null, "agent", name, detached);
        }
        // A selected child of an unselected parent starts its own trace. Never skip a denied boundary.
        var parent = LangfuseObservationHandler.nearest(registry.getCurrentObservation());
        if (parent == null || parent.policy == null) return new Activity(policy, null, "agent", name);
        boolean attach = parent.span.isRecording() && parent.policy.workspace() == policy.workspace()
                && parent.policy.revision().equals(policy.revision())
                && Objects.equals(parent.policy.session(), parentSession);
        return new Activity(attach ? policy : null, parent, "agent", name);
    }

    public String sync(Long agentId, String conversationId, String message, Supplier<String> call) {
        var turn = turn(agentId, conversationId);
        return run(turn, () -> {
            turn.safely(() -> TraceContent.chat(turn, "input", message));
            String result = call.get();
            turn.safely(() -> TraceContent.chat(turn, "output", result));
            return result;
        });
    }

    public <T> Flux<T> stream(Long agentId, String conversationId, String message, Supplier<Flux<T>> call) {
        var turn = turn(agentId, conversationId);
        var observation = start(turn);
        try (var scope = observation.openScope()) {
            turn.safely(() -> TraceContent.chat(turn, "input", message));
            var output = new StringBuilder();
            return call.get().doOnNext(value -> turn.safely(() -> {
                if (value instanceof StreamDelta delta && !delta.segmentOnly()
                        && (delta.kind() == null || delta.kind() == ContentKind.FINAL_ANSWER)) {
                    TraceContent.appendChat(turn, output, delta.content());
                } else if (value instanceof String text) {
                    TraceContent.appendChat(turn, output, text);
                }
            })).doOnError(observation::error).doFinally(signal -> {
                turn.safely(() -> {
                    if (signal == SignalType.CANCEL) turn.span.setAttribute("mateclaw.cancelled", true);
                    if (!output.isEmpty() && signal == SignalType.ON_COMPLETE) TraceContent.chat(turn, "output", output.toString());
                });
                observation.stop();
            }).contextWrite(ctx -> ctx.put(ObservationThreadLocalAccessor.KEY, observation));
        } catch (RuntimeException | Error e) {
            observation.error(e).stop();
            throw e;
        }
    }

    private Activity child(String type, String name) {
        var parent = LangfuseObservationHandler.nearest(registry.getCurrentObservation());
        if (parent == null || !parent.span.isRecording()) return null;
        return new Activity(parent.policy, parent, type, name);
    }

    private <T> T run(Activity activity, Supplier<T> call) {
        var observation = start(activity);
        try (var scope = observation.openScope()) {
            return call.get();
        } catch (RuntimeException | Error e) {
            observation.error(e);
            throw e;
        } finally {
            observation.stop();
        }
    }

    public Runnable firstTokenCallback() {
        var activity = LangfuseObservationHandler.nearest(registry.getCurrentObservation());
        if (activity == null || !activity.span.isRecording() || !"generation".equals(activity.type)) return () -> {};
        var first = new AtomicBoolean(true);
        return () -> {
            if (first.compareAndSet(true, false)) activity.safely(() -> activity.span.setAttribute(
                    "langfuse.observation.completion_start_time", Instant.now().toString()));
        };
    }

    public StreamResult generation(ChatModel model, Prompt prompt, String phase, int attempt, Supplier<StreamResult> call) {
        var activity = child("generation", "llm." + phase);
        if (activity == null) return call.get();
        return run(activity, () -> {
            activity.safely(() -> {
                activity.span.setAttribute("mateclaw.attempt", attempt + 1L);
                TraceContent.request(activity, prompt, ChatModelDefaults.optionsFor(model));
            });
            StreamResult result = call.get();
            activity.safely(() -> TraceContent.result(activity, result));
            return result;
        });
    }

    public ChatResponse summary(ChatModel model, Prompt prompt) {
        var activity = child("generation", "llm.summary");
        if (activity == null) return model.call(prompt);
        return run(activity, () -> {
            // Summary prompts flatten tool results into user text, losing their per-tool permissions.
            activity.safely(() -> TraceContent.model(activity, prompt, ChatModelDefaults.optionsFor(model)));
            var response = model.call(prompt);
            activity.safely(() -> {
                if (response.getResult() == null) return;
                var message = response.getResult().getOutput();
                LangfuseMessages.output(activity, message.getText(), AssistantMessageParts.reasoningText(message),
                        message.getToolCalls());
            });
            activity.safely(() -> {
                var usage = response.getMetadata().getUsage();
                TraceContent.usage(activity, usage.getPromptTokens(), usage.getCompletionTokens(), 0, 0, 0);
            });
            return response;
        });
    }

    public String tool(String name, String arguments, Supplier<String> call, BooleanSupplier error) {
        var activity = child("tool", name);
        if (activity == null) return call.get();
        return run(activity, () -> {
            boolean mcp = McpToolNameResolver.isMcpPrefixedName(name);
            activity.span.setAttribute("mateclaw.mcp", mcp);
            boolean capture = TraceContent.captureTool(activity.policy.content(), name);
            if (capture) activity.safely(() -> TraceContent.field(activity, "input", arguments));
            String result = call.get();
            activity.safely(() -> {
                if (error.getAsBoolean()) activity.fail("tool_error");
                else if (capture) TraceContent.field(activity, "output", result);
            });
            return result;
        });
    }
}
