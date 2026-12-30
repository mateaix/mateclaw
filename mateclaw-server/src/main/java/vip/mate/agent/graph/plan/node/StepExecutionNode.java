package vip.mate.agent.graph.plan.node;

import vip.mate.agent.runtime.state.RunState;
import vip.mate.agent.runtime.state.NodeAction;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.ai.chat.messages.AssistantMessage;
import org.springframework.ai.chat.messages.Message;
import org.springframework.ai.chat.messages.SystemMessage;
import org.springframework.ai.chat.messages.ToolResponseMessage;
import org.springframework.ai.chat.messages.UserMessage;
import org.springframework.ai.chat.model.ChatModel;
import org.springframework.ai.chat.prompt.ChatOptions;
import org.springframework.ai.chat.prompt.Prompt;
import org.springframework.ai.content.Media;
import org.springframework.util.StringUtils;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import vip.mate.agent.AgentToolSet;
import vip.mate.agent.GraphEventPublisher;
import vip.mate.agent.graph.NodeStreamingChatHelper;
import vip.mate.agent.graph.ModelToolOptions;
import vip.mate.agent.graph.node.ActionNode;
import vip.mate.agent.graph.plan.state.PlanStateAccessor;
import vip.mate.agent.graph.plan.state.PlanStateKeys;
import vip.mate.agent.graph.state.DirectToolOutput;
import vip.mate.agent.graph.state.MateClawStateKeys;
import vip.mate.agent.context.ConversationWindowManager;
import vip.mate.agent.context.RuntimeContextInjector;
import vip.mate.agent.graph.executor.ToolExecutionExecutor;
import vip.mate.channel.web.ChatStreamTracker;
import vip.mate.planning.service.PlanningService;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.skill.runtime.SkillCatalogRenderer;
import vip.mate.tool.builtin.DelegateAgentTool;
import vip.mate.tool.builtin.DelegateAgentTool.ChildResult;
import vip.mate.tool.builtin.DelegationContext;
import vip.mate.tool.builtin.ToolExecutionContext;

import vip.mate.agent.runtime.agentscope.NativePolicyDriver;
import vip.mate.agent.runtime.agentscope.GuardedToolBatchResult;
import vip.mate.agent.runtime.agentscope.ToolBatchResultAdapter;
import vip.mate.agent.runtime.agentscope.SpringToolSchemaAdapter;
import vip.mate.agent.runtime.state.RuntimeExecutionScope;
import io.agentscope.core.model.ToolSchema;
import java.util.LinkedHashMap;
import static vip.mate.agent.graph.state.MateClawStateKeys.*;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Executes one plan step through native AgentScope ReAct orchestration.
 * Private step history, usage, progress and approval state belong to one invocation.
 * A step permits at most 100 completed tool batch rounds; the outer plan owns
 * delegation, result persistence, summary and bounded replanning.
 */
public class StepExecutionNode implements NodeAction {
    private static final Logger log = LoggerFactory.getLogger(StepExecutionNode.class);

    private final ChatModel chatModel;
    private final AgentToolSet toolSet;
    private final ToolExecutionExecutor executor;
    private final PlanningService planningService;
    private final ChatStreamTracker streamTracker;
    private final ConversationWindowManager conversationWindowManager;
    private final String reasoningEffort;
    private final NodeStreamingChatHelper streamingHelper;
    private final long stepWallClockTimeoutMs;
    /**
     * Renders the {@code ## Skills} catalog at runtime. Null in legacy / test
     * constructors — when null, no catalog segment is appended (the Plan path's
     * pre-disclosure behavior of baking it into the system prompt is gone).
     */
    private final SkillCatalogRenderer skillCatalogRenderer;

    /**
     * Optional per-step delegation executor. Set after construction (this node is
     * built by AgentGraphBuilder, not Spring) so a plan step assigned to a
     * specialist agent runs on that agent. Null disables per-step delegation.
     */
    private DelegateAgentTool delegateAgentTool;
    private vip.mate.goal.service.GoalDecisionAdapter goalDecisionAdapter;
    public void setGoalDecisionAdapter(vip.mate.goal.service.GoalDecisionAdapter adapter) {
        this.goalDecisionAdapter = adapter;
    }


    public void setDelegateAgentTool(DelegateAgentTool delegateAgentTool) {
        this.delegateAgentTool = delegateAgentTool;
    }

    private vip.mate.i18n.I18nService i18nService;

    public void setI18nService(vip.mate.i18n.I18nService i18nService) {
        this.i18nService = i18nService;
    }

    /**
     * Finite model/tool-round ceiling for each plan step. This is independent
     * of the ReAct agent's max_iterations; one round can execute several tools.
     */
    private static final int MAX_TOOL_CALLS_PER_STEP = 100;

    /**
     * Wall-clock budget per step, complementing {@link #MAX_TOOL_CALLS_PER_STEP}.
     * The call-count cap doesn't help when a single LLM stream stalls or a
     * concurrency-unsafe tool runs synchronously without a per-tool deadline
     * (the parallel batch path enforces {@code ToolTimeoutProperties}, but the
     * single-unsafe path in {@code ToolExecutionExecutor#executeSingleTool}
     * currently does not). 10 minutes is generous for legitimate long steps
     * (large file edits, multi-page browser flows) while still cutting off the
     * pathological cases where the agent appears frozen to the user.
     */
    private static final long STEP_WALL_CLOCK_TIMEOUT_MS = 10 * 60 * 1000L;

    /**
     * Max re-plans per graph run. When a step throws, the executor re-plans the
     * remaining work around the failure instead of aborting the whole plan — a
     * single transient tool error or one badly-scoped step no longer kills the
     * task. Bounded so a step that fails every attempt can't re-plan forever;
     * once exhausted the plan aborts as before. Kept small (the recursion
     * ceiling already accommodates it) — raise with care.
     */
    private static final int MAX_REPLANS_PER_RUN = 1;
    private static final ObjectMapper MAPPER = new ObjectMapper();

    public StepExecutionNode(ChatModel chatModel, AgentToolSet toolSet,
                             ToolExecutionExecutor executor,
                             PlanningService planningService,
                             ChatStreamTracker streamTracker,
                             String reasoningEffort, NodeStreamingChatHelper streamingHelper,
                             ConversationWindowManager conversationWindowManager) {
        this(chatModel, toolSet, executor, planningService, streamTracker,
                reasoningEffort, streamingHelper, conversationWindowManager,
                null, STEP_WALL_CLOCK_TIMEOUT_MS);
    }

    /** Production constructor with the runtime skill-catalog renderer. */
    public StepExecutionNode(ChatModel chatModel, AgentToolSet toolSet,
                             ToolExecutionExecutor executor,
                             PlanningService planningService,
                             ChatStreamTracker streamTracker,
                             String reasoningEffort, NodeStreamingChatHelper streamingHelper,
                             ConversationWindowManager conversationWindowManager,
                             SkillCatalogRenderer skillCatalogRenderer) {
        this(chatModel, toolSet, executor, planningService, streamTracker,
                reasoningEffort, streamingHelper, conversationWindowManager,
                skillCatalogRenderer, STEP_WALL_CLOCK_TIMEOUT_MS);
    }

    /** Test-friendly overload — production callers use the default timeout. */
    StepExecutionNode(ChatModel chatModel, AgentToolSet toolSet,
                      ToolExecutionExecutor executor,
                      PlanningService planningService,
                      ChatStreamTracker streamTracker,
                      String reasoningEffort, NodeStreamingChatHelper streamingHelper,
                      ConversationWindowManager conversationWindowManager,
                      long stepWallClockTimeoutMs) {
        this(chatModel, toolSet, executor, planningService, streamTracker,
                reasoningEffort, streamingHelper, conversationWindowManager,
                null, stepWallClockTimeoutMs);
    }

    StepExecutionNode(ChatModel chatModel, AgentToolSet toolSet,
                      ToolExecutionExecutor executor,
                      PlanningService planningService,
                      ChatStreamTracker streamTracker,
                      String reasoningEffort, NodeStreamingChatHelper streamingHelper,
                      ConversationWindowManager conversationWindowManager,
                      SkillCatalogRenderer skillCatalogRenderer,
                      long stepWallClockTimeoutMs) {
        this.chatModel = chatModel;
        this.toolSet = toolSet;
        this.executor = executor;
        this.planningService = planningService;
        this.streamTracker = streamTracker;
        this.conversationWindowManager = conversationWindowManager;
        this.reasoningEffort = reasoningEffort;
        this.streamingHelper = streamingHelper;
        this.skillCatalogRenderer = skillCatalogRenderer;
        this.stepWallClockTimeoutMs = stepWallClockTimeoutMs;
    }

    @Override
    @SuppressWarnings("unchecked")
    public Map<String, Object> apply(RunState state) throws Exception {
        PlanStateAccessor accessor = new PlanStateAccessor(state);
        int stepIndex = accessor.currentStepIndex();
        List<String> steps = accessor.planSteps();
        Long planId = accessor.planId();
        String systemPrompt = accessor.systemPrompt();

        String conversationId = state.value(MateClawStateKeys.CONVERSATION_ID, "");
        String agentId = state.value(MateClawStateKeys.AGENT_ID, "");
        String workspaceBasePath = state.value(MateClawStateKeys.WORKSPACE_BASE_PATH, "");
        // RFC-063r §2.5: read parent ChatOrigin from graph state so tools in
        // this step (and any DelegateAgentTool sub-graphs) inherit channel /
        // workspace / requester context.
        vip.mate.agent.context.ChatOrigin chatOrigin =
                state.<vip.mate.agent.context.ChatOrigin>value(MateClawStateKeys.CHAT_ORIGIN)
                        .orElse(vip.mate.agent.context.ChatOrigin.EMPTY);
        String runtimeModelName = state.value(MateClawStateKeys.RUNTIME_MODEL_NAME, "");
        String runtimeProviderId = state.value(MateClawStateKeys.RUNTIME_PROVIDER_ID, "");
        Set<String> loadedSkills = new LinkedHashSet<>(accessor.loadedSkills());

        if (stepIndex >= steps.size()) {
            log.warn("[StepExecution] stepIndex {} >= steps.size() {}, skipping", stepIndex, steps.size());
            return PlanStateAccessor.output()
                    .currentStepResult("步骤索引越界")
                    .completedResults(formatStepResult(stepIndex, "步骤索引越界"))
                    .currentStepIndex(stepIndex + 1)
                    .loadedSkills(Set.copyOf(loadedSkills))
                    .build();
        }

        String step = steps.get(stepIndex);
        log.info("[StepExecution] Executing step {}/{}: {}", stepIndex + 1, steps.size(), step);

        List<GraphEventPublisher.GraphEvent> events = new ArrayList<>();
        // Iteration boundary for the plan-execute loop: each step is one
        // iteration that may itself fan out to multiple LLM calls. Reason is
        // "plan_step" so consumers can distinguish it from ReAct's
        // "react_step" / "first_turn" markers when both stream into the
        // same SSE feed.
        boolean iterationEventsOn = streamTracker == null || streamTracker.isIterationEventsEnabled();

        // Per-step delegation: when this step is assigned to a different
        // specialist agent, run it on that agent (as an isolated child) and use
        // its reply as the step result, instead of executing locally with the
        // parent agent's tools. assignedAgentId comes from the DB so it survives
        // replay / approval-resume.
        Long assignedAgentId = planningService.getStepAssignedAgent(planId, stepIndex);
        if (delegateAgentTool != null && assignedAgentId != null
                && !assignedAgentId.equals(parseLongOrNull(agentId))) {
            return executeDelegatedStep(accessor, stepIndex, step, planId, assignedAgentId,
                    conversationId, chatOrigin, events, iterationEventsOn);
        }

        if (iterationEventsOn) {
            events.add(GraphEventPublisher.iterationStart(stepIndex, "plan_step", "parent", null));
        }
        events.add(GraphEventPublisher.stepStarted(stepIndex, step));
        events.add(GraphEventPublisher.phase("executing", Map.of("stepIndex", stepIndex, "stepTitle", step)));

        planningService.updateSubPlanStatus(planId, stepIndex, "running");

        // 构建消息列表
        List<Message> messages = buildStepMessages(accessor, step, systemPrompt, workspaceBasePath,
                runtimeModelName, runtimeProviderId);

        // 显式工具执行循环
        String finalResult = null;
        String stepThinking = "";
        int toolCallCount = 0;
        boolean approvalTriggered = false;
        String approvalToolName = null;
        int stepPromptTokens = 0;
        int stepCompletionTokens = 0;
        int stepCacheReadTokens = 0;
        int stepCacheWriteTokens = 0;
        int stepReasoningTokens = 0;

        // RFC-052: any returnDirect tool that fires inside this step must
        // short-circuit the entire plan (not just this step). We accumulate
        // outputs across the inner loop and break out as soon as one appears.
        List<DirectToolOutput> stepDirectOutputs = new ArrayList<>();

        // Wall-clock budget guards against a single hung LLM stream or
        // synchronous unsafe-tool call (the per-tool timeout is enforced only
        // in the parallel batch path of ToolExecutionExecutor). Checked at the
        // top of each iteration so we never issue another LLM call after the
        // budget is gone.
        long stepStartedAtMs = System.currentTimeMillis();
        boolean wallClockExceeded = false;

        // Signature-based progress detector: nudges the model to change strategy
        // when a round stalls (repeated failures / identical results), and flags
        // the step as stuck past a hard threshold so we re-plan instead of
        // burning the whole tool-call budget and advancing with junk.
        StepProgressTracker progressTracker = new StepProgressTracker();
        boolean preApprovedConsumed = false;
        boolean payloadRejected = false;

        try {
            StepSession session = new StepSession(state, messages, events, stepDirectOutputs, loadedSkills,
                    stepIndex, conversationId, agentId, workspaceBasePath, chatOrigin, stepStartedAtMs, progressTracker);
            try {
                session.run();
            } finally {
                payloadRejected = session.result != null && session.result.isPayloadTooLarge();
                preApprovedConsumed = session.preApprovedConsumed;
                finalResult = session.finalResult;
                stepThinking = session.stepThinking;
                toolCallCount = session.toolCallCount;
                approvalTriggered = session.approvalTriggered;
                approvalToolName = session.approvalToolName;
                wallClockExceeded = session.wallClockExceeded;
                stepPromptTokens = session.stepPromptTokens;
                stepCompletionTokens = session.stepCompletionTokens;
                stepCacheReadTokens = session.stepCacheReadTokens;
                stepCacheWriteTokens = session.stepCacheWriteTokens;
                stepReasoningTokens = session.stepReasoningTokens;
            }

            // 处理审批暂停
            if (approvalTriggered) {
                planningService.updateSubPlanStatus(planId, stepIndex, "awaiting_approval");
                String awaitingResult = "[APPROVAL_PENDING] " + approvalToolName + " awaiting user decision";
                return PlanStateAccessor.output()
                    .put(PRE_APPROVED_TOOL_CALL, preApprovedConsumed ? "" : state.value(PRE_APPROVED_TOOL_CALL, ""))
                        .currentStepResult(awaitingResult)
                        .currentStepIndex(stepIndex)  // 不递增！下次重放从同一步开始
                        .currentPhase("awaiting_approval")
                        .contentStreamed(true)
                        .thinkingStreamed(!stepThinking.isEmpty())
                        .loadedSkills(Set.copyOf(loadedSkills))
                        .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                                stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                        .events(events)
                        .build();
            }

            // RFC-052: direct tool short-circuit at the plan level. Treat the
            // assembled direct text as the final summary and abort the plan;
            // the dispatcher routes plan_aborted to END so no further LLM call
            // is made. Persisting RETURN_DIRECT_TRIGGERED + DIRECT_TOOL_OUTPUTS
            // lets the SSE accumulator pick up directToolNames metadata so
            // history scrub (BaseAgent.isDirectToolMessage) kicks in next turn.
            //
            // Plan status is "completed" (not "failed"): the user got their
            // answer correctly, the plan just terminated earlier than the
            // model's planning stage anticipated. Marking as failed would skew
            // operational dashboards and confuse plan-history readers.
            if (!stepDirectOutputs.isEmpty()) {
                String assembled = assembleDirectAnswerText(stepDirectOutputs);
                planningService.updateSubPlanResult(planId, stepIndex, assembled);
                planningService.completePlan(planId,
                        "Plan completed via returnDirect tool: " +
                        stepDirectOutputs.get(0).toolName());
                events.add(GraphEventPublisher.stepCompleted(stepIndex, assembled));
                if (iterationEventsOn) {
                    events.add(GraphEventPublisher.iterationEnd(stepIndex, "parent", null,
                            assembled != null ? assembled.length() : 0, 0));
                }
                return PlanStateAccessor.output()
                    .put(PRE_APPROVED_TOOL_CALL, preApprovedConsumed ? "" : state.value(PRE_APPROVED_TOOL_CALL, ""))
                        .currentStepResult(assembled)
                        .currentStepIndex(steps.size())  // 越界 → dispatcher 收束
                        .currentPhase("plan_aborted")
                        .finalSummary(assembled)
                        .contentStreamed(false)  // 由 StateGraphPlanExecuteAgent 经 finalSummary 推送
                        .put(MateClawStateKeys.RETURN_DIRECT_TRIGGERED, true)
                        .put(MateClawStateKeys.DIRECT_TOOL_OUTPUTS, List.copyOf(stepDirectOutputs))
                        .loadedSkills(Set.copyOf(loadedSkills))
                        .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                                stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                        .events(events)
                        .build();
            }

            if (payloadRejected) {
                String diagnosis = vip.mate.agent.graph.PayloadReduction.INCOMPLETE;
                planningService.updateSubPlanFailure(planId, stepIndex, diagnosis);
                planningService.markPlanFailed(planId, diagnosis);
                events.add(GraphEventPublisher.finishReason("incomplete"));
                return PlanStateAccessor.output().currentStepResult(diagnosis)
                        .put(MateClawStateKeys.FINISH_REASON, "incomplete")
                        .currentPhase("plan_aborted").finalSummary(diagnosis).contentStreamed(false)
                        .loadedSkills(Set.copyOf(loadedSkills))
                        .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                                stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                        .events(events).build();
            }

            // Step-failure recovery WITHOUT an exception: the inner loop ended
            // with no usable result — stalled (repeated failures / identical
            // results, flagged by the progress tracker), hit the wall-clock or
            // tool-call ceiling, or returned an empty answer. Re-plan the
            // remaining work around it instead of advancing dependent steps with
            // junk. Shares PLAN_REPLAN_COUNT with the exception path; once the
            // budget is spent the step must fail closed; dependent steps cannot
            // consume an unfinished step as if it were a successful result.
            boolean noUsableResult = progressTracker.isStuck()
                    || finalResult == null || finalResult.isBlank();
            int noProgressReplanCount = accessor.replanCount();
            String noResultReason = progressTracker.isStuck()
                    ? "本步骤陷入停滞（" + progressTracker.haltReason() + "），未取得有效结果"
                    : wallClockExceeded
                        ? "本步骤超过最大耗时限制，未取得有效结果"
                        : finalResult == null
                            ? "本步骤达到工具执行轮次上限（" + MAX_TOOL_CALLS_PER_STEP + "轮），未取得有效结果"
                            : "本步骤未产出有效结果";
            if (noUsableResult && noProgressReplanCount < MAX_REPLANS_PER_RUN) {
                String reason = noResultReason;
                planningService.updateSubPlanFailure(planId, stepIndex, reason);
                planningService.markPlanFailed(planId, "步骤" + (stepIndex + 1) + "：" + reason);
                events.add(GraphEventPublisher.stepCompleted(stepIndex, reason));
                if (iterationEventsOn) {
                    events.add(GraphEventPublisher.iterationEnd(stepIndex, "parent", null, reason.length(), 0));
                }
                events.add(new GraphEventPublisher.GraphEvent("plan_replan", Map.of(
                        "failedStepIndex", stepIndex,
                        "attempt", noProgressReplanCount + 1,
                        "maxReplans", MAX_REPLANS_PER_RUN,
                        "reason", reason), System.currentTimeMillis()));
                log.warn("[StepExecution] Step {} produced no usable result ({}); re-planning (attempt {}/{})",
                        stepIndex + 1, reason, noProgressReplanCount + 1, MAX_REPLANS_PER_RUN);
                return PlanStateAccessor.output()
                    .put(PRE_APPROVED_TOOL_CALL, preApprovedConsumed ? "" : state.value(PRE_APPROVED_TOOL_CALL, ""))
                        .workingContext(buildReplanContext(accessor, stepIndex, reason))
                        .currentPhase("plan_replan")
                        .replanCount(noProgressReplanCount + 1)
                        .planId(null)
                        .planSteps(List.of())
                        .planValid(false)
                        .needsPlanning(true)
                        .currentStepIndex(0)
                        .currentStepTitle("")
                        .currentStepResult("")
                        .contentStreamed(false)
                        .loadedSkills(Set.copyOf(loadedSkills))
                        .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                                stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                        .events(events)
                        .build();
            }

            if (noUsableResult) {
                String diagnosis = "任务尚未完成：" + noResultReason + "；重规划次数已耗尽。";
                planningService.updateSubPlanFailure(planId, stepIndex, diagnosis);
                planningService.markPlanFailed(planId, diagnosis);
                events.add(GraphEventPublisher.stepCompleted(stepIndex, diagnosis));
                events.add(GraphEventPublisher.finishReason("incomplete"));
                if (iterationEventsOn) {
                    events.add(GraphEventPublisher.iterationEnd(stepIndex, "parent", null, diagnosis.length(), 0));
                }
                return PlanStateAccessor.output()
                        .put(PRE_APPROVED_TOOL_CALL, preApprovedConsumed ? "" : state.value(PRE_APPROVED_TOOL_CALL, ""))
                        .currentStepResult(diagnosis).finalSummary(diagnosis)
                        .put(MateClawStateKeys.FINISH_REASON, "incomplete")
                        .currentPhase("plan_aborted").contentStreamed(false)
                        .loadedSkills(Set.copyOf(loadedSkills))
                        .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                                stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                        .events(events).build();
            }

        } catch (Exception e) {
            log.error("[StepExecution] Step {} execution failed: {}", stepIndex, e.getMessage(), e);
            String shortError = summarizeError(e);
            planningService.updateSubPlanFailure(planId, stepIndex, shortError);
            planningService.markPlanFailed(planId, "步骤" + (stepIndex + 1) + " 执行失败：" + shortError);
            events.add(GraphEventPublisher.stepCompleted(stepIndex, shortError));
            if (iterationEventsOn) {
                events.add(GraphEventPublisher.iterationEnd(stepIndex, "parent", null,
                        shortError != null ? shortError.length() : 0, 0));
            }

            // Step-failure recovery: rather than aborting the whole plan on a
            // single failed step, re-plan the remaining work around the failure
            // (up to MAX_REPLANS_PER_RUN). Completed steps are preserved in
            // WORKING_CONTEXT, so the next PlanGeneration pass can skip them and
            // route around (or retry) what broke. The mid-pass plan state is
            // cleared so a fresh plan is derived; PLAN_REPLAN_COUNT bounds the loop.
            int replanCount = accessor.replanCount();
            if (replanCount < MAX_REPLANS_PER_RUN) {
                String replanContext = buildReplanContext(accessor, stepIndex, shortError);
                events.add(new GraphEventPublisher.GraphEvent("plan_replan", Map.of(
                        "failedStepIndex", stepIndex,
                        "attempt", replanCount + 1,
                        "maxReplans", MAX_REPLANS_PER_RUN,
                        "error", shortError == null ? "" : shortError),
                        System.currentTimeMillis()));
                log.warn("[StepExecution] Step {} failed; re-planning remaining work (attempt {}/{})",
                        stepIndex + 1, replanCount + 1, MAX_REPLANS_PER_RUN);
                return PlanStateAccessor.output()
                    .put(PRE_APPROVED_TOOL_CALL, preApprovedConsumed ? "" : state.value(PRE_APPROVED_TOOL_CALL, ""))
                        .workingContext(replanContext)
                        .currentPhase("plan_replan")
                        .replanCount(replanCount + 1)
                        // Wipe mid-pass plan state so PlanGenerationNode re-derives
                        // a fresh plan from goal + (failure-augmented) context.
                        .planId(null)
                        .planSteps(List.of())
                        .planValid(false)
                        .needsPlanning(true)
                        .currentStepIndex(0)
                        .currentStepTitle("")
                        .currentStepResult("")
                        .contentStreamed(false)
                        .loadedSkills(Set.copyOf(loadedSkills))
                        .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                                stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                        .events(events)
                        .build();
            }

            log.warn("[StepExecution] Step {} failed and re-plan budget exhausted ({}); aborting plan",
                    stepIndex + 1, MAX_REPLANS_PER_RUN);
            return PlanStateAccessor.output()
                    .put(PRE_APPROVED_TOOL_CALL, preApprovedConsumed ? "" : state.value(PRE_APPROVED_TOOL_CALL, ""))
                    .currentStepResult(shortError)
                    .currentPhase("plan_aborted")
                    // Terminal failures still need a canonical assistant body.
                    // CURRENT_STEP_RESULT no longer enters mate_message.content;
                    // FINAL_SUMMARY is the single persistence/broadcast channel.
                    .finalSummary(shortError)
                    .contentStreamed(false)
                    .loadedSkills(Set.copyOf(loadedSkills))
                    .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                            stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                    .events(events)
                    .build();
        }

        planningService.updateSubPlanResult(planId, stepIndex, finalResult);
        events.add(GraphEventPublisher.stepCompleted(stepIndex, finalResult));
        if (iterationEventsOn) {
            events.add(GraphEventPublisher.iterationEnd(stepIndex, "parent", null,
                    finalResult != null ? finalResult.length() : 0,
                    stepThinking != null ? stepThinking.length() : 0));
        }

        log.info("[StepExecution] Step {}/{} completed: {}",
                stepIndex + 1, steps.size(),
                finalResult.length() > 100 ? finalResult.substring(0, 100) + "..." : finalResult);

        // RFC-008 P4.2: incremental working-context update.
        // Previous behavior rebuilt the entire context from history + every
        // completed result on every step (O(N) per step). On long plans this
        // re-walks the same conversation history each iteration. Now we take
        // the previous context as-is (which already encodes earlier history
        // and earlier completed steps) and append just the freshly-completed
        // step, then trim from the head if the running total exceeds the cap.
        // For first-step calls where prior context is empty, fall through to
        // the original rebuild path so the conversation history seed is still
        // captured.
        String prevWorkingContext = accessor.workingContext();
        String formattedNewStep = formatStepResult(stepIndex, finalResult);
        String updatedWorkingContext = prevWorkingContext.isEmpty()
                ? rebuildWorkingContext(accessor,
                    appendOne(accessor.completedResults(), formattedNewStep))
                : appendStepIncremental(prevWorkingContext, formattedNewStep);

        return PlanStateAccessor.output()
                    .put(PRE_APPROVED_TOOL_CALL, preApprovedConsumed ? "" : state.value(PRE_APPROVED_TOOL_CALL, ""))
                .currentStepResult(finalResult)
                .completedResults(formatStepResult(stepIndex, finalResult))
                .currentStepIndex(stepIndex + 1)
                .currentStepThinking(stepThinking)
                .workingContext(updatedWorkingContext)
                .currentPhase("step_completed")
                .contentStreamed(true)
                .thinkingStreamed(!stepThinking.isEmpty())
                .loadedSkills(Set.copyOf(loadedSkills))
                .addStepUsage(state, stepPromptTokens, stepCompletionTokens,
                        stepCacheReadTokens, stepCacheWriteTokens, stepReasoningTokens)
                .events(events)
                .build();
    }

    /**
     * Execute a step by delegating it to its assigned specialist agent. The
     * delegated agent runs the step description as a self-contained goal and its
     * reply becomes the step result. Mirrors the success/failure bookkeeping of
     * the local execution path (sub-plan status, completed-results accumulation,
     * incremental working-context update) so the rest of the plan graph is
     * unaffected by where the step ran.
     */
    private Map<String, Object> executeDelegatedStep(
            PlanStateAccessor accessor, int stepIndex, String step, Long planId,
            Long assignedAgentId, String conversationId, ChatOrigin chatOrigin,
            List<GraphEventPublisher.GraphEvent> events, boolean iterationEventsOn) {

        if (iterationEventsOn) {
            events.add(GraphEventPublisher.iterationStart(stepIndex, "plan_step", "parent", null));
        }
        events.add(GraphEventPublisher.stepStarted(stepIndex, step));
        events.add(GraphEventPublisher.phase("executing", Map.of(
                "stepIndex", stepIndex, "stepTitle", step,
                "delegatedAgentId", String.valueOf(assignedAgentId))));
        planningService.updateSubPlanStatus(planId, stepIndex, "running");

        log.info("[StepExecution] Delegating step {} to agent {}", stepIndex + 1, assignedAgentId);

        // Seed the delegation context with the plan's REAL conversation id (from
        // graph state) so the delegated child conversation is parented to it and
        // stays hidden from the user's conversation list. The ChatOrigin in the
        // plan-execute path carries no conversationId, so the delegation can't
        // derive the parent on its own — we provide it here.
        boolean seeded = false;
        if (conversationId != null && !conversationId.isBlank()
                && DelegationContext.parentConversationId() == null
                && ToolExecutionContext.conversationId() == null) {
            DelegationContext.enter(conversationId, Set.of(), conversationId, null, 0);
            seeded = true;
        }
        ChildResult childResult = null;
        String delegateError = null;
        try {
            childResult = delegateAgentTool.delegateByAgentIdStructured(assignedAgentId,
                    DelegatedStepContract.task(step, accessor.completedResults()), chatOrigin);
        } catch (Exception e) {
            log.error("[StepExecution] Delegated step {} threw: {}", stepIndex, e.getMessage(), e);
            delegateError = e.getMessage();
        } finally {
            if (seeded) {
                DelegationContext.exit();
            }
        }

        var contract = DelegatedStepContract.parse(childResult == null ? null : childResult.result());
        boolean ok = childResult != null && childResult.success() && !childResult.isBlank()
                && contract.completed();
        // Do not infer task success from nonempty model prose or language-specific error phrases.
        if (!ok) {
            String reason = delegateError != null || childResult == null || !childResult.success()
                    ? "CHILD_EXECUTION_FAILED" : contract.reason();
            String failure = "委派步骤未通过结果验收（" + reason + "），计划已停止；请检查所需数据或执行证据后重试。";
            planningService.updateSubPlanFailure(planId, stepIndex, failure);
            planningService.markPlanFailed(planId, failure);
            log.warn("[StepExecution] Delegated result rejected: planId={}, step={}, agentId={}, reason={}",
                    planId, stepIndex, assignedAgentId, reason);
            events.add(GraphEventPublisher.stepCompleted(stepIndex, failure));
            if (iterationEventsOn) events.add(GraphEventPublisher.iterationEnd(stepIndex, "parent", null, failure.length(), 0));
            // Stop rather than replay potentially side-effecting work or summarize it as completed.
            return PlanStateAccessor.output().currentStepResult(failure).currentPhase("plan_aborted")
                    .finalSummary(failure).contentStreamed(false).events(events).build();
        }
        String finalResult = contract.text();
        planningService.updateSubPlanResult(planId, stepIndex, finalResult);

        events.add(GraphEventPublisher.stepCompleted(stepIndex, finalResult));
        if (iterationEventsOn) {
            events.add(GraphEventPublisher.iterationEnd(stepIndex, "parent", null, finalResult.length(), 0));
        }

        // Keep the rolling working-context in sync exactly like the local path
        // so later steps see this delegated step's result.
        String prevWorkingContext = accessor.workingContext();
        String summaryResult = finalResult;
        if (goalDecisionAdapter != null && goalDecisionAdapter.enabled()) {
            String name = java.util.Objects.toString(childResult.agentName(), "");
            if (name.length() > 160) name = name.substring(0, 160);
            // Runtime metadata comes from the actual child invocation, not generated prose.
            // Keep bounded evidence so summary/evaluation need not guess who ran this step.
            String identity = MAPPER.valueToTree(Map.of("assignedAgentId", String.valueOf(assignedAgentId),
                    "assignedAgentName", name, "status", "COMPLETED")).toString();
            summaryResult = "[Runtime execution evidence] " + identity + "\n" + finalResult;
        }
        String formattedNewStep = formatStepResult(stepIndex, summaryResult);
        String updatedWorkingContext = prevWorkingContext.isEmpty()
                ? rebuildWorkingContext(accessor, appendOne(accessor.completedResults(), formattedNewStep))
                : appendStepIncremental(prevWorkingContext, formattedNewStep);

        return PlanStateAccessor.output()
                .currentStepResult(finalResult)
                .completedResults(formattedNewStep)
                .currentStepIndex(stepIndex + 1)
                .workingContext(updatedWorkingContext)
                .currentPhase("step_completed")
                .contentStreamed(true)
                .events(events)
                .build();
    }

    /** Parse a string id to Long, or null when blank / non-numeric. */
    private static Long parseLongOrNull(String s) {
        if (s == null || s.isBlank()) {
            return null;
        }
        try {
            return Long.parseLong(s.trim());
        } catch (NumberFormatException e) {
            return null;
        }
    }


    private final class StepSession {
        private final RunState initial;
        private List<Message> messages;
        private final List<GraphEventPublisher.GraphEvent> events;
        private final List<DirectToolOutput> stepDirectOutputs;
        private final Set<String> loadedSkills;
        private final int stepIndex;
        private final String conversationId;
        private final String agentId;
        private final String workspaceBasePath;
        private final ChatOrigin chatOrigin;
        private final long stepStartedAtMs;
        private final StepProgressTracker progressTracker;
        private String preApprovedPayload;
        private boolean preApprovedConsumed;
        private String finalResult;
        private String stepThinking = "";
        private int toolCallCount;
        private boolean approvalTriggered;
        private String approvalToolName;
        private boolean wallClockExceeded;
        private int stepPromptTokens;
        private int stepCompletionTokens;
        private int stepCacheReadTokens;
        private int stepCacheWriteTokens;
        private int stepReasoningTokens;
        private NodeStreamingChatHelper.StreamResult result;
        private List<AssistantMessage.ToolCall> allToolCalls = List.of();
        private List<ToolResponseMessage.ToolResponse> toolResponses = List.of();

        private StepSession(RunState state, List<Message> messages, List<GraphEventPublisher.GraphEvent> events,
                            List<DirectToolOutput> direct, Set<String> skills, int index, String conversation,
                            String agent, String workspace, ChatOrigin origin, long started, StepProgressTracker tracker) {
            initial = state.snapshot(); this.messages = messages; this.events = events;
            stepDirectOutputs = direct; loadedSkills = skills; stepIndex = index;
            conversationId = conversation; agentId = agent; workspaceBasePath = workspace;
            chatOrigin = origin; stepStartedAtMs = started; progressTracker = tracker;
            // Approval replay belongs to this run and is consumed only once.
            preApprovedPayload = state.value(PRE_APPROVED_TOOL_CALL, "");
            initial.replace(MESSAGES, messages);
        }

        private void run() throws Exception {
            var policies = NativePolicyDriver.Policies.singleTask(this::modelRound,
                    state -> allToolCalls.isEmpty() ? FINAL_ANSWER_NODE : ACTION_NODE,
                    this::executeBatch, this::completeBatch,
                    state -> approvalTriggered || !stepDirectOutputs.isEmpty() || progressTracker.isStuck()
                            ? FINAL_ANSWER_NODE : REASONING_NODE,
                    state -> { throw new IllegalStateException("SDK summary is not a plan-step policy"); },
                    state -> Map.of(), state -> Map.of());
            var driver = new NativePolicyDriver(policies, schemas(), MAX_TOOL_CALLS_PER_STEP, RuntimeExecutionScope::open, NativePolicyDriver.ToolNamePolicy.APPLICATION_OWNER);
            // The helper already streams application events. SDK events are orchestration only.
            driver.run(initial).then().block();
        }

        private List<ToolSchema> schemas() {
            return SpringToolSchemaAdapter.convert(toolSet.callbacks());
        }

        private Map<String, Object> modelRound(RunState ignored) throws Exception {
            long elapsedMs = System.currentTimeMillis() - stepStartedAtMs;
            if (elapsedMs > stepWallClockTimeoutMs) {
                wallClockExceeded = true;
                allToolCalls = List.of();
                return Map.of(TOOL_CALLS, List.of());
            }
            ChatOptions options = ModelToolOptions.forModel(chatModel, toolSet.callbacks(), reasoningEffort);
            if (conversationWindowManager != null) {
                messages = conversationWindowManager.pruneOldToolResultsForModelInput(messages, conversationId, workspaceBasePath);
            }
            result = streamingHelper.streamCall(chatModel, new Prompt(messages, options), conversationId,
                    "step_execution[" + stepIndex + "]");
            boolean payloadRecovery = result.isPayloadTooLarge();
            if (payloadRecovery) {
                List<Message> reduced = vip.mate.agent.graph.PayloadReduction.reduce(messages);
                if (reduced != null) {
                    result = streamingHelper.streamCall(chatModel, new Prompt(reduced, options), conversationId,
                            "step_execution_payload_retry[" + stepIndex + "]");
                    messages = reduced;
                }
                if (result.isPayloadTooLarge()) result = vip.mate.agent.graph.PayloadReduction.incomplete(result);
            }
            if (!payloadRecovery && result.isPromptTooLong() && conversationWindowManager != null) {
                List<Message> systemPrompts = messages.stream().filter(SystemMessage.class::isInstance).toList();
                List<Message> history = messages.stream()
                        .filter(message -> !(message instanceof SystemMessage)).toList();
                List<Message> compacted = conversationWindowManager.compactForRetry(history);
                if (compacted != null) {
                    List<Message> retry = new ArrayList<>(systemPrompts);
                    retry.addAll(compacted);
                    result = streamingHelper.streamCall(chatModel, new Prompt(retry, options), conversationId,
                            "step_execution_compact_retry[" + stepIndex + "]");
                }
            }
            if (result.isPayloadTooLarge()) result = vip.mate.agent.graph.PayloadReduction.incomplete(result);
            stepPromptTokens += result.promptTokens(); stepCompletionTokens += result.completionTokens();
            stepCacheReadTokens += result.cacheReadTokens(); stepCacheWriteTokens += result.cacheWriteTokens();
            stepReasoningTokens += result.reasoningTokens();
            if (!result.thinking().isEmpty()) stepThinking = result.thinking();
            messages.add(result.assistantMessage());
            allToolCalls = result.hasToolCalls() ? List.copyOf(result.toolCalls()) : List.of();
            if (allToolCalls.isEmpty()) finalResult = result.text();
            return Map.of(MESSAGES, List.of(result.assistantMessage()), TOOL_CALLS, allToolCalls);
        }

        private Map<String, Object> executeBatch(RunState ignored) {
            int eventsBefore = events.size();
            int directBefore = stepDirectOutputs.size();
            ToolExecutionExecutor.ToolExecutionResult canonical = null;
            toolResponses = new ArrayList<>();
            if (!preApprovedPayload.isEmpty()) {
                // Replay 路径：处理预批准工具
                for (AssistantMessage.ToolCall toolCall : allToolCalls) {
                    if (isPreApprovedToolCall(toolCall.name(), preApprovedPayload)) {
                        String storedArguments = extractArgumentsFromPayload(preApprovedPayload);
                        preApprovedPayload = "";
                        preApprovedConsumed = true;
                        // Match executePreApproved's exact payload selection, including
                        // preserving a stored empty string rather than substituting model args.
                        String executionArguments = storedArguments != null ? storedArguments : toolCall.arguments();
                        events.add(GraphEventPublisher.toolStart(toolCall.id(), toolCall.name(), executionArguments));
                        // RFC-052: pass the directOutputs collector so that an
                        // approved direct tool's full content is captured here
                        // (instead of leaking into the next LLM round).
                        ToolResponseMessage.ToolResponse response = executor.executePreApproved(
                            toolCall, storedArguments, events, conversationId, workspaceBasePath,
                            stepDirectOutputs, chatOrigin);
                        toolResponses.add(response);

                    } else {
                        // 非预批准工具走正常执行器
                        ToolExecutionExecutor.ToolExecutionResult execResult = executor.execute(
                            List.of(toolCall), conversationId, agentId, false, "", workspaceBasePath,
                            chatOrigin, loadedSkills);
                        toolResponses.addAll(execResult.responses());
                        events.addAll(execResult.events());
                        if (execResult.hasDirectOutputs()) {
                        stepDirectOutputs.addAll(execResult.directOutputs());
                        }
                        if (execResult.awaitingApproval()) {
                        approvalTriggered = true;
                        approvalToolName = toolCall.name();
                        break;
                        }
                    }
                }
            } else {
                // 正常路径：委托 ToolExecutionExecutor（支持并发执行 + 审批 barrier）
                if (!allToolCalls.isEmpty()) {
                    ToolExecutionExecutor.ToolExecutionResult execResult = executor.execute(
                        allToolCalls, conversationId, agentId, false, "", workspaceBasePath,
                        chatOrigin, loadedSkills);
                    canonical = execResult;
                        toolResponses.addAll(execResult.responses());
                    events.addAll(execResult.events());
                    if (execResult.hasDirectOutputs()) {
                        stepDirectOutputs.addAll(execResult.directOutputs());
                    }
                    if (execResult.awaitingApproval()) {
                        approvalTriggered = true;
                        approvalToolName = execResult.barrierToolName() != null
                            ? execResult.barrierToolName() : "unknown";
                    }
                }
            }

            if (canonical == null) {
                canonical = new ToolExecutionExecutor.ToolExecutionResult(toolResponses,
                        List.copyOf(events.subList(eventsBefore, events.size())), approvalTriggered, null, approvalToolName,
                        List.copyOf(stepDirectOutputs.subList(directBefore, stepDirectOutputs.size())));
            }
            GuardedToolBatchResult projected = ToolBatchResultAdapter.project(allToolCalls, canonical);
            // Only projection synthesizes skipped results; it cannot execute any callback.
            toolResponses = projected.results().stream().map(block -> {
                Object response = block.getMetadata().get("productResponse");
                return response instanceof ToolResponseMessage.ToolResponse actual ? actual
                        : new ToolResponseMessage.ToolResponse(block.getId(), block.getName(), "");
            }).toList();
            return Map.of(NativePolicyDriver.BATCH_RESULT, projected);
        }

        private Map<String, Object> completeBatch(RunState ignored) {
            Set<String> requestedSkills = ActionNode.extractLoadedSkillNames(allToolCalls);
            loadedSkills.addAll(requestedSkills);
            var response = ToolResponseMessage.builder().responses(toolResponses).build();
            messages.add(response);
            toolCallCount++;
            if (!approvalTriggered) {
                Map<String, String> args = new LinkedHashMap<>();
                for (var call : allToolCalls) args.put(call.id(), call.arguments());
                for (var item : toolResponses) {
                    progressTracker.record(item.name(), args.getOrDefault(item.id(), ""), item.responseData())
                            .ifPresent(nudge -> messages.add(new SystemMessage(nudge)));
                }
            }
            return Map.of(MESSAGES, List.of(response));
        }
    }

    /**
     * RFC-052: assemble the final answer text from direct tool outputs in this
     * step. Mirrors {@code FinalAnswerNode#assembleDirectAnswer} so the user
     * sees the same shape regardless of which graph (ReAct / Plan-Execute)
     * produced the answer.
     */
    private static String assembleDirectAnswerText(List<DirectToolOutput> outputs) {
        if (outputs.size() == 1) {
            return outputs.get(0).fullResult();
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < outputs.size(); i++) {
            DirectToolOutput out = outputs.get(i);
            if (i > 0) sb.append("\n\n");
            sb.append("### ").append(out.toolName()).append("\n");
            sb.append(out.fullResult());
        }
        return sb.toString();
    }

    private List<Message> buildStepMessages(PlanStateAccessor accessor, String step, String systemPrompt,
                                            String workspaceBasePath, String runtimeModelName, String runtimeProviderId) {
        List<Message> messages = new ArrayList<>();

        // Layer 1: System prompt（增强指令）
        String enhancedSystemPrompt = systemPrompt + """

                你是任务执行器，只负责执行"当前步骤"。

                硬性规则：
                1. 不要先解释你要做什么，直接行动。
                2. 如果需要工具，直接调用工具，不要先用自然语言描述。
                3. 如果某个工具进入审批等待，立刻停止，不要改写命令重试，不要继续调用其他工具。
                4. 默认不要额外读取 MEMORY.md、PROFILE.md 或 memory/ 每日日记；但如果当前步骤明显依赖历史偏好、既有决策、长期约束或持续上下文，可以做一次必要的记忆读取。
                5. 不要输出"我来先看一下""现在我来..."之类的过程话术。
                6. 当前步骤完成后只返回这一步的结果，不要总结整个任务。
                7. 如果前一步已经有结果，默认信任，不要重复验证，除非当前步骤必须依赖再次确认。
                8. 每一步最多做一个必要的检查和一个必要的执行，不要无意义循环。
                """;
        messages.add(new SystemMessage(enhancedSystemPrompt + vip.mate.agent.prompt.ResponseLanguageGuidance.PROMPT));
        // Runtime skill catalog (rendered here instead of baked into the system
        // prompt), ranked with skills already loaded during this graph run.
        if (skillCatalogRenderer != null) {
            String skillCatalog = skillCatalogRenderer.render(accessor.loadedSkills());
            if (skillCatalog != null && !skillCatalog.isBlank()) {
                messages.add(new SystemMessage(skillCatalog));
            }
        }
        // 注入运行时上下文（当前时间 + 工作目录 + 发起者上下文 + 模型身份）
        messages.add(new UserMessage(
                RuntimeContextInjector.buildContextMessage(
                        workspaceBasePath, i18nService, accessor.chatOrigin(), runtimeModelName, runtimeProviderId)));

        // Layer 2: Working context（对话历史 + 步骤结果的受控长度摘要）
        String workingContext = accessor.workingContext();
        if (!workingContext.isEmpty()) {
            messages.add(new UserMessage(
                    "以下是此前对话上下文和已完成工作的摘要，请参考但不必重复验证：\n\n"
                            + workingContext));
        }

        // Layer 3: Plan context + current step instruction
        List<String> steps = accessor.planSteps();
        int currentIndex = accessor.currentStepIndex();
        List<String> completedResults = accessor.completedResults();

        StringBuilder context = new StringBuilder();
        context.append("总目标：").append(accessor.goal()).append("\n\n");

        // 展示计划全貌（步骤标题列表），让执行器知道自己在整个流程中的位置
        context.append("执行计划（共 ").append(steps.size()).append(" 步）：\n");
        for (int i = 0; i < steps.size(); i++) {
            String status = i < currentIndex ? "✓" : (i == currentIndex ? "→" : "○");
            context.append("  ").append(status).append(" 步骤").append(i + 1).append("：").append(steps.get(i)).append("\n");
        }
        context.append("\n");

        // Layer 4: 最近完成步骤结果（精简后，避免与 working context 重复太多）
        if (!completedResults.isEmpty()) {
            context.append("最近完成的步骤结果：\n");
            // 只保留最近 3 条，每条截断至 500 字
            List<String> recentResults = completedResults.size() > 3
                    ? completedResults.subList(completedResults.size() - 3, completedResults.size())
                    : completedResults;
            for (String result : recentResults) {
                String summary = result.length() > 500 ? result.substring(0, 500) + "…" : result;
                context.append(summary).append("\n");
            }
            context.append("\n");
        }

        // Layer 5: Current step instruction
        context.append("当前需要执行的步骤（第 ").append(currentIndex + 1).append(" 步）：").append(step);
        context.append("\n\n请执行当前步骤并给出结果。");

        // Forward the current turn's media with the step instruction. The instruction is rebuilt
        // from plain text, so a vision-capable model could not see an attached image inside a
        // step and fell back to reading the file or calling OCR tools.
        List<Media> currentTurnMedia = accessor.currentTurnMedia();
        String stepInstruction = context.toString();
        messages.add(currentTurnMedia.isEmpty()
                ? new UserMessage(stepInstruction)
                : UserMessage.builder().text(stepInstruction).media(currentTurnMedia).build());
        return messages;
    }

    private String formatStepResult(int stepIndex, String result) {
        return String.format("步骤%d结果：%s", stepIndex + 1, result);
    }

    /**
     * 判断当前工具调用是否与预批准 payload 中的工具名匹配。
     * payload 格式: {"name":"toolName","arguments":"...","status":"running"}
     */
    private boolean isPreApprovedToolCall(String toolName, String preApprovedPayload) {
        if (preApprovedPayload == null || preApprovedPayload.isEmpty()) return false;
        try {
            JsonNode node = MAPPER.readTree(preApprovedPayload);
            String approvedName = node.path("name").asText("");
            return toolName.equals(approvedName);
        } catch (Exception e) {
            log.warn("[StepExecution] Failed to parse pre-approved payload: {}", e.getMessage());
            return false;
        }
    }

    /**
     * Augment the working context with a note about the failed step so the next
     * PlanGeneration pass re-plans around it. The completed-step results are
     * already encoded in {@code WORKING_CONTEXT}; this appends only the failure
     * so the planner can skip what's done, retry differently, or route around
     * the broken step. The note is an internal LLM prompt (Chinese, matching the
     * surrounding planning/execution prompts).
     */
    static String buildReplanContext(PlanStateAccessor accessor, int failedStepIndex, String error) {
        List<String> steps = accessor.planSteps();
        String failedTitle = (failedStepIndex >= 0 && failedStepIndex < steps.size())
                ? steps.get(failedStepIndex) : ("步骤 " + (failedStepIndex + 1));
        StringBuilder sb = new StringBuilder(accessor.workingContext());
        if (sb.length() > 0) {
            sb.append("\n\n");
        }
        sb.append("【上一轮计划执行失败】步骤 ").append(failedStepIndex + 1)
          .append("（").append(failedTitle).append("）执行失败：")
          .append(error == null ? "未知错误" : error)
          .append("\n请基于上面已完成的工作，重新规划达成总目标所需的剩余步骤：")
          .append("绕开或换一种方式完成失败的部分，不要重复已经完成的步骤。");
        return sb.toString();
    }

    /**
     * 将异常转换为简短的错误摘要，避免将完整异常体（尤其是 429 JSON）写入后续 prompt。
     * <ul>
     *   <li>限流错误（429 / rate_limit / overloaded）→ 固定简短提示</li>
     *   <li>其他错误 → 取前 200 字符</li>
     * </ul>
     */
    private static String summarizeError(Exception e) {
        String msg = e.getMessage();
        if (msg == null) {
            msg = e.getClass().getSimpleName();
        }
        String lower = msg.toLowerCase();
        if (lower.contains("429") || lower.contains("rate limit") || lower.contains("rate_limit")
                || lower.contains("too many requests") || lower.contains("overloaded")) {
            return "LLM 限流（rate limit），请稍后重试";
        }
        return msg.length() > 200 ? msg.substring(0, 200) + "…" : msg;
    }

    /**
     * 从预批准 payload 中提取完整的 arguments 字符串。
     * 审批创建时存储的是原始完整参数，优先使用，避免 LLM 流式截断导致 JSON 残缺。
     *
     * @return arguments 字符串，若解析失败返回 null（调用方回退到 LLM 流式参数）
     */
    private String extractArgumentsFromPayload(String preApprovedPayload) {
        if (preApprovedPayload == null || preApprovedPayload.isEmpty()) return null;
        try {
            JsonNode node = MAPPER.readTree(preApprovedPayload);
            JsonNode argsNode = node.path("arguments");
            if (argsNode.isMissingNode() || argsNode.isNull()) return null;
            return argsNode.asText();
        } catch (Exception e) {
            log.warn("[StepExecution] Failed to extract arguments from pre-approved payload: {}", e.getMessage());
            return null;
        }
    }

    /** Append helper used by the incremental working-context fast path. */
    private static List<String> appendOne(List<String> previous, String item) {
        List<String> out = new ArrayList<>(previous);
        out.add(item);
        return out;
    }

    /**
     * Incrementally extend the previous working context with one new step
     * result. Cheap O(1) path used for steps 2..N: avoids walking the full
     * conversation history again. The result is trimmed from the head if it
     * exceeds the same overall cap that {@link #rebuildWorkingContext}
     * enforces, so the budget invariant is preserved.
     *
     * <p>Per-step truncation: a single step result longer than 800 chars is
     * abbreviated before append, mirroring the per-step caps in
     * {@code rebuildWorkingContext}.</p>
     */
    private static String appendStepIncremental(String previousContext, String formattedStepResult) {
        final int OVERALL_CAP = 6000;
        final int PER_STEP_CAP = 800;
        String stepLine = formattedStepResult.length() > PER_STEP_CAP
                ? formattedStepResult.substring(0, PER_STEP_CAP) + "…"
                : formattedStepResult;
        String combined = previousContext + "\n" + stepLine + "\n";
        if (combined.length() <= OVERALL_CAP) {
            return combined;
        }
        // Drop oldest content from the head until we fit. Cut on a newline
        // boundary so we don't truncate mid-line.
        int overshoot = combined.length() - OVERALL_CAP;
        int cutFrom = combined.indexOf('\n', overshoot);
        if (cutFrom < 0 || cutFrom >= combined.length() - 1) {
            cutFrom = overshoot;
        } else {
            cutFrom += 1; // skip the newline itself
        }
        return "…(earlier context truncated)\n" + combined.substring(cutFrom);
    }

    /**
     * Full rebuild of working context from conversation history plus all
     * completed step results. Reused on the cold path (first step, or when
     * the incremental path can't be applied). Mirrors
     * {@code StateGraphPlanExecuteAgent.buildWorkingContext}.
     */
    private static String rebuildWorkingContext(PlanStateAccessor accessor, List<String> allCompletedResults) {
        List<Message> messages = accessor.messages();
        // messages 中最后一条通常是当前 UserMessage（goal），前面的是历史
        List<Message> history = messages.size() > 1 ? messages.subList(0, messages.size() - 1) : List.of();

        StringBuilder sb = new StringBuilder();

        // 历史消息摘要
        if (!history.isEmpty()) {
            sb.append("=== 对话历史摘要 ===\n");
            int startIdx = Math.max(0, history.size() - 10);
            for (int i = startIdx; i < history.size(); i++) {
                Message msg = history.get(i);
                String role = msg.getMessageType().name().toLowerCase();
                String content = msg.getText();
                if (content != null && !content.isEmpty()) {
                    String truncated = content.length() > 500 ? content.substring(0, 500) + "…" : content;
                    sb.append("[").append(role).append("] ").append(truncated).append("\n");
                }
            }
            sb.append("\n");
        }

        // 已完成步骤结果摘要
        if (!allCompletedResults.isEmpty()) {
            sb.append("=== 已完成步骤结果 ===\n");
            int startIdx = Math.max(0, allCompletedResults.size() - 5);
            for (int i = startIdx; i < allCompletedResults.size(); i++) {
                String result = allCompletedResults.get(i);
                String truncated = result.length() > 800 ? result.substring(0, 800) + "…" : result;
                sb.append(truncated).append("\n");
            }
        }

        // 总体截断
        String context = sb.toString();
        if (context.length() > 6000) {
            context = context.substring(0, 6000) + "\n…（上下文已截断）";
        }
        return context;
    }
}
