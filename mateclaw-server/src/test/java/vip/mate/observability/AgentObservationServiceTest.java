package vip.mate.observability;

import com.fasterxml.jackson.databind.ObjectMapper;
import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.observation.Observation;
import io.micrometer.observation.contextpropagation.ObservationThreadLocalAccessor;
import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.sdk.common.CompletableResultCode;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;
import io.opentelemetry.sdk.trace.export.SimpleSpanProcessor;
import io.opentelemetry.sdk.trace.export.SpanExporter;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.observation.ChatModelObservationContext;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Hooks;
import reactor.core.scheduler.Schedulers;
import vip.mate.agent.graph.NodeStreamingChatHelper.StreamResult;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.agent.runtime.agentscope.NativePolicyDriver;
import vip.mate.observability.LangfuseSettings.Content;
import vip.mate.observability.LangfuseSettings.Scope;
import vip.mate.workspace.conversation.model.ConversationEntity;
import vip.mate.workspace.conversation.repository.ConversationMapper;

import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static vip.mate.agent.graph.state.MateClawStateKeys.FINAL_ANSWER_NODE;

class AgentObservationServiceTest implements SpanExporter {
    private final List<SpanData> spans = new CopyOnWriteArrayList<>();
    private final ObservationRegistry registry = ObservationRegistry.create();
    private final ObservationThreadLocalAccessor accessor = ObservationThreadLocalAccessor.getInstance();
    private final ObservationRegistry previous = accessor.getObservationRegistry();
    private final boolean propagationEnabled = Hooks.isAutomaticContextPropagationEnabled();
    private final SdkTracerProvider sdk = SdkTracerProvider.builder()
            .addSpanProcessor(SimpleSpanProcessor.create(this)).build();
    private final LangfuseSettingsService settings = mock(LangfuseSettingsService.class);
    private final AgentMapper agents = mock(AgentMapper.class);
    private final ConversationMapper conversations = mock(ConversationMapper.class);
    private final AgentObservationService tracing = new AgentObservationService(registry, settings, agents, conversations);

    @BeforeEach
    void setUp() {
        registry.observationConfig().observationHandler(new LangfuseObservationHandler(sdk, null));
        accessor.setObservationRegistry(registry);
        Hooks.enableAutomaticContextPropagation();
        for (long id : List.of(1L, 2L, 3L)) {
            var agent = new AgentEntity();
            agent.setId(id);
            agent.setWorkspaceId(id == 3 ? 1L : id);
            when(agents.selectById(id)).thenReturn(agent);
        }
        when(settings.current(1)).thenReturn(enabled(Content.NONE));
        when(settings.current(2)).thenReturn(LangfuseSettings.disabled(2));
    }

    private LangfuseSettings enabled(Content content) {
        return new LangfuseSettings(1, "revision", true, "", "", "", false, Scope.SELECTED, Set.of(1L), content);
    }

    @AfterEach
    void tearDown() {
        if (!propagationEnabled) Hooks.disableAutomaticContextPropagation();
        accessor.setObservationRegistry(previous);
        sdk.close();
    }

    @Test
    void rootUsesCurrentAgentNameIndependentlyOfConversationTitle() {
        var agent = agents.selectById(1L);
        agent.setName("旅游助手");
        var conversation = new ConversationEntity();
        conversation.setWorkspaceId(1L);
        conversation.setAgentId(1L);
        conversation.setTitle("广州的天气怎样");
        when(conversations.selectOne(any())).thenReturn(conversation);
        when(settings.current(1)).thenReturn(enabled(new Content(true, false, false, false, false, false)));

        tracing.sync(1L, "session", "question", () -> "answer");
        agent.setName("天气助手");
        tracing.stream(1L, "session", "question", () -> Flux.just("answer")).blockLast();

        assertThat(spans).extracting(SpanData::getName).containsExactly("旅游助手", "天气助手");
        assertThat(spans).allSatisfy(span -> assertThat(
                span.getAttributes().get(AttributeKey.stringKey("langfuse.trace.name"))).isEqualTo("广州的天气怎样"));
    }

    @Test
    void carriesParentAcrossReactorAndVirtualThreadsWithoutCapturingText() {
        var model = mock(ChatModel.class);
        try (var pool = ContextExecutorService.wrap(Executors.newVirtualThreadPerTaskExecutor(),
                ContextSnapshotFactory.builder().build())) {
            String result = tracing.stream(1L, null, "private request", () -> Flux.just("private answer")
                    .publishOn(Schedulers.boundedElastic()).map(text -> {
                        tracing.generation(model, new Prompt("private prompt"), "reason", 0,
                                () -> new StreamResult(text, "private reasoning", null, List.of(), false, 7, 4));
                        return CompletableFuture.supplyAsync(() -> tracing.tool("sample", "private args",
                                () -> text, () -> false), pool).join();
                    })).blockLast();
            assertThat(result).isEqualTo("private answer");
        }
        assertThat(spans).extracting(SpanData::getName).containsExactlyInAnyOrder("agent.chat", "llm.reason", "sample");
        var root = spans.stream().filter(s -> s.getName().equals("agent.chat")).findFirst().orElseThrow();
        for (var span : spans) {
            assertThat(span.getTraceId()).isEqualTo(root.getTraceId());
            if (span != root) assertThat(span.getParentSpanId()).isEqualTo(root.getSpanId());
            assertThat(span.getAttributes().toString()).doesNotContain("private");
        }
        assertThat(spans.getFirst().getAttributes().get(AttributeKey.longKey("gen_ai.usage.input_tokens"))).isEqualTo(7L);
        assertThat(registry.getCurrentObservation()).isNull();
    }

    @Test
    void exportsConfiguredModelAndStructuredWeatherToolRoundTrip() throws Exception {
        var json = new ObjectMapper();
        var model = mock(ChatModel.class);
        when(model.getDefaultOptions()).thenReturn(ChatOptions.builder().model("default-model").build());
        when(settings.current(1)).thenReturn(enabled(new Content(false, false, true, true, false, true)));
        var weather = callback("mcp_2_get_weather");
        var options = ToolCallingChatOptions.builder().model("trs-m6")
                .toolCallbacks(List.of(weather, callback("search"))).build();
        var system = new SystemMessage("你是旅游助手");
        var user = new UserMessage("广州的天气怎样");
        var call = new AssistantMessage.ToolCall("call-1", "function", "mcp_2_get_weather", "{\"city\":\"广州\"}");
        var assistant = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
        var tool = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(call.id(), call.name(), "{\"weather\":\"晴\"}"))).build();
        var first = new Prompt(List.of(system, user), options);
        var next = new Prompt(List.of(system, user, assistant, tool), options);
        tracing.sync(1L, null, "question", () -> {
            tracing.generation(model, first, "reasoning", 0, () ->
                    new StreamResult("", "查询天气", assistant, List.of(call), true, 10, 5));
            return tracing.generation(model, next, "reasoning", 0, () ->
                    new StreamResult("广州晴天", "", null, List.of(), false, 20, 6)).text();
        });
        assertThat(spans).extracting(SpanData::getName).containsExactly("trs-m6", "trs-m6", "agent.chat");
        var request = json.readTree(attribute(0, "input"));
        assertThat(request.at("/messages/0/role").asText()).isEqualTo("system");
        assertThat(request.at("/messages/1/content").asText()).isEqualTo("广州的天气怎样");
        assertThat(request.get("tools").size()).isEqualTo(2);
        assertThat(request.at("/tools/0/function/name").asText()).isEqualTo(call.name());
        assertThat(request.at("/tools/0/function/parameters/type").asText()).isEqualTo("object");
        assertThat(request.at("/tools/1/function/name").asText()).isEqualTo("search");
        var output = json.readTree(attribute(0, "output"));
        assertThat(output.get("role").asText()).isEqualTo("assistant");
        assertThat(output.at("/content/0/type").asText()).isEqualTo("reasoning");
        assertThat(output.at("/tool_calls/0/id").asText()).isEqualTo("call-1");
        assertThat(output.at("/tool_calls/0/function/arguments").asText()).isEqualTo(call.arguments());
        var followUp = json.readTree(attribute(1, "input"));
        assertThat(followUp.at("/messages/2/tool_calls")).isEqualTo(output.get("tool_calls"));
        assertThat(followUp.at("/messages/3/tool_call_id").asText()).isEqualTo(call.id());
        assertThat(followUp.at("/messages/3/content").asText()).contains("晴");
        assertThat(json.readTree(attribute(1, "output")).get("content").asText()).isEqualTo("广州晴天");
        assertThat(attribute(1, "metadata.phase")).isEqualTo("llm.reasoning");
    }

    @Test
    void nameOnlyToolCallsDoNotRevealDisabledContentAndLongPromptsRemainJson() throws Exception {
        var model = mock(ChatModel.class);
        var defaults = ToolCallingChatOptions.builder().model("trs-m6")
                .toolCallbacks(List.of(callback("mcp_weather"))).build();
        when(model.getDefaultOptions()).thenReturn(defaults);
        when(settings.current(1)).thenReturn(enabled(new Content(false, false, true, false, true, false)));
        var call = new AssistantMessage.ToolCall("id", "function", "mcp_weather", "{\"city\":\"private\"}");
        var response = ToolResponseMessage.builder().responses(List.of(
                new ToolResponseMessage.ToolResponse(call.id(), call.name(), "private result"))).build();
        var prompt = new Prompt(List.of(new SystemMessage("s".repeat(25000)), new UserMessage("latest"), response));
        tracing.sync(1L, null, "", () -> tracing.generation(model, prompt, "reasoning", 0, () ->
                new StreamResult("", "private thoughts", null, List.of(call), true, 1, 1)).text());
        assertThat(spans.getFirst().getName()).isEqualTo("trs-m6");
        assertThat(attribute(0, "input")).contains("latest", "mcp_weather").doesNotContain("private", "description");
        var json = new ObjectMapper();
        assertThat(json.readTree(attribute(0, "input")).get("messages").size()).isEqualTo(2);
        assertThat(attribute(0, "output")).contains("mcp_weather").doesNotContain("private", "city");
        assertThat(json.readTree(attribute(0, "output")).at("/tool_calls/0/function/name").asText()).isEqualTo(call.name());
    }

    private String attribute(int index, String name) {
        return spans.get(index).getAttributes().get(AttributeKey.stringKey("langfuse.observation." + name));
    }

    private static ToolCallback callback(String name) {
        var callback = mock(ToolCallback.class);
        when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name(name)
                .description("Tool description").inputSchema("{\"type\":\"object\"}").build());
        return callback;
    }

    @Test
    void enrichesOneGenerationWhenSpringAiAlsoEmitsAnObservation() {
        var prompt = new Prompt("input");
        var model = mock(ChatModel.class);
        tracing.sync(1L, null, "input", () -> tracing.generation(model, prompt, "native", 0, () -> {
            var context = ChatModelObservationContext.builder().prompt(prompt).provider("openai").build();
            var nativeCall = Observation.createNotStarted("gen_ai.client.operation", () -> context, registry).start();
            tracing.firstTokenCallback().run();
            context.setResponse(new ChatResponse(List.of()));
            nativeCall.stop();
            return new StreamResult("answer", "", null, List.of(), false, 1, 1);
        }).text());
        assertThat(spans).extracting(SpanData::getName).containsExactly("llm.native", "agent.chat");
        assertThat(spans.getFirst().getAttributes().get(
                AttributeKey.stringKey("langfuse.observation.completion_start_time"))).isNotBlank();
    }

    @Test
    void nativeAgentScopeReasoningKeepsTheTurnAcrossSdkSchedulers() {
        var model = mock(ChatModel.class);
        var policies = NativePolicyDriver.Policies.singleTask(state -> {
            tracing.generation(model, new Prompt("input"), "reason", 0,
                    () -> new StreamResult("answer", "", null, List.of(), false, 1, 1));
            return Map.of();
        }, state -> FINAL_ANSWER_NODE, state -> Map.of(), state -> Map.of(), state -> FINAL_ANSWER_NODE,
                state -> Map.of(), state -> Map.of(), state -> Map.of());
        var driver = new NativePolicyDriver(policies, List.of(), 3, state -> () -> {});
        tracing.stream(1L, null, "input", () -> driver.stream(Map.of())).blockLast();
        assertThat(spans).extracting(SpanData::getName).containsExactly("llm.reason", "agent.chat");
        assertThat(spans.getFirst().getParentSpanId()).isEqualTo(spans.getLast().getSpanId());
    }

    @Test
    void disabledAndUnselectedNestedTurnsCannotInheritOuterTrace() {
        tracing.sync(1L, null, "question", () -> {
            for (long id : List.of(2L, 3L, 4L)) {
                tracing.sync(id, null, "private", () -> tracing.tool("hidden", "", () -> "result", () -> false));
            }
            return "answer";
        });
        assertThat(spans).extracting(SpanData::getName).containsExactly("agent.chat");
        when(settings.current(2)).thenThrow(new IllegalStateException());
        assertThat(tracing.sync(2L, null, "", () -> "still works")).isEqualTo("still works");
        assertThat(spans).hasSize(1);
    }

    @Test
    void respectsContentPermissionsAndRedactsSensitiveText() {
        when(settings.current(1)).thenReturn(enabled(new Content(false, true, false, false, true, false)));
        tracing.sync(1L, null, "question 13812345678", () -> {
            tracing.tool("mcp_test", "private", () -> "private", () -> false);
            tracing.tool("delegateToAgent", "private", () -> "private", () -> false);
            tracing.tool("read", "allowed", () -> "ok", () -> false);
            return "<think>private</think>answer";
        });
        assertThat(spans.toString()).doesNotContain("private", "13812345678").contains("question", "answer", "allowed");
    }

    @Test
    void closesOnCancellationAndSynchronousFailure() {
        tracing.stream(1L, null, "", Flux::never).subscribe().dispose();
        assertThatThrownBy(() -> tracing.stream(1L, null, "", () -> {
            throw new IllegalStateException("private");
        })).isInstanceOf(IllegalStateException.class);
        assertThat(spans).hasSize(2);
        assertThat(spans.getFirst().getAttributes().get(AttributeKey.booleanKey("mateclaw.cancelled"))).isTrue();
        assertThat(spans.getLast().getStatus().getDescription()).isEqualTo("IllegalStateException");
        assertThat(registry.getCurrentObservation()).isNull();
    }

    @Override public CompletableResultCode export(Collection<SpanData> data) {
        spans.addAll(data);
        return CompletableResultCode.ofSuccess();
    }
    @Override public CompletableResultCode flush() { return CompletableResultCode.ofSuccess(); }
    @Override public CompletableResultCode shutdown() { return CompletableResultCode.ofSuccess(); }
}
