package vip.mate.observability;

import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import vip.mate.agent.graph.NodeStreamingChatHelper.StreamResult;
import vip.mate.common.text.SecretRedactor;
import vip.mate.observability.LangfuseObservationHandler.Activity;
import vip.mate.observability.LangfuseSettings.Content;
import vip.mate.tool.mcp.runtime.McpToolNameResolver;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Locale;
import java.util.regex.Pattern;

final class TraceContent {
    static final int LIMIT = 8192;
    private static final Pattern IDENTIFIERS = Pattern.compile("(?<!\\d)(?:\\d{17}[\\dXx]|1[3-9]\\d{9})(?!\\d)");
    private static final Pattern THINK = Pattern.compile("(?is)<think(?:ing)?>.*?(?:</think(?:ing)?>|\\z)");

    private TraceContent() {}

    static String session(long workspace, String conversation) {
        try {
            byte[] hash = MessageDigest.getInstance("SHA-256")
                    .digest((workspace + ":" + conversation).getBytes(StandardCharsets.UTF_8));
            return workspace + "-" + HexFormat.of().formatHex(hash, 0, 16);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    static String clean(String text) {
        String bounded = text.substring(0, Math.min(text.length(), LIMIT));
        String redacted = SecretRedactor.redact(THINK.matcher(bounded).replaceAll(""));
        return IDENTIFIERS.matcher(redacted).replaceAll("[redacted]");
    }

    static void field(Activity activity, String name, String text) {
        if (text == null || text.isBlank()) return;
        String value = clean(text);
        activity.span.setAttribute("langfuse.observation." + name, value);
        if (activity.parent == null) activity.span.setAttribute("langfuse.trace." + name, value);
    }

    static void appendChat(Activity turn, StringBuilder output, String text) {
        if (text == null || text.isEmpty()) return;
        if (text.startsWith("[错误]")) turn.fail("agent_error");
        if (turn.policy.content().chat() && output.length() < LIMIT) {
            output.append(text, 0, Math.min(text.length(), LIMIT - output.length()));
        }
    }

    static void chat(Activity turn, String field, String text) {
        if ("output".equals(field) && text != null && text.startsWith("[错误]")) {
            turn.fail("agent_error");
        } else if (turn.policy.content().chat()) {
            field(turn, field, text);
        }
    }

    static boolean captureTool(Content content, String name) {
        if (name == null) return false;
        String normalized = name.toLowerCase(Locale.ROOT);
        if (normalized.contains("delegate") || normalized.contains("subagent") || normalized.equals("taskoutput")) {
            return false;
        }
        return McpToolNameResolver.isMcpPrefixedName(name) ? content.mcp() : content.tools();
    }

    static void request(Activity activity, Prompt prompt, ChatOptions defaults) {
        model(activity, prompt, defaults);
        LangfuseMessages.input(activity, prompt, defaults);
    }

    static void model(Activity activity, Prompt prompt, ChatOptions defaults) {
        var options = prompt.getOptions();
        String model = options == null ? null : options.getModel();
        if ((model == null || model.isBlank()) && defaults != null) model = defaults.getModel();
        activity.span.setAttribute("langfuse.observation.metadata.phase", activity.name);
        if (model != null && !model.isBlank()) {
            activity.span.updateName(model).setAttribute("gen_ai.request.model", model)
                    .setAttribute("langfuse.observation.model.name", model);
        }
    }

    static void result(Activity activity, StreamResult result) {
        if (result == null) {
            activity.fail("retry");
            return;
        }
        usage(activity, result.promptTokens(), result.completionTokens(), result.cacheReadTokens(),
                result.cacheWriteTokens(), result.reasoningTokens());
        if (result.stopped()) activity.span.setAttribute("mateclaw.cancelled", true);
        if (result.partial()) activity.span.setAttribute("mateclaw.partial", true);
        if (result.assistantMessage() != null
                && result.assistantMessage().getMetadata().get("generationFinishReason") instanceof String reason
                && reason.matches("[A-Za-z0-9_-]{1,64}")) {
            activity.span.setAttribute("langfuse.observation.metadata.finishReason", reason);
        }
        if (result.errorMessage() != null) {
            activity.fail(String.valueOf(result.errorType()));
            return;
        }
        LangfuseMessages.output(activity, result.text(), result.thinking(), result.toolCalls());
    }

    static void usage(Activity activity, int input, int output, int read, int write, int reasoning) {
        activity.span.setAttribute("gen_ai.usage.input_tokens", input)
                .setAttribute("gen_ai.usage.output_tokens", output)
                .setAttribute("langfuse.observation.usage_details",
                        "{\"input\":" + input + ",\"output\":" + output + ",\"total\":" + ((long) input + output) + "}")
                .setAttribute("langfuse.observation.metadata.cacheReadTokens", read)
                .setAttribute("langfuse.observation.metadata.cacheWriteTokens", write)
                .setAttribute("langfuse.observation.metadata.reasoningTokens", reasoning);
    }
}
