package vip.mate.agentgraph.adapter;

import lombok.RequiredArgsConstructor;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.tool.ToolCallback;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.retry.support.RetryTemplate;
import org.springframework.stereotype.Component;
import vip.mate.agentgraph.engine.GraphExecution.Turn;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.engine.GraphPlan.Step;
import vip.mate.agentgraph.engine.NodeAccess;
import vip.mate.auth.repository.UserMapper;
import vip.mate.llm.chatmodel.ProviderChatModelFactory;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.tool.ToolRegistry;
import vip.mate.tool.mcp.runtime.McpClientManager;
import vip.mate.tool.mcp.runtime.McpToolNameResolver;
import vip.mate.tool.mcp.runtime.McpWorkspaceAccess;
import vip.mate.tool.mcp.service.McpServerService;
import vip.mate.workspace.core.service.WorkspaceService;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

import static vip.mate.agentgraph.engine.GraphFault.require;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class GraphResourceAccess implements NodeAccess {
    public record Choice(String id, String name, String tool) {}
    public record Options(List<Choice> models, List<Choice> tools) {}

    private final WorkspaceService workspaces;
    private final UserMapper users;
    private final AgentNodeAdapter agents;
    private final ModelConfigService models;
    private final ProviderChatModelFactory factory;
    private final McpServerService servers;
    private final McpWorkspaceAccess access;
    private final McpClientManager clients;
    private final ToolRegistry registry;
    private final GraphHttp http;

    public Options options(long ws) {
        var choices = models.listEnabledModels().stream().filter(this::available)
                .map(m -> new Choice(m.getId().toString(), m.getName() + " · " + m.getProvider(), null)).toList();
        var tools = new ArrayList<Choice>();
        for (var server : servers.listEnabledVisible(ws)) {
            long id = server.getId();
            if (!access.canUse(id, ws) || !clients.getActiveClients().containsKey(id)) continue;
            for (var tool : servers.listToolsByServer(id)) {
                if (callback(id, tool.name()) != null) tools.add(new Choice(Long.toString(id), server.getName(), tool.name()));
            }
        }
        return new Options(choices, tools);
    }

    @Override
    public void authorize(long ws, String userId) {
        caller(ws, userId);
    }

    private String caller(long ws, String userId) {
        try {
            long user = Long.parseLong(userId);
            var account = users.selectById(user);
            if (account != null && Boolean.TRUE.equals(account.getEnabled()) && workspaces.hasPermission(ws, user, "member")) {
                return account.getUsername();
            }
        } catch (RuntimeException ignored) {
            // Identity lookup failures must never grant access.
        }
        throw new GraphFault(null, "actor", "denied");
    }

    private boolean available(ModelConfigEntity model) {
        if (model == null || !Boolean.TRUE.equals(model.getEnabled())
                || model.getModelType() != null && !"chat".equals(model.getModelType())) return false;
        var exact = models.findAvailableChatModel(model.getProvider(), model.getModelName());
        return exact != null && model.getId().equals(exact.getId());
    }

    private ModelConfigEntity model(Step step) {
        try {
            var model = models.getModel(Long.valueOf(step.option("modelId")));
            if (available(model)) return model;
        } catch (RuntimeException ignored) {
            // Never resolve by display name or select a fallback provider.
        }
        throw new GraphFault(step.id(), "modelId", "modelUnavailable");
    }

    private ToolCallback callback(long id, String name) {
        return registry.getEnabledToolSet().callbackByName().get(McpToolNameResolver.prefixedName(id, name));
    }

    private ToolCallback tool(long ws, Step step) {
        try {
            long id = Long.parseLong(step.option("serverId"));
            String name = step.option("tool");
            if (access.canUse(id, ws) && clients.getActiveClients().containsKey(id)
                    && servers.listToolsByServer(id).stream().anyMatch(t -> name.equals(t.name()))) {
                var callback = callback(id, name);
                if (callback != null) return callback;
            }
        } catch (RuntimeException ignored) {
            // Hide server details from other workspaces.
        }
        throw new GraphFault(step.id(), "mcpTools", "toolUnavailable");
    }

    @Override
    public void check(long ws, Step step) {
        switch (step.type()) {
            case "AGENT" -> agents.check(ws, step);
            case "LLM", "CLASSIFY", "EXTRACT" -> model(step);
            case "MCP" -> tool(ws, step);
            case "HTTP" -> http.check(ws, step);
            default -> { }
        }
    }

    @Override
    public String invoke(long ws, Turn turn, Step step, String input, String parameter, Consumer<String> delta) {
        String user = caller(ws, turn.userId());
        var origin = AgentNodeAdapter.origin(ws, Long.parseLong(turn.userId()), user);
        try {
            return switch (step.type()) {
                case "AGENT" -> agents.invoke(step, origin, input, delta);
                case "LLM", "CLASSIFY", "EXTRACT" -> factory.buildFor(model(step),
                        RetryTemplate.builder().maxAttempts(1).build())
                        .call(new Prompt(List.of(new SystemMessage(parameter), new UserMessage(input))))
                        .getResult().getOutput().getText();
                case "MCP" -> tool(ws, step).call(parameter, origin.toToolContext());
                case "HTTP" -> http.send(ws, step, parameter);
                default -> throw new GraphFault(step.id(), "type", "unsupported");
            };
        } catch (GraphFault fault) {
            throw fault;
        } catch (RuntimeException error) {
            throw new GraphFault(step.id(), "run", "remote");
        }
    }
}
