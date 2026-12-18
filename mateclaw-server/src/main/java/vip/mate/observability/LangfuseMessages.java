package vip.mate.observability;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.fasterxml.jackson.databind.node.TextNode;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.model.tool.ToolCallingChatOptions;
import org.springframework.ai.tool.ToolCallback;
import vip.mate.observability.LangfuseObservationHandler.Activity;
import vip.mate.observability.LangfuseSettings.Content;

import java.util.List;
import java.util.regex.Pattern;

/** OpenAI-compatible message shapes for Langfuse's formatted generation view. */
final class LangfuseMessages {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MESSAGE_BUDGET = 32768;
    private static final int TOOL_BUDGET = 32768;
    private static final Pattern SECRET_FIELD = Pattern.compile(
            "(?i)(password|passwd|secret|token|api[_-]?key|authorization|cookie|credential)");

    private LangfuseMessages() {}

    static void input(Activity activity, Prompt prompt, ChatOptions defaults) {
        var content = activity.policy.content();
        if (!content.llm()) return;
        var input = JSON.createObjectNode();
        var messages = input.putArray("messages");
        var instructions = prompt.getInstructions();
        // Prefer the latest turns when the system prompt or conversation history is large.
        int remaining = MESSAGE_BUDGET;
        for (int i = instructions.size() - 1; i >= 0 && remaining > 0; i--) {
            var message = instructions.get(i);
            if (message instanceof ToolResponseMessage tools) {
                var responses = tools.getResponses();
                for (int j = responses.size() - 1; j >= 0 && remaining > 0; j--) {
                    var result = responses.get(j);
                    if (!TraceContent.captureTool(content, result.name())) continue;
                    var item = JSON.createObjectNode().put("role", "tool").put("name", result.name())
                            .put("tool_call_id", result.id()).put("content", payload(result.responseData()));
                    messages.insert(0, item);
                    remaining -= item.toString().length();
                }
                continue;
            }
            var item = JSON.createObjectNode().put("role", message.getMessageType().getValue())
                    .put("content", text(message.getText()));
            if (message instanceof AssistantMessage assistant) {
                calls(item, assistant.getToolCalls(), content);
            }
            messages.insert(0, item);
            remaining -= item.toString().length();
        }
        if (remaining <= 0) activity.span.setAttribute("mateclaw.input.truncated", true);
        var callbacks = ToolCallingChatOptions.mergeToolCallbacks(callbacks(prompt.getOptions()), callbacks(defaults));
        if (callbacks != null && !callbacks.isEmpty()) {
            definitions(input.putArray("tools"), callbacks, content);
        }
        activity.span.setAttribute("langfuse.observation.input", input.toString());
    }

    private static List<ToolCallback> callbacks(ChatOptions options) {
        return options instanceof ToolCallingChatOptions tools ? tools.getToolCallbacks() : null;
    }

    private static void definitions(ArrayNode tools, List<ToolCallback> callbacks, Content content) {
        int remaining = TOOL_BUDGET;
        for (var callback : callbacks) {
            try {
                var definition = callback.getToolDefinition();
                var function = tools.addObject().put("type", "function").putObject("function")
                        .put("name", definition.name());
                if (remaining <= 0 || !TraceContent.captureTool(content, definition.name())) continue;
                var details = JSON.createObjectNode().put("description", text(definition.description()));
                String schema = definition.inputSchema();
                if (schema != null && schema.length() <= remaining) {
                    var parameters = JSON.readTree(schema);
                    if (parameters != null && parameters.isObject()) {
                        sanitize(parameters);
                        details.set("parameters", parameters);
                    }
                }
                int size = details.toString().length();
                if (size <= remaining) {
                    function.setAll(details);
                    remaining -= size;
                }
            } catch (JsonProcessingException | RuntimeException ignored) {
                // A malformed plugin schema must not discard the other tools or prompt.
            }
        }
    }

    static void output(Activity activity, String answer, String thinking, List<AssistantMessage.ToolCall> toolCalls) {
        var content = activity.policy.content();
        String reasoning = content.reasoning() ? text(thinking) : "";
        if (!content.llm() && reasoning.isBlank()) return;
        String visible = content.llm() ? text(answer) : "";
        var message = JSON.createObjectNode().put("role", "assistant");
        if (reasoning.isBlank()) {
            message.put("content", visible);
        } else {
            var parts = message.putArray("content");
            parts.addObject().put("type", "reasoning").put("text", reasoning);
            if (!visible.isEmpty()) parts.addObject().put("type", "text").put("text", visible);
        }
        if (content.llm()) calls(message, toolCalls, content);
        activity.span.setAttribute("langfuse.observation.output", message.toString());
    }

    private static void calls(ObjectNode message, List<AssistantMessage.ToolCall> calls, Content content) {
        if (calls == null || calls.isEmpty()) return;
        var array = message.putArray("tool_calls");
        int remaining = TOOL_BUDGET;
        for (var call : calls) {
            var function = array.addObject().put("id", call.id()).put("type", "function")
                    .putObject("function").put("name", call.name());
            String args = "{}";
            if (remaining > 0 && TraceContent.captureTool(content, call.name())) {
                args = payload(call.arguments());
                remaining -= args.length();
            }
            function.put("arguments", args);
        }
    }

    private static String text(String value) {
        return value == null ? "" : TraceContent.clean(value);
    }

    private static String payload(String value) {
        if (value == null || value.isBlank()) return "";
        String trimmed = value.stripLeading();
        if (!trimmed.startsWith("{") && !trimmed.startsWith("[")) return text(value);
        if (value.length() > TraceContent.LIMIT) return "[truncated]";
        try {
            var node = JSON.readTree(value);
            sanitize(node);
            return node.toString();
        } catch (JsonProcessingException ignored) {
            return "[invalid JSON]";
        }
    }

    private static void sanitize(JsonNode node) {
        if (node instanceof ObjectNode object) {
            for (var property : object.properties()) {
                var child = property.getValue();
                if (SECRET_FIELD.matcher(property.getKey()).find()) {
                    object.put(property.getKey(), "[redacted]");
                } else if (child.isValueNode()) {
                    object.set(property.getKey(), sanitizedValue(child));
                } else {
                    sanitize(child);
                }
            }
        } else if (node instanceof ArrayNode array) {
            for (int i = 0; i < array.size(); i++) {
                var child = array.get(i);
                if (child.isValueNode()) array.set(i, sanitizedValue(child));
                else sanitize(child);
            }
        }
    }

    private static JsonNode sanitizedValue(JsonNode node) {
        if (!node.isTextual() && !node.isIntegralNumber()) return node;
        String value = node.asText();
        String clean = text(value);
        return value.equals(clean) ? node : TextNode.valueOf(clean);
    }
}
