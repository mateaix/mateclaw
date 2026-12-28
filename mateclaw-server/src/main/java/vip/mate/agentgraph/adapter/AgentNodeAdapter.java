package vip.mate.agentgraph.adapter;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.json.JsonMapper;
import lombok.RequiredArgsConstructor;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import vip.mate.agent.AgentService;
import vip.mate.agent.ContentKind;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.agentgraph.engine.GraphFault;
import vip.mate.agentgraph.engine.GraphPlan.Step;
import vip.mate.agentgraph.engine.NodeAccess.Stream;
import vip.mate.channel.web.ChatStreamTracker;
import vip.mate.llm.model.AgentModelPin;
import vip.mate.llm.service.ModelConfigService;

import java.util.UUID;
import java.util.function.Consumer;

import static vip.mate.agentgraph.engine.GraphFault.require;

@Component
@RequiredArgsConstructor
@ConditionalOnProperty(prefix = "mateclaw.agent-graph", name = "enabled", havingValue = "true")
public class AgentNodeAdapter {
    private final AgentService agents;
    private final ModelConfigService models;
    private final ChatStreamTracker tracker;
    private static final JsonMapper JSON = new JsonMapper();

    long check(long workspace, Step step) {
        require(Long.toString(workspace).equals(step.option("agentWorkspaceId")), step.id(), "agentId", "binding");
        try {
            long id = Long.parseLong(step.option("agentId"));
            var agent = agents.getAgent(id);
            require(id > 0 && Long.valueOf(workspace).equals(agent.getWorkspaceId()) && Boolean.TRUE.equals(agent.getEnabled())
                    && !Integer.valueOf(1).equals(agent.getDeleted()), step.id(), "agentId", "agentUnavailable");
            String model = agent.getModelName();
            if (model != null && !model.isBlank() && !"dsh".equalsIgnoreCase(agent.getRuntimeType())) {
                var pin = AgentModelPin.parse(model);
                var selected = pin == null ? models.resolveModel(model) :
                        models.findAvailableChatModel(pin.provider(), pin.modelName());
                require(selected != null && (pin != null || model.equals(selected.getModelName()))
                        && models.findAvailableChatModel(selected.getProvider(), selected.getModelName()) != null,
                        step.id(), "agentId", "modelUnavailable");
            }
            return id;
        } catch (GraphFault problem) {
            throw problem;
        } catch (RuntimeException problem) {
            throw new GraphFault(step.id(), "agentId", "agentUnavailable");
        }
    }

    static ChatOrigin origin(long workspace, long user, String username) {
        return new ChatOrigin(null, "agent-graph-" + UUID.randomUUID(), username, workspace,
                null, null, null, false, null, "agent_graph", null, null, user);
    }

    String invoke(Step step, ChatOrigin origin, String input, Consumer<String> delta) {
        long id = check(origin.workspaceId(), step);
        String cid = origin.conversationId();
        if (delta == null) return agents.chat(id, input, cid, origin.withAgent(id));
        var live = new StringBuffer();
        var terminal = new StringBuilder();
        var handle = tracker.register(cid);
        var remove = tracker.addEventRelay(cid, (event, raw) -> {
            if (!"content_delta".equals(event)) return;
            try {
                String token = JSON.readTree(raw).path("delta").asText("");
                if (!token.isEmpty() && live.length() + token.length() <= 16000) {
                    live.append(token);
                    delta.accept(token);
                }
            } catch (JsonProcessingException ignored) {
                // Never forward malformed events, tool payloads or private reasoning.
            }
        });
        try {
            collect(step, origin, input, delta, id, live, terminal);
        } finally {
            try {
                tracker.complete(handle);
            } finally {
                remove.run();
            }
        }
        if (live.isEmpty() && !terminal.isEmpty()) delta.accept(terminal.toString());
        return terminal.isEmpty() ? live.toString() : terminal.toString();
    }

    private void collect(Step step, ChatOrigin origin, String input, Consumer<String> delta, long id,
                         StringBuffer live, StringBuilder terminal) {
        // Reactor cancels the upstream subscription when the bounded node task is interrupted.
        agents.chatStructuredStream(id, input, origin.conversationId(), origin.requesterId(), origin.withAgent(id))
                .doOnNext(part -> {
                    if ("tool_call_started".equals(part.eventType()) && delta instanceof Stream stream
                            && part.eventData() != null && part.eventData().get("toolName") instanceof String name) {
                        stream.tool(name);
                    }
                    if ("error".equals(part.eventType())) throw new GraphFault(step.id(), "agentId", "remote");
                    if (part.segmentOnly() || part.content() == null) return;
                    if (part.kind() == ContentKind.FINAL_ANSWER) {
                        terminal.append(part.content());
                    }
                    if (!part.persistenceOnly()) {
                        live.append(part.content());
                        require(live.length() <= 16000, step.id(), "output", "outputLimit");
                        delta.accept(part.content());
                    }
                    require(terminal.length() <= 16000, step.id(), "output", "outputLimit");
                }).then().block();
    }
}
