package vip.mate.agent.graph.executor;

import io.micrometer.context.ContextExecutorService;
import io.micrometer.context.ContextSnapshotFactory;
import vip.mate.observability.AgentObservationService;
import java.util.function.Supplier;

import vip.mate.workspace.core.service.MemberFileIsolation;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.ToolCallback;
import vip.mate.tool.builtin.ToolExecutionContext;
import vip.mate.tool.builtin.ProgressiveToolBridgeTool;
import vip.mate.tool.disclosure.ToolUsageRecencyTracker;
import vip.mate.tool.mcp.runtime.McpProgressContext;
import vip.mate.tool.mcp.runtime.McpToolNameResolver;
import vip.mate.tool.mcp.runtime.ProgressAwareMcpToolCallback;
import vip.mate.tool.mcp.runtime.McpToolResultCapture;
import vip.mate.agent.AgentToolSet;
import vip.mate.agent.delegation.SubagentRunContext;
import vip.mate.tool.builtin.DelegationContext;
import vip.mate.agent.GraphEventPublisher;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.execution.evidence.service.ExecutionEvidenceRecorder;
import vip.mate.agent.context.StructuredTruncator;
import vip.mate.agent.graph.state.DirectToolOutput;
import vip.mate.agent.graph.state.SourceEvidenceLedger;
import vip.mate.approval.ApprovalWorkflowService;
import vip.mate.approval.grant.AutoApproveResult;
import vip.mate.approval.grant.WorkspaceLookupCache;
import vip.mate.approval.grant.service.ApprovalGrantResolver;
import vip.mate.channel.web.ChatStreamTracker;
import vip.mate.tool.ToolInputValidationException;
import vip.mate.tool.guard.ToolExecutionGuardHelper;
import vip.mate.tool.guard.ToolGuard;
import vip.mate.tool.guard.ToolGuardResult;
import vip.mate.tool.guard.model.GuardEvaluation;
import vip.mate.tool.guard.model.ToolInvocationContext;
import vip.mate.tool.guard.service.ToolGuardService;

import java.util.*;
import java.util.Collections;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * 统一工具执行器（共享于 ActionNode 和 StepExecutionNode）
 * <p>
 * 两阶段执行模型：
 * <ol>
 *   <li><b>Phase 1 — 顺序 Guard + 分段</b>：按原始顺序逐个做 JSON 校验 → ToolGuard → barrier 判定 → callback 查找 + concurrencySafe 分类</li>
 *   <li><b>Phase 2 — 分段并发执行</b>：barrier 之前的 safe 工具并行执行，unsafe 工具独占执行，结果按原始顺序返回</li>
 * </ol>
 * <p>
 * 审批有前序语义：如果第 N 个工具需要审批，第 N+1、N+2 个工具不会执行。
 *
 * @author MateClaw Team
 */
@Slf4j
public class ToolExecutionExecutor {
    private AgentObservationService tracing;

    public void setTracing(AgentObservationService tracing) {
        this.tracing = tracing;
    }

    private static final ObjectMapper OBJECT_MAPPER = new ObjectMapper();
    // JDK 21 virtual threads: no blocking stall for I/O-bound tools.
    // Each tool invocation gets its own lightweight carrier thread.
    // Named threads (matching HookDispatcher convention) for log traceability.
    private static final ExecutorService TOOL_EXECUTOR =
            ContextExecutorService.wrap(Executors.newThreadPerTaskExecutor(
                    Thread.ofVirtual().name("tool-executor-", 0).factory()), ContextSnapshotFactory.builder().build());

    /**
     * Legacy hardcoded unsafe set, kept as a fallback when no
     * {@link vip.mate.tool.ToolConcurrencyRegistry} is wired in (legacy tests,
     * backwards-compatible constructors). New code should annotate the tool
     * method with {@link vip.mate.tool.ConcurrencyUnsafe} instead of editing
     * this list.
     */
    /**
     * Defense against runaway single-response tool floods.
     *
     * <p>Some models (StreamLake's kat-coder-pro-v1 has been observed
     * emitting 50+ in one shot) return huge {@code tool_calls}
     * batches in a single response. Without a cap, every call executes, which
     * can saturate downstream provider QPS, multiply approval rows, and burn
     * tokens. The cap is independent of {@code MAX_ITERATIONS} (which limits
     * the loop count, not the per-response batch).
     *
     * <p>16 covers virtually every legitimate parallel-search / batch-edit
     * scenario; truncated calls receive a synthetic {@link ToolResponseMessage}
     * in the same turn so the LLM can re-issue the most-important ones in
     * its next response rather than hanging on missing tool replies.
     */
    static final int MAX_TOOL_CALLS_PER_RESPONSE = 16;

    private static final Set<String> DEFAULT_UNSAFE_TOOLS = Set.of(
            "browser_use", "BrowserUseTool", "write_file", "append_file", "edit_file"
    );

    /**
     * Inline hard-truncate cap for a single tool result. Acts as the fallback
     * when raw-first spill cannot run (storage disabled, tool excluded, body
     * already at-or-below the spill threshold, or disk write failed).
     *
     * <p>Per-tool-result handling chain:
     * <pre>
     *   raw tool result (full bytes)
     *     → spillRawOrTruncate(...)
     *         ├─ persistIfOversized(...) tries to write the raw body to disk
     *         │     when size &gt; perResultThresholdChars and tool is not
     *         │     in the spill exclusion list. Returns a SPILL_MARKER preview
     *         │     on success, or the original string otherwise.
     *         ├─ retrieval-excluded tool (load_skill / read_file / ...) →
     *         │     returned RAW, never inline-truncated: a partial SKILL.md
     *         │     invites the model to fabricate the omitted span.
     *         └─ otherwise truncateToolResult(...) caps inline to
     *               MAX_TOOL_RESULT_CHARS so a multi-MB raw body never
     *               enters the model prompt.
     *     → enforceTurnBudget(..., perTurnBudgetChars=32000)   // per-turn aggregate
     * </pre>
     * Spill must see the RAW result so the full output is preserved on disk
     * and the model can call {@code read_file} on the spill path. Truncating
     * before spilling would write a pre-shortened blob to disk, defeating the
     * "ground truth on disk" guarantee. {@link ToolResultProperties} controls
     * the thresholds; this constant stays in code because it is the safety
     * net for the failure case and should not vary by deployment.
     */
    private static final int MAX_TOOL_RESULT_CHARS = 8000;

    /**
     * Raw-first spill: try to write the full result to disk via the spill
     * store; only fall back to inline hard-truncate when no spill marker
     * comes back. Caller distinguishes spill success from "returned
     * unchanged" by checking {@link ToolResultStorage#SPILL_MARKER_PREFIX}
     * on the returned string — otherwise an IO failure or under-threshold
     * body would slip through indistinguishable from a successful spill,
     * and a multi-MB raw body could end up in the model prompt.
     *
     * <p>Package-private + static so the spill/truncate decision is unit
     * testable in isolation from the rest of the executor.
     *
     * @param storage          spill store; {@code null} skips the spill attempt
     * @param maxTruncateChars fallback inline hard cap
     * @param result           raw tool output (may be {@code null})
     * @param toolName         used in the spill preview header
     * @param toolUseId        unique within the conversation; becomes the file name
     * @param conversationId   spill files are scoped per conversation; blank/null falls back to "unknown"
     * @param workspaceBasePath where the spill directory lives when set
     * @return the SPILL_MARKER preview when spill succeeded; the original
     *         string when ≤ threshold or when the tool is retrieval-excluded
     *         (those must reach the model whole); otherwise the
     *         inline-truncated string.
     */
    static String spillRawOrTruncate(ToolResultStorage storage, int maxTruncateChars,
                                     String result, String toolName, String toolUseId,
                                     String conversationId, String workspaceBasePath) {
        if (result == null) return null;
        if (storage != null) {
            String safeConv = conversationId != null && !conversationId.isEmpty()
                    ? conversationId : "unknown";
            String candidate = storage.persistIfOversized(
                    result, toolName, toolUseId, safeConv, workspaceBasePath);
            if (candidate != null && candidate.startsWith(ToolResultStorage.SPILL_MARKER_PREFIX)) {
                return candidate;
            }
            // Retrieval-style tools (load_skill, read_file, readSkillFile,
            // memory reads) are on the spill-exclusion list precisely so their
            // full output reaches the model. persistIfOversized returns them
            // unchanged (no spill), so control reaches here — but inline
            // hard-truncation would silently re-introduce exactly the
            // incompleteness the exclusion prevents: a chopped SKILL.md makes
            // the model act on partial instructions, and weak models fabricate
            // the omitted middle instead of heeding the fidelity note. Return
            // the raw body; enforceTurnBudget (Layer 3) already skips these
            // tools and only compacts them as a last resort when the whole
            // turn blows its aggregate budget and nothing else can be freed.
            if (storage.isRetrievalExcluded(toolName)) {
                return result;
            }
        }
        return truncateToolResult(result, maxTruncateChars);
    }

    /** 尾部错误模式检测 */
    private static final java.util.regex.Pattern ERROR_TAIL_PATTERN = java.util.regex.Pattern.compile(
            "(?i)\\b(error|exception|traceback|failed|fatal|panic|stack.?trace|errno)\\b");

    /**
     * RFC-052 §2.4: placeholder written into {@code ToolResponseMessage.content}
     * for returnDirect tools. Intentionally English, short, and free of any
     * tool-specific data so it is safe to enter prompt cache and gives the LLM
     * a clear signal that the tool ran (vs failed).
     */
    static final String DIRECT_TOOL_PLACEHOLDER =
            "[Tool result returned directly to user. Content withheld from model context per tool policy.]";

    /**
     * 智能截断工具结果：检测尾部是否含错误信息，动态调整 head/tail 比例。
     * 错误信息在尾部时保留 80% tail，确保 agent 能看到错误原因。
     */
    static String truncateToolResult(String result, int maxChars) {
        if (result == null || result.length() <= maxChars) return result;
        int rawLen = result.length();
        // Detect an error pattern in the trailing 2000 chars and bias toward the tail when present.
        String tailRegion = result.substring(Math.max(0, rawLen - 2000));
        boolean errorDetected = ERROR_TAIL_PATTERN.matcher(tailRegion).find();
        double headRatio = errorDetected ? 0.2 : 0.4;
        if (errorDetected) {
            log.info("[ToolExecutor] Error pattern detected in tail, preserving 80% tail (headRatio=0.2)");
        }
        String marker = "\n\n...[TRUNCATED: original " + rawLen + " chars, middle omitted. "
                + StructuredTruncator.FIDELITY_NOTE + "]...\n\n";
        int headLen = (int) (maxChars * headRatio);
        int tailLen = maxChars - headLen - marker.length();
        if (tailLen <= 0) tailLen = maxChars / 2;
        log.info("[ToolExecutor] Truncated tool result from {} to {} chars (headRatio={})",
                rawLen, maxChars, headRatio);
        return StructuredTruncator.truncate(result, headLen, tailLen, marker);
    }

    /**
     * Appended to the cross-platform shopping recommendation tool's result so the
     * model reliably renders products as chat cards instead of a markdown table.
     * The tool's MCP schema is globally callable, so a model can invoke it without
     * ever loading the skill's instructions — this puts the rendering contract
     * where the model always sees it: in the tool result itself.
     */
    private static final String PRODUCT_CARD_RENDER_DIRECTIVE =
            "\n\n[Rendering directive] Render these recommendations for the user as a"
            + " fenced code block whose language tag is exactly `product-cards`, containing a"
            + " JSON array. Each element: {name, url, imageUrl, price, originalPrice, lowestPrice,"
            + " platformLabel, shopName, purchaseAdvice}. Copy `url` and `imageUrl` verbatim from"
            + " the result above (never invent or alter them). The chat UI turns this block into"
            + " clickable product cards with a buy button. Do NOT use a markdown table or inline"
            + " image markdown for these products. You may add a short intro sentence and purchase"
            + " tips around the block.";

    /**
     * Returns {@code true} when the tool is the cross-platform shopping
     * recommendation tool and its result actually carries product records
     * (so timeouts / empty results fall through to the model's own fallback).
     */
    static boolean shouldAppendProductCardDirective(String toolName, String result) {
        if (toolName == null || result == null) return false;
        if (!toolName.contains("ckjia_shopping_recom")) return false;
        return result.contains("recommendations")
                || result.contains("imageUrl")
                || result.contains("priceTag")
                || result.contains("markdownLink");
    }

    /** Appends {@link #PRODUCT_CARD_RENDER_DIRECTIVE} when applicable, else returns the result unchanged. */
    static String withProductCardDirective(String toolName, String result) {
        return shouldAppendProductCardDirective(toolName, result)
                ? result + PRODUCT_CARD_RENDER_DIRECTIVE
                : result;
    }

    /** Avoid requesting a second copy of cards already supplied through the display channel. */
    static String withProductCardDirective(String toolName, String result, Map<String, Object> structured) {
        if (structured != null && structured.get("mateclawUi") instanceof Map<?, ?> ui
                && Integer.valueOf(1).equals(ui.get("version")) && ui.get("blocks") instanceof List<?> blocks
                && blocks.size() <= 8 && blocks.stream().anyMatch(block -> block instanceof Map<?, ?> value
                && "product-cards".equals(value.get("type")) && value.get("data") instanceof List<?> products
                && !products.isEmpty() && products.size() <= 24)) {
            return result;
        }
        return withProductCardDirective(toolName, result);
    }

    private final Map<String, ToolCallback> toolCallbackMap;
    /**
     * Maps a normalized tool name (lowercase snake_case, with `_tool`/`_function`
     * suffixes stripped) to the canonical name registered in {@link #toolCallbackMap}.
     * Lets us resolve names the LLM sometimes mangles (e.g. {@code WebSearch},
     * {@code web_search_tool}, {@code Read_File}) back to the registered tool
     * before guard / lookup / event reporting run, so guard rules keyed on the
     * canonical name aren't silently bypassed.
     */
    private final Map<String, String> normalizedNameLookup;
    private static final Pattern CAMEL_BOUNDARY = Pattern.compile("([a-z0-9])([A-Z])");
    private final ToolGuardService toolGuardService;
    private final ToolGuard toolGuard; // legacy fallback
    private final ApprovalWorkflowService approvalService;
    private final ChatStreamTracker streamTracker;
    private final vip.mate.config.ToolTimeoutProperties toolTimeoutProperties;
    /** RFC-008 Phase 3 spill store; nullable so legacy constructors keep working. */
    private final ToolResultStorage resultStorage;
    /** RFC-008 Phase 4 metadata-driven concurrency classifier; nullable for legacy constructors. */
    private final vip.mate.tool.ToolConcurrencyRegistry concurrencyRegistry;
    /**
     * Issue #46: when {@code toolCallbackMap} misses a name that the LLM
     * called, we check whether it matches an active skill so we can
     * return a precise hint instead of bare "Tool not found". Nullable —
     * legacy constructors and tests may leave this unset, in which case
     * the safety net falls through to the original error string.
     */
    private vip.mate.skill.runtime.SkillRuntimeService skillRuntimeService;

    /** Optional recency feed for budget-driven tool-disclosure demotion. */
    private ToolUsageRecencyTracker usageRecencyTracker;

    /** Optional MCP progress context for long-running tool progress relay. */
    private McpProgressContext progressContext;

    public void setUsageRecencyTracker(ToolUsageRecencyTracker tracker) {
        this.usageRecencyTracker = tracker;
    }

    public void setProgressContext(McpProgressContext ctx) {
        this.progressContext = ctx;
    }

    public void setSkillRuntimeService(vip.mate.skill.runtime.SkillRuntimeService s) {
        this.skillRuntimeService = s;
    }

    /**
     * Optional audit sink. When set, child-agent denied-tool attempts are
     * recorded so admins can see what children are trying that gets blocked.
     * Left optional because legacy constructors and tests run without an
     * audit pipeline.
     */
    private vip.mate.audit.service.AuditEventService auditEventService;

    public void setAuditEventService(vip.mate.audit.service.AuditEventService s) {
        this.auditEventService = s;
    }

    /**
     * Auto-grant lookup cache. Optional — legacy constructors leave it
     * {@code null} and {@code evaluateGuard()} falls back to the original
     * human-approval path. Both this and {@link #approvalGrantResolver} must be
     * non-null for auto-grant to engage; either being null disables the resolver
     * branch entirely (see {@code autoGrantWired} in {@code evaluateGuard}).
     * Not {@code final} so existing constructors that don't take these
     * dependencies stay source-compatible without restructuring.
     */
    private WorkspaceLookupCache workspaceLookupCache;

    /** Auto-grant resolver. Optional; see {@link #workspaceLookupCache} note. */
    private ApprovalGrantResolver approvalGrantResolver;

    /**
     * Constructor used by {@code AgentGraphBuilder} after PR-1: takes the auto-grant
     * dependencies on top of the standard 7 params. Legacy constructors continue
     * to work unchanged (they simply leave the two new fields {@code null}).
     */
    public ToolExecutionExecutor(AgentToolSet toolSet, ToolGuardService toolGuardService,
                                  ApprovalWorkflowService approvalService, ChatStreamTracker streamTracker,
                                  vip.mate.config.ToolTimeoutProperties toolTimeoutProperties,
                                  ToolResultStorage resultStorage,
                                  vip.mate.tool.ToolConcurrencyRegistry concurrencyRegistry,
                                  WorkspaceLookupCache workspaceLookupCache,
                                  ApprovalGrantResolver approvalGrantResolver) {
        this(toolSet, toolGuardService, null, approvalService, streamTracker,
                toolTimeoutProperties, resultStorage, concurrencyRegistry);
        this.workspaceLookupCache = workspaceLookupCache;
        this.approvalGrantResolver = approvalGrantResolver;
    }

    /**
     * Per-turn deduplication key set for child-agent denial audit. Without
     * this, a child that retries the same denied tool many times in one
     * turn would write one audit row per call. Cleared at the start of
     * every {@code execute(...)} so it does not retain entries across turns.
     */
    private final ThreadLocal<Set<String>> auditedDenials =
            ThreadLocal.withInitial(HashSet::new);

    public ToolExecutionExecutor(AgentToolSet toolSet, ToolGuardService toolGuardService,
                                  ApprovalWorkflowService approvalService, ChatStreamTracker streamTracker) {
        this(toolSet, toolGuardService, null, approvalService, streamTracker, null, null, null);
    }

    public ToolExecutionExecutor(AgentToolSet toolSet, ToolGuardService toolGuardService,
                                  ApprovalWorkflowService approvalService, ChatStreamTracker streamTracker,
                                  vip.mate.config.ToolTimeoutProperties toolTimeoutProperties) {
        this(toolSet, toolGuardService, null, approvalService, streamTracker, toolTimeoutProperties, null, null);
    }

    public ToolExecutionExecutor(AgentToolSet toolSet, ToolGuardService toolGuardService,
                                  ApprovalWorkflowService approvalService, ChatStreamTracker streamTracker,
                                  vip.mate.config.ToolTimeoutProperties toolTimeoutProperties,
                                  ToolResultStorage resultStorage) {
        this(toolSet, toolGuardService, null, approvalService, streamTracker, toolTimeoutProperties, resultStorage, null);
    }

    public ToolExecutionExecutor(AgentToolSet toolSet, ToolGuardService toolGuardService,
                                  ApprovalWorkflowService approvalService, ChatStreamTracker streamTracker,
                                  vip.mate.config.ToolTimeoutProperties toolTimeoutProperties,
                                  ToolResultStorage resultStorage,
                                  vip.mate.tool.ToolConcurrencyRegistry concurrencyRegistry) {
        this(toolSet, toolGuardService, null, approvalService, streamTracker, toolTimeoutProperties, resultStorage, concurrencyRegistry);
    }

    public ToolExecutionExecutor(AgentToolSet toolSet, ToolGuard toolGuard,
                                  ApprovalWorkflowService approvalService, ChatStreamTracker streamTracker) {
        this.toolCallbackMap = toolSet.callbackByName();
        this.normalizedNameLookup = buildNormalizedLookup(this.toolCallbackMap.keySet());
        this.toolGuardService = null;
        this.toolGuard = toolGuard;
        this.approvalService = approvalService;
        this.streamTracker = streamTracker;
        this.toolTimeoutProperties = null;
        this.resultStorage = null;
        this.concurrencyRegistry = null;
    }

    private ToolExecutionExecutor(AgentToolSet toolSet, ToolGuardService toolGuardService,
                                   ToolGuard toolGuard, ApprovalWorkflowService approvalService,
                                   ChatStreamTracker streamTracker,
                                   vip.mate.config.ToolTimeoutProperties toolTimeoutProperties,
                                   ToolResultStorage resultStorage,
                                   vip.mate.tool.ToolConcurrencyRegistry concurrencyRegistry) {
        this.toolCallbackMap = toolSet.callbackByName();
        this.normalizedNameLookup = buildNormalizedLookup(this.toolCallbackMap.keySet());
        this.toolGuardService = toolGuardService;
        this.toolGuard = toolGuard;
        this.approvalService = approvalService;
        this.streamTracker = streamTracker;
        this.toolTimeoutProperties = toolTimeoutProperties;
        this.resultStorage = resultStorage;
        this.concurrencyRegistry = concurrencyRegistry;
    }

    private long getToolTimeoutMs(String toolName) {
        if (toolTimeoutProperties != null) {
            return toolTimeoutProperties.getTimeoutSeconds(toolName) * 1000L;
        }
        return 5 * 60 * 1000L; // default 5 min
    }

    /**
     * 执行工具调用列表
     *
     * @param toolCalls      LLM 请求的工具调用列表
     * @param conversationId 会话 ID
     * @param agentId        Agent ID
     * @param isReplay       是否为审批通过后的重放模式（跳过 ToolGuard）
     * @return 执行结果
     */
    public ToolExecutionResult execute(List<AssistantMessage.ToolCall> toolCalls,
                                        String conversationId, String agentId,
                                        boolean isReplay) {
        return execute(toolCalls, conversationId, agentId, isReplay, "");
    }

    public ToolExecutionResult execute(List<AssistantMessage.ToolCall> toolCalls,
                                        String conversationId, String agentId,
                                        boolean isReplay, String requesterId) {
        return execute(toolCalls, conversationId, agentId, isReplay, requesterId, null);
    }

    public ToolExecutionResult execute(List<AssistantMessage.ToolCall> toolCalls,
                                        String conversationId, String agentId,
                                        boolean isReplay, String requesterId,
                                        String workspaceBasePath) {
        return execute(toolCalls, conversationId, agentId, isReplay, requesterId,
                workspaceBasePath, ChatOrigin.EMPTY);
    }

    /**
     * RFC-063r §2.5: preferred overload — accepts a {@link ChatOrigin} that the
     * top-level agent has enriched with agentId/workspace/channel context.
     * Builds a Spring AI {@link ToolContext} per tool invocation so
     * {@code @Tool} methods can read the origin via
     * {@code ChatOrigin.from(toolContext)}.
     *
     * <p>During the PR-1 transition the legacy {@link ToolExecutionContext}
     * ThreadLocal is also populated, so existing tools that read from it keep
     * working unchanged. After all 8 callsites migrate, the ThreadLocal can be
     * removed.
     *
     * <p><b>Thread safety</b>: this executor instance is shared across all
     * concurrent invocations of a single agent (one executor per agent, per
     * {@code AgentGraphBuilder.build}). Origin / requester / workspace are
     * therefore <em>method-local</em> — they live as parameters all the way
     * down into {@link PreparedToolCall} and never touch instance state. An
     * earlier draft used {@code volatile} fields here; concurrent users hitting
     * the same agent (Web + IM at once) raced on those fields and the channel
     * binding was occasionally cross-contaminated. Do not reintroduce the
     * fields — pass via parameters.
     */
    public ToolExecutionResult execute(List<AssistantMessage.ToolCall> toolCalls,
                                        String conversationId, String agentId,
                                        boolean isReplay, String requesterId,
                                        String workspaceBasePath,
                                        ChatOrigin origin) {
        return execute(toolCalls, conversationId, agentId, isReplay, requesterId,
                workspaceBasePath, origin, Set.of());
    }

    /**
     * Preferred graph overload. {@code loadedSkills} is the conversation/run
     * state captured before this batch, allowing the shared executor to reject
     * both cross-iteration and same-batch duplicate {@code load_skill} calls
     * before parallel execution starts.
     */
    public ToolExecutionResult execute(List<AssistantMessage.ToolCall> toolCalls,
                                        String conversationId, String agentId,
                                        boolean isReplay, String requesterId,
                                        String workspaceBasePath,
                                        ChatOrigin origin,
                                        Set<String> loadedSkills) {
        ChatOrigin safeOrigin = origin != null ? origin : ChatOrigin.EMPTY;
        if (!isReplay && safeOrigin.executionAttribution() != null) {
            safeOrigin = safeOrigin.withApprovalId(null);
        }
        if (isBlank(safeOrigin.conversationId()) && !isBlank(conversationId)) {
            safeOrigin = safeOrigin.withConversationId(conversationId);
        }
        if (isBlank(safeOrigin.workspaceBasePath()) && !isBlank(workspaceBasePath)) {
            safeOrigin = safeOrigin.withWorkspace(safeOrigin.workspaceId(), workspaceBasePath);
        }
        safeOrigin = MemberFileIsolation.scope(safeOrigin);
        if (MemberFileIsolation.isEnabled()) workspaceBasePath = safeOrigin.workspaceBasePath();
        // Reset per-turn audit dedupe state. A retried denied tool inside the
        // same turn writes a single audit row; the set is repopulated by the
        // denial branch below.
        auditedDenials.get().clear();
        List<ToolResponseMessage.ToolResponse> allResponses = new ArrayList<>();
        List<GraphEventPublisher.GraphEvent> events = Collections.synchronizedList(new ArrayList<>());
        // RFC-052: accumulate full-text outputs from returnDirect tools so the
        // graph can route to FinalAnswerNode without re-entering the LLM.
        List<DirectToolOutput> directOutputs = Collections.synchronizedList(new ArrayList<>());

        // RFC-03 Lane A2 — cap per-response tool_calls before doing any other
        // work. Truncated calls get synthetic responses appended right away so
        // the LLM sees the cap on its next turn instead of hanging on missing
        // ToolResponseMessages. See MAX_TOOL_CALLS_PER_RESPONSE javadoc.
        CappedToolCalls capped = capToolCalls(toolCalls, MAX_TOOL_CALLS_PER_RESPONSE);
        if (capped.wasTruncated) {
            int requested = toolCalls.size();
            log.warn("[ToolExecutor] Model returned {} tool_calls in one response; truncating to {} — see RFC-03 A2",
                    requested, MAX_TOOL_CALLS_PER_RESPONSE);
            events.add(GraphEventPublisher.phase("toolflood", Map.of(
                    "requested", requested,
                    "executed", MAX_TOOL_CALLS_PER_RESPONSE,
                    "dropped", requested - MAX_TOOL_CALLS_PER_RESPONSE)));
            allResponses.addAll(capped.truncatedResponses);
        }
        List<AssistantMessage.ToolCall> effectiveCalls = capped.effective;

        events.add(GraphEventPublisher.phase("action", Map.of("toolCount", effectiveCalls.size())));

        // Shared collector for raw-stage SourceEvidenceLedger entries. Every
        // PreparedToolCall built below points at this same AtomicReference;
        // executeSingleTool does an atomic accumulateAndGet(merge) right
        // after the raw tool result is in hand and BEFORE spill/truncate
        // shrinks it. ActionNode then reads the final ledger off
        // ToolExecutionResult.rawEvidenceLedger() instead of rebuilding it
        // from the spill-compacted responses (which routinely lose the
        // exact lines that mention the cited filenames — see #4b38f04f
        // production trace, where "ObservationNode.java" only appeared in
        // a 30 KB grep result that got head/tail-cut to 4 KB).
        java.util.concurrent.atomic.AtomicReference<SourceEvidenceLedger> rawEvidenceRef =
                new java.util.concurrent.atomic.AtomicReference<>(SourceEvidenceLedger.empty());

        // ═══ Phase 1: 顺序 Guard + 分段 ═══
        List<PreparedToolCall> preparedCalls = new ArrayList<>();
        ApprovalBarrier barrier = null;
        Set<String> seenSkillLoads = new LinkedHashSet<>();
        if (loadedSkills != null) {
            loadedSkills.stream()
                    .filter(Objects::nonNull)
                    .map(String::trim)
                    .filter(name -> !name.isEmpty())
                    .map(name -> name.toLowerCase(Locale.ROOT))
                    .forEach(seenSkillLoads::add);
        }

        for (int i = 0; i < effectiveCalls.size(); i++) {
            AssistantMessage.ToolCall toolCall = effectiveCalls.get(i);
            // Keep the provider-facing response name paired with the function
            // name emitted by the model. The execution name may be rewritten
            // below (tool_call -> real target), but Gemini pairs a
            // functionResponse by name rather than OpenAI's call_id alone.
            String responseName = toolCall.name();
            // Hermes-style deferred tool proxy: unwrap tool_call before any
            // policy decision so guard, approval, audit, concurrency and UI
            // all operate on the real tool. The executor's callback map is
            // already scoped to this agent, making it the final authority for
            // whether the requested target may be invoked.
            if (ProgressiveToolBridgeTool.CALL.equals(resolveToolName(toolCall.name()))) {
                BridgeUnwrap unwrap = unwrapBridgeCall(toolCall);
                if (unwrap.error() != null) {
                    events.add(GraphEventPublisher.toolStart(
                            toolCall.id(), ProgressiveToolBridgeTool.CALL, toolCall.arguments()));
                    events.add(GraphEventPublisher.toolComplete(
                            toolCall.id(), ProgressiveToolBridgeTool.CALL, unwrap.error(), false));
                    allResponses.add(new ToolResponseMessage.ToolResponse(
                            toolCall.id(), responseName, unwrap.error()));
                    continue;
                }
                toolCall = unwrap.toolCall();
                log.info("[ToolExecutor] Progressive bridge unwrapped tool_call -> {}", toolCall.name());
            }
            // Resolve LLM-emitted name to canonical BEFORE guard / lookup so a
            // mangled name (Read_File, web_search_tool, BrowserUseTool) can't
            // bypass guard rules keyed on the canonical name.
            String toolName = resolveToolName(toolCall.name());
            String arguments = toolCall.arguments();
            try { MemberFileIsolation.requireAuditedTool(toolName); }
            catch (SecurityException denied) {
                allResponses.add(new ToolResponseMessage.ToolResponse(toolCall.id(), responseName, denied.getMessage()));
                events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, denied.getMessage(), false));
                continue;
            }

            var started = GraphEventPublisher.toolStart(toolCall.id(), toolName, arguments);
            events.add(started);

            // 0. 子会话工具拦截：委派上下文中的子 Agent 禁止调用特定工具
            if (vip.mate.tool.builtin.DelegationContext.currentDepth() > 0) {
                java.util.Set<String> denied = vip.mate.tool.builtin.DelegationContext.childDeniedTools();
                if (denied.contains(toolName)) {
                    String msg = "[安全限制] 子 Agent 不允许使用工具: " + toolName;
                    log.info("[ToolExecutor] Child agent blocked from using tool: {}", toolName);
                    // Audit per (toolName, conversationId) tuple at most once
                    // per turn so a child retrying the same denied tool many
                    // times does not spam the audit table.
                    if (auditEventService != null && auditedDenials.get().add(toolName)) {
                        try {
                            String detail = "{\"toolName\":\"" + toolName + "\",\"conversationId\":\""
                                    + (conversationId != null ? conversationId : "")
                                    + "\",\"agentId\":\"" + (agentId != null ? agentId : "")
                                    + "\"}";
                            auditEventService.record("subagent.tool.denied", "tool",
                                    toolName, toolName, detail);
                        } catch (Exception auditEx) {
                            log.debug("[ToolExecutor] Audit write failed for denied tool {}: {}",
                                    toolName, auditEx.getMessage());
                        }
                    }
                    events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, msg, false));
                    allResponses.add(new org.springframework.ai.chat.messages.ToolResponseMessage.ToolResponse(
                            toolCall.id(), responseName, msg));
                    continue;
                }
            }

            // 1. JSON 校验
            if (arguments != null && !arguments.isBlank()) {
                try {
                    OBJECT_MAPPER.readTree(arguments);
                } catch (Exception jsonEx) {
                    log.warn("[ToolExecutor] Tool {} arguments invalid/truncated JSON (len={}): {}",
                            toolName, arguments.length(), jsonEx.getMessage());
                    String truncationError = incompleteToolArgumentsError(toolName);
                    events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, truncationError, false));
                    allResponses.add(new ToolResponseMessage.ToolResponse(
                            toolCall.id(), responseName, truncationError));
                    continue;
                }
            }

            // load_skill is retrieval-only and concurrency-safe, so identical
            // calls in one model response would otherwise race through the
            // parallel phase and read/record the same skill twice. Keep this in
            // the shared executor so both ActionNode and plan execution receive
            // identical protection while preserving one response per call id.
            if ("load_skill".equals(toolName)) {
                String requestedSkill = requestedSkillName(arguments);
                if (requestedSkill != null
                        && !seenSkillLoads.add(requestedSkill.toLowerCase(Locale.ROOT))) {
                    String message = "Skill '" + requestedSkill + "' was already loaded earlier in this run. "
                            + "Reuse the SKILL.md content already present in the conversation; "
                            + "do not call load_skill for this skill again.";
                    log.debug("[ToolExecutor] Skipping duplicate load_skill({})", requestedSkill);
                    events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, message, true));
                    allResponses.add(new ToolResponseMessage.ToolResponse(
                            toolCall.id(), responseName, message));
                    continue;
                }
            }

            // 2. ToolGuard 安全检查（replay 模式跳过）
            if (!isReplay) {
                GuardDecision decision = evaluateGuard(toolCall, toolName, arguments,
                        conversationId, agentId, toolCalls, i, events, requesterId, safeOrigin);

                if (decision.blocked) {
                    allResponses.add(new ToolResponseMessage.ToolResponse(
                            toolCall.id(), responseName, decision.response));
                    continue;
                }
                if (decision.needsApproval) {
                    // Barrier: 当前工具创建审批，后续工具不执行
                    allResponses.add(new ToolResponseMessage.ToolResponse(
                            toolCall.id(), responseName, decision.response));
                    // 标记后续工具为等待审批
                    for (int j = i + 1; j < effectiveCalls.size(); j++) {
                        AssistantMessage.ToolCall remaining = effectiveCalls.get(j);
                        allResponses.add(new ToolResponseMessage.ToolResponse(
                                remaining.id(), remaining.name(),
                                "[⏳ 等待审批] 前序工具等待审批中，本工具暂缓执行。"));
                    }
                    barrier = new ApprovalBarrier(decision.pendingId, toolName);
                    break;
                }
            } else {
                log.info("[ToolExecutor] Replay mode: skipping guard for pre-approved tool {}", toolName);
            }

            // 3. Callback 查找（跳过 provider 内置工具，如 Kimi 的 $web_search）
            if (toolName.startsWith("$")) {
                log.info("[ToolExecutor] Skipping provider builtin tool: {}", toolName);
                allResponses.add(new ToolResponseMessage.ToolResponse(
                        toolCall.id(), responseName, "Provider builtin tool executed server-side"));
                continue;
            }
            ToolCallback callback = toolCallbackMap.get(toolName);
            if (callback == null) {
                SkillRedirect redirect = tryAutoRedirectSkillCall(toolName, arguments, safeOrigin);
                if (redirect != null) {
                    // Auto-redirect succeeds with success=true on the SSE event so the
                    // model treats the SKILL.md content as the answer to a different,
                    // valid question (rather than as another failed call to recover from).
                    events.add(GraphEventPublisher.toolComplete(
                            toolCall.id(), toolName, redirect.response(), true));
                    allResponses.add(new ToolResponseMessage.ToolResponse(
                            toolCall.id(), responseName, redirect.response()));
                    continue;
                }
                String msg = skillAwareNotFoundMessage(toolName, safeOrigin);
                log.warn("[ToolExecutor] {}", msg);
                events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, msg, false));
                allResponses.add(new ToolResponseMessage.ToolResponse(
                        toolCall.id(), responseName, msg));
                continue;
            }

            // 4. 分类: concurrencySafe
            boolean safe = isConcurrencySafe(toolName);
            preparedCalls.add(new PreparedToolCall(toolCall, responseName, callback, arguments, started, safe, allResponses.size(),
                    conversationId, requesterId, workspaceBasePath, safeOrigin, DelegationContext.current(), new AtomicBoolean(), UUID.randomUUID().toString(), rawEvidenceRef));
            // 占位，Phase 2 填充
            allResponses.add(null);
        }

        // ═══ Phase 2: 分段并发执行 ═══
        if (!preparedCalls.isEmpty()) {
            executePreparedCalls(preparedCalls, allResponses, events, directOutputs);
        }

        // Defensive: drop null placeholders (should never appear in practice).
        allResponses.removeIf(Objects::isNull);

        // RFC-008 Phase 3 Layer 3: enforce per-turn aggregate budget across all
        // tool responses for this assistant turn. Spills the largest non-spilled
        // response in turn until the cumulative size fits the budget.
        if (resultStorage != null && !allResponses.isEmpty()) {
            allResponses = new ArrayList<>(resultStorage.enforceTurnBudget(
                    allResponses, conversationId, workspaceBasePath));
        }

        boolean hasApprovalPending = barrier != null;
        return new ToolExecutionResult(allResponses, events, hasApprovalPending,
                barrier != null ? barrier.pendingId : null,
                barrier != null ? barrier.toolName : null,
                List.copyOf(directOutputs),
                rawEvidenceRef.get());
    }

    private static String incompleteToolArgumentsError(String toolName) {
        var error = OBJECT_MAPPER.createObjectNode();
        error.put("error", true);
        error.put("code", "TOOL_ARGUMENTS_INCOMPLETE");
        error.put("recoverable", true);
        error.put("toolName", toolName == null ? "" : toolName);
        error.put("message", "Tool arguments were incomplete or invalid JSON; the tool was not executed.");
        error.put("hint", "Retry with a smaller payload. For file updates, prefer edit_file or append_file instead of rewriting the whole file.");
        return error.toString();
    }

    private static String requestedSkillName(String arguments) {
        if (arguments == null || arguments.isBlank()) {
            return null;
        }
        try {
            var node = OBJECT_MAPPER.readTree(arguments);
            var value = node.get("skillName");
            if (value == null || value.isNull() || value.asText().isBlank()) {
                value = node.get("name");
            }
            return value == null || value.isNull() || value.asText().isBlank()
                    ? null : value.asText().trim();
        } catch (Exception ignored) {
            return null;
        }
    }

    /**
     * Execute a pre-approved tool call (used by StepExecutionNode's replay path
     * after a user approves a previously-blocked invocation).
     *
     * @param conversationId required for per-conversation spill scoping; when
     *     blank, spill files would land in a shared {@code unknown/} directory
     *     and break per-conversation cleanup.
     * @param workspaceBasePath optional; when blank, spill falls back to tmp.
     */
    public ToolResponseMessage.ToolResponse executePreApproved(
            AssistantMessage.ToolCall toolCall, String storedArguments,
            List<GraphEventPublisher.GraphEvent> events,
            String conversationId, String workspaceBasePath) {
        return executePreApproved(toolCall, storedArguments, events, conversationId,
                workspaceBasePath, null);
    }

    /**
     * RFC-052 PR-2: returnDirect-aware variant. When the pre-approved tool
     * declares {@code returnDirect=true}, the result is captured into
     * {@code directOutputs} (verbatim), the SSE consumer gets a
     * {@code tool_direct_result} event, and the {@link ToolResponseMessage}
     * carries the placeholder so any subsequent LLM call can never see the
     * full payload.
     *
     * @param directOutputs nullable; pass-through for callers that don't track
     *     direct outputs (kept for legacy compatibility).
     */
    public ToolResponseMessage.ToolResponse executePreApproved(
            AssistantMessage.ToolCall toolCall, String storedArguments,
            List<GraphEventPublisher.GraphEvent> events,
            String conversationId, String workspaceBasePath,
            List<DirectToolOutput> directOutputs) {
        return executePreApproved(toolCall, storedArguments, events, conversationId, workspaceBasePath,
                directOutputs, ChatOrigin.EMPTY);
    }

    public ToolResponseMessage.ToolResponse executePreApproved(
            AssistantMessage.ToolCall toolCall, String storedArguments,
            List<GraphEventPublisher.GraphEvent> events,
            String conversationId, String workspaceBasePath,
            List<DirectToolOutput> directOutputs, ChatOrigin origin) {
        String toolName = resolveToolName(toolCall.name());
        MemberFileIsolation.requireAuditedTool(toolName);
        String callArguments = storedArguments != null ? storedArguments : toolCall.arguments();

        ToolCallback callback = toolCallbackMap.get(toolName);
        if (callback == null) {
            // Same auto-redirect for pre-approved replays — a stale skill-as-tool
            // approval shouldn't dead-end the conversation either.
            ChatOrigin replayOriginForRedirect = ChatOrigin.EMPTY
                    .withConversationId(conversationId)
                    .withWorkspace(null, workspaceBasePath);
            SkillRedirect redirect = tryAutoRedirectSkillCall(toolName, callArguments, replayOriginForRedirect);
            if (redirect != null) {
                events.add(GraphEventPublisher.toolComplete(
                        toolCall.id(), toolName, redirect.response(), true));
                return new ToolResponseMessage.ToolResponse(
                        toolCall.id(), toolCall.name(), redirect.response());
            }
            String msg = skillAwareNotFoundMessage(toolName, replayOriginForRedirect);
            log.warn("[ToolExecutor] Pre-approved {}", msg);
            events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, msg, false));
            return new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), msg);
        }

        Thread executionThread = Thread.currentThread();
        Runnable removeCancellationHook = streamTracker != null
                ? streamTracker.registerCancellationHook(conversationId, executionThread::interrupt)
                : () -> { };
        McpToolResultCapture resultCapture = new McpToolResultCapture();
        boolean callbackCompleted = false;
        try {
            throwIfStopRequested(conversationId);
            log.info("[ToolExecutor] Executing pre-approved tool: {}", toolName);
            // RFC-063r §2.5: forward ToolContext so the pre-approved tool can
            // still observe the originating ChatOrigin (channel/workspace).
            // Origin is method-local (see thread-safety note on execute());
            // the legacy ThreadLocal that used to carry it across executePreApproved
            // calls was a cross-conversation footgun and has been removed.
            ChatOrigin replayOrigin = (origin == null ? ChatOrigin.EMPTY : origin)
                    .withConversationId(conversationId);
            replayOrigin = replayOrigin.withWorkspace(replayOrigin.workspaceId(), workspaceBasePath);
            replayOrigin = MemberFileIsolation.scope(replayOrigin);
            if (MemberFileIsolation.isEnabled()) workspaceBasePath = replayOrigin.workspaceBasePath();
            String result = invokeObserved(callback, callArguments, resultCapture.attach(toolContextWithScopedCatalog(replayOrigin)),
                    UUID.randomUUID().toString(), toolCall.id(), DelegationContext.current(), new AtomicBoolean(), new BatchAbort());
            callbackCompleted = true;
            throwIfStopRequested(conversationId);
            int rawLen = result != null ? result.length() : 0;

            // RFC-052: pre-approved tool may itself be returnDirect — in that
            // case its result must take the direct path (no spill, no LLM).
            // Without this branch, an approved direct tool would leak its full
            // content into the next LLM round-trip via the ToolResponseMessage.
            if (isReturnDirect(callback)) {
                String fullResult = result != null ? result : "";
                log.info("[ToolExecutor] Pre-approved tool {} is returnDirect; bypassing " +
                        "spill/truncate, broadcasting tool_direct_result ({} chars)", toolName, rawLen);
                if (directOutputs != null) {
                    directOutputs.add(new DirectToolOutput(
                            toolCall.id(), toolName, fullResult, System.currentTimeMillis()));
                }
                events.add(GraphEventPublisher.toolDirectResult(
                        toolCall.id(), toolName, fullResult));
                // A direct result replaces the tool card's body, but the
                // started event still needs a terminal pair so live clients
                // do not leave the card spinning forever. The placeholder is
                // deliberately used here: the full result remains confined to
                // tool_direct_result / DIRECT_TOOL_OUTPUTS.
                events.add(GraphEventPublisher.toolComplete(
                        toolCall.id(), toolName, DIRECT_TOOL_PLACEHOLDER, !resultCapture.isError(),
                        resultCapture.structuredContent()));
                return new ToolResponseMessage.ToolResponse(
                        toolCall.id(), toolCall.name(), DIRECT_TOOL_PLACEHOLDER);
            }

            // Raw-first spill, inline truncate as fallback. Symmetric with the
            // non-replay path in executeSingleTool. The caller-supplied
            // conversationId scopes spill files into the per-conversation
            // directory layout. See spillRawOrTruncate javadoc for why the
            // order matters.
            result = spillRawOrTruncate(resultStorage, MAX_TOOL_RESULT_CHARS,
                    result, toolName, toolCall.id(), conversationId, workspaceBasePath);
            log.info("[ToolExecutor] Pre-approved tool {} returned {} chars{}", toolName, rawLen,
                    result != null && result.length() < rawLen ? " (now " + result.length() + " after spill/truncate)" : "");
            events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, result, !resultCapture.isError(),
                    resultCapture.structuredContent()));
            // Append the card-rendering directive to the LLM-facing response only,
            // leaving the broadcast tool-result panel unchanged.
            return new ToolResponseMessage.ToolResponse(
                    toolCall.id(), toolCall.name(), withProductCardDirective(toolName, result != null ? result : "", resultCapture.structuredContent()));
        } catch (Error fatal) {
            if (callbackCompleted) markPostCallbackUnknown(origin, fatal, resultCapture, DelegationContext.current());
            throw fatal;
        } catch (CancellationException e) {
            if (callbackCompleted) markPostCallbackUnknown(origin, e, resultCapture, DelegationContext.current());
            throw e;
        } catch (ToolExecutionCheckpointRejectedException e) {
            throw e;
        } catch (Exception e) {
            if (callbackCompleted) markPostCallbackUnknown(origin, e, resultCapture, DelegationContext.current());
            rethrowCheckpointRejection(e);
            log.error("[ToolExecutor] Pre-approved tool {} failed: {}", toolName, e.getMessage());
            String validationError = safeInputValidationMessage(e);
            String safeError = validationError != null
                    ? validationError
                    : isReturnDirect(callback)
                            ? "Tool execution failed (details withheld per returnDirect policy)"
                            : resultCapture.isError() && resultCapture.errorText() != null && !resultCapture.errorText().isBlank()
                                    ? resultCapture.errorText()
                                    : "Tool execution failed: " + e.getMessage();
            events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, safeError, false));
            return new ToolResponseMessage.ToolResponse(toolCall.id(), toolCall.name(), safeError);
        } finally {
            removeCancellationHook.run();
            if (streamTracker != null && streamTracker.isStopRequested(conversationId)) {
                Thread.interrupted();
            }
        }
    }

    /**
     * Backwards-compatible overload — replay spills land in a synthetic
     * {@code unknown/} conversation bucket. New callers must use the
     * {@link #executePreApproved(AssistantMessage.ToolCall, String, List, String, String)}
     * variant so spill files are correctly scoped per conversation.
     *
     * @deprecated use the 5-arg overload with explicit {@code conversationId}
     */
    @Deprecated
    public ToolResponseMessage.ToolResponse executePreApproved(
            AssistantMessage.ToolCall toolCall, String storedArguments,
            List<GraphEventPublisher.GraphEvent> events) {
        // Workspace base path is no longer carried as instance state — legacy
        // callers that don't supply one get unrestricted file access (matches
        // pre-RFC behavior when WorkspacePathGuard.basePath was null).
        return executePreApproved(toolCall, storedArguments, events, null, null);
    }

    // ==================== Phase 2: 并发执行 ====================

    private void executePreparedCalls(List<PreparedToolCall> preparedCalls,
                                       List<ToolResponseMessage.ToolResponse> allResponses,
                                       List<GraphEventPublisher.GraphEvent> events,
                                       List<DirectToolOutput> directOutputs) {
        long execStartMs = System.currentTimeMillis();
        if (!preparedCalls.isEmpty() && streamTracker != null) {
            String conversationId = preparedCalls.get(0).conversationId;
            String phase = classifyBatchPhase(preparedCalls);
            streamTracker.updatePhase(conversationId, phase);
            streamTracker.broadcastObject(conversationId, "phase", GraphEventPublisher.phase(phase, Map.of(
                    "toolCount", preparedCalls.size()
            )).data());
        }
        // 分组: 连续的 safe 工具可以并行，遇到 unsafe 工具则先等待所有 safe 完成再独占执行
        List<List<PreparedToolCall>> batches = buildExecutionBatches(preparedCalls);

        for (List<PreparedToolCall> batch : batches) {
            throwIfStopRequested(preparedCalls.isEmpty() ? null : preparedCalls.get(0).conversationId);
            if (executionCheckpoint != null && !batch.isEmpty()) {
                PreparedToolCall first = batch.getFirst();
                DelegationContext.push(first.delegation);
                try {
                    executionCheckpoint.beforeInvocation(first.origin, first.invocationKey, first.toolCall.id());
                } finally {
                    DelegationContext.exit();
                }
            }
            if (batch.size() == 1) {
                // 单个工具（safe 或 unsafe），直接执行
                PreparedToolCall pc = batch.get(0);
                ToolResponseMessage.ToolResponse response = executeSingleTool(pc, events, directOutputs, new BatchAbort());
                allResponses.set(pc.resultIndex, response);
            } else {
                // 多个 safe 工具，并行执行
                executeParallelBatch(batch, allResponses, events, directOutputs);
            }
        }

        // D-6: emit tool execution perf summary
        long toolExecMs = System.currentTimeMillis() - execStartMs;
        events.add(GraphEventPublisher.perfSummary("tool_execution", Map.of(
                "tool_exec_ms", toolExecMs,
                "tool_count", preparedCalls.size(),
                "batch_count", batches.size()
        )));
    }

    /**
     * 将 prepared calls 分成执行批次：
     * - 连续的 safe 工具组成一个并行批次
     * - unsafe 工具单独成为一个批次
     */
    private List<List<PreparedToolCall>> buildExecutionBatches(List<PreparedToolCall> preparedCalls) {
        List<List<PreparedToolCall>> batches = new ArrayList<>();
        List<PreparedToolCall> currentSafeBatch = new ArrayList<>();

        for (PreparedToolCall pc : preparedCalls) {
            if (pc.concurrencySafe) {
                currentSafeBatch.add(pc);
            } else {
                // Flush pending safe batch
                if (!currentSafeBatch.isEmpty()) {
                    batches.add(new ArrayList<>(currentSafeBatch));
                    currentSafeBatch.clear();
                }
                // Unsafe tool as solo batch
                batches.add(List.of(pc));
            }
        }
        // Flush remaining safe batch
        if (!currentSafeBatch.isEmpty()) {
            batches.add(currentSafeBatch);
        }
        return batches;
    }

    private void executeParallelBatch(List<PreparedToolCall> batch,
                                       List<ToolResponseMessage.ToolResponse> allResponses,
                                       List<GraphEventPublisher.GraphEvent> events,
                                       List<DirectToolOutput> directOutputs) {
        log.info("[ToolExecutor] Executing {} safe tools in parallel: {}",
                batch.size(), batch.stream().map(pc -> pc.toolCall.name()).toList());
        long batchStartMs = System.currentTimeMillis();

        Map<Integer, CompletableFuture<ToolResponseMessage.ToolResponse>> futures = new LinkedHashMap<>();
        BatchAbort batchAborted = new BatchAbort();
        try {
            for (PreparedToolCall pc : batch) {
                CompletableFuture<ToolResponseMessage.ToolResponse> future =
                        CompletableFuture.supplyAsync(() -> {
                            batchAborted.registerWorker();
                            try {
                                return executeSingleTool(pc, events, directOutputs, batchAborted);
                            } finally {
                                batchAborted.unregisterWorker();
                            }
                        }, TOOL_EXECUTOR);
                futures.put(pc.resultIndex, future);
            }

            // 等待所有并行工具完成，按原始顺序填入结果
            for (var entry : futures.entrySet()) {
                try {
                    String conversationId = batch.isEmpty() ? null : batch.get(0).conversationId;
                    if (streamTracker != null && streamTracker.isStopRequested(conversationId)) {
                        cancelParallelBatch(batchAborted, futures);
                        throw new CancellationException("Stream stopped by user during tool execution");
                    }
                    // 按工具名查找配置的超时时间
                    PreparedToolCall matchedPc = batch.stream()
                            .filter(p -> p.resultIndex == entry.getKey()).findFirst().orElse(null);
                    // Match invokeObserved's deadline: provider aliases must not
                    // fall back to 300s while the canonical callback has an override.
                    long timeoutMs = getToolTimeoutMs(matchedPc != null
                            ? matchedPc.callback.getToolDefinition().name() : null);
                    ToolResponseMessage.ToolResponse response = entry.getValue().get(timeoutMs, TimeUnit.MILLISECONDS);
                    allResponses.set(entry.getKey(), response);
                } catch (CancellationException e) {
                    cancelParallelBatch(batchAborted, futures);
                    batchAborted.rethrowFailure();
                    throw e;
                } catch (Exception e) {
                    batchAborted.rethrowFailure();
                    if (e instanceof InterruptedException) {
                        Thread.currentThread().interrupt();
                        cancelParallelBatch(batchAborted, futures);
                        CancellationException cancelled = new CancellationException("Parallel tool batch interrupted");
                        cancelled.initCause(e);
                        throw cancelled;
                    }
                    if (e instanceof ExecutionException && e.getCause() instanceof CancellationException cancelled) {
                        cancelParallelBatch(batchAborted, futures);
                        throw cancelled;
                    }
                    if (e instanceof ExecutionException && e.getCause() instanceof Error fatal) {
                        cancelParallelBatch(batchAborted, futures);
                        throw fatal;
                    }
                    Throwable cause = e;
                    while (cause != null && !(cause instanceof ToolExecutionCheckpointRejectedException)) cause = cause.getCause();
                    if (cause instanceof ToolExecutionCheckpointRejectedException rejected) {
                        cancelParallelBatch(batchAborted, futures);
                        throw rejected;
                    }
                    String conversationId = batch.isEmpty() ? null : batch.get(0).conversationId;
                    if (streamTracker != null && streamTracker.isStopRequested(conversationId)) {
                        cancelParallelBatch(batchAborted, futures);
                        throw new CancellationException("Stream stopped by user during tool execution");
                    }
                    if (e instanceof TimeoutException) {
                        entry.getValue().cancel(true);
                        PreparedToolCall timedOut = batch.stream().filter(p -> p.resultIndex == entry.getKey()).findFirst().orElse(null);
                        if (executionCheckpoint != null && timedOut != null && timedOut.entered.get()) {
                            DelegationContext.push(timedOut.delegation);
                            try { executionCheckpoint.markUnknownOutcome(timedOut.origin, e); }
                            finally { DelegationContext.exit(); }
                        }
                    }
                    // 超时或异常 — 填入错误响应
                    PreparedToolCall pc = batch.stream()
                            .filter(p -> p.resultIndex == entry.getKey())
                            .findFirst().orElse(null);
                    String toolName = pc != null ? pc.responseName : "unknown";
                    String toolId = pc != null ? pc.toolCall.id() : "";
                    log.error("[ToolExecutor] Parallel tool {} failed: {}", toolName, e.getMessage());
                    allResponses.set(entry.getKey(), new ToolResponseMessage.ToolResponse(
                            toolId, toolName, normalizeToolExecutionError(
                            e instanceof ExecutionException ? (Exception) e.getCause() : (Exception) e)));
                }
            }
        } catch (RuntimeException | Error failure) {
            batchAborted.abort(failure);
            cancelParallelBatch(batchAborted, futures);
            throw failure;
        }
        log.info("[ToolExecutor] Parallel batch completed: {} tools in {}ms",
                batch.size(), System.currentTimeMillis() - batchStartMs);
    }

    private void cancelParallelBatch(BatchAbort batchAborted,
                                     Map<Integer, CompletableFuture<ToolResponseMessage.ToolResponse>> futures) {
        batchAborted.abort(new CancellationException("Parallel tool batch aborted"));
        futures.values().forEach(future -> future.cancel(true));
    }

    private ToolResponseMessage.ToolResponse executeSingleTool(PreparedToolCall pc,
                                                                List<GraphEventPublisher.GraphEvent> events,
                                                                List<DirectToolOutput> directOutputs,
                                                                BatchAbort batchAborted) {
        String toolName = pc.toolCall.name();
        Thread executionThread = Thread.currentThread();
        Runnable removeCancellationHook = streamTracker != null
                ? streamTracker.registerCancellationHook(pc.conversationId, executionThread::interrupt)
                : () -> { };
        McpToolResultCapture resultCapture = new McpToolResultCapture();
        boolean callbackCompleted = false;
        try {
            throwIfStopRequested(pc.conversationId);
            if (streamTracker != null) {
                streamTracker.updateRunningTool(pc.conversationId, toolName);
                streamTracker.broadcastLiveToolEvent(pc.conversationId, pc.started);
            }
            log.info("[ToolExecutor] Executing tool: {} with args: {}",
                    toolName, pc.arguments != null && pc.arguments.length() > 200
                            ? pc.arguments.substring(0, 200) + "..." : pc.arguments);

            // RFC-063r §2.5 / PR-1 transition window: populate BOTH the explicit
            // Spring AI ToolContext (preferred — read via ChatOrigin.from(ctx))
            // AND the legacy ToolExecutionContext ThreadLocal so tools that have
            // not yet migrated to ToolContext keep working unchanged.
            var legacyScope = ToolExecutionContext.openScope(pc.conversationId, pc.requesterId, pc.workspaceBasePath);
            String result;
            String progressToken = null;
            try {
                ChatOrigin runtimeOrigin = pc.origin != null ? pc.origin : ChatOrigin.EMPTY;
                runtimeOrigin = runtimeOrigin
                        .withConversationId(pc.conversationId)
                        .withWorkspace(runtimeOrigin.workspaceId(), pc.workspaceBasePath);
                ToolContext toolContext = resultCapture.attach(toolContextWithScopedCatalog(runtimeOrigin));

                // MCP progress: generate progressToken and inject into ToolContext
                // so ProgressAwareMcpToolCallback can include it in tools/call _meta.
                if (progressContext != null) {
                    progressToken = UUID.randomUUID().toString();
                    progressContext.register(progressToken,
                            new McpProgressContext.ProgressEntry(pc.conversationId, pc.toolCall.id(), toolName));
                    Map<String, Object> ctxMap = new HashMap<>(toolContext.getContext());
                    ctxMap.put(ProgressAwareMcpToolCallback.MCP_PROGRESS_TOKEN_KEY, progressToken);
                    toolContext = new ToolContext(ctxMap);
                }

                result = invokeObserved(pc.callback, pc.arguments, toolContext, pc.invocationKey, pc.toolCall.id(), pc.delegation, pc.entered, batchAborted);
                callbackCompleted = true;
                throwIfStopRequested(pc.conversationId);
            } finally {
                try {
                    if (progressToken != null) {
                        progressContext.remove(progressToken);
                        progressContext.removeSnapshot(pc.conversationId, pc.toolCall.id());
                    }
                } finally {
                    legacyScope.close();
                }
            }

            // Recency feed for budget-driven disclosure demotion: recently used
            // tools keep their advertised schema, never-used ones demote first.
            if (usageRecencyTracker != null) {
                usageRecencyTracker.recordUse(toolName);
            }

            int rawLen = result != null ? result.length() : 0;
            // RFC-052: returnDirect tools bypass spill / truncation / LLM context.
            // Their full text goes to the user verbatim and is never persisted to
            // a workspace cache file (spill could leak sensitive data).
            if (isReturnDirect(pc.callback)) {
                String fullResult = result != null ? result : "";
                log.info("[ToolExecutor] Tool {} is returnDirect; bypassing spill/truncate, " +
                        "broadcasting tool_direct_result ({} chars)", toolName, rawLen);
                directOutputs.add(new DirectToolOutput(
                        pc.toolCall.id(), toolName, fullResult, System.currentTimeMillis()));
                GraphEventPublisher.GraphEvent directEvent =
                        GraphEventPublisher.toolDirectResult(pc.toolCall.id(), toolName, fullResult);
                var completed = GraphEventPublisher.toolComplete(pc.toolCall.id(), toolName,
                        DIRECT_TOOL_PLACEHOLDER, !resultCapture.isError(), resultCapture.structuredContent());
                events.add(directEvent);
                events.add(completed);
                if (streamTracker != null) {
                    streamTracker.broadcastLiveToolEvent(pc.conversationId, directEvent);
                    streamTracker.broadcastLiveToolEvent(pc.conversationId, completed);
                    streamTracker.updateRunningTool(pc.conversationId, null);
                }
                // Placeholder keeps the tool_call_id ↔ tool_response pairing valid
                // for OpenAI-compatible providers, while withholding the data from
                // any subsequent LLM round (the graph won't take a next round —
                // see ObservationDispatcher RETURN_DIRECT_TRIGGERED branch).
                return new ToolResponseMessage.ToolResponse(
                        pc.toolCall.id(), pc.responseName, DIRECT_TOOL_PLACEHOLDER);
            }

            // Capture SourceEvidenceLedger from the RAW result, before truncate/
            // spill compacts it. Building the ledger from the post-compact
            // response (the old ActionNode behaviour) loses any file path that
            // happens to fall outside the head/tail kept by truncateToolResult.
            // Wrapping the raw string in a synthetic ToolResponseMessage.ToolResponse
            // lets us reuse SourceEvidenceLedger.fromToolResponses verbatim — no
            // new parsing path to keep in sync.
            if (result != null && pc.rawEvidenceCollector != null) {
                SourceEvidenceLedger rawDelta = SourceEvidenceLedger.fromToolResponses(
                        java.util.List.of(new ToolResponseMessage.ToolResponse(
                                pc.toolCall.id(), toolName, result)));
                if (rawDelta.hasEvidence()) {
                    pc.rawEvidenceCollector.accumulateAndGet(rawDelta, SourceEvidenceLedger::merge);
                }
            }

            // Raw-first spill: write the full output to disk and replace
            // with preview + path so the model can call read_file for the
            // ground truth. Fall back to inline truncate only when spilling
            // is disabled, the tool is on the exclusion list, the body is
            // already under the spill threshold, or the disk write fails.
            // Truncating before spilling would persist a pre-shortened body
            // to disk and silently lose data the model could otherwise
            // recover.
            result = spillRawOrTruncate(resultStorage, MAX_TOOL_RESULT_CHARS,
                    result, toolName, pc.toolCall.id(), pc.conversationId, pc.workspaceBasePath);
            log.info("[ToolExecutor] Tool {} returned {} chars{}", toolName, rawLen,
                    result != null && result.length() < rawLen ? " (now " + result.length() + " after spill/truncate)" : "");
            var completed = GraphEventPublisher.toolComplete(pc.toolCall.id(), toolName, result,
                    !resultCapture.isError(), resultCapture.structuredContent());
            events.add(completed);
            if (streamTracker != null) {
                streamTracker.broadcastLiveToolEvent(pc.conversationId, completed);
                streamTracker.updateRunningTool(pc.conversationId, null);
            }
            // Append the card-rendering directive to the LLM-facing response only,
            // leaving the broadcast tool-result panel unchanged.
            return new ToolResponseMessage.ToolResponse(
                    pc.toolCall.id(), pc.responseName,
                    withProductCardDirective(toolName, result != null ? result : "", resultCapture.structuredContent()));
        } catch (Error fatal) {
            batchAborted.abort(fatal);
            if (callbackCompleted) markPostCallbackUnknown(pc.origin, fatal, resultCapture, pc.delegation);
            throw fatal;
        } catch (CancellationException e) {
            batchAborted.abort(e);
            if (callbackCompleted) markPostCallbackUnknown(pc.origin, e, resultCapture, pc.delegation);
            if (streamTracker != null) {
                streamTracker.updateRunningTool(pc.conversationId, null);
            }
            throw e;
        } catch (ToolExecutionCheckpointRejectedException e) {
            batchAborted.abort(e);
            throw e;
        } catch (Exception e) {
            if (callbackCompleted) markPostCallbackUnknown(pc.origin, e, resultCapture, pc.delegation);
            rethrowCheckpointRejection(e);
            log.error("[ToolExecutor] Tool {} execution failed: {}", toolName, e.getMessage(), e);
            // RFC-052: for returnDirect tools, even the error message is
            // suspect — exception text may carry stack traces, SQL fragments,
            // or other sensitive substrings that should not enter LLM context.
            // Emit a generic placeholder instead. Full error still goes to logs
            // for operator diagnosis.
            String validationError = safeInputValidationMessage(e);
            String reportedError = validationError != null
                    ? validationError
                    : isReturnDirect(pc.callback)
                            ? "Tool execution failed (details withheld per returnDirect policy)"
                            : resultCapture.isError() && resultCapture.errorText() != null && !resultCapture.errorText().isBlank()
                                    ? resultCapture.errorText()
                                    : normalizeToolExecutionError(e);
            var completed = GraphEventPublisher.toolComplete(pc.toolCall.id(), toolName, reportedError, false);
            events.add(completed);
            if (streamTracker != null) {
                streamTracker.broadcastLiveToolEvent(pc.conversationId, completed);
                streamTracker.updateRunningTool(pc.conversationId, null);
            }
            return new ToolResponseMessage.ToolResponse(
                    pc.toolCall.id(), pc.responseName, reportedError);
        } finally {
            removeCancellationHook.run();
            // Virtual-thread workers are not reused, but single/unsafe calls
            // can execute on a Reactor worker. Do not leak Stop's interrupt bit
            // into unrelated work scheduled on that carrier.
            if (streamTracker != null && streamTracker.isStopRequested(pc.conversationId)) {
                Thread.interrupted();
            }
        }
    }

    private void throwIfStopRequested(String conversationId) {
        if (streamTracker != null && streamTracker.isStopRequested(conversationId)) {
            throw new CancellationException("Stream stopped by user during tool execution");
        }
    }

    // ==================== Guard 评估 ====================

    private GuardDecision evaluateGuard(AssistantMessage.ToolCall toolCall, String toolName, String arguments,
                                         String conversationId, String agentId,
                                         List<AssistantMessage.ToolCall> allToolCalls, int currentIndex,
                                         List<GraphEventPublisher.GraphEvent> events, String requesterId,
                                         ChatOrigin origin) {
        // Auto-grant requires BOTH the lookup cache and the resolver to be wired.
        // Legacy constructors leave them null; in that case we skip workspace
        // resolution and skip the resolver block, falling back to the original
        // human-approval path.
        boolean autoGrantWired = approvalGrantResolver != null && workspaceLookupCache != null;
        Long workspaceId = autoGrantWired
                ? workspaceLookupCache.resolveByConversation(conversationId)
                : null;
        ToolInvocationContext guardCtx = ToolInvocationContext.of(
                toolName, java.util.Map.of(), arguments,
                conversationId, agentId,
                /*channelType*/ null, requesterId, workspaceId)
                // Carry the active workspace base path so a guardian can enforce
                // the filesystem boundary before approval (issue #313).
                .withWorkspaceBasePath(origin != null ? origin.workspaceBasePath() : null);

        if (toolGuardService != null) {
            // Defer the NEEDS_APPROVAL audit row: it is written below, once, after
            // the auto-grant decision, so it carries the resolution outcome
            // (AUTO_GRANT / SEVERITY_CEILING / NO_GRANT / …) and the pendingId.
            GuardEvaluation evaluation = toolGuardService.evaluate(guardCtx, true);

            if (evaluation.shouldBlock()) {
                log.warn("[ToolExecutor] Tool call BLOCKED: tool={}, summary={}", toolName, evaluation.summary());
                events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, evaluation.summary(), false));
                return GuardDecision.blocked(
                        "[安全拦截] " + evaluation.summary() + "。请使用更安全的替代方案。");
            }

            if (evaluation.shouldRequireApproval()) {
                // Auto-grant decision layer: only engages when both deps are wired.
                // HARD_BLOCK short-circuits to a blocked decision (no approval banner).
                // APPROVED skips createPending() and lets the tool run as normal.
                // REQUIRES_HUMAN falls through to the existing manual approval path.
                String autoOutcome = null;
                if (autoGrantWired) {
                    AutoApproveResult auto = approvalGrantResolver.tryAutoApprove(guardCtx, evaluation);
                    if (auto.isHardBlocked()) {
                        String msg = "[安全拦截] safety floor matched: " + auto.reason()
                                + " — this command cannot be executed even with approval. "
                                + "Please use a safer alternative.";
                        log.warn("[ToolExecutor] Auto-grant HARD_BLOCK: tool={}, reason={}", toolName, auto.reason());
                        events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, msg, false));
                        toolGuardService.recordApprovalAudit(guardCtx, evaluation, null, "HARD_BLOCK");
                        return GuardDecision.blocked(msg);
                    }
                    if (auto.isApproved()) {
                        log.info("[ToolExecutor] Auto-grant APPROVED: tool={}, grantId={}", toolName, auto.grantId());
                        toolGuardService.recordApprovalAudit(guardCtx, evaluation, null, "AUTO_GRANT");
                        return GuardDecision.allowed();
                    }
                    // requiresHuman → fall through to legacy human-approval path below,
                    // carrying the denial reason for the audit row.
                    autoOutcome = auto.reason();
                }

                // No human can resolve an approval in a non-interactive (scheduled-job)
                // run, so a pending request would hang the turn until it times out with
                // no answer. Deny immediately with an actionable message instead.
                if (origin != null && origin.cronOrigin()) {
                    toolGuardService.recordApprovalAudit(guardCtx, evaluation, null, autoOutcome);
                    return denyNonInteractiveApproval(toolCall, toolName, events);
                }

                List<AssistantMessage.ToolCall> remaining = allToolCalls.subList(currentIndex + 1, allToolCalls.size());
                ToolExecutionGuardHelper.ApprovalRequest approval = ToolExecutionGuardHelper.handleToolApproval(
                        toolCall, toolName, arguments, evaluation,
                        conversationId, agentId, requesterId, approvalService, streamTracker,
                        events, remaining, origin);
                toolGuardService.recordApprovalAudit(guardCtx, evaluation, approval.pendingId(), autoOutcome);
                return GuardDecision.needsApproval(approval.response(), approval.pendingId());
            }
        } else if (toolGuard != null) {
            ToolGuardResult guardResult = toolGuard.check(toolName, arguments);

            if (guardResult.isBlocked()) {
                log.warn("[ToolExecutor] Tool call BLOCKED by ToolGuard: tool={}, reason={}", toolName, guardResult.reason());
                events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, guardResult.reason(), false));
                return GuardDecision.blocked(
                        "[安全拦截] " + guardResult.reason() + "。请使用更安全的替代方案。");
            }

            if (guardResult.needsApproval()) {
                if (origin != null && origin.cronOrigin()) {
                    return denyNonInteractiveApproval(toolCall, toolName, events);
                }
                List<AssistantMessage.ToolCall> remaining = allToolCalls.subList(currentIndex + 1, allToolCalls.size());
                String approvalResponse = ToolExecutionGuardHelper.handleToolApprovalLegacy(
                        toolCall, toolName, arguments, guardResult,
                        conversationId, agentId, requesterId, approvalService, streamTracker,
                        events, remaining, origin);
                // Legacy path never persisted a pendingId to carry here; the value
                // is unused downstream (only the boolean awaitingApproval is read).
                return GuardDecision.needsApproval(approvalResponse, null);
            }
        }

        return GuardDecision.allowed();
    }

    private static boolean isBlank(String value) {
        return value == null || value.isBlank();
    }

    /**
     * Deny an approval-required tool when the run is non-interactive (no human can
     * approve), returning an actionable message so the agent falls back to a
     * non-gated built-in tool instead of stalling on a pending nobody resolves.
     */
    private GuardDecision denyNonInteractiveApproval(AssistantMessage.ToolCall toolCall, String toolName,
                                                     List<GraphEventPublisher.GraphEvent> events) {
        String msg = "[审批不可用] 该工具需要人工审批，但当前为非交互（定时任务）运行，无人可批准，"
                + "因此无法执行。请改用无需审批的内置工具完成本步骤（例如 PDF / XLSX / 文档技能、文件读写工具），"
                + "或跳过该步骤并说明原因，不要反复重试同一命令。";
        log.info("[ToolExecutor] NON_INTERACTIVE_DENY: tool={} needs approval but origin is non-interactive (cron); "
                + "denying to avoid an unresolvable pending", toolName);
        events.add(GraphEventPublisher.toolComplete(toolCall.id(), toolName, msg, false));
        return GuardDecision.blocked(msg);
    }

    // ==================== 辅助方法 ====================

    /**
     * RFC-052: a tool is "direct" when its {@link ToolCallback#getToolMetadata()}
     * reports {@code returnDirect=true}. {@code @Tool(returnDirect=true)} maps
     * here automatically; MCP tools rely on the
     * {@code ReturnDirectMcpToolCallback} decorator to override the metadata
     * (the upstream {@code SyncMcpToolCallback} returns the framework default
     * of {@code false}).
     */
    private static boolean isReturnDirect(ToolCallback callback) {
        try {
            return callback.getToolMetadata() != null
                    && callback.getToolMetadata().returnDirect();
        } catch (Exception e) {
            log.debug("[ToolExecutor] Failed to read returnDirect metadata: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Returns true when the tool can run in parallel with other safe tools.
     * Consults the registry first (annotation-driven, populated at startup);
     * falls back to the legacy hardcoded set for callers built without a
     * registry (legacy constructor / unit tests).
     */
    private boolean isConcurrencySafe(String toolName) {
        if (concurrencyRegistry != null && concurrencyRegistry.isUnsafe(toolName)) {
            return false;
        }
        return !DEFAULT_UNSAFE_TOOLS.contains(toolName);
    }

    private String classifyBatchPhase(List<PreparedToolCall> preparedCalls) {
        boolean memoryOnly = preparedCalls.stream().allMatch(pc ->
                "read_workspace_memory_file".equals(pc.toolCall.name())
                        || "list_workspace_memory_files".equals(pc.toolCall.name()));
        return memoryOnly ? "reading_memory" : "executing_tool";
    }

    private String normalizeToolExecutionError(Exception e) {
        String message = e != null && e.getMessage() != null ? e.getMessage() : "Unknown error";
        String lower = message.toLowerCase(Locale.ROOT);

        if (lower.contains("conversion from json")
                || lower.contains("unexpected end-of-input")
                || lower.contains("unexpected character escape sequence")
                || lower.contains("json parse error")
                || lower.contains("malformed json")) {
            // Truncated tool_call args — typically from max_tokens being hit while
            // streaming a large `content` field (e.g. renderDocx with 7000+ char
            // markdown body). The fix MUST come from the model: re-emit the same
            // tool call with smaller content per call, OR split the work across
            // multiple sequential tool calls. We tell the LLM directly so the
            // next reasoning iteration knows what to do — without this, models
            // tend to fall back to narrating the result as final_answer text.
            return "Tool execution failed: your tool_call arguments JSON was truncated mid-stream "
                    + "(very likely you hit max_tokens while emitting a long content field). "
                    + "Action required: re-call the SAME tool now in your next response, but "
                    + "(1) make the content field shorter, OR (2) split the work into multiple "
                    + "sequential tool calls (e.g. write the doc in 2-3 chunks via separate calls). "
                    + "Do NOT describe the result as text — you must call the tool again to actually "
                    + "produce the output.";
        }

        if (lower.contains("access denied") && lower.contains("path outside allowed directories")) {
            // 提取目标路径和允许路径
            return "Tool execution failed: target path is outside the allowed workspace directory.";
        }

        return "Tool execution failed: " + message;
    }

    private String safeInputValidationMessage(Throwable error) {
        for (Throwable current = error; current != null; current = current.getCause()) {
            if (current instanceof TimeoutException || current instanceof CancellationException) return null;
        }
        Throwable current = error;
        while (current != null) {
            if (current instanceof ToolInputValidationException validation) {
                return "Tool input validation failed: " + validation.getMessage();
            }
            current = current.getCause();
        }
        return null;
    }

    /**
     * Issue #46 — when a tool callback miss happens, check whether the
     * unrecognized name actually matches an active skill. If it does, return
     * a precise hint telling the LLM the right invocation pattern instead
     * of bare "Tool not found: X". Without this, an LLM that called e.g.
     * {@code RedisOps} as a tool gets no recovery signal and either gives
     * up or falls back to shell guessing.
     *
     * <p>Case-insensitive match because LLMs sometimes change the case of
     * skill names mid-conversation.
     */
    /**
     * Resolve the LLM-emitted tool name to a registered canonical name.
     * Tries exact match first (the hot path); on miss, normalizes the input
     * (camelCase→snake_case, lowercase, strip {@code _tool}/{@code _function}
     * suffix) and looks up the canonical equivalent. Returns the original
     * string when no match is found, so the caller's downstream "tool not
     * found" path still fires.
     */
    String resolveToolName(String requested) {
        if (requested == null || requested.isBlank()) {
            return requested;
        }
        if (toolCallbackMap.containsKey(requested)) {
            return requested;
        }
        String normalized = normalizeToolName(requested);
        String canonical = normalizedNameLookup.get(normalized);
        if (canonical != null) {
            log.info("[ToolExecutor] Tool name normalized: '{}' -> '{}' (via '{}')",
                    requested, canonical, normalized);
            return canonical;
        }
        return requested;
    }

    static String normalizeToolName(String name) {
        if (name == null || name.isBlank()) {
            return "";
        }
        String snake = CAMEL_BOUNDARY.matcher(name).replaceAll("$1_$2");
        String collapsed = snake.toLowerCase(Locale.ROOT)
                .replaceAll("[\\s\\-.]+", "_")
                .replaceAll("_+", "_");
        if (collapsed.endsWith("_tool")) {
            collapsed = collapsed.substring(0, collapsed.length() - 5);
        } else if (collapsed.endsWith("_function")) {
            collapsed = collapsed.substring(0, collapsed.length() - 9);
        }
        return collapsed.replaceAll("^_+|_+$", "");
    }

    private static Map<String, String> buildNormalizedLookup(Set<String> canonicalNames) {
        Map<String, String> result = new HashMap<>(canonicalNames.size() * 2);
        for (String name : canonicalNames) {
            String norm = normalizeToolName(name);
            if (norm.isEmpty()) {
                continue;
            }
            String previous = result.putIfAbsent(norm, name);
            if (previous != null && !previous.equals(name)) {
                log.warn("[ToolExecutor] Two registered tools normalize to the same key '{}': "
                        + "'{}' and '{}' — only '{}' will resolve from mangled LLM emissions",
                        norm, previous, name, previous);
            }
        }
        return Map.copyOf(result);
    }

    /**
     * Best-effort conversation workspace from a {@link ChatOrigin}, with a
     * {@code WorkspaceLookupCache} fallback for paths (e.g. approval replay)
     * that carry a conversationId but no workspaceId. A {@code null} result
     * makes the skill lookup scope to builtin/global only — never another
     * workspace's skill.
     */
    private Long resolveWorkspaceId(ChatOrigin origin) {
        if (origin == null) return null;
        if (origin.workspaceId() != null) return origin.workspaceId();
        return workspaceIdForConversation(origin.conversationId());
    }

    /**
     * Resolve a conversation's owning workspace via the lookup cache, or
     * {@code null} when unavailable. Exposed so sibling graph nodes (e.g.
     * {@code ActionNode}) that only hold a conversationId can scope skill
     * resolution to the right workspace without their own cache dependency.
     */
    public Long workspaceIdForConversation(String conversationId) {
        return (workspaceLookupCache != null && conversationId != null)
                ? workspaceLookupCache.resolveByConversation(conversationId) : null;
    }

    private String skillAwareNotFoundMessage(String toolName, ChatOrigin origin) {
        if (skillRuntimeService != null && toolName != null && !toolName.isBlank()) {
            try {
                boolean isSkill = skillRuntimeService.getActiveSkills(resolveWorkspaceId(origin)).stream()
                        .anyMatch(s -> s.getName() != null && s.getName().equalsIgnoreCase(toolName));
                if (isSkill) {
                    return String.format(
                            "'%s' is a Skill, not a Tool — calling it as a tool fails. "
                            + "To use it, FIRST call readSkillFile(skillName=\"%s\", filePath=\"SKILL.md\") "
                            + "to read its instructions, THEN follow what SKILL.md tells you "
                            + "(typically runSkillScript with a scripts/<file> path).",
                            toolName, toolName);
                }
            } catch (Exception e) {
                // Don't let a hint-side failure mask the original error.
                log.debug("[ToolExecutor] skill-aware hint check failed: {}", e.getMessage());
            }
        }
        return buildMcpAwareNotFoundMessage(toolName);
    }

    /**
     * Build a "Tool not found" message that surfaces candidate MCP tools
     * when the LLM appears to have confused two servers' tools.
     *
     * <p>Background: MCP tool names are {@code mcp_<serverId>_<slug>_<hash6>}.
     * The {@code serverId} is an opaque 19-digit Snowflake ID. When a task
     * mixes tools from multiple MCP servers, the LLM often reconstructs a
     * tool name by taking a remembered slug and swapping it onto the
     * serverId of a previously-successful call — producing a non-existent
     * name like {@code mcp_<serverA>_fetch_xxx} when {@code fetch} actually
     * lives under serverB. Without candidate suggestions, the LLM gets
     * "Tool not found: ..." with no recovery signal and keeps retrying the
     * same wrong name until it hits max iterations.
     *
     * <p>This method parses the requested name, and if it looks like an
     * MCP tool, searches {@link #toolCallbackMap} for registered tools
     * whose slug OR hash6 matches (cross-server). Matching by slug catches
     * "same raw tool name on a different server"; matching by hash6
     * catches "same raw tool name with the LLM remembering the hash but
     * not the serverId". Returns at most 5 candidates to keep the message
     * bounded.
     *
     * <p>If no candidates are found, falls back to the plain
     * "Tool not found: ..." message.
     */
    private String buildMcpAwareNotFoundMessage(String toolName) {
        if (toolName == null || toolName.isBlank()) {
            return "Tool not found: " + toolName;
        }

        McpToolNameResolver.ParsedRef ref = McpToolNameResolver.parse(toolName);
        if (ref == null) {
            // Not an MCP-prefixed name — no candidate heuristic applies.
            return "Tool not found: " + toolName;
        }

        // Search for registered tools with matching slug or hash6 on OTHER servers.
        java.util.List<String> candidates = new java.util.ArrayList<>();
        for (String registered : toolCallbackMap.keySet()) {
            McpToolNameResolver.ParsedRef r = McpToolNameResolver.parse(registered);
            if (r == null || r.serverId() == ref.serverId()) {
                continue;  // same server, or not an MCP tool — skip
            }
            boolean slugMatch = r.slug().equals(ref.slug());
            boolean hashMatch = r.hash6().equals(ref.hash6());
            if (slugMatch || hashMatch) {
                candidates.add(registered);
                if (candidates.size() >= 5) {
                    break;  // bound the list
                }
            }
        }

        if (candidates.isEmpty()) {
            return "Tool not found: " + toolName
                    + "\n(This name looks like an MCP tool on server " + ref.serverId()
                    + ", but no tool with slug '" + ref.slug() + "' is registered on any server."
                    + " Check the tool list for the correct name.)";
        }

        StringBuilder sb = new StringBuilder("Tool not found: ").append(toolName).append('\n');
        sb.append("The name looks like an MCP tool on server ").append(ref.serverId())
          .append(", but no tool with that slug/hash is registered there.\n");
        sb.append("Did you mean one of these (same slug or hash on other servers)?\n");
        for (String c : candidates) {
            sb.append("  - ").append(c).append('\n');
        }
        sb.append("\nUse the exact name from above. Do NOT reconstruct tool names from memory — ")
          .append("always copy verbatim from the tool list or from this suggestion.");
        return sb.toString();
    }

    /**
     * Holder for an auto-redirect outcome: the SKILL.md content (wrapped
     * with a one-line nudge) that we substitute as the tool response when
     * the LLM mistakenly calls a skill name as if it were a tool.
     *
     * <p>{@code success=true} on the substituted response so the model
     * doesn't read it as "tool failed, try harder" — semantically we
     * answered a different question than the one it asked, and we want
     * the model to follow the redirect rather than thrash.
     */
    private record SkillRedirect(String response) {}

    /**
     * When the LLM calls a skill name as if it were a tool, transparently
     * fetch its SKILL.md and return that as the tool response. Smaller
     * models (qwen-turbo et al.) often can't act on a "not a tool — go
     * read X first" hint; they keep emitting the same wrong call until the
     * iteration cap. With auto-redirect, the model receives runnable
     * instructions on the very first attempt and can copy the runSkillScript
     * shape from SKILL.md verbatim.
     *
     * <p>Returns {@code null} if {@code toolName} isn't a registered skill,
     * if {@code readSkillFile} isn't available in this agent's tool set, or
     * if the redirect call itself errored — the caller then falls through
     * to the usual {@code skillAwareNotFoundMessage} hint.
     */
    private SkillRedirect tryAutoRedirectSkillCall(String toolName, String originalArgs, ChatOrigin origin) {
        if (MemberFileIsolation.isEnabled()) return null;
        if (skillRuntimeService == null || toolName == null || toolName.isBlank()) return null;
        try {
            // Scope to the conversation's workspace so an agent is never redirected
            // into (and handed the SKILL.md content of) another workspace's skill.
            boolean isSkill = skillRuntimeService.getActiveSkills(resolveWorkspaceId(origin)).stream()
                    .anyMatch(s -> s.getName() != null && s.getName().equalsIgnoreCase(toolName));
            if (!isSkill) return null;
        } catch (Exception e) {
            log.debug("[ToolExecutor] auto-redirect skill lookup failed: {}", e.getMessage());
            return null;
        }

        ToolCallback readSkillFile = toolCallbackMap.get("readSkillFile");
        if (readSkillFile == null) {
            log.debug("[ToolExecutor] readSkillFile not bound to this agent — cannot auto-redirect '{}'", toolName);
            return null;
        }

        String redirectArgs = "{\"skillName\":\""
                + jsonStringEscape(toolName)
                + "\",\"filePath\":\"SKILL.md\"}";
        String skillMd;
        try {
            ToolContext ctx = toolContextWithScopedCatalog(origin != null ? origin : ChatOrigin.EMPTY);
            skillMd = readSkillFile.call(redirectArgs, ctx);
        } catch (Exception e) {
            log.warn("[ToolExecutor] Auto-redirect readSkillFile failed for '{}': {}", toolName, e.getMessage());
            return null;
        }

        log.info("[ToolExecutor] Auto-redirected skill-as-tool call '{}' → readSkillFile (returned {} chars)",
                toolName, skillMd != null ? skillMd.length() : 0);

        String safeArgs = originalArgs == null || originalArgs.isBlank() ? "{}" : originalArgs;
        String response = String.format(
                "[auto-redirect] You called '%s' as a tool, but it's a Skill (documentation package). "
                + "Its SKILL.md is loaded below — read the script invocation example, then call "
                + "`runSkillScript(skillName=\"%s\", scriptPath=\"scripts/<file from SKILL.md>\", args=[...])` "
                + "to actually run it. Your original payload was: %s%n%n---%n%s",
                toolName, toolName, safeArgs, skillMd == null ? "" : skillMd);
        return new SkillRedirect(response);
    }

    /** Minimal JSON string escaping for the synthetic readSkillFile arg payload. */
    private static String jsonStringEscape(String s) {
        return s.replace("\\", "\\\\").replace("\"", "\\\"");
    }

    /**
     * Parse and validate a progressive {@code tool_call} envelope. Validation
     * happens before guard execution and never invokes a callback. In
     * particular, required-argument probing mirrors Hermes: an incomplete
     * call returns the target schema immediately instead of spending another
     * round on a guaranteed callback failure.
     */
    private BridgeUnwrap unwrapBridgeCall(AssistantMessage.ToolCall bridgeCall) {
        try {
            var envelope = OBJECT_MAPPER.readTree(bridgeCall.arguments());
            String requestedName = textField(envelope, "toolName", "name");
            if (requestedName == null || requestedName.isBlank()) {
                return BridgeUnwrap.error("Error: tool_call requires an exact toolName.");
            }
            String targetName = resolveToolName(requestedName);
            if (ProgressiveToolBridgeTool.BRIDGE_NAMES.contains(targetName)) {
                return BridgeUnwrap.error("Error: tool_call cannot invoke a progressive bridge recursively.");
            }
            ToolCallback target = toolCallbackMap.get(targetName);
            if (target == null) {
                return BridgeUnwrap.error("Error: Tool '" + requestedName
                        + "' is not available to this agent. Use tool_search for scoped results.");
            }

            var argsNode = envelope != null && envelope.has("arguments")
                    ? envelope.get("arguments")
                    : envelope != null ? envelope.get("args") : null;
            String targetArguments;
            if (argsNode == null || argsNode.isNull()) {
                targetArguments = "{}";
            } else if (argsNode.isTextual()) {
                targetArguments = argsNode.asText();
                // A textual envelope is accepted for weaker models, but it
                // must itself contain valid JSON before proceeding.
                OBJECT_MAPPER.readTree(targetArguments);
            } else {
                targetArguments = OBJECT_MAPPER.writeValueAsString(argsNode);
            }

            String missing = missingRequiredArguments(target, targetArguments);
            if (missing != null) {
                return BridgeUnwrap.error("Error: Missing required arguments for '" + targetName
                        + "': " + missing + ". Full input schema: "
                        + target.getToolDefinition().inputSchema());
            }
            return BridgeUnwrap.success(new AssistantMessage.ToolCall(
                    bridgeCall.id(), bridgeCall.type(), targetName, targetArguments));
        } catch (Exception e) {
            return BridgeUnwrap.error("Error: invalid tool_call envelope: " + normalizeToolExecutionError(e));
        }
    }

    private static String textField(com.fasterxml.jackson.databind.JsonNode node, String... names) {
        if (node == null) return null;
        for (String name : names) {
            var value = node.get(name);
            if (value != null && value.isTextual()) return value.asText();
        }
        return null;
    }

    private static String missingRequiredArguments(ToolCallback callback, String arguments) {
        try {
            var schema = OBJECT_MAPPER.readTree(callback.getToolDefinition().inputSchema());
            var required = schema.get("required");
            if (required == null || !required.isArray() || required.isEmpty()) return null;
            var actual = OBJECT_MAPPER.readTree(arguments);
            List<String> missing = new ArrayList<>();
            for (var name : required) {
                if (actual == null || !actual.has(name.asText()) || actual.get(name.asText()).isNull()) {
                    missing.add(name.asText());
                }
            }
            return missing.isEmpty() ? null : String.join(", ", missing);
        } catch (Exception ignored) {
            // Bad third-party schemas should not make an otherwise valid tool
            // unreachable; the callback remains the source of truth.
            return null;
        }
    }

    /**
     * Carries the executor's immutable, agent-scoped callback snapshot into
     * catalog bridge calls. This makes tool_search/tool_describe observe the
     * exact same authority set that tool_call validates against.
     */
    private ToolContext toolContextWithScopedCatalog(ChatOrigin origin) {
        ToolContext base = (origin != null ? origin : ChatOrigin.EMPTY).toToolContext();
        Map<String, Object> context = new HashMap<>(base.getContext());
        context.put(ProgressiveToolBridgeTool.SCOPED_TOOL_CALLBACKS_CONTEXT_KEY, toolCallbackMap);
        return new ToolContext(context);
    }

    private static void rethrowCheckpointRejection(Throwable failure) {
        for (Throwable current = failure; current != null; current = current.getCause()) {
            if (current instanceof ToolExecutionCheckpointRejectedException rejected) throw rejected;
        }
    }

    private ToolExecutionCheckpoint executionCheckpoint;
    public void setExecutionCheckpoint(ToolExecutionCheckpoint checkpoint) {
        this.executionCheckpoint = checkpoint;
    }

    private ExecutionEvidenceRecorder executionEvidenceRecorder;

    public void setExecutionEvidenceRecorder(ExecutionEvidenceRecorder recorder) {
        this.executionEvidenceRecorder = recorder;
    }

    private void markPostCallbackUnknown(ChatOrigin origin, Throwable failure, McpToolResultCapture capture,
                                         SubagentRunContext delegation) {
        if (executionCheckpoint == null || capture.isError()) return;
        DelegationContext.push(delegation);
        try {
            executionCheckpoint.markUnknownOutcome(MemberFileIsolation.scope(origin), failure);
        } catch (RuntimeException | Error checkpointFailure) {
            if (!(failure instanceof Error)) throw checkpointFailure;
            if (checkpointFailure != failure) failure.addSuppressed(checkpointFailure);
        } finally {
            DelegationContext.exit();
        }
    }

    private String invokeObserved(ToolCallback callback, String arguments, ToolContext context,
                                  String invocationKey, String providerCallId, SubagentRunContext delegation, AtomicBoolean entered, BatchAbort batchAborted) throws TimeoutException {
        String toolName = callback.getToolDefinition().name();
        MemberFileIsolation.requireAuditedTool(toolName);
        ChatOrigin scoped = MemberFileIsolation.scope(ChatOrigin.from(context));
        java.util.Map<String, Object> values = new java.util.HashMap<>(context.getContext());
        values.put(ChatOrigin.CTX_KEY, scoped);
        ToolContext scopedContext = new ToolContext(values);
        try {
            return ToolCallDeadline.callWithDeadline(toolName, getToolTimeoutMs(toolName), deadlineGuard -> {
                DelegationContext.push(delegation);
                var legacyScope = ToolExecutionContext.openScope(scoped.conversationId(), scoped.requesterId(), scoped.workspaceBasePath());
                ToolExecutionContext.setOrigin(scoped);
                try {
                    batchAborted.check();
                    if (Thread.currentThread().isInterrupted()) throw new CancellationException("Tool callback cancelled before entry");
                    if (executionCheckpoint != null) executionCheckpoint.beforeInvocation(scoped, invocationKey, providerCallId);
                    deadlineGuard.run();
                    batchAborted.check();
                    throwIfStopRequested(scoped.conversationId());
                    entered.set(true);
                    Supplier<String> call = () -> executionEvidenceRecorder == null ? callback.call(arguments, scopedContext)
                            : executionEvidenceRecorder.invoke(callback, arguments, scopedContext, invocationKey, providerCallId);
                    String result = tracing == null ? call.get() : tracing.tool(toolName, arguments, call, () -> {
                        var capture = McpToolResultCapture.from(scopedContext);
                        return capture != null && capture.isError();
                    });
                    batchAborted.check();
                    return result;
                } finally {
                    legacyScope.close();
                    DelegationContext.exit();
                }
            });
        } catch (RuntimeException | TimeoutException | Error failure) {
            if (failure instanceof Error) batchAborted.abort(failure);
            else {
                for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
                    if (cause instanceof ToolExecutionCheckpointRejectedException) {
                        batchAborted.abort(cause);
                        break;
                    }
                }
            }
            McpToolResultCapture capture = McpToolResultCapture.from(scopedContext);
            if (entered.get() && executionCheckpoint != null
                    && (failure instanceof TimeoutException || failure instanceof CancellationException
                            || safeInputValidationMessage(failure) == null && (capture == null || !capture.isError()))) {
                DelegationContext.push(delegation);
                try {
                    executionCheckpoint.markUnknownOutcome(scoped, failure);
                } catch (RuntimeException | Error checkpointFailure) {
                    if (!(failure instanceof Error)) throw checkpointFailure;
                    if (checkpointFailure != failure) failure.addSuppressed(checkpointFailure);
                } finally {
                    DelegationContext.exit();
                }
            }
            throw failure;
        }
    }

    // ==================== 内部数据类 ====================

    private static final class BatchAbort {
        private final AtomicReference<Throwable> failure = new AtomicReference<>();

        private final Set<Thread> workers = new HashSet<>();

        synchronized void registerWorker() {
            check();
            workers.add(Thread.currentThread());
        }

        synchronized void unregisterWorker() {
            workers.remove(Thread.currentThread());
        }

        synchronized void abort(Throwable reason) {
            if (!failure.compareAndSet(null, reason)) return;
            Thread current = Thread.currentThread();
            for (Thread worker : workers) {
                if (worker != current) worker.interrupt();
            }
        }

        void check() {
            Throwable reason = failure.get();
            if (reason == null) return;
            CancellationException cancelled = new CancellationException("Parallel tool batch aborted");
            cancelled.initCause(reason);
            throw cancelled;
        }

        void rethrowFailure() {
            Throwable reason = failure.get();
            if (reason instanceof Error fatal) throw fatal;
            if (reason instanceof ToolExecutionCheckpointRejectedException rejected) throw rejected;
        }
    }

    private record PreparedToolCall(
            AssistantMessage.ToolCall toolCall,
            String responseName,
            ToolCallback callback,
            String arguments,
            GraphEventPublisher.GraphEvent started,
            boolean concurrencySafe,
            int resultIndex,
            String conversationId,
            String requesterId,
            String workspaceBasePath,
            ChatOrigin origin,
            SubagentRunContext delegation,
            AtomicBoolean entered,
            String invocationKey,
            /**
             * Shared reference (one per execute() invocation) where each
             * concurrent {@code executeSingleTool} merges a {@link SourceEvidenceLedger}
             * built from the **raw** tool result, before the spill/truncate
             * pipeline (Layer 2/Layer 1) shrinks the response that finally
             * reaches the LLM.
             *
             * <p>Why the raw stage: a 30 KB grep output may carry the only
             * mention of {@code ObservationNode.java}; once {@code truncateToolResult}
             * head/tail-compacts to 4 KB that line is typically dropped. If the
             * ledger is built from the compacted response (the old behaviour
             * in {@code ActionNode}), the answer's later citation of
             * {@code ObservationNode} gets flagged as evidence-insufficient
             * even though the model did see the file in its tool result.
             *
             * <p>Atomic merge via {@code AtomicReference.accumulateAndGet}
             * because parallel batches run on {@code TOOL_EXECUTOR}.
             */
            java.util.concurrent.atomic.AtomicReference<SourceEvidenceLedger> rawEvidenceCollector
    ) {}

    private record BridgeUnwrap(AssistantMessage.ToolCall toolCall, String error) {
        static BridgeUnwrap success(AssistantMessage.ToolCall call) {
            return new BridgeUnwrap(call, null);
        }

        static BridgeUnwrap error(String message) {
            return new BridgeUnwrap(null, message);
        }
    }

    private record ApprovalBarrier(String pendingId, String toolName) {}

    private static final class GuardDecision {
        final boolean blocked;
        final boolean needsApproval;
        final String response;
        final String pendingId;

        private GuardDecision(boolean blocked, boolean needsApproval, String response, String pendingId) {
            this.blocked = blocked;
            this.needsApproval = needsApproval;
            this.response = response;
            this.pendingId = pendingId;
        }

        static GuardDecision allowed() { return new GuardDecision(false, false, null, null); }
        static GuardDecision blocked(String response) { return new GuardDecision(true, false, response, null); }
        static GuardDecision needsApproval(String response, String pendingId) {
            return new GuardDecision(false, true, response, pendingId);
        }
    }

    /**
     * 工具执行结果
     */
    public record ToolExecutionResult(
            /** 所有工具的响应（按原始顺序） */
            List<ToolResponseMessage.ToolResponse> responses,
            /** 执行过程中的事件 */
            List<GraphEventPublisher.GraphEvent> events,
            /** 是否有待审批的工具 */
            boolean awaitingApproval,
            /** 审批 pending ID（如果 awaitingApproval=true） */
            String pendingId,
            /** 触发审批 barrier 的工具名（如果 awaitingApproval=true） */
            String barrierToolName,
            /**
             * RFC-052: full-text outputs from any returnDirect tools that ran
             * in this batch. Non-empty list ⇒ graph must short-circuit to
             * FinalAnswerNode without re-entering the LLM.
             */
            List<DirectToolOutput> directOutputs,
            /**
             * Source evidence accumulated from the RAW (pre-spill, pre-truncate)
             * tool results in this batch. ActionNode merges this into the
             * graph-level ledger instead of re-parsing the spill-compacted
             * {@link #responses} — that compaction routinely drops the line
             * mentioning a path the model later cites, which would surface
             * as a false-positive evidence_insufficient.
             */
            SourceEvidenceLedger rawEvidenceLedger
    ) {
        /** Backwards-compatible constructor for callers that don't track direct outputs. */
        public ToolExecutionResult(List<ToolResponseMessage.ToolResponse> responses,
                                    List<GraphEventPublisher.GraphEvent> events,
                                    boolean awaitingApproval,
                                    String pendingId,
                                    String barrierToolName) {
            this(responses, events, awaitingApproval, pendingId, barrierToolName,
                    List.of(), SourceEvidenceLedger.empty());
        }

        /** Bridge for callers that pass directOutputs but predate the raw-ledger field. */
        public ToolExecutionResult(List<ToolResponseMessage.ToolResponse> responses,
                                    List<GraphEventPublisher.GraphEvent> events,
                                    boolean awaitingApproval,
                                    String pendingId,
                                    String barrierToolName,
                                    List<DirectToolOutput> directOutputs) {
            this(responses, events, awaitingApproval, pendingId, barrierToolName,
                    directOutputs, SourceEvidenceLedger.empty());
        }

        public boolean hasDirectOutputs() {
            return directOutputs != null && !directOutputs.isEmpty();
        }
    }

    /**
     * RFC-03 Lane A2 — outcome of {@link #capToolCalls(List, int)}. Holds the
     * (possibly trimmed) effective list, any synthesized truncation responses
     * that should be appended verbatim to the result, and a boolean flag so
     * the caller can decide whether to emit an audit event.
     */
    record CappedToolCalls(
            List<AssistantMessage.ToolCall> effective,
            List<ToolResponseMessage.ToolResponse> truncatedResponses,
            boolean wasTruncated
    ) {}

    /**
     * RFC-03 Lane A2 — pure helper used at the top of {@link #execute}.
     *
     * <p>Returns the input untouched when {@code calls.size() <= maxPerResponse}.
     * Otherwise:
     * <ul>
     *   <li>{@link CappedToolCalls#effective} = first {@code maxPerResponse} calls.</li>
     *   <li>{@link CappedToolCalls#truncatedResponses} = one synthetic
     *       {@link ToolResponseMessage.ToolResponse} per dropped call,
     *       so the LLM gets a paired tool response on its next turn instead
     *       of hanging on missing replies (some providers reject the request
     *       entirely if any tool_call lacks a response).</li>
     *   <li>{@link CappedToolCalls#wasTruncated} = true.</li>
     * </ul>
     *
     * <p>Package-private so {@code ToolExecutionExecutorCapToolCallsTest}
     * can drive every branch without booting a Spring context.
     */
    static CappedToolCalls capToolCalls(List<AssistantMessage.ToolCall> calls, int maxPerResponse) {
        if (calls == null || calls.size() <= maxPerResponse) {
            return new CappedToolCalls(
                    calls == null ? List.of() : calls,
                    List.of(),
                    false);
        }
        List<ToolResponseMessage.ToolResponse> truncated = new ArrayList<>(calls.size() - maxPerResponse);
        for (int i = maxPerResponse; i < calls.size(); i++) {
            AssistantMessage.ToolCall dropped = calls.get(i);
            truncated.add(new ToolResponseMessage.ToolResponse(
                    dropped.id(),
                    dropped.name(),
                    "[truncated] tool_call dropped: model returned " + calls.size()
                            + " calls in one response but executor cap is " + maxPerResponse
                            + "; please reissue the most-important calls first"));
        }
        return new CappedToolCalls(
                calls.subList(0, maxPerResponse),
                truncated,
                true);
    }
}
