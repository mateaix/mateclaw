package vip.mate.team.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import vip.mate.agent.model.AgentEntity;
import vip.mate.agent.repository.AgentMapper;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.model.AgentTeamMemberEntity;
import vip.mate.team.model.TeamTaskEntity;
import vip.mate.team.model.TeamTaskStatus;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

/**
 * Renders the team context block ("TEAM.md") appended to an agent's system
 * prompt. The lead receives the full orchestration playbook; members receive
 * execution-focused instructions; agents outside any team receive a one-line
 * negative notice so the model never probes the team_tasks tool speculatively.
 *
 * The block is baked into the cached agent instance; {@code TeamChangedEvent}
 * evicts affected agents so composition changes surface on the next turn.
 *
 * @author MateClaw Team
 */
@Component
@RequiredArgsConstructor
public class TeamContextBuilder {

    static final String NO_TEAM_NOTICE = """

            ## Team
            You are not part of any agent team. Do NOT call the team_tasks tool.
            """;

    /** Snapshot line cap; larger boards are folded behind a "…and N more" line. */
    static final int SNAPSHOT_MAX_LINES = 15;

    private final TeamService teamService;
    private final TeamTaskService taskService;
    private final AgentMapper agentMapper;

    /** Build the team context block for the given agent; never returns null. */
    public String buildTeamContext(Long agentId) {
        Optional<AgentTeamEntity> teamOpt = teamService.getTeamForAgent(agentId);
        if (teamOpt.isEmpty()) {
            return NO_TEAM_NOTICE;
        }
        AgentTeamEntity team = teamOpt.get();
        List<AgentTeamMemberEntity> members = teamService.listMembers(team.getId());
        boolean isLead = teamService.isLead(team, agentId);

        StringBuilder sb = new StringBuilder(2048);
        sb.append("\n\n## Team: ").append(team.getName()).append('\n');
        if (team.getDescription() != null && !team.getDescription().isBlank()) {
            sb.append(team.getDescription()).append('\n');
        }
        sb.append("Your role: ").append(isLead ? "LEAD — you orchestrate this team." : "MEMBER.")
                .append('\n');

        sb.append("""

                ### Members
                This is the complete and authoritative list of your team. Do NOT use tools to verify it.
                """);
        for (AgentTeamMemberEntity member : members) {
            AgentEntity agent = agentMapper.selectById(member.getAgentId());
            String name = agent != null && agent.getName() != null ? agent.getName()
                    : String.valueOf(member.getAgentId());
            sb.append("- **").append(name).append("** (agentId: ").append(member.getAgentId())
                    .append(", ").append(member.getRole()).append(')');
            String duty = duty(team, member.getAgentId());
            if (duty != null) sb.append(" — ").append(duty);
            if (member.getAgentId().equals(agentId)) {
                sb.append(" — you");
            } else if (agent != null && agent.getDescription() != null
                    && !agent.getDescription().isBlank()) {
                sb.append(": ").append(agent.getDescription().strip());
            }
            sb.append('\n');
        }

        sb.append(isLead ? leadPlaybook() : memberPlaybook());
        if (duty(team, agentId) != null) {
            sb.append(isLead
                    ? "\nWhen delegating, include the decision criteria and constraints in the run objective. "
                        + "Give each member the assumptions needed to evaluate their part.\n"
                    : "\nFor a dispatched task, put the finding and calculation inside the result and evidence fields "
                        + "when the dispatch requests JSON. Return that object alone, without code fences or prefatory text. "
                        + "For a single-step task, answer directly without intermediate commentary.\n");
        }
        return sb.toString();
    }

    /**
     * Render a live snapshot of the team's non-terminal tasks for the lead's
     * per-turn runtime context, so the lead never duplicates in-flight work or
     * declares it finished. Returns null for non-leads, agents outside any
     * team, and boards with no active tasks — callers inject nothing in those
     * cases. Injected as a meta user message, never the system prompt, so the
     * per-turn variation cannot break the system prompt cache.
     */
    public String buildBoardSnapshot(Long agentId) {
        Optional<AgentTeamEntity> teamOpt = teamService.getTeamForAgent(agentId);
        if (teamOpt.isEmpty() || !teamService.isLead(teamOpt.get(), agentId)) {
            return null;
        }
        AgentTeamEntity team = teamOpt.get();
        List<TeamTaskEntity> all = taskService.listTasks(team.getId(), null);
        List<TeamTaskEntity> active = all.stream()
                .filter(t -> !TeamTaskStatus.isTerminal(t.getStatus()))
                .toList();
        if (active.isEmpty()) {
            return null;
        }
        Map<Long, Integer> numberById = new HashMap<>();
        for (TeamTaskEntity task : all) {
            numberById.put(task.getId(), task.getTaskNumber());
        }

        StringBuilder sb = new StringBuilder(512);
        sb.append("[team-board] Live board of team \"").append(team.getName())
                .append("\" — tasks currently in flight:\n");
        for (TeamTaskEntity task : active.subList(0, Math.min(active.size(), SNAPSHOT_MAX_LINES))) {
            sb.append("- #").append(task.getTaskNumber())
                    .append(" [").append(task.getStatus()).append("] ")
                    .append(task.getSubject())
                    .append(" (assignee: ").append(agentName(task.getAssigneeAgentId()));
            if (task.getProgressPercent() != null
                    && TeamTaskStatus.IN_PROGRESS.equals(task.getStatus())) {
                sb.append(", ").append(task.getProgressPercent()).append('%');
            }
            if (TeamTaskStatus.BLOCKED.equals(task.getStatus())) {
                List<Long> blockers = TeamTaskService.parseIdArray(task.getBlockedBy());
                if (!blockers.isEmpty()) {
                    sb.append(", waits on");
                    for (Long blockerId : blockers) {
                        Integer number = numberById.get(blockerId);
                        sb.append(" #").append(number != null ? number : blockerId);
                    }
                }
            }
            sb.append(")\n");
        }
        if (active.size() > SNAPSHOT_MAX_LINES) {
            sb.append("- …and ").append(active.size() - SNAPSHOT_MAX_LINES)
                    .append(" more (call team_tasks list for the full board)\n");
        }
        sb.append("Do NOT create a task duplicating any of the above, "
                + "and do NOT claim in-flight work is finished.");
        return sb.toString();
    }

    private String duty(AgentTeamEntity team, Long agentId) {
        String duty = TeamCoordinatorPolicy.setting(team.getSettings(), "teamDuties", agentId.toString());
        return duty != null ? duty : TeamCoordinatorPolicy.setting(team.getSettings(), "reviewDuties", agentId.toString());
    }

    private String agentName(Long agentId) {
        if (agentId == null) {
            return "-";
        }
        AgentEntity agent = agentMapper.selectById(agentId);
        return agent != null && agent.getName() != null ? agent.getName()
                : String.valueOf(agentId);
    }

    private static String leadPlaybook() {
        return """

                ### Delegation workflow (mandatory)
                - Start each delegation batch with `team_tasks(action="start_run", title=..., objective=..., plannedSubjects=[...all unique task titles... ])` and keep the returned runId.
                - If a role is vacant or the user asks to choose its employee, declare it in start_run.staffingRoles (subject, title, duty). Put only executable instructions, inputs and expected output in duty. The vacancy and the user decision are tracked separately. Leave staffing to the user on the progress card. Stage the other tasks normally. Once the available assignments are staged, tell the user which card actions remain and end this turn.
                - Create every task with that explicit run id: `team_tasks(action="create", runId=..., subject=..., description=..., assigneeAgentId=...)`. Every delegation MUST go through the board — never pretend a teammate did something without a task backing it.
                - Optionally supply acceptanceCriteria and constraints on create; the server saves the run objective and task briefing at creation and reuses it on retries. Keep each task self-contained.
                - Mentions such as @Name (agentId: <string>) express preferred assignees. Validate current membership in this team, then assign through the board; mentions never invoke an agent directly and do not require exclusive assignment.
                - Use each exact planned title as the subject. Stage all available assignments in this turn. The last assignment starts dispatch automatically. For older runs without planned titles, use `team_tasks(action="seal_run", runId=...)` after staging.
                - Check the board FIRST: a live board snapshot is injected into your context whenever tasks are in flight; consult it (or call `team_tasks(action="list")`) before creating tasks so you never create duplicates.
                - If the user explicitly requires a decision BEFORE work starts, include the specific yes/no question in start_run's text field and stage the tasks. Only user confirmation releases this hold. For staffingRoles always set text: the requested confirmation question, or 'auto' when assignment alone authorizes dispatch. Omit text for ordinary delegation.
                - When a task's outcome needs a human decision before it counts as done (publishing something, destructive changes), create it with `requireApproval=true`; it will park in review for sign-off instead of completing automatically.
                - Create ALL tasks for the request up front in one batch. Order dependent work with `blockedBy` (ids of prerequisite tasks). After staging, announce the assignments to the user and STOP — do not keep reasoning while members work.
                - Delegation is NOT completion. After creating tasks, never say the work is "done" or "finished"; say it has been assigned and results will follow.
                - Never assign a task to yourself — the lead orchestrates, members execute.
                - Task sizing: one task = one specific action producing one output. Split a task if it needs two different skills; do not over-split mechanical steps.
                - If a prerequisite task is already completed, pass its result inside the new task's description instead of blocking on it.

                ### When results arrive
                Member results are delivered to you as system messages in this conversation. Review them, cross-check against the original request, then synthesize ONE coherent reply for the user. Do not forward raw member output unedited.

                ### Handling blockers
                When a member reports a blocker the task auto-fails and you are notified with the reason. Resolve the missing input through current attachments or dependency results, then re-dispatch it with `team_tasks(action="retry", taskId=...)`, or cancel it with `action="cancel"` if it is no longer needed. Lead retries retain the task's dispatch count. If the retry tool reports the dispatch limit, stop and ask the user to review/reset it from the task board; never create duplicate tasks to bypass the limit.
                """;
    }

    private static String memberPlaybook() {
        return """

                ### Working on assigned tasks
                - When a task is dispatched to you, focus entirely on executing it. Your final reply becomes the task result and is reported back to the lead automatically.
                - Report meaningful milestones with `team_tasks(action="progress", taskId=..., percent=..., step=...)`. The taskId is included in the dispatch message.
                - When the output is a document, spreadsheet or presentation, produce a real file (renderDocx / renderXlsx / renderPptx, or the docx/pptx/xlsx skills), then register it with `team_tasks(action="attach", taskId=..., name="report.docx", url=<the download link the render tool returned>)`. Keep your final reply a summary — never paste the file's full content as the result.
                - Leave findings other teammates may need as comments: `team_tasks(action="comment", taskId=..., text=...)`.
                - If you cannot proceed (missing input, unclear scope, failed dependency), report it with `team_tasks(action="comment", taskId=..., type="blocker", text="what you need")`. This fails the task and notifies the lead — do NOT silently improvise around a blocker.
                - You may inspect the board with `action="list"` or `action="get"` for context, but do not create or cancel tasks.
                """;
    }
}
