package vip.mate.tool.builtin;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.ai.chat.model.ToolContext;
import org.springframework.ai.tool.annotation.Tool;
import org.springframework.ai.tool.annotation.ToolParam;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.lang.Nullable;
import org.springframework.stereotype.Component;
import vip.mate.agent.context.ChatOrigin;
import vip.mate.channel.web.ChatStreamTracker;
import vip.mate.exception.MateClawException;
import vip.mate.goal.config.GoalProperties;
import vip.mate.goal.model.GoalCreateRequest;
import vip.mate.goal.model.GoalEntity;
import vip.mate.goal.model.GoalEvaluationResult;
import vip.mate.goal.model.GoalStatus;
import vip.mate.goal.service.GoalService;
import vip.mate.tool.ConcurrencyUnsafe;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Built-in tools that let an agent create and manipulate its own
 * persistent goal. The agent should reach for these when the user states
 * an objective that spans multiple turns — the runtime then tracks
 * progress across the entire conversation.
 *
 * <p>All goal tool names are added to
 * {@code DelegateAgentTool.DEFAULT_CHILD_DENIED_TOOLS} so a child agent
 * cannot mutate the parent conversation's goal. Goal ownership is bound
 * to the parent conversation, period.
 */
@Slf4j
@Component
@RequiredArgsConstructor
public class GoalManagementTool {

    private final GoalService goalService;
    private final GoalProperties properties;
    private final ObjectMapper objectMapper;
    private final ChatStreamTracker streamTracker;
    private vip.mate.decision.config.DecisionProperties decisionProperties;

    @Autowired(required = false)
    public void setDecisionProperties(vip.mate.decision.config.DecisionProperties properties) {
        this.decisionProperties = properties;
    }


    @Tool(description = """
            Set a persistent goal for the current conversation. The agent will \
            self-evaluate progress after every reply and surface what is still \
            missing. Use ONLY when the user states an objective that genuinely \
            spans multiple turns (e.g. 'deploy this to production', 'rewrite \
            this module to use async I/O'). Single-question Q&A does not need \
            a goal.""")
    public String setGoal(
            @ToolParam(description = "Short title under 80 chars; shown in UI hover.") String title,
            @ToolParam(description = "Full description of what success looks like.",
                    required = false) String description,
            @ToolParam(description = "Preserve the user's actual deliverable and acceptance conditions. Creating, waiting, or asking a question is not a substitute for delivering the requested result.",
                    required = false) String exitCriteria,
            @ToolParam(description = "Optional evaluation-turn cap. Persistent goals default to unlimited (0); positive values pause execution at the cap. Legacy goals default to 20.",
                    required = false) Integer turnBudget,
            @ToolParam(description = "If true, the agent may auto-followup when progress is incomplete. "
                    + "Omit to use the system default.",
                    required = false) Boolean autoFollowup,
            @ToolParam(description = "Optional initial checklist: a list of short, individually verifiable "
                    + "acceptance criteria faithful to the requested final deliverable, not intermediate setup actions. When exitCriteria is supplied, it is authoritative in enabled decision modes. Omit to let the system derive the checklist on first evaluation.",
                    required = false) java.util.List<String> criteria,
            @Nullable ToolContext ctx) {

        if (!properties.isEnabled()) {
            return errorJson("Goal subsystem is disabled on this server");
        }
        if (title == null || title.isBlank()) {
            return errorJson("title is required");
        }

        ChatOrigin origin = ChatOrigin.from(ctx);
        if (origin == null || origin.conversationId() == null || origin.conversationId().isBlank()) {
            return errorJson("setGoal requires a bound conversation context");
        }
        if (origin.agentId() == null) {
            return errorJson("setGoal requires an agent context");
        }

        GoalCreateRequest req = new GoalCreateRequest();
        req.setConversationId(origin.conversationId());
        req.setAgentId(origin.agentId());
        req.setWorkspaceId(origin.workspaceId() != null ? origin.workspaceId() : 1L);
        req.setTitle(title.trim());
        req.setDescription(description != null ? description : title.trim());
        req.setExitCriteria(exitCriteria);
        if (turnBudget != null) req.setTurnBudget(turnBudget);
        if (autoFollowup != null) req.setAutoFollowupEnabled(autoFollowup);
        // One authoritative definition: do not let a competing model-generated checklist
        // add setup/waiting actions to an explicitly supplied delivery condition.
        if (decisionProperties != null
                && decisionProperties.modeFor(vip.mate.decision.api.DecisionType.GOAL_CONTINUATION)
                    != vip.mate.decision.api.DecisionMode.OFF
                && exitCriteria != null && !exitCriteria.isBlank()) {
            req.setCriteria(java.util.List.of(new vip.mate.goal.model.GoalCriterion(
                    "", exitCriteria.trim(), false, "")));
        } else if (criteria != null && !criteria.isEmpty()) {
            java.util.List<vip.mate.goal.model.GoalCriterion> items = new java.util.ArrayList<>();
            for (String text : criteria) {
                if (text != null && !text.isBlank()) {
                    // Only text matters; create() assigns ids, forces passed=false, clears evidence.
                    items.add(new vip.mate.goal.model.GoalCriterion("", text.trim(), false, ""));
                }
            }
            if (!items.isEmpty()) req.setCriteria(items);
        }

        String username = origin.requesterId() != null && !origin.requesterId().isBlank()
                ? origin.requesterId() : "system";
        try {
            GoalEntity created = goalService.create(req, username);
            broadcastGoalEvent(created.getConversationId(), "goal_created", created);
            return successJson(Map.of(
                    "goalId", String.valueOf(created.getId()),
                    "status", created.getStatus().getValue(),
                    "turnBudget", created.getTurnBudget(),
                    "llmCallBudget", created.getLlmCallBudget(),
                    "autoFollowup", created.getAutoFollowupEnabled()));
        } catch (MateClawException e) {
            return errorJson(e.getMessage());
        }
    }

    @Tool(description = """
            Append a sub-criterion to the active goal without restarting it. \
            Use when the user adds a new requirement mid-task (e.g. 'also make \
            sure it works on Safari'). No-op if no active goal is bound.""")
    public String addGoalCriterion(
            @ToolParam(description = "Single new criterion sentence.") String criterion,
            @Nullable ToolContext ctx) {

        if (!properties.isEnabled()) return errorJson("Goal subsystem is disabled");
        if (criterion == null || criterion.isBlank()) {
            return errorJson("criterion must not be empty");
        }
        GoalEntity goal = resolveActive(ctx);
        if (goal == null) {
            return errorJson("No active goal on this conversation");
        }
        String username = resolveUsername(ctx);
        try {
            GoalEntity updated = goalService.appendCriterion(goal.getId(), criterion.trim(), username);
            broadcastGoalEvent(updated.getConversationId(), "goal_updated", updated);
            return successJson(Map.of(
                    "goalId", String.valueOf(updated.getId()),
                    "exitCriteria", updated.getExitCriteria() == null ? "" : updated.getExitCriteria()));
        } catch (MateClawException e) {
            return errorJson(e.getMessage());
        }
    }

    @Tool(description = """
            Explicitly mark the active goal as completed. Use ONLY when EVERY \
            checklist criterion is genuinely satisfied with concrete evidence \
            in the conversation (e.g. tests actually passed, feature actually \
            deployed, user confirmed). Do NOT call this to close out work that \
            is unfinished, blocked, or impossible. In normal operation you do \
            not need this tool at all: the runtime evaluator marks the goal \
            completed automatically once all checklist criteria pass — prefer \
            that path and just keep working.""")
    public String completeGoal(@Nullable ToolContext ctx) {
        if (!properties.isEnabled()) return errorJson("Goal subsystem is disabled");
        GoalEntity goal = resolveActive(ctx);
        if (goal == null) {
            return errorJson("No active goal on this conversation");
        }
        // Synthesize a completion-style evaluation result for the audit trail.
        GoalEvaluationResult synthetic = new GoalEvaluationResult(
                1.0, "completed by agent", GoalEvaluationResult.DECISION_COMPLETED,
                true, "manual", 0, 0L,
                java.util.List.of(), null);
        try {
            GoalEntity completed = goalService.markRuntimeCompleted(goal.getId(), synthetic, ChatOrigin.from(ctx));
            // Broadcast a goal_completed event with the same shape as the
            // GoalEvaluationNode auto-completed path, so the frontend
            // handler doesn't need to branch on which path completed it.
            if (streamTracker != null && completed.getConversationId() != null) {
                streamTracker.broadcastObject(completed.getConversationId(), "goal_completed", Map.of(
                        "goalId", String.valueOf(completed.getId()),
                        "score", synthetic.score(),
                        "goal", goalService.toResponse(completed)));
            }
            return successJson(Map.of(
                    "goalId", String.valueOf(completed.getId()),
                    "status", completed.getStatus().getValue()));
        } catch (MateClawException e) {
            return errorJson(e.getMessage());
        }
    }

    @Tool(description = """
            Get the active goal's current status, progress score, and the most \
            recent gap text. Useful when the user asks 'how are we doing?' or \
            before deciding the next sub-step.""")
    public String getGoalStatus(@Nullable ToolContext ctx) {
        if (!properties.isEnabled()) return errorJson("Goal subsystem is disabled");
        GoalEntity goal = resolveActive(ctx);
        if (goal == null) {
            ChatOrigin origin = ChatOrigin.from(ctx);
            GoalEntity latest = origin != null && origin.conversationId() != null
                    ? goalService.findLatestByConversation(origin.conversationId()) : null;
            if (latest == null) {
                return successJson(Map.of(
                        "active", false,
                        "recoverable", false,
                        "reason", "no_goal_on_conversation"));
            }
            boolean recoverable = latest.getStatus() == GoalStatus.PAUSED;
            Map<String, Object> out = new LinkedHashMap<>();
            out.put("active", false);
            out.put("goalId", String.valueOf(latest.getId()));
            out.put("title", latest.getTitle());
            out.put("status", latest.getStatus().getValue());
            out.put("recoverable", recoverable);
            out.put("reason", "latest_goal_" + latest.getStatus().getValue());
            return successJson(out);
        }
        Map<String, Object> out = new LinkedHashMap<>();
        out.put("active", true);
        out.put("goalId", String.valueOf(goal.getId()));
        out.put("title", goal.getTitle());
        out.put("status", goal.getStatus().getValue());
        out.put("turnsUsed", goal.getTurnsUsed());
        out.put("turnBudget", goal.getTurnBudget());
        out.put("agentLlmCallsUsed", goal.getAgentLlmCallsUsed());
        out.put("evalLlmCallsUsed", goal.getEvalLlmCallsUsed());
        out.put("totalLlmCallsUsed", goal.totalLlmCallsUsed());
        out.put("llmCallBudget", goal.getLlmCallBudget());
        out.put("jsonAcceptanceRequired", goal.isJsonAcceptanceRequired());
        out.put("completionScore", goal.getCompletionScore());
        out.put("progressSummary", goal.getProgressSummary());
        out.put("autoFollowupEnabled", goal.getAutoFollowupEnabled());
        return successJson(out);
    }

    @Tool(description = """
            Pause the current persistent goal only when essential user input or permission \
            is missing after inspecting available state, files, and existing async handles. \
            Give the precise missing information or authorization and what was checked; \
            ask the user once, then wait for explicit resume. Do not use this because of \
            difficulty, elapsed time, incomplete work, or a transient error. This pauses \
            the goal without marking it complete.""")
    public String waitForGoalInput(
            @ToolParam(description = "Precise essential input or permission missing, why it is necessary, "
                    + "and which available state was checked first.") String reason,
            @Nullable ToolContext ctx) {
        if (!properties.isEnabled()) return errorJson("Goal subsystem is disabled");
        if (reason == null || reason.isBlank()) {
            return errorJson("A precise reason describing the missing input or permission is required");
        }
        ChatOrigin origin = ChatOrigin.from(ctx);
        if (origin == null || origin.conversationId() == null || origin.conversationId().isBlank()) {
            return errorJson("waitForGoalInput requires a bound conversation context");
        }
        GoalEntity goal = resolveActive(ctx);
        if (goal == null || goal.getStatus() != GoalStatus.ACTIVE
                || !origin.conversationId().equals(goal.getConversationId())) {
            return errorJson("No active goal on this conversation");
        }
        if (!Boolean.TRUE.equals(goal.getPersistentExecution())) {
            return errorJson("Waiting for input requires a persistent goal");
        }
        try {
            GoalEntity paused = goalService.waitForInput(goal.getId(), reason.trim(), resolveUsername(ctx));
            broadcastGoalEvent(paused.getConversationId(), "goal_updated", paused);
            return successJson(Map.of("goalId", String.valueOf(paused.getId()),
                    "status", paused.getStatus().getValue(), "waitingForInput", true,
                    "reason", paused.getProgressSummary() == null ? "" : paused.getProgressSummary()));
        } catch (MateClawException error) {
            return errorJson(error.getMessage());
        }
    }

    @Tool(description = """
            Resume the latest paused goal on this conversation ONLY when the user explicitly
            asks to resume or supplies the missing input and asks to continue. This does not
            complete the goal or bypass approval, evidence, or budget checks. Report resumed
            only after this tool returns status=active; never claim completion from prose.
            """)
    @ConcurrencyUnsafe("mutates goal state; serialize with status reads and other lifecycle tools")
    public String resumeGoal(@Nullable ToolContext ctx) {
        if (!properties.isEnabled()) return errorJson("Goal subsystem is disabled");
        ChatOrigin origin = ChatOrigin.from(ctx);
        if (origin == null || origin.conversationId() == null || origin.conversationId().isBlank()
                || origin.agentId() == null || origin.workspaceId() == null
                || origin.requesterId() == null || origin.requesterId().isBlank()) {
            return errorJson("resumeGoal requires a bound conversation, agent, workspace and requester");
        }
        GoalEntity goal = goalService.findLatestByConversation(origin.conversationId());
        if (goal == null || goal.getStatus() != GoalStatus.PAUSED
                || !origin.conversationId().equals(goal.getConversationId())
                || !origin.agentId().equals(goal.getAgentId())
                || !origin.workspaceId().equals(goal.getWorkspaceId())
                || !origin.requesterId().equals(goal.getCreatedBy())) {
            return errorJson("No owned paused goal bound to this conversation and agent");
        }
        try {
            GoalEntity resumed = goalService.resume(goal.getId(), origin.requesterId());
            broadcastGoalEvent(resumed.getConversationId(), "goal_updated", resumed);
            return successJson(Map.of("goalId", String.valueOf(resumed.getId()),
                    "status", resumed.getStatus().getValue(), "completed", false));
        } catch (MateClawException error) {
            return errorJson(error.getMessage());
        }
    }

    // ==================== Internals ====================

    private GoalEntity resolveActive(ToolContext ctx) {
        ChatOrigin origin = ChatOrigin.from(ctx);
        if (origin == null || origin.conversationId() == null) return null;
        return goalService.findActiveByConversation(origin.conversationId());
    }

    private String resolveUsername(ToolContext ctx) {
        ChatOrigin origin = ChatOrigin.from(ctx);
        if (origin != null && origin.requesterId() != null && !origin.requesterId().isBlank()) {
            return origin.requesterId();
        }
        return "system";
    }

    private String successJson(Map<String, Object> payload) {
        try {
            return objectMapper.writeValueAsString(payload);
        } catch (JsonProcessingException e) {
            return "{\"ok\":true}";
        }
    }

    /**
     * Broadcast a goal-namespaced SSE event so the frontend store can
     * refresh its active-goal cache without waiting for the user to
     * reload. Best-effort: a missing stream (e.g. cron-origin tool call
     * with no SSE subscriber) is not an error path.
     */
    private void broadcastGoalEvent(String conversationId, String eventName, GoalEntity goal) {
        if (streamTracker == null || conversationId == null || conversationId.isBlank()) {
            return;
        }
        // Send the full goal payload so the store can hydrate without an
        // extra GET round-trip. Long IDs are stringified at the wire by
        // ToStringSerializer; the rest of the payload is plain JSON.
        try {
            streamTracker.broadcastObject(conversationId, eventName, Map.of(
                    "goalId", String.valueOf(goal.getId()),
                    "conversationId", conversationId,
                    "goal", goalService.toResponse(goal)));
        } catch (Exception e) {
            log.debug("[GoalManagementTool] broadcast {} failed: {}", eventName, e.getMessage());
        }
    }

    private String errorJson(String message) {
        try {
            return objectMapper.writeValueAsString(Map.of(
                    "error", true,
                    "message", message != null ? message : ""));
        } catch (JsonProcessingException e) {
            return "{\"error\":true}";
        }
    }
}
