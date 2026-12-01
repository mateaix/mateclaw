package vip.mate.memory.nudge;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.scheduling.annotation.Async;
import org.springframework.stereotype.Service;
import vip.mate.agent.AgentGraphBuilder;
import vip.mate.agent.prompt.PromptLoader;
import vip.mate.llm.model.ModelConfigEntity;
import vip.mate.llm.service.ModelConfigService;
import vip.mate.memory.MemoryProperties;
import vip.mate.memory.service.StructuredMemoryCandidate;
import vip.mate.memory.service.StructuredMemoryService;
import vip.mate.workspace.conversation.ConversationService;
import vip.mate.workspace.conversation.MessageMetadataJson;
import vip.mate.memory.identity.MemoryOwnerResolver;
import vip.mate.workspace.conversation.model.MessageEntity;

import java.time.Instant;
import java.util.List;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Memory Nudge service — periodically reviews recent conversation turns
 * and extracts structured memory entries (user/feedback/project/reference).
 * <p>
 * Triggered every N turns via ConversationCompletedEvent.
 * Runs async to avoid blocking the user response.
 *
 * @author MateClaw Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class MemoryNudgeService {

    private final ConversationService conversationService;
    private final StructuredMemoryService structuredMemoryService;
    private final ModelConfigService modelConfigService;
    private final AgentGraphBuilder agentGraphBuilder;
    private final MemoryProperties properties;
    private final ObjectMapper objectMapper;

    /** Per-agent cooldown tracking */
    private final ConcurrentHashMap<String, Instant> lastNudgeTimes = new ConcurrentHashMap<>();

    /**
     * Check if a nudge should be triggered and execute if so.
     * Called from PostConversationMemoryListener or directly.
     */
    /** Backwards-compatible entry without an owner key (writes shared memory). */
    @Async
    public void maybeNudge(Long agentId, String conversationId, int messageCount) {
        maybeNudge(agentId, conversationId, messageCount, null);
    }

    @Async
    public void maybeNudge(Long agentId, String conversationId, int messageCount, String ownerKey) {
        if (!properties.isNudgeEnabled()) {
            return;
        }
        // Check turn interval
        if (properties.getNudgeTurnInterval() <= 0
                || messageCount % properties.getNudgeTurnInterval() != 0) {
            return;
        }

        // Cooldown keyed per (agent, owner) so one owner can't starve another.
        String cooldownKey = agentId + ":" + (ownerKey == null ? "" : ownerKey);
        if (isInCooldown(cooldownKey)) {
            log.debug("[Nudge] Agent {} (owner {}) is in cooldown, skipping", agentId, ownerKey);
            return;
        }

        try {
            if (doNudge(agentId, conversationId, ownerKey)) {
                lastNudgeTimes.put(cooldownKey, Instant.now());
            }
        } catch (Exception e) {
            log.warn("[Nudge] Failed for agent={}, conv={}: {}",
                    agentId, conversationId, e.getMessage());
        }
    }

    private boolean doNudge(Long agentId, String conversationId, String ownerKey) {
        // 1. Load recent messages
        List<MessageEntity> messages = conversationService.listMessages(conversationId);
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        int maxReview = properties.getNudgeMaxMessages();
        List<MessageEntity> recent = messages.size() > maxReview
                ? messages.subList(messages.size() - maxReview, messages.size())
                : messages;

        if (recent.size() < 4) {
            log.debug("[Nudge] Not enough messages to review ({}), skipping", recent.size());
            return false;
        }

        if (ownerKey != null && !ownerKey.isBlank() && !MemoryOwnerResolver.SYSTEM_OWNER.equals(ownerKey)) {
            for (MessageEntity message : recent) {
                if ("user".equals(message.getRole()) && !ownerKey.equals(MessageMetadataJson.textValue(
                        message.getMetadata(), MemoryOwnerResolver.MESSAGE_OWNER_KEY))) {
                    log.debug("[Nudge] Skipping history without matching turn ownership for agent={}", agentId);
                    return false;
                }
            }
        }

        // 2. Build transcript
        String transcript = buildTranscript(recent);
        if (transcript.isBlank()) return false;

        // 3. Load existing structured memories for dedup (owner-scoped)
        String existingMemories = structuredMemoryService.buildMemoryBlock(agentId, ownerKey);

        // 4. Build prompt
        String systemPrompt = PromptLoader.loadPrompt("memory/nudge-system");
        String userTemplate = PromptLoader.loadPrompt("memory/nudge-user");
        String userPrompt = userTemplate
                .replace("{transcript}", transcript)
                .replace("{existing_memories}", existingMemories.isBlank() ? "(none)" : existingMemories);

        // 5. Call LLM (with rate limit retry)
        String llmResponse;
        try {
            ChatModel chatModel = buildChatModel();
            Prompt prompt = new Prompt(List.of(
                    new SystemMessage(systemPrompt),
                    new UserMessage(userPrompt)
            ));
            llmResponse = callLlmWithRetry(chatModel, prompt, 2);
            if (llmResponse == null) {
                log.warn("[Nudge] LLM returned null after retries for agent={}", agentId);
                return false;
            }
        } catch (Exception e) {
            log.warn("[Nudge] LLM call failed for agent={}: {}", agentId, e.getMessage());
            return false;
        }

        // 6. Parse and apply
        try {
            JsonNode root = parseJsonResponse(llmResponse);
            if (root == null || !root.isArray()) {
                log.debug("[Nudge] No entries extracted for agent={}", agentId);
                return false;
            }

            int saved = 0;
            for (JsonNode entry : root) {
                var candidate = StructuredMemoryCandidate.fromJson(entry);
                if (candidate.isEmpty() || !candidate.get().isAdmissible(java.time.LocalDate.now())) continue;

                try {
                    structuredMemoryService.remember(agentId, candidate.get(), "nudge", ownerKey);
                    saved++;
                } catch (Exception e) {
                    log.debug("[Nudge] Failed to save entry {}/{}: {}",
                            candidate.get().type(), candidate.get().key(), e.getMessage());
                }
            }

            if (saved > 0) {
                log.info("[Nudge] Extracted {} entries for agent={}", saved, agentId);
            }
            return true;

        } catch (Exception e) {
            log.warn("[Nudge] Failed to parse nudge response for agent={}: {}", agentId, e.getMessage());
            return false;
        }
    }

    private String buildTranscript(List<MessageEntity> messages) {
        StringBuilder sb = new StringBuilder();
        for (MessageEntity msg : messages) {
            String role = msg.getRole();
            String content = msg.getContent();
            if (content == null || content.isBlank()) continue;
            if (!"user".equals(role) && !"assistant".equals(role)) continue;

            String label = "user".equals(role) ? "User" : "Assistant";
            if (content.length() > 1500) {
                content = content.substring(0, 1500) + "... [truncated]";
            }
            sb.append(label).append(": ").append(content).append("\n\n");
        }
        return sb.toString().trim();
    }

    private ChatModel buildChatModel() {
        ModelConfigEntity defaultModel = modelConfigService.getDefaultModel();
        return agentGraphBuilder.buildRuntimeChatModel(defaultModel);
    }

    private JsonNode parseJsonResponse(String response) {
        if (response == null || response.isBlank()) return null;
        String cleaned = response.trim();
        if (cleaned.startsWith("```json")) cleaned = cleaned.substring(7);
        else if (cleaned.startsWith("```")) cleaned = cleaned.substring(3);
        if (cleaned.endsWith("```")) cleaned = cleaned.substring(0, cleaned.length() - 3);
        cleaned = cleaned.trim();

        try {
            return objectMapper.readTree(cleaned);
        } catch (Exception e) {
            log.debug("[Nudge] JSON parse failed: {}", e.getMessage());
            return null;
        }
    }

    private String callLlmWithRetry(ChatModel chatModel, Prompt prompt, int maxRetries) {
        for (int attempt = 0; attempt <= maxRetries; attempt++) {
            try {
                ChatResponse response = chatModel.call(prompt);
                if (response != null && response.getResult() != null
                        && response.getResult().getOutput() != null) {
                    return response.getResult().getOutput().getText();
                }
                return null;
            } catch (Exception e) {
                if (attempt < maxRetries && isRateLimitError(e)) {
                    long delay = 5000L * (attempt + 1);
                    log.info("[Nudge] Rate limited, waiting {}ms before retry ({}/{})",
                            delay, attempt + 1, maxRetries);
                    try { Thread.sleep(delay); } catch (InterruptedException ie) {
                        Thread.currentThread().interrupt();
                        return null;
                    }
                } else {
                    throw e instanceof RuntimeException re ? re : new RuntimeException(e);
                }
            }
        }
        return null;
    }

    private boolean isRateLimitError(Exception e) {
        String msg = e.getMessage();
        return msg != null && (msg.contains("429") || msg.contains("rate_limit")
                || msg.contains("速率限制") || msg.contains("Too Many Requests"));
    }

    private boolean isInCooldown(String cooldownKey) {
        Instant lastRun = lastNudgeTimes.get(cooldownKey);
        if (lastRun == null) return false;
        long cooldownSeconds = properties.getNudgeCooldownMinutes() * 60L;
        return Instant.now().isBefore(lastRun.plusSeconds(cooldownSeconds));
    }
}
