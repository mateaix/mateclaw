package vip.mate.agent.graph;

import vip.mate.observability.AgentObservationService;
import java.util.function.Supplier;

import vip.mate.llm.chatmodel.ChatModelDefaults;
import vip.mate.llm.chatmodel.AssistantMessageParts;
import org.springframework.ai.chat.messages.part.ReasoningPart;
import org.springframework.ai.chat.metadata.FinishReasonCategory;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.model.ChatResponse;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.openai.OpenAiChatOptions;
import org.springframework.http.HttpHeaders;
import org.springframework.web.reactive.function.client.WebClientResponseException;
import vip.mate.channel.web.ChatStreamTracker;
import vip.mate.llm.ProviderHttpError;
import vip.mate.llm.chatmodel.AssistantThinkingRelay;
import vip.mate.llm.chatmodel.ReasoningContentCache;
import vip.mate.llm.chatmodel.ThinkingLevelHolder;

import reactor.core.Disposable;
import reactor.core.publisher.Flux;

import java.time.Duration;
import java.time.Instant;
import java.time.ZonedDateTime;
import java.time.format.DateTimeFormatter;
import java.time.format.DateTimeParseException;
import java.util.ArrayList;
import java.util.List;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ThreadLocalRandom;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Consumer;

/**
 * 节点级流式 LLM 调用辅助
 * <p>
 * 核心原则：模型流驱动渠道流，State 只保存最终聚合结果。
 * <ul>
 *   <li>调用 {@code chatModel.stream(prompt)}，逐 chunk 处理</li>
 *   <li>从每个 chunk 中提取 content delta 和 thinking delta（reasoningContent）</li>
 *   <li>通过 {@link ChatStreamTracker} 实时广播 content_delta / thinking_delta</li>
 *   <li>同时内部累积完整 text、thinking 和 tool calls</li>
 *   <li>流结束后返回 {@link StreamResult} 供节点写回 State</li>
 * </ul>
 * <p>
 * 所有面向用户的 LLM 节点（ReasoningNode、StepExecutionNode、PlanSummaryNode 等）
 * 统一使用此 helper，而不是各自散落 {@code chatModel.call()}。
 *
 * @author MateClaw Team
 */
@Slf4j
public class NodeStreamingChatHelper {
    private AgentObservationService tracing;

    public void setTracing(AgentObservationService tracing) {
        this.tracing = tracing;
    }

    private final ChatStreamTracker streamTracker;

    /**
     * Ordered fallback chain tried after the primary model exhausts retries.
     * Each entry is attempted once (no retry); the first successful response
     * wins. Empty list disables fallover entirely. See RFC-009.
     *
     * <p>Stored as {@link vip.mate.llm.failover.FallbackEntry} (providerId +
     * ChatModel) so the chain walker can consult {@link vip.mate.llm.failover.ProviderHealthTracker}
     * — cooldown state is keyed by providerId, not by ChatModel instance.</p>
     */
    private final List<vip.mate.llm.failover.FallbackEntry> fallbackChain;

    /** Optional cache-metrics aggregator; {@code null} in tests or when the bean is absent. */
    private final vip.mate.llm.cache.LlmCacheMetricsAggregator cacheMetrics;

    /** Optional per-provider health tracker; {@code null} in tests or when bean absent. */
    private final vip.mate.llm.failover.ProviderHealthTracker healthTracker;

    /**
     * Provider id of the primary {@link ChatModel} this helper drives. Used
     * by {@link #streamCallInternal} to consult / update {@link #healthTracker}
     * for the primary too — if a provider's API key is revoked, primary
     * cooldown lets us bypass the 5-retry stall on subsequent calls within
     * the same conversation. Falls back to {@code null} when unknown
     * (legacy callers, tests).
     */
    private final String primaryProviderId;

    /**
     * RFC-009 Phase 4: membership gate for usable providers. A provider is
     * removed from the pool on HARD errors (AUTH_ERROR / BILLING /
     * MODEL_NOT_FOUND) so subsequent requests skip it entirely without
     * burning a round-trip. {@code null} disables the gate (legacy callers,
     * tests) — every provider then counts as in-pool (fail-open).
     */
    private final vip.mate.llm.failover.AvailableProviderPool providerPool;

    /**
     * Inter-frame idle timeout (seconds) applied to every streaming LLM call.
     * The JDK HttpClient request timeout (which {@code setReadTimeout} maps to)
     * only protects up to the response headers; once they arrive the clock
     * stops, so a provider that returns 200 + a first SSE frame then goes
     * silent hangs the body Flux forever — no exception, so health tracking /
     * failover never engage (issue #585). A reactor {@code .timeout()} on the
     * delta Flux fills that gap: total silence for this long propagates a
     * {@code TimeoutException} down the existing error path (classifyError
     * buckets it as a retryable SERVER_ERROR).
     * <p>
     * Defaults to {@link vip.mate.llm.chatmodel.HttpTimeouts#DEFAULT_STREAM_IDLE_TIMEOUT}
     * (180s). {@code 0} or negative disables it (for tests / opt-out).
     * Production wiring sets it from {@code ModelConfigEntity.requestTimeoutSeconds}
     * so a single per-model knob governs both the connect-level read timeout
     * and the body-level idle timeout.
     */
    private long streamIdleTimeoutSec =
            vip.mate.llm.chatmodel.HttpTimeouts.DEFAULT_STREAM_IDLE_TIMEOUT.toSeconds();

    public NodeStreamingChatHelper(ChatStreamTracker streamTracker) {
        this(streamTracker, List.of(), null, null, null, null);
    }

    /**
     * @deprecated use the full constructor — a single fallback cannot
     *     express the ordered multi-provider chain from RFC-009.
     */
    @Deprecated
    public NodeStreamingChatHelper(ChatStreamTracker streamTracker, ChatModel fallbackModel) {
        this(streamTracker, wrap(fallbackModel), null, null, null, null);
    }

    /**
     * @deprecated use the full constructor.
     */
    @Deprecated
    public NodeStreamingChatHelper(ChatStreamTracker streamTracker, ChatModel fallbackModel,
                                   vip.mate.llm.cache.LlmCacheMetricsAggregator cacheMetrics) {
        this(streamTracker, wrap(fallbackModel), cacheMetrics, null, null, null);
    }

    /**
     * Chain constructor without health tracker — primarily for tests and
     * legacy wiring. Production callers should use the full constructor.
     */
    public NodeStreamingChatHelper(ChatStreamTracker streamTracker,
                                   List<vip.mate.llm.failover.FallbackEntry> fallbackChain,
                                   vip.mate.llm.cache.LlmCacheMetricsAggregator cacheMetrics) {
        this(streamTracker, fallbackChain, cacheMetrics, null, null, null);
    }

    /**
     * Constructor with health tracker but unknown primary provider — used by
     * tests where the helper isn't tied to a specific primary. Primary
     * health tracking is disabled for instances built this way.
     */
    public NodeStreamingChatHelper(ChatStreamTracker streamTracker,
                                   List<vip.mate.llm.failover.FallbackEntry> fallbackChain,
                                   vip.mate.llm.cache.LlmCacheMetricsAggregator cacheMetrics,
                                   vip.mate.llm.failover.ProviderHealthTracker healthTracker) {
        this(streamTracker, fallbackChain, cacheMetrics, healthTracker, null, null);
    }

    /**
     * Constructor that wires health tracker + primary provider id but leaves
     * the {@link vip.mate.llm.failover.AvailableProviderPool} disabled. Kept
     * so existing tests (e.g. {@code NodeStreamingChatHelperFailoverTest})
     * compile unchanged — they don't exercise the pool gate.
     */
    public NodeStreamingChatHelper(ChatStreamTracker streamTracker,
                                   List<vip.mate.llm.failover.FallbackEntry> fallbackChain,
                                   vip.mate.llm.cache.LlmCacheMetricsAggregator cacheMetrics,
                                   vip.mate.llm.failover.ProviderHealthTracker healthTracker,
                                   String primaryProviderId) {
        this(streamTracker, fallbackChain, cacheMetrics, healthTracker, primaryProviderId, null);
    }

    /**
     * Full constructor — preferred for production wiring. The
     * {@link vip.mate.llm.failover.AvailableProviderPool} hookup gates both
     * the primary short-circuit and the fallback walker; passing {@code null}
     * runs in fail-open mode (every provider counted as in-pool).
     */
    public NodeStreamingChatHelper(ChatStreamTracker streamTracker,
                                   List<vip.mate.llm.failover.FallbackEntry> fallbackChain,
                                   vip.mate.llm.cache.LlmCacheMetricsAggregator cacheMetrics,
                                   vip.mate.llm.failover.ProviderHealthTracker healthTracker,
                                   String primaryProviderId,
                                   vip.mate.llm.failover.AvailableProviderPool providerPool) {
        this.streamTracker = streamTracker;
        this.fallbackChain = fallbackChain == null ? List.of() : List.copyOf(fallbackChain);
        this.cacheMetrics = cacheMetrics;
        this.healthTracker = healthTracker;
        this.primaryProviderId = primaryProviderId;
        this.providerPool = providerPool;
    }

    /**
     * Optional hook fired with the raw error chain whenever the PRIMARY model
     * rejects a call for exceeding its context window. Lets the caller feed
     * the server-reported limit back into the context-window resolver so the
     * next turn budgets against the model's true window. Fallback-model
     * rejections are not reported — they belong to a different model.
     */
    private Consumer<String> contextLimitObserver;

    public void setContextLimitObserver(Consumer<String> observer) {
        this.contextLimitObserver = observer;
    }

    private static List<vip.mate.llm.failover.FallbackEntry> wrap(ChatModel m) {
        // Legacy single-fallback path: providerId is unknown so health tracking
        // is silently disabled for that one entry (it gets a synthetic id).
        return m == null ? List.of() : List.of(new vip.mate.llm.failover.FallbackEntry("__legacy__", m));
    }

    /**
     * Map an {@link ErrorType} to the matching pool
     * {@link vip.mate.llm.failover.AvailableProviderPool.RemovalSource} for
     * provider-wide HARD failures (AUTH / BILLING). Returns {@code null} for
     * SOFT errors, benign types, and model-scoped errors — those keep the
     * provider in-pool.
     *
     * <p>{@code MODEL_NOT_FOUND} is deliberately excluded: it means the
     * provider rejected one specific model id, not that the provider is
     * unusable. Evicting the whole provider would needlessly take its other
     * models offline. SOFT errors are absorbed by
     * {@link vip.mate.llm.failover.ProviderHealthTracker}'s cooldown instead.</p>
     */
    private static vip.mate.llm.failover.AvailableProviderPool.RemovalSource hardRemovalSource(ErrorType type) {
        // Policy lives on the enum ({@code evictsProvider}); this switch is
        // only the name mapping to the pool's RemovalSource. A type marked
        // evicting but missing here falls through to null (fail-open, logged
        // nowhere) — extend the switch when adding a new evicting type.
        if (type == null || !type.evictsProvider()) return null;
        return switch (type) {
            case AUTH_ERROR -> vip.mate.llm.failover.AvailableProviderPool.RemovalSource.AUTH_ERROR;
            case BILLING -> vip.mate.llm.failover.AvailableProviderPool.RemovalSource.BILLING;
            default -> null;
        };
    }

    /**
     * True when {@code type} reflects the <i>provider's own health</i> (auth,
     * billing, rate limit, server error, empty response) rather than something
     * specific to the requested model or prompt. Only provider-level failures
     * should feed pool eviction and the consecutive-failure cooldown tracker —
     * a {@code MODEL_NOT_FOUND} / {@code CLIENT_ERROR} / {@code PROMPT_TOO_LONG}
     * says nothing about whether the provider's other models still work.
     */
    private static boolean isProviderLevelFailure(ErrorType type) {
        return type != null && type.countsHealth();
    }

    /** Convenience: pool-aware membership check. Null pool means fail-open (everyone in). */
    private boolean inPool(String providerId) {
        return providerPool == null || providerId == null || providerPool.contains(providerId);
    }

    /**
     * Remove the given provider from the pool if {@code errorType} is HARD
     * (AUTH_ERROR / BILLING / MODEL_NOT_FOUND). No-op when the pool is
     * disabled, the provider id is unknown, or the error is SOFT.
     */
    private void removeFromPool(String providerId, ErrorType errorType, String message) {
        if (providerPool == null || providerId == null) return;
        var source = hardRemovalSource(errorType);
        if (source == null) return;
        providerPool.remove(providerId, source, message != null ? message : errorType.name());
    }

    /** Defensively re-affirm pool membership after a successful call. Idempotent + cheap. */
    private void addToPool(String providerId) {
        if (providerPool == null || providerId == null) return;
        providerPool.add(providerId);
    }

    /**
     * 流式调用 LLM 并实时广播增量内容
     *
     * @param chatModel      LLM 模型
     * @param prompt         完整 prompt
     * @param conversationId 会话 ID，用于广播
     * @param phase          阶段标识，用于日志（如 "reasoning"、"step_execution"）
     * @return 聚合结果
     */
    public StreamResult streamCall(ChatModel chatModel, Prompt prompt,
                                   String conversationId, String phase) {
        return streamCallInternal(chatModel, prompt, conversationId, phase, PublicationMode.LIVE);
    }

    /**
     * 流式调用 LLM 但不广播增量内容到前端。
     * <p>
     * 用于 PlanGenerationNode 等返回结构化 JSON 的节点 —— LLM 输出不应直接展示给用户，
     * 需要后续解析后再决定是否广播。
     *
     * @param chatModel      LLM 模型
     * @param prompt         完整 prompt
     * @param conversationId 会话 ID（仅用于日志，不广播）
     * @param phase          阶段标识
     * @return 聚合结果
     */
    public StreamResult streamCallSilent(ChatModel chatModel, Prompt prompt,
                                          String conversationId, String phase) {
        return streamCallInternal(chatModel, prompt, conversationId, phase, PublicationMode.SILENT);
    }

    /**
     * Accumulate a candidate answer without publishing content deltas. Thinking
     * and lifecycle/error events remain live while the caller validates it.
     */
    public StreamResult streamCallBufferedContent(ChatModel chatModel, Prompt prompt,
                                                  String conversationId, String phase) {
        return streamCallInternal(chatModel, prompt, conversationId, phase, PublicationMode.BUFFER_CONTENT);
    }

    private enum PublicationMode {
        LIVE, BUFFER_CONTENT, SILENT
    }

    /**
     * 广播文本内容到前端（用于 silent 调用后手动推送 direct_answer 等）
     */
    public void broadcastContent(String conversationId, String content) {
        if (content != null && !content.isEmpty()) {
            broadcastDelta(conversationId, "content_delta", content);
        }
    }

    /**
     * Broadcast a lightweight progress event so the frontend shows activity
     * during silent LLM calls (e.g. triage). Sent as a "progress" SSE event.
     */
    public void broadcastProgress(String conversationId, String message) {
        if (streamTracker == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        streamTracker.broadcastObject(conversationId, "progress",
                Map.of("message", message != null ? message : ""));
    }

    // ==================== 重试配置 ====================

    /** Start checking for repeated reasoning only after a substantial transcript. */
    private static final int THINKING_REPEAT_MIN_CHARS = 32768;
    /**
     * Memory safety fallback, distinct from repetition. The local highest
     * Anthropic thinking tier allows 32768 tokens, not characters; reserve
     * conservative character headroom and honor larger configured output budgets.
     */
    private static final long THINKING_ONLY_MIN_SAFETY_CAP_CHARS = 32768L * 16;

    /**
     * Narrow content-repetition guard — fires when the buffer ends with
     * the same period-sized chunk repeated {@link
     * #CONTENT_REPEAT_MAX_OCCURRENCES}+ times in a row. Picked to catch
     * the specific failure mode where reasoning-mode models (qwen3.6,
     * deepseek-r1) get into a "Wait, I should X. → 写答案 → Wait, I
     * should Y. → 写同一份答案 → …" self-arguing loop and emit the same
     * final-answer paragraph dozens of times until {@code max_tokens}
     * runs out.
     *
     * <p>Tests probe sizes from {@link #CONTENT_REPEAT_MIN_PERIOD} up
     * to {@link #CONTENT_REPEAT_MAX_PERIOD}; the smallest period that
     * yields the required consecutive copies trips the guard. 4
     * verbatim consecutive copies of any 24+ char unit is a near-
     * impossible coincidence in real text, so false positives are very
     * rare. Not as exhaustive as the previous {@code RepetitionDetector}
     * (removed at 42d406ff for being brittle on legitimate long-form
     * content), just the cheap specific check that catches this loop.
     */
    public static final int CONTENT_REPEAT_MIN_PERIOD = 24;
    public static final int CONTENT_REPEAT_MAX_PERIOD = 240;
    private static final int CONTENT_REPEAT_MAX_OCCURRENCES = 4;
    /**
     * Re-scan every N chars of new content. Smaller = faster reaction,
     * larger = less CPU. The probe loop is O(period_range × occurrences)
     * char comparisons per scan — cheap even at 400-char intervals.
     */
    private static final int CONTENT_REPEAT_CHECK_INTERVAL = 200;

    /**
     * Maximum retry attempts for SERVER_ERROR / transient network failures.
     * Total LLM calls per turn = MAX_RETRIES + 1 (attempt 0 is the initial,
     * attempts 1..MAX_RETRIES are the retries). Bumped from 5 to 10 in
     * commit 1dd99b68 so sustained wiki batch load can ride out provider
     * flaps without surfacing the error.
     *
     * <p>Package-private so {@code LaneDPerformanceFixesTest} can stay in
     * sync without a magic number — when this value changes again, the
     * test follows automatically.
     */
    static final int MAX_RETRIES = 10;
    // RATE_LIMIT: fail fast to failover chain — staying on the same
    // provider during a rate-limit window wastes time without recovery.
    // SERVER_ERROR keeps MAX_RETRIES (upstream flaps often self-heal).
    static final int MAX_RETRIES_RATE_LIMIT = 2;
    // EMPTY_RESPONSE: transient gateway blip often resolves on same-model
    // retry (e.g., proxy timeout returns HTTP 200 with empty body). Keep
    // the cap low — if it truly takes 4+ attempts, the provider is sick.
    static final int MAX_RETRIES_EMPTY_RESPONSE = 3;
    static final long EMPTY_RESPONSE_BACKOFF_MS = 250;
    // UNKNOWN: conservative retry cap. Defensive: retry what we can't
    // classify, but with a smaller budget than SERVER_ERROR (5 vs 10) to
    // avoid masking truly fatal errors. MAX_TOTAL_DURATION_MS is the
    // ultimate safety net.
    static final int MAX_RETRIES_UNKNOWN = 5;
    // OVERLOADED: the provider's serving capacity is saturated (Anthropic 529,
    // "engine_overloaded", "model is overloaded"). Unlike RATE_LIMIT this says
    // nothing about the caller's key, so waiting on the same provider is the
    // productive move — recovery periods are typically tens of seconds, hence
    // the dedicated long backoff table below instead of the generic 3s-based
    // exponential.
    static final int MAX_RETRIES_OVERLOADED = 5;
    /**
     * Backoff table for {@link ErrorType#OVERLOADED} retries, indexed by
     * {@code attempt - 1} (attempts past the table reuse the last entry).
     * A ±30% jitter is applied on top so concurrent conversations don't
     * re-hit a saturated provider in lockstep. The 3-minute wall-clock
     * budget still bounds the total wait.
     */
    static final long[] OVERLOADED_BACKOFF_MS = {10_000, 20_000, 40_000, 60_000, 60_000};
    // Hard time budget for the primary retry loop (3 min). Prevents
    // retries from stalling a single conversation turn indefinitely.
    // Aligned with WikiProcessingService.llmMaxTotalDurationMs.
    //
    // Because the backoff grows exponentially (3s, 6s, 12s, 24s, 48s, then
    // capped at 60s), this wall-clock budget — not MAX_RETRIES — is what
    // actually bounds a sustained SERVER_ERROR loop: only ~8 of the 10
    // retries fit inside 3 minutes before the elapsed-time check in
    // streamCallInternal breaks to the fallback chain.
    //
    // These three values are instance fields seeded from the DEFAULT_*
    // constants (rather than compile-time constants) so tests can shrink
    // them to exercise the full retry path in milliseconds instead of
    // minutes. Production wiring never overrides them — see
    // setRetryTimingForTest.
    private static final long DEFAULT_MAX_TOTAL_DURATION_MS = 3 * 60 * 1000L;
    private static final long DEFAULT_BACKOFF_BASE_MS = 3000;
    private static final long DEFAULT_BACKOFF_CAP_MS = 60_000;

    private long maxTotalDurationMs = DEFAULT_MAX_TOTAL_DURATION_MS;
    private long backoffBaseMs = DEFAULT_BACKOFF_BASE_MS;
    private long backoffCapMs = DEFAULT_BACKOFF_CAP_MS;

    /**
     * Test-only seam to shrink the retry backoff and total-time budget so the
     * full {@link #MAX_RETRIES} path (or the time-budget cut-off) can be
     * exercised in milliseconds instead of minutes. Package-private and never
     * invoked from production wiring, which always keeps the {@code DEFAULT_*}
     * timings.
     *
     * @param backoffBaseMs       base backoff for the first retry (doubles each attempt)
     * @param backoffCapMs        per-attempt backoff ceiling
     * @param maxTotalDurationMs  hard wall-clock budget for the whole primary retry loop
     */
    void setRetryTimingForTest(long backoffBaseMs, long backoffCapMs, long maxTotalDurationMs) {
        this.backoffBaseMs = backoffBaseMs;
        this.backoffCapMs = backoffCapMs;
        this.maxTotalDurationMs = maxTotalDurationMs;
    }

    /**
     * Override the streaming inter-frame idle timeout (seconds). Wired from
     * {@code ModelConfigEntity.requestTimeoutSeconds} by AgentGraphBuilder so a
     * single per-model knob governs both the connect-level read timeout and
     * the body-level idle timeout. {@code 0} or negative disables the idle
     * timeout (used by tests / opt-out). See {@link #streamIdleTimeoutSec}.
     */
    public void setStreamIdleTimeoutSec(long seconds) {
        this.streamIdleTimeoutSec = seconds;
    }

    private static final ObjectMapper TOOL_ARG_JSON_MAPPER = new ObjectMapper();

    /**
     * 分类错误类型（用于分级重试和上层 Node 决策）
     */
    private static ErrorType classifyError(Throwable error) {
        String msg = extractFullErrorChain(error);
        // Trust structured transport status before body text (which can mention
        // unrelated context/token errors). Bound malformed cyclic cause chains.
        Throwable current = error;
        int transportStatus = 0;
        for (int depth = 0; current != null && depth < 32; depth++, current = current.getCause()) {
            int status = current instanceof WebClientResponseException response
                    ? response.getStatusCode().value() : ProviderHttpError.status(current);
            if (status == 413) return ErrorType.PAYLOAD_TOO_LARGE;
            if (transportStatus == 0 && status != 0) transportStatus = status;
        }
        String payloadText = msg.toLowerCase(Locale.ROOT);
        if (transportStatus == 0 && (hasHttpStatus(0, msg, 413)
                || payloadText.contains("payload too large")
                || payloadText.contains("request entity too large")
                || payloadText.contains("请求体过大"))) {
            return ErrorType.PAYLOAD_TOO_LARGE;
        }
        // PTL: prompt too long / context length exceeded
        if (msg.contains("prompt is too long")
                || msg.contains("context_length_exceeded")
                || msg.contains("context length exceeded")
                || msg.contains("maximum context length")
                || msg.contains("token limit")
                || msg.contains("This model's maximum context length")
                || msg.contains("请求体中的 input tokens 总数超出了模型允许")) {
            return ErrorType.PROMPT_TOO_LONG;
        }
        // Auth errors — keys, certs, DNS, TLS infrastructure. These will not
        // self-heal on retry (a bad API key / expired cert / wrong host won't
        // suddenly become valid), so classify as AUTH_ERROR to terminate the
        // retry loop and hand off to the fallback chain.
        // Infrastructure-level permanent failures checked first:
        //   DNS resolution (UnknownHostException) — misconfigured endpoint
        //   TLS certificate (CertificateException, SSLPeerUnverifiedException,
        //     pkix path building failed, certificate verify failed) — expired
        //     or untrusted certs that cannot recover without human intervention
        if (msg.contains("UnknownHostException")
                || msg.contains("CertificateException")
                || msg.contains("SSLPeerUnverifiedException")
                // Java's ValidatorException emits "PKIX path building failed" with an
                // uppercase PKIX, and the error chain is not lower-cased — the pattern
                // must match the real casing, otherwise the fatal cert failure falls
                // through to the retryable SERVER_ERROR bucket and is retried in vain.
                || msg.contains("PKIX path building failed")
                || msg.contains("certificate verify failed")
                || msg.contains("certificate_unknown")) {
            return ErrorType.AUTH_ERROR;
        }
        if (hasHttpStatus(transportStatus, msg, 401) || msg.contains("Unauthorized") || msg.contains("Invalid API Key")
                || msg.contains("authentication") || msg.contains("AuthenticationError")) {
            return ErrorType.AUTH_ERROR;
        }
        // Overloaded — the provider's serving capacity is saturated. Checked
        // BEFORE the rate-limit patterns: providers commonly surface overload
        // through a reused 429 status ("engine_overloaded" arrives alongside
        // "429" in the same chain), and the more specific semantic must win —
        // an overloaded provider deserves patient same-provider backoff, not
        // the rate-limit fast-failover path.
        if (msg.contains("engine_overloaded")
                || msg.contains("overloaded_error")     // Anthropic 529 body type
                || msg.contains("Overloaded")           // Anthropic 529 message
                || msg.contains("model is overloaded")  // Gemini / OpenAI-compatible
                || hasHttpStatus(transportStatus, msg, 529)
                || msg.contains("server is busy")
                || msg.contains("当前分组上游负载已饱和")) { // SiliconFlow group saturation
            return ErrorType.OVERLOADED;
        }
        // Rate limit
        if (hasHttpStatus(transportStatus, msg, 429) || msg.contains("rate_limit") || msg.contains("RateLimitError")
                || msg.contains("Too Many Requests")) {
            return ErrorType.RATE_LIMIT;
        }
        // Thinking block errors (Anthropic: old thinking blocks cannot be modified)
        if (msg.contains("thinking blocks cannot be modified")
                || msg.contains("thinking content is not allowed")
                || msg.contains("thinking block")) {
            return ErrorType.THINKING_BLOCK_ERROR;
        }
        // RFC-009 P3.2: BILLING — payment / quota exhausted. Distinct from AUTH because
        // a different provider may have credits, so we should fall back instead of
        // terminating the call. Both OpenAI ("insufficient_quota") and Anthropic
        // ("credit balance is too low") use these phrases in 402-class responses.
        // Chinese provider patterns (Zhipu 1113, DashScope, general) — same hard
        // failure semantics: retrying the same provider won't refill the balance.
        String lowerMsg = msg.toLowerCase(Locale.ROOT);
        if (hasHttpStatus(transportStatus, msg, 402) || msg.contains("insufficient_quota")
                || msg.contains("credit balance is too low")
                || msg.contains("billing_error") || msg.contains("billing_hard_limit_reached")
                || msg.contains("You exceeded your current quota")
                || msg.contains("quota exceeded") || msg.contains("Quota exceeded")
                || msg.contains("余额不足") || msg.contains("请充值")
                || msg.contains("\"code\":\"1113\"") || msg.contains("\"code\":1113")
                || msg.contains("AccountBalanceNotEnough")
                || msg.contains("balance not enough")
                || lowerMsg.contains("invalidsubscription")
                || lowerMsg.contains("subscription has expired")
                || lowerMsg.contains("arrearage")
                || lowerMsg.contains("account is in good standing")
                || lowerMsg.contains("insufficient_balance")
                || lowerMsg.contains("insufficient balance")) {
            return ErrorType.BILLING;
        }
        // RFC-009 P3.2: MODEL_NOT_FOUND — provider rejects the requested model id.
        // DashScope signals an unknown/unsupported model id specifically as
        // "[InvalidParameter] url error, please check url"
        // (https://help.aliyun.com/zh/model-studio/error-code#error-url). Splitting this
        // out from CLIENT_ERROR lets us hand off to the fallback chain instead of
        // terminating — a different provider may recognize the model name (or have an
        // equivalent default).
        //
        // Note: we match on the specific "url error" wording rather than a bare
        // "InvalidParameter", because DashScope reuses the InvalidParameter code for
        // request-shape problems that have nothing to do with the model id (an illegal
        // tool name, or an unsupported parameter) — those are handled as CLIENT_ERROR
        // below so a healthy model is not evicted from the failover pool.
        if (msg.contains("Model not exist")
                || msg.contains("model_not_found")
                || msg.contains("Model not found")
                || msg.contains("does not exist")
                || msg.contains("url error")
                // Volcano Ark: model exists but the user's account hasn't opened it,
                // or the id isn't valid for this region. Both are hard failures —
                // retrying won't help, and a different provider may serve the model.
                || msg.contains("ModelNotOpen")
                || msg.contains("InvalidEndpointOrModel")) {
            return ErrorType.MODEL_NOT_FOUND;
        }
        // Server errors and transient TLS / socket-level network hiccups.
        // MUST be checked BEFORE CLIENT_ERROR. 5xx patterns (502/503/504) are
        // transient gateway failures that self-heal on retry. If the error chain
        // carries BOTH 5xx and 4xx-like keywords (a proxy 502 whose response body
        // happens to say "bad request"), the 5xx is the root cause and should win
        // — retrying a true 400 wastes seconds, but NOT retrying a transient 502
        // loses the user's entire conversation turn. MAX_TOTAL_DURATION_MS
        // provides the ultimate safety net against unbounded retry.
        // Without the TLS-specific patterns, a single SSL fatal alert
        // (e.g. bad_record_mac during long-running streams) falls through to
        // UNKNOWN — non-retryable — so one transient handshake glitch surfaces
        // to the user as "LLM 调用失败" with no recovery attempt. These are
        // network-layer transients that almost always succeed on retry, so
        // they belong in the same retryable bucket as 5xx/timeouts.
        if (hasHttpStatus(transportStatus, msg, 500) || hasHttpStatus(transportStatus, msg, 502) || hasHttpStatus(transportStatus, msg, 503) || hasHttpStatus(transportStatus, msg, 504)
                || msg.contains("APITimeoutError") || msg.contains("APIConnectionError")
                || msg.contains("Connection reset") || msg.contains("Connection refused")
                || msg.contains("timeout") || msg.contains("Timeout")
                // TLS-layer transients: bad_record_mac (RFC 5246 §7.2.2 fatal
                // alert 20), aborted handshakes, mid-stream protocol errors.
                || msg.contains("SSLException") || msg.contains("SSLHandshakeException")
                || msg.contains("SSLProtocolException") || msg.contains("bad_record_mac")
                // Socket-level transients: a peer closing the TCP connection
                // mid-response, or the OS reporting a half-closed pipe.
                || msg.contains("SocketException") || msg.contains("Broken pipe")
                || msg.contains("Premature close") || msg.contains("PrematureCloseException")
                || msg.contains("Connection prematurely closed")
                || msg.contains("Connection closed prematurely")
                // Reactor Netty wraps the raw socket cause in WebClientRequestException;
                // surface that wrapper too so retries fire even when the cause chain
                // string is "WebClientRequestException ...; nested ... SSLException".
                || msg.contains("WebClientRequestException")
                // SiliconFlow and some other providers return "network connection error"
                // in the response body when their backend is under high load or the
                // upstream connection to the model server is disrupted. This is a
                // transient server-side failure — classify as retryable.
                || msg.contains("network connection error")
                // AI gateway / reverse-proxy rewrites: upstream 5xx (502/503/504)
                // surfaced as HTTP 400 with a body that describes the upstream
                // outage. These are transient server-side failures — retryable.
                || msg.contains("temporarily unavailable")
                || msg.contains("service unavailable")) {
            return ErrorType.SERVER_ERROR;
        }
        // Client errors (400 Bad Request — unsupported format, invalid params, etc.) — NOT retryable.
        // DashScope's remaining "InvalidParameter" responses are request-shape bugs, e.g. a reserved
        // or illegal tool name ("Tool names are not allowed to be [search]") or an unsupported
        // parameter. These fail identically on every provider, so classifying them as CLIENT_ERROR
        // (rather than MODEL_NOT_FOUND) keeps the model in the failover pool and surfaces the real
        // cause instead of a misleading "model not available" message.
        if (hasHttpStatus(transportStatus, msg, 400) || msg.contains("Bad Request")
                || msg.contains("invalid_request_error") || msg.contains("unsupported")
                || msg.contains("Tool names are not allowed")
                || msg.contains("InvalidParameter")) {
            return ErrorType.CLIENT_ERROR;
        }
        return ErrorType.UNKNOWN;
    }

    /** Numeric status evidence must come from transport or explicit HTTP/status syntax. */
    private static boolean hasHttpStatus(int transportStatus, String message, int expected) {
        if (transportStatus != 0) return transportStatus == expected;
        // Leading codes cover old adapters ("503 Service Unavailable"). The
        // chain delimiter also permits a nested exception's leading status.
        // Never interpret digits embedded in request IDs, counters or payloads.
        String code = Integer.toString(expected);
        return java.util.regex.Pattern.compile(
                "(?im)(?:^|\\|)\\s*" + code + "(?![\\w-])"
                + "|\\b(?:http(?:/\\d(?:\\.\\d)?)?|status(?:\\s+code)?)\\s*[:=]?\\s*" + code + "(?![\\w-])")
                .matcher(message).find();
    }

    /**
     * Ceiling for honoring a provider-stated retry window as an in-loop
     * backoff sleep. Longer windows (quota resets measured in minutes or
     * hours) are not worth blocking a conversation turn for — the call fails
     * over instead, and the window is honored as a
     * {@code ProviderHealthTracker} cooldown override so later turns skip
     * the provider without re-probing it.
     */
    static final long HINTED_BACKOFF_CAP_MS = 90_000;

    /** Floor / ceiling for any parsed retry-window hint (guards absurd values). */
    private static final long MIN_HINT_MS = 1_000;
    private static final long MAX_HINT_MS = 2 * 60 * 60 * 1000L;

    private static final List<String> ANTHROPIC_RESET_HEADERS = List.of(
            "anthropic-ratelimit-requests-reset",
            "anthropic-ratelimit-tokens-reset",
            "anthropic-ratelimit-input-tokens-reset",
            "anthropic-ratelimit-output-tokens-reset");

    private static final List<String> OPENAI_RESET_HEADERS = List.of(
            "x-ratelimit-reset-requests",
            "x-ratelimit-reset-tokens");

    /** Matches Go-style duration strings ("1s", "6m0s", "120ms", "1h2m"). */
    private static final java.util.regex.Pattern GO_DURATION = java.util.regex.Pattern.compile(
            "^(?:(\\d+)h)?(?:(\\d+)m)?(?:(\\d+(?:\\.\\d+)?)s)?(?:(\\d+)ms)?$");

    /**
     * Walk the error chain for an HTTP response exception and parse the
     * provider-stated retry window from its headers. Returns milliseconds
     * clamped to {@code [MIN_HINT_MS, MAX_HINT_MS]}, or {@code 0} when no
     * usable hint is present.
     *
     * <p>Priority: {@code Retry-After} (delta-seconds or HTTP-date) →
     * Anthropic RFC-3339 reset instants → OpenAI-style duration resets. For
     * multi-bucket reset headers the <b>earliest</b> future instant wins —
     * optimistic, because a premature retry just re-records the hint, while
     * over-waiting silently costs the user the whole window.</p>
     */
    static long extractRetryAfterMs(Throwable error) {
        for (Throwable cur = error; cur != null; cur = cur.getCause()) {
            HttpHeaders headers = null;
            if (cur instanceof WebClientResponseException wre) {
                headers = wre.getHeaders();
            } else {
                headers = ProviderHttpError.headers(cur);
            }
            if (headers == null) continue;
            long ms = parseRetryWindowMs(headers);
            if (ms > 0) return ms;
        }
        return 0;
    }

    private static long parseRetryWindowMs(HttpHeaders headers) {
        String retryAfter = headers.getFirst("retry-after");
        if (retryAfter != null && !retryAfter.isBlank()) {
            String v = retryAfter.trim();
            if (v.chars().allMatch(Character::isDigit)) {
                return clampHint(Long.parseLong(v) * 1000);
            }
            try {
                long epochMs = ZonedDateTime.parse(v, DateTimeFormatter.RFC_1123_DATE_TIME)
                        .toInstant().toEpochMilli();
                return clampHint(epochMs - System.currentTimeMillis());
            } catch (DateTimeParseException ignored) {
                // fall through to the reset headers
            }
        }
        long best = 0;
        for (String name : ANTHROPIC_RESET_HEADERS) {
            String v = headers.getFirst(name);
            if (v == null || v.isBlank()) continue;
            try {
                long delta = Instant.parse(v.trim()).toEpochMilli() - System.currentTimeMillis();
                if (delta > 0 && (best == 0 || delta < best)) best = delta;
            } catch (DateTimeParseException ignored) {
            }
        }
        if (best > 0) return clampHint(best);
        for (String name : OPENAI_RESET_HEADERS) {
            long ms = parseGoDurationMs(headers.getFirst(name));
            if (ms > 0 && (best == 0 || ms < best)) best = ms;
        }
        return best > 0 ? clampHint(best) : 0;
    }

    private static long parseGoDurationMs(String value) {
        if (value == null || value.isBlank()) return 0;
        java.util.regex.Matcher m = GO_DURATION.matcher(value.trim());
        if (!m.matches()) return 0;
        long ms = 0;
        if (m.group(1) != null) ms += Long.parseLong(m.group(1)) * 3_600_000L;
        if (m.group(2) != null) ms += Long.parseLong(m.group(2)) * 60_000L;
        if (m.group(3) != null) ms += (long) (Double.parseDouble(m.group(3)) * 1000);
        if (m.group(4) != null) ms += Long.parseLong(m.group(4));
        return ms;
    }

    private static long clampHint(long ms) {
        if (ms <= 0) return 0;
        return Math.max(MIN_HINT_MS, Math.min(ms, MAX_HINT_MS));
    }

    /** 提取完整异常链信息用于关键字匹配 */
    private static String extractFullErrorChain(Throwable error) {
        StringBuilder sb = new StringBuilder();
        Throwable cur = error;
        while (cur != null) {
            if (cur.getMessage() != null) {
                sb.append(cur.getMessage()).append(" | ");
            }
            sb.append(cur.getClass().getSimpleName()).append(" | ");
            // Include the HTTP response body for WebClient errors. Many providers
            // (Volcano Ark, Ollama, …) put the actionable error code only in the
            // body, while the surface message is just "404 Not Found from POST X".
            // Without this, classifyError() can never see codes like ModelNotOpen.
            if (cur instanceof WebClientResponseException wre) {
                try {
                    String body = wre.getResponseBodyAsString();
                    if (body != null && !body.isEmpty()) {
                        sb.append(body.length() > 1024 ? body.substring(0, 1024) : body)
                          .append(" | ");
                    }
                } catch (Exception ignored) {
                }
            }
            int status = ProviderHttpError.status(cur);
            if (status != 0) {
                sb.append("HTTP ").append(status).append(" | ");
                String body = ProviderHttpError.body(cur);
                if (!body.isEmpty()) sb.append(body.length() > 1024 ? body.substring(0, 1024) : body).append(" | ");
            }
            cur = cur.getCause();
        }
        return sb.toString();
    }

    private void throwIfCancelled(String conversationId) {
        if (streamTracker.isStopRequested(conversationId) || Thread.currentThread().isInterrupted()) {
            throw new CancellationException("LLM call cancelled");
        }
    }

    private static CancellationException cancellation(InterruptedException interrupted) {
        CancellationException cancelled = new CancellationException("LLM call interrupted");
        cancelled.initCause(interrupted);
        return cancelled;
    }

    private StreamResult streamCallInternal(ChatModel chatModel, Prompt prompt,
                                             String conversationId, String phase,
                                             PublicationMode publicationMode) {
        boolean broadcast = publicationMode != PublicationMode.SILENT;
        // Normalize every assistant tool call in the outgoing history to valid
        // JSON arguments. The streaming aggregator already does this for the
        // current turn's calls, but tool calls replayed from persisted history
        // (e.g. an earlier MCP tool call with empty arguments, or messages
        // stored by an older build) bypass that path. Strict providers reject
        // the whole request with HTTP 400 when any function.arguments is not
        // parseable JSON, so harmonize them here at the single send chokepoint.
        prompt = normalizeToolCallArguments(prompt);

        // 在开始 LLM 调用前检查停止标志
        if (streamTracker.isStopRequested(conversationId)) {
            log.info("[{}] Stop requested before LLM call, aborting: conversationId={}", phase, conversationId);
            throw new CancellationException("Stream stopped by user");
        }

        // RFC-009 P3.1 + Phase 4: short-circuit the primary retry loop in two cases.
        //   (a) primary is in cooldown (P3.3) — soft, transient
        //   (b) primary was HARD-removed from the pool (Phase 4) — auth/billing/missing model
        // Either way, retrying the same model wastes seconds; head straight to fallback.
        boolean primaryInCooldown = primaryProviderId != null
                && healthTracker != null
                && healthTracker.isInCooldown(primaryProviderId);
        boolean primaryOutOfPool = primaryProviderId != null && !inPool(primaryProviderId);
        boolean primarySkipped = primaryInCooldown || primaryOutOfPool;
        if (primarySkipped) {
            String reason = primaryOutOfPool ? "removed from pool" : "in cooldown";
            log.warn("[{}] Primary provider={} {} — skipping straight to fallback chain",
                    phase, primaryProviderId, reason);
            if (broadcast) {
                broadcastDelta(conversationId, "warning",
                        "主模型暂时不可用（" + (primaryOutOfPool ? "已下线" : "冷却中")
                                + "），将尝试可用备选模型；如无可用模型请稍后重试。");
            }
        }

        // D-6: performance counters
        int retryCount = 0;
        long totalBackoffMs = 0;
        int failoverCount = 0;
        int llmCallCount = 0;
        long callStartMs = System.currentTimeMillis();
        // True once the generic routing below has already recorded a health
        // failure for this incident — stops the post-loop fallback record from
        // double-counting it.
        boolean healthRecorded = false;
        // Carries the ErrorType behind each null-return retry so the next
        // attempt's backoff can be type-aware (see doStreamCall).
        AtomicReference<ErrorType> retryType = new AtomicReference<>();
        // Provider-stated retry window (ms) parsed from the latest 429/529
        // response headers; 0 when absent. Consumed by the next attempt's
        // backoff and by the health-cooldown override on failover.
        AtomicReference<Long> retryHint = new AtomicReference<>(0L);

        // 主模型重试循环
        StreamResult lastResult = null;
        if (!primarySkipped) for (int attempt = 0; attempt <= MAX_RETRIES; attempt++) {
            // Time budget check: prevent retries from stalling a single
            // conversation turn indefinitely (e.g., a provider that stays
            // at 503 for minutes). Aligned with Wiki's maxTotalDurationMs.
            long elapsedMs = System.currentTimeMillis() - callStartMs;
            if (elapsedMs >= maxTotalDurationMs) {
                log.warn("[{}] Primary retry time budget exhausted ({}ms), handing off to fallback chain",
                        phase, elapsedMs);
                break;
            }
            llmCallCount++;
            if (attempt > 0) retryCount++;
            lastResult = doStreamCall(chatModel, prompt, conversationId, phase, publicationMode, attempt, true, retryType, retryHint, primaryProviderId);
            if (lastResult == null || !lastResult.stopped()) throwIfCancelled(conversationId);
            if (lastResult != null) {
                ErrorType errType = lastResult.errorType();
                // Success — reaffirm health / pool membership and return.
                if (lastResult.errorMessage() == null || errType == ErrorType.NONE) {
                    logPerfSummary(phase, conversationId, callStartMs, llmCallCount, retryCount, failoverCount);
                    return lastResult;
                }
                // PROMPT_TOO_LONG — side-effectful recovery owned by the caller:
                // the node runs structured compaction and retries by itself, so
                // the error must surface unchanged (never routed to fallback —
                // a different provider has a different window and the caller
                // would lose the compaction signal).
                if (errType == ErrorType.PROMPT_TOO_LONG || errType == ErrorType.PAYLOAD_TOO_LARGE) {
                    return lastResult;
                }
                // THINKING_BLOCK_ERROR — side-effectful recovery: strip stale
                // thinking blocks from the prompt, then retry once. Kept as an
                // explicit branch because the generic path cannot mutate the
                // outgoing prompt.
                if (errType == ErrorType.THINKING_BLOCK_ERROR) {
                    if (attempt == 0) {
                        log.warn("[{}] Thinking block error detected, stripping old thinking and retrying once", phase);
                        prompt = stripThinkingFromPrompt(prompt);
                        continue;
                    }
                    return lastResult;
                }
                // EMPTY_RESPONSE retries here in the outer loop — it is a
                // result (HTTP 200 with an empty body), not an exception, so
                // the inner retry gate never sees it. Same-model retry often
                // resolves the transient gateway blip.
                if (errType == ErrorType.EMPTY_RESPONSE && attempt < errType.retryBudget()) {
                    log.warn("[{}] Primary returned empty response (attempt {}/{}), retrying same model...",
                            phase, attempt + 1, errType.retryBudget() + 1);
                    retryType.set(ErrorType.EMPTY_RESPONSE);
                    continue;
                }
                // Generic routing — driven entirely by the ErrorType policy
                // attributes. By the time a typed error result surfaces here
                // the type's same-model retry budget is already exhausted
                // (enforced inside the call for exception-path types).
                if (!errType.failsOver()) {
                    // Fails identically everywhere (e.g. CLIENT_ERROR) —
                    // surface to the caller instead of burning the chain.
                    return lastResult;
                }
                // Outcome / pool state is published under the admission permit,
                // before queued requests can pass their cooldown check.
                healthRecorded = errType.countsHealth();
                log.warn("[{}] Primary failed (type={}) — handing off to fallback chain", phase, errType);
                break;
            }
            // lastResult == null 表示需要重试
        }
        // Exits that bypassed the generic routing (time-budget break, an
        // EMPTY_RESPONSE retry cut short by the loop bound) still count one
        // health failure for provider-level errors. healthRecorded guards
        // against double-counting the generic-path breaks; model-scoped
        // errors (MODEL_NOT_FOUND et al.) never dent provider health.
        if (!primarySkipped && !healthRecorded && lastResult != null
                && isProviderLevelFailure(lastResult.errorType())) {
            if (healthTracker != null) healthTracker.recordFailure(primaryProviderId);
        }

        // Primary exhausted retries — walk the fallback chain in priority order.
        // Each fallback gets a single shot (no retry); first successful result wins.
        // Same-instance entries (e.g., primary accidentally included in the chain)
        // are skipped so we don't re-try the exact model that just failed.
        // Providers in cooldown (RFC-009 P3.3) are also skipped so a known-bad
        // provider doesn't add latency to every conversation turn.
        for (int i = 0; i < fallbackChain.size(); i++) {
            throwIfCancelled(conversationId);
            vip.mate.llm.failover.FallbackEntry entry = fallbackChain.get(i);
            ChatModel fallback = entry.chatModel();
            if (fallback == chatModel) continue;
            // RFC-009 Phase 4 — pool gate (the real runtime fence). A provider
            // HARD-removed earlier (or by another conversation) must not even
            // be attempted here. Build-time filtering is best-effort; this is
            // the one that matters when pool state changes mid-conversation.
            if (!inPool(entry.providerId())) {
                log.info("[{}] Skipping fallback {}/{} provider={} — not in pool",
                        phase, i + 1, fallbackChain.size(), entry.providerId());
                continue;
            }
            if (healthTracker != null && healthTracker.isInCooldown(entry.providerId())) {
                log.info("[{}] Skipping fallback {}/{} provider={} — in cooldown",
                        phase, i + 1, fallbackChain.size(), entry.providerId());
                continue;
            }
            log.warn("[{}] Primary exhausted, trying fallback {}/{} provider={} ({}) for conversation {}",
                    phase, i + 1, fallbackChain.size(), entry.providerId(),
                    fallback.getClass().getSimpleName(), conversationId);
            if (broadcast) {
                broadcastDelta(conversationId, "warning",
                        "主模型不可用，正在切换到备选模型 (" + (i + 1) + "/" + fallbackChain.size() + ")...");
            }
            failoverCount++;
            llmCallCount++;
            StreamResult fallbackResult = doStreamCall(fallback, promptForFallback(prompt, fallback), conversationId,
                    phase + "_fallback_" + (i + 1), publicationMode, 0, false,
                    new AtomicReference<>(), new AtomicReference<>(0L), entry.providerId());
            if (fallbackResult == null || !fallbackResult.stopped()) throwIfCancelled(conversationId);
            if (fallbackResult != null && fallbackResult.isPayloadTooLarge()) return fallbackResult;
            // Accept only fully successful fallbacks. Non-successful results (auth
            // error, client error, still-rate-limited) propagate to the next
            // fallback instead of being surfaced as the final result.
            if (fallbackResult != null
                    && fallbackResult.errorType() == ErrorType.NONE
                    && fallbackResult.errorMessage() == null) {
                logPerfSummary(phase, conversationId, callStartMs, llmCallCount, retryCount, failoverCount);
                return fallbackResult;
            }
            if (fallbackResult != null) {
                lastResult = fallbackResult; // remember most recent to report if the whole chain fails
            }
        }

        logPerfSummary(phase, conversationId, callStartMs, llmCallCount, retryCount, failoverCount);
        if (lastResult == null && primaryInCooldown && !primaryOutOfPool)
            return buildErrorResultWithType("供应商冷却中，且没有可用备选模型，请稍后重试", conversationId,
                    phase, ErrorType.PROVIDER_BUSY, publicationMode);
        return lastResult != null ? lastResult
                : buildErrorResult("当前没有可用模型，请检查供应商状态或稍后重试", conversationId, phase, publicationMode);
    }

    /** Rebase only model identity; preserve per-call budgets, tool restrictions and other controls. */
    private static Prompt promptForFallback(Prompt prompt, ChatModel fallback) {
        if (prompt.getOptions() == null) return prompt;
        var defaults = ChatModelDefaults.optionsFor(fallback);
        String model = defaults == null ? null : defaults.getModel();
        return new Prompt(prompt.getInstructions(), prompt.getOptions().mutate().model(model).build());
    }

    /** D-6: log a structured performance summary for the LLM call phase. */
    private void logPerfSummary(String phase, String conversationId, long startMs,
                                int llmCallCount, int retryCount, int failoverCount) {
        long totalMs = System.currentTimeMillis() - startMs;
        log.info("[{}] perf_summary: conversationId={} total_ms={} llm_call_count={} retry_count={} failover_count={}",
                phase, conversationId, totalMs, llmCallCount, retryCount, failoverCount);
    }

    /**
     * 单次流式调用尝试。
     * @param retryTypeRef carries the {@link ErrorType} that caused the
     *                     previous attempt's retry (set on every
     *                     {@code return null}) so the next attempt's backoff
     *                     can be type-aware (OVERLOADED uses the long table).
     * @return StreamResult 如果成功/降级/不可重试；null 如果应该重试
     */
    private StreamResult doStreamCall(ChatModel chatModel, Prompt prompt,
                                       String conversationId, String phase,
                                       PublicationMode publicationMode, int attempt, boolean primaryCall,
                                       AtomicReference<ErrorType> retryTypeRef,
                                       AtomicReference<Long> retryHintRef, String providerId) {
        // Collapse every SystemMessage in the prompt into a single SystemMessage
        // at index 0. Some OpenAI-compatible providers (LM Studio's built-in
        // server, certain strict vLLM / SGLang deployments) reject 400
        // "System message must be at the beginning" when SystemMessages appear
        // after user / assistant / tool messages — the runtime composes the
        // non-history prefix from several SystemMessage segments (main prompt,
        // skill catalog, progress-ledger snapshot) and some of them land mid-
        // list. Permissive providers see an equivalent token sequence either
        // way; non-OpenAI protocols (Anthropic, Vertex) extract the merged
        // system into their top-level system field exactly as before.
        // Preserves the input's options reference so downstream relay logic
        // (options.user = relay token) keeps working.
        Prompt outbound = MediaRequestNormalizer.normalize(MessageNormalizer.normalize(prompt));

        // PR-2 L4 (RFC-049 §2.4.2): normalize as a pre-egress step (not only on retry).
        // Strip reasoning_content from prior-turn AssistantMessages (i <= lastUserIdx),
        // preserving in-turn thinking (i > lastUserIdx) so DeepSeek's contract holds.
        // The returned Prompt shares `options` by reference with the input prompt.
        outbound = stripThinkingFromPrompt(outbound);

        // RFC-049 follow-up (2026-04-27): trim trailing AssistantMessage from the
        // outbound prompt. Triggered in practice by the summarizing→reasoning
        // graph transition: the summarizer emits an in-turn AssistantMessage,
        // graph state ends with it, reasoning's next LLM call sends history
        // ending with assistant. Anthropic Claude returns 400 "does not
        // support assistant message prefill"; some DeepSeek model variants 400
        // similarly. The dropped assistant is summarizer scaffolding, not
        // user-relevant content, so removing it before egress is safe.
        outbound = dropTrailingAssistant(outbound);

        // PR-2 L3 (RFC-049 §2.3.2): producer-side relay stash. Extract per-assistant
        // thinking from the normalized prompt (cross-turn positions are already "" due
        // to strip), stash with the caller's original `user` field, and overwrite
        // `options.user` with the relay token. The consumer in
        // AgentGraphBuilder.patchReasoningContent restores the original user when
        // rebuilding the outbound ChatCompletionRequest; the token never reaches the
        // provider. We only activate relay on OpenAiChatOptions paths — Anthropic has
        // its own thinking mechanism (extended thinking via AnthropicChatOptions.thinking).
        String relayToken = null;
        if (outbound.getOptions() instanceof org.springframework.ai.openai.OpenAiChatOptions oaiOpts) {
            List<String> thinkings = extractAssistantThinkings(outbound);
            if (thinkings.stream().anyMatch(s -> !s.isEmpty())) {
                relayToken = AssistantThinkingRelay.stash(thinkings, oaiOpts.getUser());
                outbound = new Prompt(outbound.getInstructions(), oaiOpts.mutate().user(relayToken).build());
            }
        }

        try (var permit = healthTracker == null ? null : healthTracker.acquireRequest(providerId,
                () -> streamTracker.isStopRequested(conversationId) || Thread.currentThread().isInterrupted(), conversationId)) {
            throwIfCancelled(conversationId);
            if (healthTracker != null && permit == null)
                return buildErrorResultWithType("供应商请求排队超时，请稍后重试或降低并发", conversationId,
                        phase, ErrorType.PROVIDER_BUSY, publicationMode);
            // Another request may have triggered cooldown while this one queued.
            if (!inPool(providerId))
                return buildErrorResultWithType("供应商已下线，请检查配置或切换模型", conversationId,
                        phase, ErrorType.PROVIDER_BUSY, publicationMode);
            if (healthTracker != null && healthTracker.isInCooldown(providerId))
                return buildErrorResultWithType("供应商冷却中，请稍后重试", conversationId,
                        phase, ErrorType.PROVIDER_BUSY, publicationMode);
            StreamResult result = doStreamCallInner(chatModel, outbound, conversationId, phase,
                    publicationMode, attempt, primaryCall, retryTypeRef, retryHintRef, providerId);
            // Publish completion state BEFORE releasing capacity. Otherwise a queued
            // request can slip between permit release and a newly established cooldown.
            if (result != null) {
                ErrorType type = result.errorType();
                if (result.errorMessage() == null || type == ErrorType.NONE) {
                    if (healthTracker != null) healthTracker.recordSuccess(providerId);
                    addToPool(providerId);
                } else {
                    boolean emptyRetryPending = primaryCall && type == ErrorType.EMPTY_RESPONSE
                            && attempt < type.retryBudget();
                    if (healthTracker != null && type.countsHealth() && !emptyRetryPending) {
                        Long hint = retryHintRef.get();
                        healthTracker.recordFailure(providerId,
                                type == ErrorType.RATE_LIMIT && hint != null ? hint : 0);
                    }
                    removeFromPool(providerId, type, result.errorMessage());
                }
            }
            return result;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw cancellation(interrupted);
        } finally {
            // Idempotent: if consumer already took the entry, discard is a no-op.
            if (relayToken != null) {
                AssistantThinkingRelay.discard(relayToken);
            }
        }
    }

    /**
     * PR-2: Extract per-assistant {@code reasoningContent} from a Prompt's messages in
     * order. Non-assistant messages are skipped; assistants with no metadata or no
     * reasoningContent yield {@code ""} so the returned list's positional index aligns
     * with the assistant-message index as seen by the consumer.
     */
    private static List<String> extractAssistantThinkings(Prompt prompt) {
        List<String> out = new ArrayList<>();
        for (Message m : prompt.getInstructions()) {
            if (m instanceof AssistantMessage am) {
                // Let the native adapter replay signed blocks only to their own provider.
                // The legacy wire relay must never turn them into unsigned OpenAI reasoning.
                boolean signed = am.getReasoning().stream().anyMatch(part -> part.payload() != null);
                String reasoning = signed ? null : AssistantMessageParts.reasoningText(am);
                out.add(reasoning != null ? reasoning : "");
            }
        }
        return out;
    }

    private StreamResult doStreamCallInner(ChatModel chatModel, Prompt prompt,
                                            String conversationId, String phase,
                                            PublicationMode publicationMode, int attempt, boolean primaryCall,
                                            AtomicReference<ErrorType> retryTypeRef,
                                            AtomicReference<Long> retryHintRef, String providerId) {
        boolean broadcast = publicationMode != PublicationMode.SILENT;
        throwIfCancelled(conversationId);
        if (attempt > 0) {
            boolean overloaded = retryTypeRef.get() == ErrorType.OVERLOADED;
            boolean emptyResponse = retryTypeRef.get() == ErrorType.EMPTY_RESPONSE;
            Long hintedMs = retryHintRef.get();
            long delay;
            if (hintedMs != null && hintedMs > 0) {
                // The provider stated exactly when to come back — honor it
                // (capped: longer windows are handled by failover + the
                // health-cooldown override, not by blocking this turn), with
                // a small additive jitter so concurrent sessions don't retry
                // in lockstep at the stated instant.
                delay = Math.min(hintedMs, HINTED_BACKOFF_CAP_MS)
                        + ThreadLocalRandom.current().nextLong(0, 1_000);
            } else if (emptyResponse) {
                delay = EMPTY_RESPONSE_BACKOFF_MS;
            } else if (overloaded) {
                // Saturated provider: recovery periods run tens of seconds, so
                // the generic 3s-based exponential would burn attempts before
                // capacity returns. Table lookup + ±30% jitter (decorrelates
                // concurrent conversations re-hitting the same provider).
                int idx = Math.min(attempt - 1, OVERLOADED_BACKOFF_MS.length - 1);
                long base = OVERLOADED_BACKOFF_MS[idx];
                delay = base * (70 + ThreadLocalRandom.current().nextLong(61)) / 100;
            } else {
                delay = Math.min(backoffBaseMs * (1L << (attempt - 1)), backoffCapMs);
                // 加入 jitter 防止雷群效应
                delay += ThreadLocalRandom.current().nextLong(0, Math.max(1, delay / 2));
                delay = Math.min(delay, backoffCapMs);
            }
            log.warn("[{}] Retry attempt {}/{} after {}ms (prev type={}) for conversation {}",
                    phase, attempt, MAX_RETRIES, delay, retryTypeRef.get(), conversationId);
            // 广播给前端：用户可见的重试倒计时
            if (broadcast && !emptyResponse) {
                String cause = overloaded ? "模型服务繁忙" : "请求频率受限";
                broadcastDelta(conversationId, "warning",
                        "⏱️ " + cause + "，等待 " + (delay / 1000) + " 秒后重试（第 " + attempt + "/" + MAX_RETRIES + " 次）...");
            }
            // Poll stop flag every 100ms so user Stop is honored mid-backoff.
            long remaining = delay;
            while (remaining > 0) {
                if (streamTracker != null && streamTracker.isStopRequested(conversationId)) {
                    log.info("[{}] Stop requested during backoff — aborting retry: conversationId={}",
                            phase, conversationId);
                    throw new CancellationException("Stream stopped by user");
                }
                long slice = Math.min(100, remaining);
                try {
                    Thread.sleep(slice);
                } catch (InterruptedException ie) {
                    Thread.currentThread().interrupt();
                    throw cancellation(ie);
                }
                remaining -= slice;
            }
        }

        Supplier<StreamResult> call = () -> executeAttempt(chatModel, prompt, conversationId, phase,
                publicationMode, attempt, primaryCall, retryTypeRef, retryHintRef, providerId);
        return tracing == null ? call.get() : tracing.generation(chatModel, prompt, phase, attempt, call);
    }

    private StreamResult executeAttempt(ChatModel chatModel, Prompt prompt, String conversationId, String phase,
                                        PublicationMode publicationMode, int attempt, boolean primaryCall,
                                        AtomicReference<ErrorType> retryTypeRef,
                                        AtomicReference<Long> retryHintRef, String providerId) {
        boolean broadcast = publicationMode != PublicationMode.SILENT;
        StringBuilder contentAccum = new StringBuilder();
        StringBuilder thinkingAccum = new StringBuilder();
        List<ToolCallAccumulator> toolCallAccumulators = new ArrayList<>();
        StreamingMessageParts messageParts = new StreamingMessageParts();
        AtomicReference<Map<String, Object>> providerMetadata = new AtomicReference<>(Map.of());
        boolean cumulativeReasoning = ChatModelDefaults.optionsFor(chatModel) instanceof OpenAiChatOptions;
        AtomicReference<String> previousReasoning = new AtomicReference<>("");
        AtomicReference<Throwable> errorRef = new AtomicReference<>();
        AtomicReference<String> finishReason = new AtomicReference<>();
        AtomicReference<FinishReasonCategory> finishCategory = new AtomicReference<>(FinishReasonCategory.UNSPECIFIED);
        AtomicInteger promptTokens = new AtomicInteger(0);
        AtomicInteger completionTokens = new AtomicInteger(0);
        // Prompt cache / reasoning counters; providers that don't report them stay 0.
        AtomicInteger cacheReadTokens = new AtomicInteger(0);
        AtomicInteger cacheWriteTokens = new AtomicInteger(0);
        AtomicInteger reasoningTokens = new AtomicInteger(0);

        // Detect actual reasoning loops; retain a budget-aware volume fallback.
        long thinkingSafetyCapChars = THINKING_ONLY_MIN_SAFETY_CAP_CHARS;
        var defaultOptions = ChatModelDefaults.optionsFor(chatModel);
        if (defaultOptions != null && defaultOptions.getMaxTokens() != null) {
            thinkingSafetyCapChars = Math.max(thinkingSafetyCapChars, defaultOptions.getMaxTokens().longValue() * 16);
        }
        if (prompt.getOptions() != null && prompt.getOptions().getMaxTokens() != null) {
            thinkingSafetyCapChars = Math.max(thinkingSafetyCapChars, prompt.getOptions().getMaxTokens().longValue() * 16);
        }
        final long thinkingOnlySafetyCapChars = thinkingSafetyCapChars;
        AtomicInteger lastThinkingRepeatCheckLen = new AtomicInteger(0);
        AtomicBoolean thinkingOnlyCapTriggered = new AtomicBoolean(false);
        // Content-repetition guard: trips when the same paragraph-sized
        // suffix appears CONTENT_REPEAT_MAX_OCCURRENCES+ times in
        // contentAccum. The outer poll loop disposes the upstream
        // subscription within 500ms once flipped — same pattern as the
        // thinking-only cap above.
        AtomicBoolean contentRepeatCapTriggered = new AtomicBoolean(false);
        // Last contentAccum length at which we ran the repetition scan.
        // Throttles the O(n) substring scan so it runs at most once per
        // CONTENT_REPEAT_CHECK_INTERVAL chars, not on every chunk.
        AtomicInteger lastContentRepeatCheckLen = new AtomicInteger(0);

        // Lifecycle events emitted at most once per call so consumers can
        // pivot the UI between "thinking" and "drafting" without inspecting
        // delta rates.
        AtomicBoolean thinkingStartEmitted = new AtomicBoolean(false);
        AtomicBoolean thinkingEndEmitted = new AtomicBoolean(false);
        AtomicBoolean firstTokenSignaled = new AtomicBoolean(false);

        // Pre-stream lifecycle: tell the front-end how the prompt was sized
        // and which provider/model is being asked. These events ride on the
        // existing SSE bus, so the heartbeat / first_token signaling stays
        // consistent.
        if (broadcast && streamTracker != null && conversationId != null && !conversationId.isEmpty()) {
            int messageCount = prompt.getInstructions() != null ? prompt.getInstructions().size() : 0;
            int contextChars = approximatePromptChars(prompt);
            streamTracker.broadcastObject(conversationId, "context_prepared", Map.of(
                    "messages", messageCount,
                    "contextChars", contextChars,
                    "timestamp", System.currentTimeMillis()
            ));
            String modelId = identifyModel(chatModel);
            String actualProviderId = providerId != null ? providerId : "";
            streamTracker.broadcastObject(conversationId, "llm_request_sent", Map.of(
                    "provider", actualProviderId,
                    "model", modelId != null ? modelId : "",
                    "phase", phase != null ? phase : "",
                    "timestamp", System.currentTimeMillis()
            ));
        }

        // Inline <think> tag extraction: models without structured reasoning
        // stream their reasoning inside <think>...</think> in the content
        // channel. Split those spans off live so the stream the user watches
        // matches what persistence later stores (raw tags used to leak into
        // content_delta and only disappear after a reload).
        ThinkTagStreamExtractor thinkExtractor = new ThinkTagStreamExtractor();

        // Shared handling for a thinking delta, regardless of origin
        // (structured reasoningContent metadata or inline-tag extraction).
        Runnable firstToken = tracing == null ? () -> {} : tracing.firstTokenCallback();
        Consumer<String> onThinkingDelta = thinkingDelta -> {
            firstToken.run();
            // First-token signaling fires for thinking too — UI
            // shows "thinking" activity before any content streams.
            if (broadcast && streamTracker != null
                    && firstTokenSignaled.compareAndSet(false, true)) {
                streamTracker.markFirstTokenReceived(conversationId);
            }
            // First thinking delta opens the thinking phase. We
            // emit the start lazily (on first delta) rather than
            // before subscription so models that never produce
            // thinking don't ghost-pair an empty segment.
            if (broadcast && thinkingAccum.length() == 0
                    && thinkingStartEmitted.compareAndSet(false, true)) {
                streamTracker.broadcastObject(conversationId, "thinking_start", Map.of(
                        "phase", phase != null ? phase : "",
                        "timestamp", System.currentTimeMillis()
                ));
            }
            thinkingAccum.append(thinkingDelta);
            // thinkingLevel=off 时不广播 thinking（模型仍可能产生，但前端不展示）
            boolean suppressThinking = "off".equalsIgnoreCase(ThinkingLevelHolder.get());
            if (broadcast && !suppressThinking) {
                broadcastDelta(conversationId, "thinking_delta", thinkingDelta);
            }
        };

        CountDownLatch latch = new CountDownLatch(1);

        // Issue #585: inter-frame idle timeout on the streaming body Flux.
        // The JDK HttpClient request timeout (which setReadTimeout maps to)
        // only protects up to the response headers; once they arrive the
        // clock stops, so a provider that returns 200 + a first frame then
        // goes silent hangs the body forever. This reactor timeout measures
        // the gap between successive stream elements, so total silence for
        // streamIdleTimeoutSec propagates an error down the existing path.
        // The fallback Flux carries a descriptive message so classifyError's
        // "timeout" pattern matches it (vanilla TimeoutException.getMessage()
        // is null) and the health tracker / failover chain engage.
        throwIfCancelled(conversationId);
        Flux<ChatResponse> streamWithIdleGuard =
                streamIdleTimeoutSec > 0
                        ? chatModel.stream(prompt).timeout(
                                Duration.ofSeconds(streamIdleTimeoutSec),
                                Flux.error(new TimeoutException(
                                        "LLM stream idle timeout after " + streamIdleTimeoutSec
                                                + "s with no delta — provider half-open or stalled")))
                        : chatModel.stream(prompt);

        Disposable subscription = streamWithIdleGuard
                .doOnNext(chatResponse -> {
                    if (chatResponse == null) return;
                    messageParts.accept(chatResponse);
                    // Usage-only terminal frames have no generations. Read reported counters
                    // before the content guard so completed calls do not silently become zero.
                    if (chatResponse.getMetadata() != null && chatResponse.getMetadata().getUsage() != null) {
                        var usage = chatResponse.getMetadata().getUsage();
                        if (usage.getPromptTokens() != null && usage.getPromptTokens() > 0) {
                            promptTokens.set(usage.getPromptTokens().intValue());
                        }
                        if (usage.getCompletionTokens() != null && usage.getCompletionTokens() > 0) {
                            completionTokens.set(usage.getCompletionTokens().intValue());
                        }
                        // Reflective extraction of provider-native cache / reasoning
                        // counters (Anthropic / OpenAI-compatible / DashScope).
                        var cache = vip.mate.llm.cache.CacheUsageExtractor.extract(usage);
                        if (cache.cacheReadTokens() > 0)  cacheReadTokens.set(cache.cacheReadTokens());
                        if (cache.cacheWriteTokens() > 0) cacheWriteTokens.set(cache.cacheWriteTokens());
                        if (cache.reasoningTokens() > 0)  reasoningTokens.set(cache.reasoningTokens());
                    }
                    if (chatResponse.getResults() == null || chatResponse.getResults().isEmpty()) {
                        return;
                    }
                    var generation = chatResponse.getResult();
                    if (generation.getMetadata() != null
                            && generation.getMetadata().getFinishReason() != null
                            && !generation.getMetadata().getFinishReason().isBlank()) {
                        finishReason.set(generation.getMetadata().getFinishReason());
                    }
                    AssistantMessage msg = generation.getOutput();
                    FinishReasonCategory category = generation.getMetadata().getFinishReasonCategory();
                    if (category != FinishReasonCategory.UNSPECIFIED) finishCategory.set(category);
                    providerMetadata.updateAndGet(previous -> mergeProviderMetadata(previous, msg.getMetadata()));

                    // thinking-only soft cap 已触发 → 跳过一切处理（等外层 dispose）
                    if (thinkingOnlyCapTriggered.get() || contentRepeatCapTriggered.get()) {
                        return;
                    }

                    // 1. 拆分本 chunk 的通道：出现结构化 reasoningContent 即关闭
                    //    内联标签提取（此类模型不会再用 <think> 包裹思考，正文里的
                    //    字面标签是真实内容）。
                    String nativeThinking = extractReasoningContent(msg);
                    if (cumulativeReasoning && msg.getReasoning().isEmpty() && nativeThinking != null && !nativeThinking.isEmpty()) {
                        String previous = previousReasoning.get();
                        if (!nativeThinking.startsWith(previous)) {
                            throw new IllegalArgumentException("OpenAI cumulative reasoning is not monotonic");
                        }
                        previousReasoning.set(nativeThinking);
                        nativeThinking = nativeThinking.substring(previous.length());
                    }
                    if (nativeThinking != null && !nativeThinking.isEmpty()) {
                        thinkExtractor.disable();
                    }
                    String rawContent = msg.getText();
                    String contentDelta = rawContent;
                    String tagThinking = null;
                    if (rawContent != null && !rawContent.isEmpty()) {
                        var split = thinkExtractor.feed(rawContent);
                        contentDelta = split.content();
                        tagThinking = split.thinking();
                    }

                    if (!java.util.Objects.equals(rawContent, contentDelta)) messageParts.markTextTransformed();

                    // 2. 标签提取的 thinking 先处理：形如 "…</think>answer" 的
                    //    chunk 里思考先于正文出现。
                    if (tagThinking != null && !tagThinking.isEmpty()) {
                        onThinkingDelta.accept(tagThinking);
                    }

                    // 3. content delta（已剥离 <think> 内文本）
                    if (contentDelta != null && !contentDelta.isEmpty()) {
                        firstToken.run();
                        // First content delta closes the thinking phase if one
                        // was open, and arms first-token heartbeat relaxation.
                        if (broadcast && streamTracker != null
                                && firstTokenSignaled.compareAndSet(false, true)) {
                            streamTracker.markFirstTokenReceived(conversationId);
                        }
                        if (broadcast && thinkingAccum.length() > 0
                                && thinkingEndEmitted.compareAndSet(false, true)) {
                            streamTracker.broadcastObject(conversationId, "thinking_end", Map.of(
                                    "thinkingChars", thinkingAccum.length(),
                                    "timestamp", System.currentTimeMillis()
                            ));
                        }
                        contentAccum.append(contentDelta);
                        if (publicationMode == PublicationMode.LIVE) {
                            broadcastDelta(conversationId, "content_delta", contentDelta);
                        }
                    }

                    // 4. 结构化 thinking delta. Do not cancel the stream for
                    // repeated thinking phrases: some models emit repetitive
                    // internal planning while still making valid tool progress.
                    if (nativeThinking != null && !nativeThinking.isEmpty()) {
                        onThinkingDelta.accept(nativeThinking);
                    }

                    // 5. 累积 tool calls（处理分片）
                    if (msg.hasToolCalls()) {
                        accumulateToolCalls(msg.getToolCalls(), toolCallAccumulators);
                    }

                    // 6. Thinking-only no-progress guard. MUST run after both
                    // content delta and tool call accumulation, otherwise a
                    // chunk that carries thinking AND a tool_call together
                    // (some Anthropic / DeepSeek-thinking responses do this)
                    // would trip the guard before we observe the tool_call —
                    // the user would see "INCOMPLETE: thinking-only" on a
                    // request that was actually about to dispatch a tool.
                    // Long, diverse reasoning is progress: length alone must
                    // not classify it as a loop. Throttle suffix scans as for content.
                    int thinkingLen = thinkingAccum.length();
                    boolean repeatingThinking = false;
                    if (thinkingLen >= THINKING_REPEAT_MIN_CHARS
                            && thinkingLen - lastThinkingRepeatCheckLen.get() >= CONTENT_REPEAT_CHECK_INTERVAL) {
                        lastThinkingRepeatCheckLen.set(thinkingLen);
                        repeatingThinking = hasRepeatingSuffix(thinkingAccum, CONTENT_REPEAT_MIN_PERIOD,
                                CONTENT_REPEAT_MAX_PERIOD, CONTENT_REPEAT_MAX_OCCURRENCES);
                    }
                    if ((repeatingThinking || thinkingLen >= thinkingOnlySafetyCapChars)
                            && contentAccum.length() == 0
                            && toolCallAccumulators.isEmpty()
                            && !msg.hasToolCalls()) {
                        log.warn("[{}] Thinking-only guard reached " +
                                        "(trigger={}, {} thinking chars, safety limit={} chars, no content/tool yet) " +
                                        "— disposing stream for conversation {}",
                                phase, repeatingThinking ? "repetition" : "safety_limit",
                                thinkingLen, thinkingOnlySafetyCapChars, conversationId);
                        if (broadcast) {
                            broadcastContentTruncated(conversationId,
                                    "thinking_only_no_content", thinkingAccum.length());
                        }
                        thinkingOnlyCapTriggered.set(true);
                        return;
                    }

                    // 7. Content-repetition guard. Some reasoning-mode models
                    // (qwen3.6, deepseek-r1) get stuck in a "Wait, I should X
                    // → 写答案 → Wait, I should Y → 写同一份答案 → ..." loop
                    // and emit the same final-answer paragraph dozens of times
                    // until max_tokens runs out. Without this, the user sees a
                    // wall of duplicated text and the bot never actually finishes.
                    // Throttled to one scan per CONTENT_REPEAT_CHECK_INTERVAL
                    // chars of new content — the probe loop is cheap but no
                    // need to run on every chunk.
                    int currentLen = contentAccum.length();
                    int floor = CONTENT_REPEAT_MIN_PERIOD * CONTENT_REPEAT_MAX_OCCURRENCES;
                    if (currentLen >= floor
                            && currentLen - lastContentRepeatCheckLen.get() >= CONTENT_REPEAT_CHECK_INTERVAL) {
                        lastContentRepeatCheckLen.set(currentLen);
                        if (hasRepeatingSuffix(contentAccum, CONTENT_REPEAT_MIN_PERIOD,
                                               CONTENT_REPEAT_MAX_PERIOD,
                                               CONTENT_REPEAT_MAX_OCCURRENCES)) {
                            log.warn("[{}] Content-repetition cap reached " +
                                            "({} chars, tail repeated {}+ times) " +
                                            "— disposing stream for conversation {}",
                                    phase, currentLen, CONTENT_REPEAT_MAX_OCCURRENCES,
                                    conversationId);
                            if (broadcast) {
                                broadcastContentTruncated(conversationId, "content_repetition", currentLen);
                            }
                            contentRepeatCapTriggered.set(true);
                            return;
                        }
                    }
                })
                .contextCapture()
                .subscribe(
                        chunk -> { /* 处理逻辑已在 doOnNext 中完成 */ },
                        err -> { errorRef.set(err); latch.countDown(); },
                        latch::countDown
                );

        // 阻塞等待流完成（节点本身是同步 NodeAction），每 500ms 检查一次停止/重复标志
        try {
            long deadlineMs = System.currentTimeMillis() + TimeUnit.MINUTES.toMillis(10);
            while (!latch.await(500, TimeUnit.MILLISECONDS)) {
                // thinking-only 软上限触发 → 立即 dispose 上游订阅，停止消耗 tokens
                if (thinkingOnlyCapTriggered.get()) {
                    log.warn("[{}] Stream guard tripped (thinking_only_no_content), disposing " +
                            "upstream subscription for conversation {}", phase, conversationId);
                    subscription.dispose();
                    if (broadcast) {
                        broadcastDelta(conversationId, "warning",
                                "模型在思考阶段停留过久，已自动截断");
                    }
                    // dispose 后 latch 可能不会 countDown，直接跳出
                    break;
                }
                if (contentRepeatCapTriggered.get()) {
                    // Same dispose pattern as thinking-only cap. The
                    // accumulated content is preserved (it's the looping
                    // text — at least the user gets the FIRST occurrence
                    // as a partial answer instead of waiting for max_tokens).
                    log.warn("[{}] Stream guard tripped (content_repetition), disposing " +
                            "upstream subscription for conversation {}", phase, conversationId);
                    subscription.dispose();
                    if (broadcast) {
                        broadcastDelta(conversationId, "warning",
                                "检测到回答内容反复重复，已自动截断");
                    }
                    break;
                }
                if (streamTracker.isStopRequested(conversationId)) {
                    // 用户主动停止 — 也 dispose 上游
                    subscription.dispose();
                    boolean hasContent = !contentAccum.isEmpty() || !thinkingAccum.isEmpty()
                            || !toolCallAccumulators.isEmpty();
                    if (hasContent) {
                        log.info("[{}] Stop requested during LLM call with partial content " +
                                        "(content={} chars, thinking={} chars, toolCalls={}), " +
                                        "returning stopped partial result: conversationId={}",
                                phase, contentAccum.length(), thinkingAccum.length(),
                                toolCallAccumulators.size(), conversationId);
                        drainThinkExtractor(thinkExtractor, contentAccum, thinkingAccum);
                        return assembleStoppedResult(contentAccum, thinkingAccum, toolCallAccumulators,
                                promptTokens.get(), completionTokens.get(),
                                cacheReadTokens.get(), cacheWriteTokens.get(),
                                reasoningTokens.get(), phase, providerMetadata.get(), messageParts.finish());
                    }
                    log.info("[{}] Stop requested during LLM call, no content accumulated, aborting: conversationId={}",
                            phase, conversationId);
                    throw new CancellationException("Stream stopped by user");
                }
                if (System.currentTimeMillis() > deadlineMs) {
                    subscription.dispose();
                    log.warn("[{}] Stream call timed out for conversation {}", phase, conversationId);
                    return buildErrorResult("LLM 调用超时", conversationId, phase, publicationMode);
                }
            }
        } catch (InterruptedException e) {
            subscription.dispose();
            Thread.currentThread().interrupt();
            throw cancellation(e);
        }

        // Stream is over (complete, error, or disposed by a guard) — drain the
        // extractor's held-back tail so the accumulators are complete before
        // any assembly or emptiness check below.
        drainThinkExtractor(thinkExtractor, contentAccum, thinkingAccum);

        Throwable error = errorRef.get();
        if (error != null) {
            boolean hasAccumulatedContent = !contentAccum.isEmpty() || !toolCallAccumulators.isEmpty();

            if (hasAccumulatedContent) {
                // ===== 优雅降级：LLM 已产出部分内容（如 engine_overloaded 在流尾部触发） =====
                log.warn("[{}] Stream error after partial content ({} chars, {} tool calls), " +
                                "using accumulated content as partial result: {}",
                        phase, contentAccum.length(), toolCallAccumulators.size(), error.getMessage());
                if (broadcast) {
                    broadcastDelta(conversationId, "warning",
                            "LLM 响应中断，使用已生成的部分内容继续");
                }
                return assembleResult(contentAccum, thinkingAccum, toolCallAccumulators,
                        promptTokens.get(), completionTokens.get(),
                        cacheReadTokens.get(), cacheWriteTokens.get(),
                        reasoningTokens.get(),
                        phase, true, error.getMessage(), providerMetadata.get(), messageParts.finish());
            }

            // ===== 无内容：分类错误并决定是否重试 =====
            ErrorType errorType = classifyError(error);

            // Extract the provider-stated retry window once per failure and
            // publish it for both consumers (next attempt's backoff; health
            // cooldown override on failover). Non-throttling types clear the
            // slot so a stale hint from an earlier attempt can't leak into an
            // unrelated retry's backoff.
            retryHintRef.set(errorType == ErrorType.RATE_LIMIT || errorType == ErrorType.OVERLOADED
                    ? extractRetryAfterMs(error) : 0L);

            // PTL: 不重试，返回给上层 Node 处理压缩
            if (errorType == ErrorType.PROMPT_TOO_LONG) {
                log.warn("[{}] Prompt too long error, returning to node for compaction: {}",
                        phase, error.getMessage());
                // Teach the context-window resolver the server-reported limit so
                // the next turn budgets against the model's true window. Raw
                // chain (incl. response body) — the friendly text may drop the
                // numbers. Primary model only; fallbacks are different models.
                if (primaryCall && contextLimitObserver != null) {
                    try {
                        contextLimitObserver.accept(extractFullErrorChain(error));
                    } catch (Exception observerError) {
                        log.debug("context-limit observer failed: {}", observerError.getMessage());
                    }
                }
                return buildErrorResultWithType("Prompt 过长: " + extractUserFriendlyError(error),
                        conversationId, phase, errorType, publicationMode);
            }

            // Generic retry gate — the ErrorType's own budget decides whether
            // this attempt returns null (outer loop retries with backoff) or
            // surfaces a typed terminal result for the routing skeleton.
            // THINKING_BLOCK_ERROR is excluded: its retry needs the prompt
            // mutation (strip thinking) that only the outer loop can do, so it
            // always surfaces immediately despite a non-zero budget.
            if (errorType != ErrorType.THINKING_BLOCK_ERROR && attempt < errorType.retryBudget()) {
                log.warn("[{}] Retryable error (attempt {}/{}, type={}): {}",
                        phase, attempt, errorType.retryBudget(), errorType, error.getMessage());
                retryTypeRef.set(errorType);
                return null;
            }

            // Not retryable, or retry budget exhausted — surface with a
            // type-appropriate user-facing prefix.
            String friendly = extractUserFriendlyError(error);
            String message = switch (errorType) {
                case AUTH_ERROR -> "认证失败: " + friendly;
                case CLIENT_ERROR -> "Bad request: " + friendly;
                case PAYLOAD_TOO_LARGE -> "请求体过大（HTTP 413）";
                default -> "LLM 调用失败: " + friendly;
            };
            log.error("[{}] LLM call failed (type={}) after {} attempts for conversation {}: {}",
                    phase, errorType, attempt + 1, conversationId, error.getMessage());
            return buildErrorResultWithType(message, conversationId, phase, errorType, publicationMode);
        }

        // ===== 成功（检查是否因 thinking-only 软上限或内容重复被截断） =====
        boolean truncatedByThinkingCap = thinkingOnlyCapTriggered.get();
        boolean truncatedByContentRepeat = contentRepeatCapTriggered.get();
        boolean thinkingTokenLimit = (finishCategory.get() == FinishReasonCategory.TRUNCATED
                || isOutputLimitFinishReason(finishReason.get()))
                && thinkingAccum.length() > 0 && contentAccum.toString().isBlank()
                && toolCallAccumulators.isEmpty();
        boolean truncated = truncatedByThinkingCap || truncatedByContentRepeat || thinkingTokenLimit;
        if (truncatedByThinkingCap) {
            log.warn("[{}] LLM stream disposed: thinking-only soft cap reached for conversation {}",
                    phase, conversationId);
        } else if (truncatedByContentRepeat) {
            log.warn("[{}] LLM stream disposed: content-repetition cap reached for conversation {}",
                    phase, conversationId);
        }

        // RFC-009: guard against silent empty responses. Some providers return
        // HTTP 200 with an empty body under soft-failure conditions (rate-limit
        // capacity, context filter, upstream overload). Treat this as a failure
        // signal so streamCallInternal can hand off to the fallback chain.
        // Only fire when neither truncation cap fired (those deliberately
        // produce non-empty output) and there are no tool calls
        // (tool-only responses are legitimately empty-text).
        if (!truncated
                && contentAccum.length() == 0
                && thinkingAccum.length() == 0
                && toolCallAccumulators.isEmpty()) {
            log.warn("[{}] LLM returned empty response (no content, no thinking, no tool calls) — marking as EMPTY_RESPONSE for fallback", phase);
            // The outer policy owns retry/failover. Keep transient empty
            // attempts out of the user-visible error stream, and leave text
            // blank so callers can apply a deterministic final fallback.
            return buildEmptyResponseResult();
        }

        String truncationReason = truncatedByThinkingCap ? "thinking_only_no_content"
                : truncatedByContentRepeat ? "content_repetition"
                : thinkingTokenLimit ? "thinking_token_limit"
                : null;
        // Retain the provider's end condition even when it emitted some content.
        // A verifier JSON cut off by length is not a malformed completed verdict.
        Map<String, Object> resultMetadata = new LinkedHashMap<>(providerMetadata.get());
        if (finishReason.get() != null) resultMetadata.put("generationFinishReason", finishReason.get());
        resultMetadata.put("generationFinishReasonCategory", finishCategory.get().name());
        return assembleResult(contentAccum, thinkingAccum, toolCallAccumulators,
                promptTokens.get(), completionTokens.get(),
                cacheReadTokens.get(), cacheWriteTokens.get(),
                reasoningTokens.get(), phase,
                truncated,
                truncationReason, resultMetadata, messageParts.finish(contentAccum, thinkingAccum));
    }

    /** 组装 stopped partial 结果（用户主动停止，有已累积内容） */
    private StreamResult assembleStoppedResult(StringBuilder contentAccum, StringBuilder thinkingAccum,
                                                List<ToolCallAccumulator> toolCallAccumulators,
                                                int promptTok, int completionTok,
                                                int cacheReadTok, int cacheWriteTok,
                                                int reasoningTok, String phase, Map<String, Object> providerMetadata, AssistantMessage nativeMessage) {
        List<AssistantMessage.ToolCall> finalToolCalls = buildFinalToolCalls(toolCallAccumulators);
        String fullContent = contentAccum.toString();
        String fullThinking = thinkingAccum.toString();

        // Fallback: <think> 标签提取
        if (fullThinking.isEmpty() && fullContent.contains("<think>")) {
            var extracted = extractThinkTags(fullContent);
            if (!extracted.thinking.isEmpty()) {
                fullThinking = extracted.thinking;
                fullContent = extracted.content;
            }
        }

        AssistantMessage assembledMessage = buildAssistantMessageWithThinking(fullContent, fullThinking, finalToolCalls, providerMetadata, nativeMessage);

        // Cache reasoning_content for MiMo-style providers that require it on
        // subsequent turns.
        cacheReasoningContent(fullThinking, finalToolCalls);

        recordCacheMetrics(phase, promptTok, completionTok, cacheReadTok, cacheWriteTok);
        return new StreamResult(fullContent, fullThinking, assembledMessage,
                finalToolCalls, !finalToolCalls.isEmpty(), promptTok, completionTok,
                true, null, ErrorType.NONE, true, cacheReadTok, cacheWriteTok, reasoningTok);
    }

    /** 组装最终 StreamResult（成功或 partial） */
    private StreamResult assembleResult(StringBuilder contentAccum, StringBuilder thinkingAccum,
                                         List<ToolCallAccumulator> toolCallAccumulators,
                                         int promptTok, int completionTok,
                                         int cacheReadTok, int cacheWriteTok, int reasoningTok,
                                         String phase, boolean partial, String errorMsg, Map<String, Object> providerMetadata, AssistantMessage nativeMessage) {
        List<AssistantMessage.ToolCall> finalToolCalls = buildFinalToolCalls(toolCallAccumulators);
        String fullContent = contentAccum.toString();
        String fullThinking = thinkingAccum.toString();

        // Fallback: <think> 标签提取
        if (fullThinking.isEmpty() && fullContent.contains("<think>")) {
            var extracted = extractThinkTags(fullContent);
            if (!extracted.thinking.isEmpty()) {
                fullThinking = extracted.thinking;
                fullContent = extracted.content;
                log.debug("[{}] Extracted <think> tags from content: {} thinking chars, {} content chars",
                        phase, fullThinking.length(), fullContent.length());
            }
        }

        AssistantMessage assembledMessage = buildAssistantMessageWithThinking(fullContent, fullThinking, finalToolCalls, providerMetadata, nativeMessage);

        // Cache reasoning_content for MiMo-style providers that require it on
        // subsequent turns. The cache replays real values instead of empty strings.
        cacheReasoningContent(fullThinking, finalToolCalls);

        recordCacheMetrics(phase, promptTok, completionTok, cacheReadTok, cacheWriteTok);
        return new StreamResult(fullContent, fullThinking, assembledMessage,
                finalToolCalls, !finalToolCalls.isEmpty(), promptTok, completionTok,
                partial, errorMsg, ErrorType.NONE, false, cacheReadTok, cacheWriteTok, reasoningTok);
    }

    /** Preserve native ordered parts and retain legacy metadata for saved histories and plugins. */
    private static AssistantMessage buildAssistantMessageWithThinking(
            String fullContent, String fullThinking, List<AssistantMessage.ToolCall> finalToolCalls,
            Map<String, Object> providerMetadata, AssistantMessage nativeMessage) {
        AssistantMessage.Builder<?> builder = nativeMessage == null ? AssistantMessage.builder() : nativeMessage.mutate();
        if (nativeMessage == null || !java.util.Objects.equals(nativeMessage.getText(), fullContent)) {
            builder.content(fullContent);
        }
        if (finalToolCalls != null && (nativeMessage == null || !finalToolCalls.equals(nativeMessage.getToolCalls()))) {
            builder.toolCalls(finalToolCalls);
        }
        if (fullThinking != null && !fullThinking.isEmpty()
                && (nativeMessage == null || nativeMessage.getReasoning().isEmpty())) {
            builder.reasoning(ReasoningPart.of(fullThinking));
        }
        Map<String, Object> metadata = new LinkedHashMap<>(providerMetadata);
        if (fullThinking != null && !fullThinking.isEmpty()) {
            metadata.put("reasoningContent", fullThinking);
        }
        builder.properties(metadata);
        return builder.build();
    }

    private static Map<String, Object> mergeProviderMetadata(Map<String, Object> previous, Map<String, Object> incoming) {
        Map<String, Object> merged = new LinkedHashMap<>(previous);
        for (String key : List.of("anthropicThinkingBlocks", "openai.tool_calls.additional_properties", "search_info")) {
            Object value = incoming.get(key);
            if (value == null || value instanceof Map<?, ?> map && map.isEmpty()
                    || value instanceof List<?> list && list.isEmpty()
                    || value instanceof String text && text.isBlank()) continue;
            if ("openai.tool_calls.additional_properties".equals(key) && value instanceof Map<?, ?> properties) {
                Map<Object, Object> combined = new LinkedHashMap<>();
                if (previous.get(key) instanceof Map<?, ?> oldProperties) combined.putAll(oldProperties);
                combined.putAll(properties);
                merged.put(key, Map.copyOf(combined));
            } else {
                merged.put(key, value);
            }
        }
        return Map.copyOf(merged);
    }

    /**
     * Store reasoning content in the cache for cross-turn replay.
     * Only caches when there are tool calls (MiMo requires reasoning_content
     * specifically on assistant messages with tool_calls).
     */
    private static void cacheReasoningContent(String fullThinking,
                                               List<AssistantMessage.ToolCall> toolCalls) {
        if (fullThinking == null || fullThinking.isBlank()) return;
        if (toolCalls == null || toolCalls.isEmpty()) return;
        List<String> ids = toolCalls.stream()
                .map(AssistantMessage.ToolCall::id)
                .filter(id -> id != null && !id.isEmpty())
                .toList();
        if (!ids.isEmpty()) {
            ReasoningContentCache.store(ids, fullThinking);
        }
    }

    /**
     * Record token / cache usage to the optional metrics aggregator.
     * Called only from successful assembly paths ({@link #assembleResult}
     * and {@link #assembleStoppedResult}) — error paths are excluded because
     * their token counts are typically zero and would skew the ratio.
     */
    private void recordCacheMetrics(String phase, int promptTok, int completionTok,
                                    int cacheReadTok, int cacheWriteTok) {
        if (cacheMetrics == null) return;
        // Skip empty-usage records (pure error responses or broken chunks).
        if (promptTok == 0 && completionTok == 0 && cacheReadTok == 0 && cacheWriteTok == 0) {
            return;
        }
        cacheMetrics.record(phase, promptTok, completionTok, cacheReadTok, cacheWriteTok);
    }

    /** 构建纯错误 StreamResult（无任何内容） */
    /**
     * Strip {@code reasoningContent} from AssistantMessages that belong to <em>prior</em>
     * user turns, keeping thinking for messages within the <strong>current</strong> user
     * turn intact.
     *
     * <p>PR-2 L4 (RFC-049 §2.4.1): The old semantics "keep only the last AssistantMessage's
     * thinking" broke DeepSeek's contract for multi-round tool-calls within a single user
     * turn (DeepSeek requires all in-turn assistant thinking to be passed back on subsequent
     * rounds). Now the boundary is the most recent {@link UserMessage}: AssistantMessages at
     * index {@code <= lastUserIdx} are prior-turn history (their thinking must be stripped
     * per DeepSeek's "reset across user turns" rule); AssistantMessages at {@code > lastUserIdx}
     * are in-turn (their thinking must be preserved).
     *
     * <p>PR-2 L4 (RFC-049 §2.4.2): This method is called as a normal pre-egress step from
     * {@link #doStreamCall}, not only from the {@code THINKING_BLOCK_ERROR} retry path. The
     * retry path still calls it too (idempotent), serving as defensive re-application.
     *
     * <p>Note: {@code Prompt.getOptions()} is preserved by reference into the returned
     * {@code Prompt} (this is existing behavior). Callers rely on that — mutations to
     * {@code options.user} via {@link AssistantThinkingRelay} must stay visible after
     * normalize.
     */
    static Prompt stripThinkingFromPrompt(Prompt prompt) {
        List<Message> messages = prompt.getInstructions();

        // Find most recent UserMessage — boundary of the current user turn
        int lastUserIdx = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                lastUserIdx = i;
                break;
            }
        }

        int strippedCount = 0;
        List<Message> cleaned = new ArrayList<>(messages.size());
        for (int i = 0; i < messages.size(); i++) {
            Message msg = messages.get(i);
            // Only strip prior-turn assistant thinking (i <= lastUserIdx); in-turn (i > lastUserIdx) stays
            if (msg instanceof AssistantMessage am && i <= lastUserIdx) {
                Map<String, Object> meta = am.getMetadata();
                if (meta.containsKey("reasoningContent") || !am.getReasoning().isEmpty()) {
                    Map<String, Object> cleanMeta = new java.util.HashMap<>(meta);
                    cleanMeta.remove("reasoningContent");
                    cleanMeta.remove("reasoning_content");
                    cleaned.add(AssistantMessageParts.withoutReasoning(am, true, cleanMeta));
                    strippedCount++;
                    continue;
                }
            }
            cleaned.add(msg);
        }
        if (strippedCount > 0) {
            log.debug("[ThinkingRecovery] Stripped reasoningContent from {} prior-turn assistant messages "
                            + "(lastUserIdx={}, total={})",
                    strippedCount, lastUserIdx, messages.size());
        }
        return new Prompt(cleaned, prompt.getOptions());
    }

    /**
     * Drop trailing {@link AssistantMessage} entries from a Prompt's instructions.
     * Most LLM providers reject prompts whose history ends with an assistant turn —
     * Anthropic Claude with a 400 "does not support assistant message prefill",
     * DeepSeek thinking-mode variants with reasoning_content errors. The
     * trailing assistant is typically a summarizer-emitted scaffold message that
     * shouldn't be sent as the final user-facing prompt anyway. Returns the
     * input unchanged if there's nothing to drop.
     */
    static Prompt dropTrailingAssistant(Prompt prompt) {
        List<Message> messages = prompt.getInstructions();
        if (messages.isEmpty()) {
            return prompt;
        }
        int end = messages.size();
        while (end > 0 && messages.get(end - 1) instanceof AssistantMessage) {
            end--;
        }
        if (end == messages.size()) {
            return prompt;
        }
        if (end == 0) {
            // Refuse to produce an empty prompt — caller's bug; let provider error surface.
            log.warn("[dropTrailingAssistant] all messages were AssistantMessage; skipping trim to avoid empty prompt");
            return prompt;
        }
        log.debug("[dropTrailingAssistant] trimmed {} trailing AssistantMessage(s) from prompt (size {} -> {})",
                messages.size() - end, messages.size(), end);
        return new Prompt(new ArrayList<>(messages.subList(0, end)), prompt.getOptions());
    }

    /**
     * Rebuild any {@link AssistantMessage} whose tool calls carry blank or
     * non-JSON {@code function.arguments} so the entire outgoing prompt stays
     * acceptable to strict OpenAI-compatible providers (e.g. aliyun-codingplan,
     * which 400s the whole request otherwise). Messages with no tool calls, or
     * whose tool-call arguments are already valid JSON, pass through untouched —
     * preserving content, metadata, and media. Returns the input unchanged when
     * nothing needs fixing.
     */
    static Prompt normalizeToolCallArguments(Prompt prompt) {
        if (prompt == null) {
            return null;
        }
        List<Message> messages = prompt.getInstructions();
        if (messages == null || messages.isEmpty()) {
            return prompt;
        }
        List<Message> rebuilt = null;
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            if (!(m instanceof AssistantMessage am)
                    || am.getToolCalls() == null || am.getToolCalls().isEmpty()) {
                if (rebuilt != null) rebuilt.add(m);
                continue;
            }
            List<AssistantMessage.ToolCall> fixedCalls = null;
            List<AssistantMessage.ToolCall> calls = am.getToolCalls();
            for (int j = 0; j < calls.size(); j++) {
                AssistantMessage.ToolCall tc = calls.get(j);
                String safe = sanitizeToolCallArguments(tc.name(), tc.arguments());
                if (!safe.equals(tc.arguments())) {
                    if (fixedCalls == null) fixedCalls = new ArrayList<>(calls);
                    fixedCalls.set(j, new AssistantMessage.ToolCall(tc.id(), tc.type(), tc.name(), safe));
                }
            }
            if (fixedCalls == null) {
                if (rebuilt != null) rebuilt.add(m);
                continue;
            }
            if (rebuilt == null) {
                rebuilt = new ArrayList<>(messages.subList(0, i));
            }
            rebuilt.add(AssistantMessageParts.mapToolCalls(am, tc ->
                    new AssistantMessage.ToolCall(tc.id(), tc.type(), tc.name(),
                            sanitizeToolCallArguments(tc.name(), tc.arguments()))));
        }
        if (rebuilt == null) {
            return prompt;
        }
        log.debug("[normalizeToolCallArguments] normalized non-JSON tool-call arguments in outgoing prompt");
        return new Prompt(rebuilt, prompt.getOptions());
    }

    private StreamResult buildErrorResult(String errorMsg, String conversationId, String phase,
                                          PublicationMode publicationMode) {
        log.error("[{}] Building error result for conversation {}: {}", phase, conversationId, errorMsg);
        if (publicationMode != PublicationMode.SILENT && streamTracker != null && conversationId != null) {
            broadcastDelta(conversationId, "warning",
                    errorMsg);
        }
        AssistantMessage errorMessage = new AssistantMessage("[错误] " + errorMsg);
        return new StreamResult("[错误] " + errorMsg, "", errorMessage,
                List.of(), false, 0, 0, false, errorMsg, ErrorType.UNKNOWN);
    }

    /** 构建带错误类型的 StreamResult */
    private StreamResult buildErrorResultWithType(String errorMsg, String conversationId,
                                                    String phase, ErrorType errorType, PublicationMode publicationMode) {
        log.error("[{}] Building typed error result for conversation {}: {} (type={})",
                phase, conversationId, errorMsg, errorType);
        if (publicationMode != PublicationMode.SILENT && streamTracker != null && conversationId != null) {
            broadcastDelta(conversationId, "warning", errorMsg);
            // 广播结构化 error 事件，供前端展示错误卡片
            String errorJson = buildErrorEventJson(errorMsg, conversationId, errorType);
            streamTracker.broadcast(conversationId, "error", errorJson);
        }
        AssistantMessage errorMessage = new AssistantMessage("[错误] " + errorMsg);
        return new StreamResult("[错误] " + errorMsg, "", errorMessage,
                List.of(), false, 0, 0, false, errorMsg, errorType);
    }

    private StreamResult buildEmptyResponseResult() {
        return new StreamResult("", "", new AssistantMessage(""),
                List.of(), false, 0, 0, false,
                "LLM 返回空响应", ErrorType.EMPTY_RESPONSE);
    }

    /** 构建 error 事件的 JSON payload */
    private static String buildErrorEventJson(String message, String conversationId, ErrorType errorType) {
        StringBuilder sb = new StringBuilder("{");
        sb.append("\"message\":\"");
        appendJsonEscaped(sb, message);
        sb.append("\",\"conversationId\":\"");
        appendJsonEscaped(sb, conversationId);
        sb.append("\",\"errorType\":\"");
        sb.append(errorType.name());
        sb.append("\"}");
        return sb.toString();
    }

    /** JSON 字符串转义辅助 */
    private static void appendJsonEscaped(StringBuilder sb, String value) {
        if (value == null) return;
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\t') sb.append("\\t");
            else if (c == '\r') sb.append("\\r");
            else sb.append(c);
        }
    }

    // Pulls the offending model id out of a Volcano Ark error body. Both
    // ModelNotOpen and InvalidEndpointOrModel.NotFound mention it after a
    // recognizable phrase ("activated the model X" / "model or endpoint X").
    private static final java.util.regex.Pattern ARK_MODEL_NAME_PATTERN =
            java.util.regex.Pattern.compile(
                    "(?:activated the model|model or endpoint)\\s+([A-Za-z0-9._-]+)");

    private static String extractArkModelName(String body) {
        if (body == null) return null;
        java.util.regex.Matcher m = ARK_MODEL_NAME_PATTERN.matcher(body);
        return m.find() ? m.group(1) : null;
    }

    /** 从异常链提取用户友好的错误信息 */
    private static String extractUserFriendlyError(Throwable error) {
        String msg = error.getMessage();
        if (msg == null) msg = error.getClass().getSimpleName();

        // 若是 WebClientResponseException，先把 response body 也并入判定样本，
        // 因为 Ollama 的 "does not support tools" 错误只在 body 里，不在 status line 里。
        String bodySample = "";
        Throwable cursor = error;
        for (int i = 0; cursor != null && i < 5; i++, cursor = cursor.getCause()) {
            if (cursor instanceof WebClientResponseException wre) {
                try {
                    String body = wre.getResponseBodyAsString();
                    if (body != null && !body.isEmpty()) {
                        bodySample = body.length() > 512 ? body.substring(0, 512) : body;
                    }
                } catch (Exception ignored) {
                }
                break;
            }
        }
        String combined = msg + " " + bodySample;

        // ↓↓↓ 具体错误翻译（优先级由高到低）↓↓↓

        // Ollama / 其他 provider 在模型不支持 function calling 时返回此文案：
        //   "<model> does not support tools"
        // 这不是模型坏，而是用户选错了模型 —— 给出可操作的切换建议。
        if (bodySample.contains("does not support tools") || msg.contains("does not support tools")) {
            return "当前模型不支持工具调用（function calling）。请在 设置 → 模型 里切换到支持 tools 的模型，"
                    + "例如 qwen3、qwen2.5:7b+、llama3.1:8b+、mistral-nemo、command-r 等。";
        }

        // Volcano Engine Ark — model exists but the user's account hasn't activated it.
        // Body shape: {"error":{"code":"ModelNotOpen","message":"Your account ... has not activated the model X. Please activate the model service in the Ark Console..."}}
        if (combined.contains("ModelNotOpen")) {
            String modelId = extractArkModelName(combined);
            String suffix = modelId != null ? "「" + modelId + "」" : "";
            return "火山方舟（Volcano Ark）尚未为该账号开通模型" + suffix
                    + "。请前往 Ark 控制台 → 模型广场，对该模型点击「开通服务」后重试。"
                    + "（控制台：https://console.volcengine.com/ark）";
        }

        // Volcano Engine Ark — model id doesn't exist for the user's region/key.
        // Body shape: {"error":{"code":"InvalidEndpointOrModel.NotFound","message":"The model or endpoint X does not exist or you do not have access to it..."}}
        if (combined.contains("InvalidEndpointOrModel")) {
            String modelId = extractArkModelName(combined);
            String suffix = modelId != null ? "「" + modelId + "」" : "";
            return "火山方舟（Volcano Ark）找不到模型" + suffix
                    + "。原因可能是模型 ID 不在当前区域，或你的账号没有访问权限。"
                    + "建议在 设置 → 模型 里点「刷新模型」重新发现，或在 Ark 控制台创建「推理接入点」(ep-XXX) 后使用该 ID。";
        }

        // DashScope "url error" is really "model name not mapped to any valid endpoint".
        if (msg.contains("url error") || msg.contains("[InvalidParameter]")
                || msg.contains("Model not exist") || msg.contains("model_not_found")
                || msg.contains("Model not found")
                || combined.contains("model not found") || combined.contains("not_found_error")) {
            return "Model name not available on this provider — verify the model exists and is supported (Settings → Models)";
        }
        // Do not mislabel unsupported model parameters as image errors (#640).
        // Only emit known parameter names and fixed guidance, never raw response
        // bodies, which may contain credentials or echoed conversation content.
        String lowerError = combined.toLowerCase(java.util.Locale.ROOT);
        if (lowerError.contains("unsupported parameter") || lowerError.contains("unsupported_parameter")
                || lowerError.contains("unsupported value") || lowerError.contains("unsupported_value")) {
            if (lowerError.contains("max_tokens") && lowerError.contains("max_completion_tokens")) {
                return "模型不支持 max_tokens，请改用 max_completion_tokens。请更新 MateClaw，并检查模型及提供商生成参数配置。";
            }
            for (String parameter : java.util.List.of("max_completion_tokens", "max_tokens", "temperature", "top_p",
                    "reasoning_effort", "stream_options", "parallel_tool_calls", "tool_choice", "response_format")) {
                if (lowerError.contains(parameter)) {
                    return "模型不支持生成参数或参数值：" + parameter + "。请检查模型及提供商生成参数配置。";
                }
            }
            return "模型不支持当前生成参数或参数值，请检查模型及提供商生成参数配置。";
        }
        // 对 Jackson 反序列化错误，提取关键信息
        if (msg.contains("engine_overloaded")) return "Model service overloaded, please retry later";
        if (lowerError.contains("unsupported image format")) return "Unsupported file format (e.g. SVG), use PNG/JPG instead";
        if (msg.contains("invalid_request_error") || msg.contains("400 Bad Request")) return "Bad request, please check input";
        if (msg.contains("rate_limit") || msg.contains("429")) return "Rate limit exceeded, please retry later";
        if (msg.contains("timeout") || msg.contains("Timeout")) return "Request timeout, please retry";
        if (msg.contains("502") || msg.contains("503") || msg.contains("504")) return "Model service temporarily unavailable";
        // SiliconFlow and similar providers surface "network connection error" when their
        // backend is under high load or the upstream model connection is disrupted.
        // Treat this as a transient failure so the user gets a retry-oriented message.
        if (combined.contains("network connection error"))
            return "Model service network error, please retry in a moment";
        // 截断过长的原始消息
        return msg.length() > 100 ? msg.substring(0, 100) + "..." : msg;
    }

    /**
     * LLM 调用错误类型分类
     */
    /**
     * Error classification with the recovery policy attached to each type.
     *
     * <p>Each constant carries four policy attributes so the retry loop, the
     * fallback-chain router, the pool eviction hook, and the health tracker
     * all read <b>one</b> source of truth instead of maintaining parallel
     * per-type branch chains:</p>
     * <ul>
     *   <li>{@link #retryBudget()} — same-model retry attempts before the
     *       type is considered exhausted (0 = never retried).</li>
     *   <li>{@link #failsOver()} — whether an exhausted failure of this type
     *       hands off to the fallback chain (vs. returning the error to the
     *       caller, for errors that would fail identically on every provider
     *       or that the caller must handle, e.g. prompt compaction).</li>
     *   <li>{@link #evictsProvider()} — provider-wide HARD failure: remove
     *       the provider from {@code AvailableProviderPool} so later walks
     *       skip it entirely.</li>
     *   <li>{@link #countsHealth()} — whether the failure reflects the
     *       <i>provider's own health</i> and feeds the consecutive-failure
     *       cooldown in {@code ProviderHealthTracker}. Model-scoped and
     *       request-scoped errors must not penalise a healthy provider.</li>
     * </ul>
     *
     * <p>Two types additionally have side-effectful recovery steps that
     * cannot be expressed as attributes and keep explicit branches in the
     * loop: {@link #PROMPT_TOO_LONG} (report server-stated window, return to
     * node for compaction) and {@link #THINKING_BLOCK_ERROR} (strip stale
     * thinking blocks from the prompt, then retry once).</p>
     */
    public enum ErrorType {
        //                    retryBudget                 failsOver  evicts  countsHealth
        /** No error. */
        NONE                 (0,                          false,     false,  false),
        /**
         * The caller's own key is throttled (HTTP 429). Small retry budget —
         * staying on a rate-limited provider wastes time — then fail over.
         */
        RATE_LIMIT           (MAX_RETRIES_RATE_LIMIT,     true,      false,  true),
        /** Local admission/cooldown; no provider request failed and health must not be penalized. */
        PROVIDER_BUSY        (0,                          true,      false,  false),
        /**
         * The provider's serving capacity is saturated (HTTP 529,
         * "engine_overloaded", "model is overloaded"). The caller's key is
         * healthy, so this neither dents provider health (a busy provider is
         * not a broken one) nor rotates away eagerly — it waits on the long
         * backoff table, then falls over.
         */
        OVERLOADED           (MAX_RETRIES_OVERLOADED,     true,      false,  false),
        /** Transient server / network failure (5xx, timeout, TLS/socket flap). */
        SERVER_ERROR         (MAX_RETRIES,                true,      false,  true),
        /**
         * Context window exceeded. Never retried here — returned to the node,
         * which owns structured compaction and its own retry.
         */
        PAYLOAD_TOO_LARGE    (0,                          false,     false,  false),
        PROMPT_TOO_LONG      (0,                          false,     false,  false),
        /** Auth / infrastructure failure (bad key, cert, DNS). Will not self-heal. */
        AUTH_ERROR           (0,                          true,      true,   true),
        /**
         * 400-class request-shape error. Fails identically on every provider,
         * so neither retried nor failed over — surfaced to the caller.
         */
        CLIENT_ERROR         (0,                          false,     false,  false),
        /**
         * Stale thinking blocks rejected by the provider. Retried once after
         * stripping thinking from the prompt (explicit branch — needs the
         * prompt mutation the generic path cannot do).
         */
        THINKING_BLOCK_ERROR (1,                          false,     false,  false),
        /**
         * RFC-009: LLM returned no content, no thinking, and no tool calls.
         * Typical cause: upstream soft failure surfaced as HTTP 200 with an
         * empty body. Retried in the outer loop (it is a result, not an
         * exception), then falls over.
         */
        EMPTY_RESPONSE       (MAX_RETRIES_EMPTY_RESPONSE, true,      false,  true),
        /**
         * RFC-009 P3.2: payment / billing failure (HTTP 402, "insufficient_quota",
         * "credit balance is too low", etc.). Distinct from {@link #AUTH_ERROR}
         * because the right response is to <i>switch provider</i> (a different
         * provider may have credits) rather than just terminate.
         */
        BILLING              (0,                          true,      true,   true),
        /**
         * RFC-009 P3.2: requested model id not recognized by the provider
         * (HTTP 404, "Model not exist", "model_not_found", DashScope's
         * "url error"). Model-scoped: heads to the fallback chain but never
         * evicts the provider or dents its health — sibling models still work.
         */
        MODEL_NOT_FOUND      (0,                          true,      false,  false),
        /**
         * Unclassifiable. Retried defensively with a conservative budget —
         * a transient mis-missed by the keyword patterns is cheaper to retry
         * than a lost turn; the wall-clock budget bounds the fatal case.
         */
        UNKNOWN              (MAX_RETRIES_UNKNOWN,        true,      false,  true);

        private final int retryBudget;
        private final boolean failsOver;
        private final boolean evictsProvider;
        private final boolean countsHealth;

        ErrorType(int retryBudget, boolean failsOver, boolean evictsProvider, boolean countsHealth) {
            this.retryBudget = retryBudget;
            this.failsOver = failsOver;
            this.evictsProvider = evictsProvider;
            this.countsHealth = countsHealth;
        }

        /** Same-model retry attempts before this type is exhausted (0 = never retried). */
        public int retryBudget() { return retryBudget; }

        /** Whether an exhausted failure hands off to the fallback chain. */
        public boolean failsOver() { return failsOver; }

        /** Whether this failure HARD-removes the provider from the available pool. */
        public boolean evictsProvider() { return evictsProvider; }

        /** Whether this failure counts toward the provider health cooldown tracker. */
        public boolean countsHealth() { return countsHealth; }
    }

    private static boolean isOutputLimitFinishReason(String reason) {
        return FinishReasonCategory.categorize(reason) == FinishReasonCategory.TRUNCATED;
    }

    /**
     * 流式调用结果
     */
    public record StreamResult(
            /** 完整内容文本 */
            String text,
            /** 完整 thinking 文本 */
            String thinking,
            /** 重建的完整 AssistantMessage（含 toolCalls） */
            AssistantMessage assistantMessage,
            /** 完整工具调用列表 */
            List<AssistantMessage.ToolCall> toolCalls,
            /** 是否包含工具调用 */
            boolean hasToolCalls,
            /** 本次调用消耗的 prompt tokens */
            int promptTokens,
            /** 本次调用消耗的 completion tokens */
            int completionTokens,
            /** 结果是否不完整（LLM 中途断开但已有部分内容） */
            boolean partial,
            /** 错误信息（非空表示调用失败，但可能仍有 partial 内容可用） */
            String errorMessage,
            /** 错误类型分类 */
            ErrorType errorType,
            /** 用户主动停止（stopRequested）导致的提前返回 */
            boolean stopped,
            /** Prompt cache 命中 tokens（provider 未上报时为 0） */
            int cacheReadTokens,
            /** Prompt cache 写入 tokens（provider 未上报时为 0） */
            int cacheWriteTokens,
            /** 思考（reasoning）阶段消耗的 completion tokens（provider 未上报时为 0） */
            int reasoningTokens
    ) {
        /** 兼容旧调用方 — 无 partial/error/stopped 的正常结果 */
        public StreamResult(String text, String thinking, AssistantMessage assistantMessage,
                            List<AssistantMessage.ToolCall> toolCalls, boolean hasToolCalls,
                            int promptTokens, int completionTokens) {
            this(text, thinking, assistantMessage, toolCalls, hasToolCalls,
                    promptTokens, completionTokens, false, null, ErrorType.NONE, false, 0, 0, 0);
        }

        /** 兼容 10-arg 调用点 */
        public StreamResult(String text, String thinking, AssistantMessage assistantMessage,
                            List<AssistantMessage.ToolCall> toolCalls, boolean hasToolCalls,
                            int promptTokens, int completionTokens,
                            boolean partial, String errorMessage, ErrorType errorType) {
            this(text, thinking, assistantMessage, toolCalls, hasToolCalls,
                    promptTokens, completionTokens, partial, errorMessage, errorType, false, 0, 0, 0);
        }

        /** 兼容 11-arg 调用点（无 cache/reasoning 计数） */
        public StreamResult(String text, String thinking, AssistantMessage assistantMessage,
                            List<AssistantMessage.ToolCall> toolCalls, boolean hasToolCalls,
                            int promptTokens, int completionTokens,
                            boolean partial, String errorMessage, ErrorType errorType,
                            boolean stopped) {
            this(text, thinking, assistantMessage, toolCalls, hasToolCalls,
                    promptTokens, completionTokens, partial, errorMessage, errorType, stopped, 0, 0, 0);
        }

        /** 是否有不可忽略的错误（无内容 + 有错误） */
        public boolean hasFatalError() {
            return errorMessage != null && (text == null || text.isBlank()) && !hasToolCalls;
        }

        /** 是否为 Prompt 过长错误 */
        public boolean isPayloadTooLarge() {
            return errorType == ErrorType.PAYLOAD_TOO_LARGE;
        }

        public boolean isPromptTooLong() {
            return errorType == ErrorType.PROMPT_TOO_LONG;
        }

        /** Explicit provider output-limit stop, distinct from transport errors and loop guards. */
        public boolean isOutputTokenLimit() {
            if (stopped || hasToolCalls || errorType != ErrorType.NONE) return false;
            if ("thinking_token_limit".equals(errorMessage)) return true;
            return errorMessage == null && assistantMessage != null
                    && (FinishReasonCategory.TRUNCATED.name().equals(
                            assistantMessage.getMetadata().get("generationFinishReasonCategory"))
                        || isOutputLimitFinishReason(String.valueOf(assistantMessage.getMetadata().get("generationFinishReason"))));
        }

        /** 是否有任何可保存的内容（text/thinking/toolCalls） */
        public boolean hasAnyContent() {
            return (text != null && !text.isBlank())
                    || (thinking != null && !thinking.isBlank())
                    || hasToolCalls;
        }
    }

    // ==================== 内部方法 ====================

    /** Native parts carry reasoning deltas; older providers expose reasoningContent metadata. */
    private String extractReasoningContent(AssistantMessage msg) {
        return AssistantMessageParts.reasoningText(msg);
    }

    /**
     * 广播 delta 事件（content_delta / thinking_delta）
     */
    private void broadcastDelta(String conversationId, String eventName, String delta) {
        if (streamTracker == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        // 手动构建 JSON 避免序列化开销，格式与 ChatController.broadcastEvent 一致
        String json = buildDeltaJson(delta);
        streamTracker.broadcast(conversationId, eventName, json);
    }

    /**
     * Broadcast a {@code content_truncated} lifecycle event so consumers can
     * surface when the volume-based thinking-only soft cap stops the stream.
     */
    private void broadcastContentTruncated(String conversationId, String reason, int truncatedChars) {
        if (streamTracker == null || conversationId == null || conversationId.isEmpty()) {
            return;
        }
        try {
            streamTracker.broadcastObject(conversationId, "content_truncated", Map.of(
                    "reason", reason != null ? reason : "thinking_only_no_content",
                    "truncatedChars", truncatedChars,
                    "timestamp", System.currentTimeMillis()
            ));
        } catch (Exception e) {
            log.debug("Failed to broadcast content_truncated for {}: {}", conversationId, e.getMessage());
        }
    }

    /**
     * Collapse a content buffer's trailing run of verbatim repeats to a
     * single copy. Used to clean up the persisted final answer after
     * {@link #hasRepeatingSuffix} fires — the streamed text already
     * contains the duplicates (SSE chunks can't be unsent), but the
     * DB-persisted message and the IM channel reply should show ONE
     * clean copy of the looping unit, not a wall.
     *
     * <p>Algorithm: find the smallest period in {@code [minPeriod,
     * maxPeriod]} where the buffer ends with that unit repeated 2+
     * times consecutively, then return everything up to (and including)
     * the FIRST copy of that unit. Conservative — if no period yields
     * 2+ consecutive matches, returns the buffer unchanged.
     *
     * <p>Public for unit-testing alongside {@link #hasRepeatingSuffix}.
     */
    public static String dedupTrailingRepeats(String content, int minPeriod, int maxPeriod) {
        if (content == null || content.isEmpty()) return content;
        int len = content.length();
        if (minPeriod <= 0 || maxPeriod < minPeriod) return content;
        int periodCap = Math.min(maxPeriod, len / 2);
        for (int p = minPeriod; p <= periodCap; p++) {
            int unitStart = len - p;
            // Walk backward as far as the unit keeps matching.
            int copies = 1;
            int blockStart = unitStart - p;
            while (blockStart >= 0
                    && content.regionMatches(blockStart, content, unitStart, p)) {
                copies++;
                blockStart -= p;
            }
            if (copies >= 2) {
                // Keep prefix + ONE copy. The first copy starts at
                // (blockStart + p) since the loop walked back one step
                // past the last match.
                int firstCopyStart = blockStart + p;
                int trimEnd = firstCopyStart + p;
                return content.substring(0, trimEnd);
            }
        }
        return content;
    }

    /**
     * Detect whether {@code accum} ends with the same {@code period}-sized
     * unit repeated at least {@code minOccurrences} times consecutively,
     * for some {@code period} in {@code [minPeriod, maxPeriod]}. Returns
     * true when the model is stuck in a "self-arguing" loop emitting the
     * same final-answer chunk over and over.
     *
     * <p>Algorithm: probe period sizes from small to large. For each
     * candidate period {@code p}, take the last {@code p} chars as the
     * unit and check whether the {@code minOccurrences-1} preceding
     * blocks of length {@code p} are byte-identical. The smallest period
     * that yields the required consecutive copies trips the guard. We
     * iterate small→large because tighter periods are more specific:
     * a 30-char unit repeated 4× is a stronger signal than a 200-char
     * unit happening to appear once.
     *
     * <p>Cost: O(periodRange × occurrences × period) char comparisons.
     * For default thresholds (~200 × 4 × 100) that's ~80K comparisons
     * per scan — microseconds against an LLM call. Throttled by the
     * caller via {@code lastContentRepeatCheckLen} so the scan amortizes.
     *
     * <p>Package-private + static for unit-testing the threshold without
     * spinning up a full {@code StreamResult}.
     */
    static boolean hasRepeatingSuffix(CharSequence accum, int minPeriod, int maxPeriod,
                                       int minOccurrences) {
        if (accum == null) return false;
        int len = accum.length();
        if (minPeriod <= 0 || minOccurrences <= 1 || maxPeriod < minPeriod) return false;
        if (len < minPeriod * minOccurrences) return false;
        String s = accum.toString();
        int periodCap = Math.min(maxPeriod, len / minOccurrences);
        for (int p = minPeriod; p <= periodCap; p++) {
            // Unit = last p chars. Check prior (minOccurrences - 1)
            // blocks of length p match the unit byte-for-byte.
            int unitStart = len - p;
            boolean allMatch = true;
            for (int k = 2; k <= minOccurrences; k++) {
                int blockStart = len - k * p;
                if (blockStart < 0) { allMatch = false; break; }
                if (!s.regionMatches(blockStart, s, unitStart, p)) {
                    allMatch = false;
                    break;
                }
            }
            if (allMatch) return true;
        }
        return false;
    }

    /**
     * Best-effort character count of the outbound prompt for the
     * {@code context_prepared} event. Cheaper than tokenizing and only used
     * for UI presentation, so an exact figure is unnecessary.
     */
    private static int approximatePromptChars(Prompt prompt) {
        if (prompt == null || prompt.getInstructions() == null) return 0;
        int total = 0;
        for (Message m : prompt.getInstructions()) {
            String text = m.getText();
            if (text != null) total += text.length();
        }
        return total;
    }

    /** Uses the common Spring AI options contract for provider request telemetry. */
    private static String identifyModel(ChatModel chatModel) {
        if (chatModel == null) return "";
        var options = ChatModelDefaults.optionsFor(chatModel);
        if (options != null && options.getModel() != null) return options.getModel();
        return chatModel.getClass().getSimpleName();
    }

    /**
     * 构建 {"delta":"..."} JSON
     */
    private static String buildDeltaJson(String delta) {
        StringBuilder sb = new StringBuilder("{\"delta\":\"");
        for (int k = 0; k < delta.length(); k++) {
            char c = delta.charAt(k);
            if (c == '"') sb.append("\\\"");
            else if (c == '\\') sb.append("\\\\");
            else if (c == '\n') sb.append("\\n");
            else if (c == '\t') sb.append("\\t");
            else if (c == '\r') sb.append("\\r");
            else sb.append(c);
        }
        sb.append("\"}");
        return sb.toString();
    }

    /**
     * 累积 tool call 分片。
     * <p>
     * 流式模式下 tool calls 可能分多个 chunk 到来：
     * - 第一个 chunk 携带 id、name 和部分 arguments
     * - 后续 chunk 只有 arguments 增量
     * <p>
     * 采用增量累积方式合并分片 tool_call。
     */
    private void accumulateToolCalls(List<AssistantMessage.ToolCall> chunkToolCalls,
                                     List<ToolCallAccumulator> accumulators) {
        for (AssistantMessage.ToolCall tc : chunkToolCalls) {
            if (tc.id() != null && !tc.id().isEmpty()) {
                // 新的 tool call 或完整 tool call
                ToolCallAccumulator existing = findAccumulator(accumulators, tc.id());
                if (existing != null) {
                    // 追加 arguments
                    if (tc.arguments() != null) {
                        existing.arguments.append(tc.arguments());
                    }
                } else {
                    ToolCallAccumulator acc = new ToolCallAccumulator();
                    acc.id = tc.id();
                    acc.type = tc.type();
                    acc.name = tc.name();
                    acc.arguments = new StringBuilder(tc.arguments() != null ? tc.arguments() : "");
                    accumulators.add(acc);
                }
            } else if (!accumulators.isEmpty()) {
                // 无 id 的 chunk，追加到最后一个 accumulator 的 arguments
                ToolCallAccumulator last = accumulators.get(accumulators.size() - 1);
                if (tc.arguments() != null) {
                    last.arguments.append(tc.arguments());
                }
                if (tc.name() != null && !tc.name().isEmpty() && (last.name == null || last.name.isEmpty())) {
                    last.name = tc.name();
                }
            }
        }
    }

    private ToolCallAccumulator findAccumulator(List<ToolCallAccumulator> accumulators, String id) {
        for (ToolCallAccumulator acc : accumulators) {
            if (id.equals(acc.id)) {
                return acc;
            }
        }
        return null;
    }

    private List<AssistantMessage.ToolCall> buildFinalToolCalls(List<ToolCallAccumulator> accumulators) {
        if (accumulators.isEmpty()) {
            return List.of();
        }
        List<AssistantMessage.ToolCall> result = new ArrayList<>();
        for (ToolCallAccumulator acc : accumulators) {
            result.add(new AssistantMessage.ToolCall(
                    acc.id,
                    acc.type != null ? acc.type : "function",
                    acc.name,
                    toolCallArgumentsForExecution(acc.name, acc.arguments.toString())));
        }
        return result;
    }

    /**
     * Finalize a streamed tool call for local execution.
     *
     * <p>Blank arguments are a common zero-argument representation and remain
     * normalized to an empty object. Invalid non-blank JSON, however, must be
     * preserved until {@code ToolExecutionExecutor} sees it; replacing it with
     * {@code {}} loses the distinction between a truncated stream and a real
     * empty call and can execute the wrong operation. The outgoing-history
     * normalization path still calls {@link #sanitizeToolCallArguments} before
     * a later provider request.</p>
     */
    private static String toolCallArgumentsForExecution(String toolName, String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "{}";
        }
        try {
            TOOL_ARG_JSON_MAPPER.readTree(arguments);
            return arguments;
        } catch (Exception e) {
            log.warn("Tool '{}' arguments are not valid JSON after stream aggregation "
                            + "(len={}, head={}); preserving the payload for safe executor rejection. "
                            + "Parse error: {}",
                    toolName,
                    arguments.length(),
                    arguments.substring(0, Math.min(80, arguments.length())),
                    e.getMessage());
            return arguments;
        }
    }

    /**
     * Ensure {@code function.arguments} is always a well-formed JSON string.
     * <p>
     * Some providers (e.g. aliyun-codingplan) reject the entire follow-up
     * request with HTTP 400 when the assistant message in history carries a
     * tool call whose {@code arguments} is not parseable JSON. Streaming
     * accumulation can produce such payloads when:
     * <ul>
     *   <li>The model emits zero-argument tool calls as {@code ""} instead
     *       of {@code "{}"}.</li>
     *   <li>The upstream stream is truncated mid-token, leaving a partial
     *       JSON fragment like {@code "{\"a\":"}.</li>
     * </ul>
     * Both cases are normalized to {@code "{}"} so the chat-completions
     * round-trip stays valid. Tool execution downstream still re-validates
     * arguments and surfaces a per-tool error if the empty payload is wrong
     * for that tool.
     */
    private static String sanitizeToolCallArguments(String toolName, String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return "{}";
        }
        try {
            TOOL_ARG_JSON_MAPPER.readTree(arguments);
            return arguments;
        } catch (Exception e) {
            log.warn("Tool '{}' arguments are not valid JSON after stream aggregation "
                            + "(len={}, head={}); replacing with empty object so the "
                            + "follow-up chat-completions request stays well-formed. "
                            + "Parse error: {}",
                    toolName,
                    arguments.length(),
                    arguments.substring(0, Math.min(80, arguments.length())),
                    e.getMessage());
            return "{}";
        }
    }

    private static class ToolCallAccumulator {
        String id;
        String type;
        String name;
        StringBuilder arguments = new StringBuilder();
    }

    // ==================== <think> 标签 fallback 解析 ====================

    /** Flush the streaming extractor's held-back tail into the accumulators. */
    private static void drainThinkExtractor(ThinkTagStreamExtractor extractor,
                                            StringBuilder contentAccum,
                                            StringBuilder thinkingAccum) {
        var rest = extractor.flush();
        if (!rest.content().isEmpty()) {
            contentAccum.append(rest.content());
        }
        if (!rest.thinking().isEmpty()) {
            thinkingAccum.append(rest.thinking());
        }
    }

    private record ThinkExtracted(String thinking, String content) {}

    /**
     * 从内容中提取 &lt;think&gt;...&lt;/think&gt; 标签内的文本作为 thinking。
     * 仅作为 fallback，当模型不支持结构化 reasoningContent 时使用。
     */
    private static ThinkExtracted extractThinkTags(String content) {
        StringBuilder thinking = new StringBuilder();
        StringBuilder cleaned = new StringBuilder();
        int i = 0;
        while (i < content.length()) {
            int tagStart = content.indexOf("<think>", i);
            if (tagStart < 0) {
                cleaned.append(content, i, content.length());
                break;
            }
            cleaned.append(content, i, tagStart);
            int tagEnd = content.indexOf("</think>", tagStart);
            if (tagEnd < 0) {
                // 未闭合的 <think> 标签，将剩余部分视为 thinking
                thinking.append(content, tagStart + 7, content.length());
                break;
            }
            thinking.append(content, tagStart + 7, tagEnd);
            i = tagEnd + 8;
        }
        return new ThinkExtracted(thinking.toString().trim(), cleaned.toString().trim());
    }
}
