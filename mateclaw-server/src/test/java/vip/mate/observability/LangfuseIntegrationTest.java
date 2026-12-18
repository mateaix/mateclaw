package vip.mate.observability;

import com.sun.net.httpserver.HttpServer;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.ai.tool.definition.ToolDefinition;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import reactor.core.publisher.Flux;
import reactor.core.scheduler.Schedulers;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agent.context.ChatOriginHolder;
import vip.mate.agent.graph.NodeStreamingChatHelper;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.channel.web.ChatStreamTracker;
import vip.mate.observability.LangfuseSettings.Content;
import vip.mate.observability.LangfuseSettings.Request;
import vip.mate.observability.LangfuseSettings.Scope;
import vip.mate.workspace.core.model.WorkspaceEntity;
import vip.mate.workspace.core.repository.WorkspaceMapper;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.LocalDateTime;
import java.util.List;
import java.util.Set;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.NONE, properties = {
        "spring.datasource.url=jdbc:h2:mem:tracing_${random.uuid};MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "mateclaw.workspace.sandbox-root=target/tracing-test"
})
class LangfuseIntegrationTest {
    @Autowired private WorkspaceMapper workspaces;
    @Autowired private AgentMapper agents;
    @Autowired private LangfuseSettingsService settings;
    @Autowired private AgentObservationService tracing;

    @Test
    void exportsOnlyAuthorizedTurnsThroughSpringRegistryAndRealSettingsTable() throws Exception {
        var ws = new WorkspaceEntity();
        ws.setName("tracing-test");
        ws.setSlug("tracing-test");
        ws.setCreateTime(LocalDateTime.now());
        ws.setUpdateTime(ws.getCreateTime());
        ws.setDeleted(0);
        workspaces.insert(ws);
        var agent = new AgentEntity();
        agent.setName("Travel Assistant");
        agent.setWorkspaceId(ws.getId());
        agent.setAgentType("react");
        agent.setDeleted(0);
        agent.setCreateTime(ws.getCreateTime());
        agent.setUpdateTime(ws.getCreateTime());
        agents.insert(agent);
        var queue = new LinkedBlockingQueue<String>();
        var receiver = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        receiver.createContext("/api/public/otel/v1/traces", exchange -> {
            try (exchange) {
                queue.add(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.ISO_8859_1));
                exchange.sendResponseHeaders(200, -1);
            }
        });
        receiver.start();
        var previous = ChatOriginHolder.get();
        try {
            String host = "http://127.0.0.1:" + receiver.getAddress().getPort();
            var config = settings.save(ws.getId(), new Request(ws.getId(), "", true, host, "pk-test", "sk-test",
                    Scope.SELECTED, Set.of(agent.getId()), new Content(false, true, true, false, false, true)), true);
            ChatOriginHolder.set(ChatOrigin.web("session", "user", 1L, null));
            tracing.sync(agent.getId(), "session", "foreign", () -> "foreign");
            ChatOriginHolder.set(ChatOrigin.web("session", "user", ws.getId(), null));
            var helper = new NodeStreamingChatHelper(mock(ChatStreamTracker.class));
            helper.setTracing(tracing);
            var model = mock(ChatModel.class);
            var callback = mock(ToolCallback.class);
            when(callback.getToolDefinition()).thenReturn(ToolDefinition.builder().name("mcp_weather")
                    .description("Weather lookup").inputSchema("{\"type\":\"object\"}").build());
            var options = ToolCallingChatOptions.builder().model("trs-m6").toolCallbacks(List.of(callback)).build();
            var prompt = new Prompt(List.of(new UserMessage("question")), options);
            var call = new AssistantMessage.ToolCall("call-123", "function", "mcp_weather",
                    "{\"city\":\"Guangzhou\",\"password\":\"private\",\"phone\":13812345678}");
            var assistant = AssistantMessage.builder().content("").toolCalls(List.of(call)).build();
            when(model.stream(any(Prompt.class))).thenReturn(Flux.just(new ChatResponse(List.of(new Generation(assistant)))));
            tracing.stream(agent.getId(), "session", "question", () -> Flux.just("answer")
                    .publishOn(Schedulers.boundedElastic())
                    .doOnNext(s -> helper.streamCall(model, prompt, "session", "reasoning"))
                    .map(s -> tracing.tool("demo_tool", "private", () -> s, () -> false))).blockLast();
            String payload = queue.poll(10, TimeUnit.SECONDS);
            assertThat(payload).isNotNull();
            for (int i = 0; i < 2 && !payload.contains(agent.getName()); i++) payload += queue.poll(5, TimeUnit.SECONDS);
            assertThat(payload).contains(agent.getName(), "demo_tool", "question", "answer")
                    .contains("trs-m6", "langfuse.observation.output", "tool_calls", "call-123", "Guangzhou",
                            "Weather lookup", "mcp_weather", "[redacted]")
                    .doesNotContain("foreign", "private", "sk-test", "13812345678");
            settings.save(ws.getId(), new Request(ws.getId(), config.version(), false, host,
                    "pk-test", "", Scope.ALL, Set.of(), Content.NONE), true);
            assertThat(settings.current(ws.getId()).enabled()).isFalse();
        } finally {
            ChatOriginHolder.set(previous);
            receiver.stop(0);
        }
    }
}
