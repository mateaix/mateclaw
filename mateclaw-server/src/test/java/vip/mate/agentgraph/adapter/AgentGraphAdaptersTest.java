package vip.mate.agentgraph.adapter;

import io.modelcontextprotocol.client.McpSyncClient;
import org.junit.jupiter.api.Test;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.model.Generation;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.retry.support.RetryTemplate;
import vip.mate.agent.AgentService;
import vip.mate.agent.AgentToolSet;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agentgraph.adapter.GraphHttp.Policy;
import vip.mate.agentgraph.adapter.GraphHttp.Target;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.engine.GraphPlan.Step;
import vip.mate.auth.model.UserEntity;
import vip.mate.auth.repository.UserMapper;
import vip.mate.llm.chatmodel.ProviderChatModelFactory;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.system.service.SettingCrypto;
import vip.mate.tool.ToolRegistry;
import vip.mate.tool.mcp.model.McpToolDescriptor;
import vip.mate.tool.mcp.runtime.McpClientManager;
import vip.mate.tool.mcp.runtime.McpToolNameResolver;
import vip.mate.tool.mcp.runtime.McpWorkspaceAccess;
import vip.mate.tool.mcp.service.McpServerService;
import vip.mate.workspace.core.service.WorkspaceService;
import vip.mate.channel.web.ChatStreamTracker;

import java.io.ByteArrayInputStream;
import java.io.InputStream;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.util.List;
import java.util.Map;

import static java.nio.charset.StandardCharsets.UTF_8;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class AgentGraphAdaptersTest {
    private static final Turn TURN = new Turn("run", "7", "private", 1, Map.of());
    private static final String URL = "https://example.invalid/approved";
    private final WorkspaceService workspace = mock(WorkspaceService.class);
    private final UserMapper users = mock(UserMapper.class);
    private final AgentService agents = mock(AgentService.class);
    private final ModelConfigService models = mock(ModelConfigService.class);
    private final ProviderChatModelFactory factory = mock(ProviderChatModelFactory.class);
    private final McpServerService servers = mock(McpServerService.class);
    private final McpWorkspaceAccess access = mock(McpWorkspaceAccess.class);
    private final McpClientManager clients = mock(McpClientManager.class);
    private final ToolRegistry registry = mock(ToolRegistry.class);
    private final GraphResourceAccess resources = new GraphResourceAccess(workspace, users,
            new AgentNodeAdapter(agents, models, mock(ChatStreamTracker.class)), models, factory, servers,
            access, clients, registry, mock(GraphHttp.class));

    AgentGraphAdaptersTest() {
        var user = new UserEntity();
        user.setUsername("alice");
        user.setEnabled(true);
        when(users.selectById(7L)).thenReturn(user);
        when(workspace.hasPermission(1L, 7L, "member")).thenReturn(true);
    }

    private Step step(String type, Map<String, String> config) {
        return new Step("n", type, "", config, List.of());
    }

    @Test
    void agentUsesExactIdAndCurrentMembership() {
        var agent = new AgentEntity();
        agent.setId(9L);
        agent.setEnabled(true);
        agent.setName("renamed");
        agent.setWorkspaceId(1L);
        var step = step("AGENT", Map.of("agentId", "9", "agentWorkspaceId", "1"));
        when(agents.getAgent(9L)).thenReturn(agent);
        when(agents.chat(eq(9L), eq("task"), any(String.class), any(ChatOrigin.class))).thenAnswer(invocation -> {
            ChatOrigin origin = invocation.getArgument(3);
            assertEquals("alice", origin.requesterId());
            assertEquals(7L, origin.requesterUserId());
            assertEquals(1L, origin.workspaceId());
            assertEquals("agent_graph", origin.channelType());
            assertEquals(origin.conversationId(), invocation.getArgument(2, String.class));
            return "result";
        });
        assertEquals("result", resources.invoke(1, TURN, step, "task", "", null));
        agent.setModelName("@provider/deleted");
        assertThrows(GraphFault.class, () -> resources.check(1, step));
        agent.setModelName(null);
        agent.setEnabled(false);
        assertThrows(GraphFault.class, () -> resources.check(1, step));
        agent.setEnabled(true);
        when(workspace.hasPermission(1L, 7L, "member")).thenReturn(false);
        assertThrows(GraphFault.class, () -> resources.invoke(1, TURN, step, "task", "", null));
        verify(agents, never()).listAgents();
    }

    @Test
    void modelUsesOnePromptAndNeverFallsBack() {
        var model = new ModelConfigEntity();
        model.setId(5L);
        model.setName("display");
        model.setModelName("m");
        model.setProvider("p");
        model.setEnabled(true);
        when(models.getModel(5L)).thenReturn(model);
        when(models.findAvailableChatModel("p", "m")).thenReturn(model);
        when(models.listEnabledModels()).thenReturn(List.of(model));
        var chat = mock(ChatModel.class);
        when(factory.buildFor(eq(model), any(RetryTemplate.class))).thenReturn(chat);
        when(chat.call(any(Prompt.class))).thenAnswer(invocation -> {
            Prompt prompt = invocation.getArgument(0);
            assertEquals("instructions", prompt.getInstructions().getFirst().getText());
            assertEquals("task", prompt.getInstructions().getLast().getText());
            return new ChatResponse(List.of(new Generation(new AssistantMessage("reply"))));
        });
        var step = step("LLM", Map.of("modelId", "5"));
        assertEquals("5", resources.options(1).models().getFirst().id());
        assertEquals("reply", resources.invoke(1, TURN, step, "task", "instructions", null));
        verify(chat).call(any(Prompt.class));
        model.setEnabled(false);
        for (var type : List.of("LLM", "CLASSIFY", "EXTRACT")) {
            assertThrows(GraphFault.class, () -> resources.check(1, step(type, step.config())));
        }
        verify(models, never()).getDefaultModel();
    }

    @Test
    void mcpRequiresVisibleOnlineServerAndExactEnabledCallback() {
        var step = step("MCP", Map.of("serverId", "8", "tool", "read"));
        var tool = mock(ToolCallback.class);
        var tools = mock(AgentToolSet.class);
        when(tools.callbackByName()).thenReturn(Map.of(McpToolNameResolver.prefixedName(8, "read"), tool));
        when(registry.getEnabledToolSet()).thenReturn(tools);
        when(servers.listToolsByServer(8L)).thenReturn(List.of(new McpToolDescriptor("read", "", null)));
        when(clients.getActiveClients()).thenReturn(Map.of(8L, mock(McpSyncClient.class)));
        when(access.canUse(8L, 1L)).thenReturn(true);
        when(tool.call(eq("{}"), any(ToolContext.class))).thenAnswer(invocation -> {
            var origin = ChatOrigin.from(invocation.getArgument(1, ToolContext.class));
            assertEquals(1L, origin.workspaceId());
            assertEquals(7L, origin.requesterUserId());
            return "result";
        });
        assertEquals("result", resources.invoke(1, TURN, step, "", "{}", null));
        assertThrows(GraphFault.class, () -> resources.check(2, step));
        assertThrows(GraphFault.class, () -> resources.check(1, step("MCP", Map.of("serverId", "8", "tool", "other"))));
        when(tool.call(eq("bad"), any(ToolContext.class))).thenThrow(new IllegalStateException("confidential"));
        var failure = assertThrows(GraphFault.class, () -> resources.invoke(1, TURN, step, "", "bad", null));
        assertFalse(failure.toString().contains("confidential"));
        when(clients.getActiveClients()).thenReturn(Map.of());
        assertThrows(GraphFault.class, () -> resources.check(1, step));
    }

    @Test
    @SuppressWarnings("unchecked")
    void exactHttpTargetCredentialsLimitsAndFailures() throws Exception {
        var client = mock(HttpClient.class);
        var db = mock(JdbcTemplate.class);
        var crypto = new SettingCrypto("test-only-key");
        var policy = new Policy(List.of(new Target(1, URL, "GET", "env.test")));
        var http = new GraphHttp(policy, db, crypto, client);
        var step = step("HTTP", Map.of("method", "GET", "url", URL, "credentialRef", "env.test"));
        String secret = "test-credential";
        assertThrows(GraphFault.class, () -> http.check(2, step));
        assertThrows(GraphFault.class, () -> http.check(1, step("HTTP", Map.of("method", "GET", "url", URL + "/other"))));
        assertThrows(GraphFault.class, () -> http.check(1, step("HTTP", Map.of("method", "POST", "url", URL))));
        assertThrows(GraphFault.class, () -> http.check(1, step));
        when(db.queryForObject(any(String.class), eq(String.class), eq(1L), eq("test"))).thenReturn(crypto.encrypt(secret));
        HttpResponse<InputStream> response = mock(HttpResponse.class);
        when(response.statusCode()).thenReturn(200, 302, 500, 200, 200);
        when(response.body()).thenReturn(new ByteArrayInputStream("answer".getBytes(UTF_8)),
                new ByteArrayInputStream(new byte[0]), new ByteArrayInputStream(new byte[0]),
                new ByteArrayInputStream(secret.getBytes(UTF_8)), new ByteArrayInputStream(new byte[64001]));
        when(client.send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class))).thenAnswer(invocation -> {
            HttpRequest request = invocation.getArgument(0);
            assertEquals("Bearer " + secret, request.headers().firstValue("Authorization").orElseThrow());
            assertEquals(URL + "?q=a+b", request.uri().toString());
            return response;
        });
        String param = "{\"q\":\"a b\"}";
        assertEquals("answer", http.send(1, step, param));
        for (String code : List.of("remote", "remote", "credential", "outputLimit")) {
            var failure = assertThrows(GraphFault.class, () -> http.send(1, step, param));
            assertEquals(code, failure.issue().code());
            assertFalse(failure.issue().toString().contains(secret));
        }
        doThrow(new HttpTimeoutException(secret)).when(client).send(any(HttpRequest.class), any(HttpResponse.BodyHandler.class));
        var timeout = assertThrows(GraphFault.class, () -> http.send(1, step, param));
        assertEquals("timeout", timeout.issue().code());
        assertFalse(timeout.toString().contains(secret));
    }
}
