package vip.mate.team.service;

import cn.hutool.json.JSONArray;
import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.context.ApplicationEventPublisher;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.decision.api.DecisionMode;
import vip.mate.decision.api.DecisionTicket;
import vip.mate.team.event.TeamTasksDelegatedEvent;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.model.TeamRunEntity;
import vip.mate.team.model.TeamRunStatus;
import vip.mate.team.model.TeamRunView;
import vip.mate.team.model.TeamTaskCommentEntity;
import vip.mate.team.model.TeamTaskCreateCommand;
import vip.mate.team.model.TeamTaskEntity;
import vip.mate.team.model.TeamTaskEventEntity;
import vip.mate.team.model.TeamTaskStatus;
import vip.mate.team.repository.TeamTaskCommentMapper;
import vip.mate.team.repository.TeamTaskEventMapper;
import vip.mate.team.repository.TeamTaskMapper;

import java.net.URI;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Shared task board service. All status transitions are guarded conditional
 * updates (state checked in the WHERE clause, success judged by affected-row
 * count), so concurrent agents cannot double-claim or double-complete a task —
 * the database is the arbiter, no in-process locking involved.
 *
 * @author MateClaw Team
 */
@Slf4j
@Service
@RequiredArgsConstructor
public class TeamTaskService {

    public static final int MAX_RESULT_CHARS = 8000;

    private static final int MAX_STAGED_REPLAY_RESULT_CHARS = 8000;

    private static final Pattern CHECKPOINT_RANGE = Pattern.compile(
            "(?i)R(\\d{3})\\s*[-–—]\\s*R(\\d{3})");

    /** Execution lease length; renewed by the runner while the member works. */
    static final int LOCK_MINUTES = 60;

    /** Dispatch attempts before the circuit breaker auto-fails the task. */
    static final int MAX_DISPATCHES = 3;

    public static final String AUTHOR_AGENT = "agent";
    public static final String AUTHOR_USER = "user";
    public static final String AUTHOR_SYSTEM = "system";

    public static final String COMMENT_NOTE = "note";
    public static final String COMMENT_BLOCKER = "blocker";

    private final TeamTaskMapper taskMapper;
    private final TeamTaskCommentMapper commentMapper;
    private final TeamTaskEventMapper eventMapper;
    private final TeamService teamService;
    private final TeamRunProjectionScheduler projectionScheduler;
    private final TeamRunService runService;

    private ApplicationEventPublisher eventPublisher;

    @Autowired
    void setEventPublisher(ApplicationEventPublisher publisher) {
        this.eventPublisher = publisher;
    }

    private WorkerDecisionAdapter decisionAdapter;

    @Autowired(required = false)
    public void setDecisionAdapter(WorkerDecisionAdapter adapter) { this.decisionAdapter = adapter; }

    public record Completion(boolean applied, List<Long> released, String status) {}

    /** Lock the execution row before applying an ACTIVE result or attaching its artifact. */
    private TeamTaskEntity lockWorkerAttempt(Long taskId, WorkerDecisionAdapter.Snapshot snapshot) {
        if (snapshot == null || !Objects.equals(taskId, snapshot.taskId())) return null;
        TeamTaskEntity locked = taskMapper.selectOne(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getId, snapshot.taskId()).last("FOR UPDATE"));
        return snapshot.matches(locked) ? locked : null;
    }

    private boolean allowWorkerMutation(Long taskId, DecisionTicket ticket, WorkerDecisionAdapter.Snapshot snapshot) {
        if (ticket == null || ticket.mode() != DecisionMode.ACTIVE || lockWorkerAttempt(taskId, snapshot) != null) return true;
        decisionAdapter.outcome(ticket, false, "STALE_ATTEMPT");
        return false;
    }

    @Transactional
    public Completion completeTask(Long taskId, Long agentId, String result, DecisionTicket ticket,
                                   WorkerDecisionAdapter.Snapshot snapshot) {
        TeamTaskEntity locked = null;
        if (ticket != null && ticket.mode() == DecisionMode.ACTIVE) {
            locked = lockWorkerAttempt(taskId, snapshot);
            if (locked == null) {
                decisionAdapter.outcome(ticket, false, "STALE_ATTEMPT");
                return new Completion(false, List.of(), null);
            }
        }
        Completion completed = completeTaskInternal(taskId, agentId, result, false, locked);
        if (decisionAdapter != null) decisionAdapter.outcome(ticket, completed.applied(), completed.status());
        return completed;
    }

    @Transactional
    public boolean failTask(Long taskId, String reason, DecisionTicket ticket, WorkerDecisionAdapter.Snapshot snapshot) {
        if (!allowWorkerMutation(taskId, ticket, snapshot)) return false;
        boolean applied = failTask(taskId, reason);
        if (decisionAdapter != null) decisionAdapter.outcome(ticket, applied, applied ? TeamTaskStatus.FAILED : "TRANSITION_REJECTED");
        return applied;
    }

    @Transactional
    public boolean requeueUnusableResult(Long taskId, String reason, DecisionTicket ticket,
                                        WorkerDecisionAdapter.Snapshot snapshot) {
        if (!allowWorkerMutation(taskId, ticket, snapshot)) return false;
        boolean applied = requeueUnusableResult(taskId, reason);
        if (decisionAdapter != null) decisionAdapter.outcome(ticket, applied, applied ? TeamTaskStatus.PENDING : "TRANSITION_REJECTED");
        return applied;
    }

    @Transactional
    public String settleUnusableResult(Long taskId, String reason, boolean retryAllowed, DecisionTicket ticket,
                                       WorkerDecisionAdapter.Snapshot snapshot) {
        if (!allowWorkerMutation(taskId, ticket, snapshot)) return null;
        String actual = retryAllowed && requeueUnusableResult(taskId, reason) ? TeamTaskStatus.PENDING
                : failTask(taskId, reason) ? TeamTaskStatus.FAILED : null;
        if (decisionAdapter != null) decisionAdapter.outcome(ticket, actual != null,
                actual == null ? "TRANSITION_REJECTED" : actual);
        return actual;
    }

    @Transactional
    public boolean parkWorkerCheckpoint(Long taskId, int percent, String step, DecisionTicket ticket,
                                        WorkerDecisionAdapter.Snapshot snapshot) {
        if (!allowWorkerMutation(taskId, ticket, snapshot)) return false;
        boolean applied = updateProgress(taskId, null, percent, step);
        if (decisionAdapter != null) decisionAdapter.outcome(ticket, applied,
                applied ? TeamTaskStatus.IN_PROGRESS : "TRANSITION_REJECTED");
        return applied;
    }

    @Transactional
    public boolean addWorkerDeliverable(WorkerDecisionAdapter.Snapshot snapshot, Long agentId, String name, String url) {
        if (snapshot == null) return false;
        TeamTaskEntity locked = lockWorkerAttempt(snapshot.taskId(), snapshot);
        if (locked == null) return false;
        addDeliverableInternal(locked, agentId, name, url);
        return true;
    }

    // ==================== creation ====================

    // Roster checks after a team-lock wait must see newly committed changes.
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TeamTaskEntity createTask(TeamTaskCreateCommand cmd) {
        teamService.lockTeam(cmd.getTeamId());
        AgentTeamEntity team = teamService.getTeam(cmd.getTeamId());
        if (team == null || !TeamService.STATUS_ACTIVE.equals(team.getStatus())) {
            throw new IllegalArgumentException("team not found or not active: " + cmd.getTeamId());
        }
        TeamDispatchPlan plan = null;
        TeamRunEntity run = null;
        if (cmd.getRunId() != null) {
            run = runService.requireRun(cmd.getRunId(), team.getWorkspaceId());
            if (!cmd.getTeamId().equals(run.getTeamId())) {
                throw new IllegalArgumentException("team task and run must belong to the same team");
            }
            plan = TeamDispatchPlan.from(run);
            if (!plan.subjects().isEmpty()) {
                String subject = cmd.getSubject() == null ? "" : cmd.getSubject().trim();
                if (!plan.subjects().contains(subject)) {
                    throw new IllegalArgumentException("Use an exact planned task title from " + plan.subjects());
                }
                if (cmd.getCreatedByAgentId() != null && TeamDispatchPlan.role(run, subject) != null) {
                    throw new IllegalStateException("The user selects this role on the progress card. Stage other assignments.");
                }
                cmd.setSubject(subject);
                TeamTaskEntity existing = runService.tasksForRun(run.getId()).stream()
                        .filter(task -> subject.equals(task.getSubject())).findFirst().orElse(null);
                if (existing != null) {
                    if (!Objects.equals(existing.getAssigneeAgentId(), cmd.getAssigneeAgentId())) {
                        throw new IllegalArgumentException("Planned task already assigned to another member");
                    }
                    return existing;
                }
            }
            if (!TeamRunStatus.PLANNING.equals(run.getStatus())) {
                throw new IllegalStateException("team run must be planning to accept tasks: " + cmd.getRunId());
            }
        }
        if (cmd.getSubject() == null || cmd.getSubject().isBlank()) {
            throw new IllegalArgumentException("subject is required");
        }
        Long assignee = cmd.getAssigneeAgentId();
        if (assignee == null) {
            throw new IllegalArgumentException(
                    "assignee is required — specify which team member should handle this task");
        }
        if (assignee.equals(team.getLeadAgentId())) {
            throw new IllegalArgumentException(
                    "cannot assign a task to the team lead; the lead orchestrates, members execute");
        }
        if (!teamService.isMember(cmd.getTeamId(), assignee)) {
            throw new IllegalArgumentException("assignee " + assignee + " is not a member of this team");
        }

        // Dependency edges can only reference pre-existing tasks and blockedBy is
        // immutable after creation, so the dependency graph is acyclic by
        // construction — adding an edit path for blockedBy would break this
        // invariant and require real cycle detection.
        List<Long> blockers = cmd.getBlockedBy() == null ? List.of() : cmd.getBlockedBy();
        for (Long blockerId : blockers) {
            TeamTaskEntity blocker = taskMapper.selectById(blockerId);
            if (blocker == null || !blocker.getTeamId().equals(cmd.getTeamId())) {
                throw new IllegalArgumentException("blocking task not found in this team: " + blockerId);
            }
            if (!Objects.equals(blocker.getRunId(), cmd.getRunId())) {
                throw new IllegalArgumentException("blocking task must belong to the same run: " + blockerId);
            }
            if (TeamTaskStatus.isTerminal(blocker.getStatus())) {
                throw new IllegalArgumentException("blocking task " + blockerId
                        + " is already " + blocker.getStatus()
                        + "; pass its result in the description instead of blocking on it");
            }
        }

        TeamTaskEntity task = new TeamTaskEntity();
        task.setTeamId(cmd.getTeamId());
        task.setRunId(cmd.getRunId());
        task.setTaskNumber(teamService.nextTaskNumber(cmd.getTeamId()));
        task.setSubject(cmd.getSubject());
        task.setDescription(cmd.getDescription());
        task.setStatus(blockers.isEmpty() ? TeamTaskStatus.PENDING : TeamTaskStatus.BLOCKED);
        task.setPriority(cmd.getPriority() == null ? 0 : cmd.getPriority());
        task.setTaskType(cmd.getTaskType() == null ? "general" : cmd.getTaskType());
        task.setAssigneeAgentId(assignee);
        task.setCreatedByAgentId(cmd.getCreatedByAgentId());
        task.setBlockedBy(blockers.isEmpty() ? null : toJsonIdArray(blockers));
        task.setRequireApproval(cmd.isRequireApproval());
        task.setDispatchCount(0);
        task.setLeadConversationId(cmd.getLeadConversationId());
        task.setUsername(cmd.getUsername());
        task.setChannel(cmd.getChannel());
        task.setMetadata(TeamTaskBriefing.capture(cmd, run == null ? null : run.getObjective()));
        taskMapper.insert(task);
        recordEvent(cmd.getTeamId(), task.getId(), TeamTaskEventEntity.CREATED,
                cmd.getCreatedByAgentId() != null ? AUTHOR_AGENT
                        : cmd.getUsername() != null ? AUTHOR_USER : AUTHOR_SYSTEM,
                cmd.getCreatedByAgentId() != null ? String.valueOf(cmd.getCreatedByAgentId())
                        : cmd.getUsername(),
                "assignee: agent " + assignee);
        log.info("Team {} task #{} created ({}), assignee={} status={}",
                cmd.getTeamId(), task.getTaskNumber(), task.getId(), assignee, task.getStatus());
        if (plan != null && plan.question() == null && !plan.subjects().isEmpty()
                && plan.unassigned(runService.tasksForRun(run.getId())).isEmpty()
                && runService.sealRunWithResult(run.getId(), team.getWorkspaceId()).transitioned()) {
            eventPublisher.publishEvent(new TeamTasksDelegatedEvent(team.getId()));
        }
        projectTask(task);
        return task;
    }

    // ==================== claim / assign ====================

    /**
     * Atomically claim a pending, unowned task. Exactly one caller wins; losers
     * get false. The WHERE clause is the mutex.
     */
    public boolean claimTask(Long taskId, Long agentId) {
        boolean claimed = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.PENDING)
                .isNull(TeamTaskEntity::getOwnerAgentId)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getOwnerAgentId, agentId)
                .set(TeamTaskEntity::getLockExpiresAt, newLease())) == 1;
        if (claimed) {
            projectTask(taskId);
        }
        return claimed;
    }

    /**
     * Assign a pending task to an agent (dispatch / admin path). Unlike claim,
     * this overrides a previously set owner but still requires pending status.
     */
    public boolean assignTask(Long taskId, Long agentId) {
        boolean assigned = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.PENDING)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getOwnerAgentId, agentId)
                .set(TeamTaskEntity::getReason, null)
                .set(TeamTaskEntity::getLockExpiresAt, newLease())) == 1;
        if (assigned) {
            projectTask(taskId);
        }
        return assigned;
    }

    /** Record the member conversation executing the task. */
    public void attachConversation(Long taskId, String conversationId) {
        taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .set(TeamTaskEntity::getConversationId, conversationId));
    }

    // ==================== completion lifecycle ====================

    /**
     * Complete a task with a result summary. A pending task is auto-claimed
     * first (single-call convenience; safe because the claim is atomic), but
     * only by its assignee — otherwise any team member could complete another
     * member's not-yet-dispatched task. When the task requires approval it
     * parks in in_review instead of completed.
     *
     * @return ids of dependent tasks released to pending by this completion
     */
    @Transactional
    public List<Long> completeTask(Long taskId, Long agentId, String result) {
        return completeTaskInternal(taskId, agentId, result, true, null).released();
    }

    private Completion completeTaskInternal(Long taskId, Long agentId, String result, boolean observe, TeamTaskEntity locked) {
        if (result != null && result.length() > MAX_RESULT_CHARS) {
            throw new IllegalArgumentException("result summary must not exceed " + MAX_RESULT_CHARS
                    + " characters; keep a concise summary here and put full content in your final reply"
                    + " or attach a deliverable");
        }
        TeamTaskEntity task = locked == null ? requireTask(taskId) : locked;
        if (TeamTaskStatus.PENDING.equals(task.getStatus()) && agentId != null) {
            if (task.getAssigneeAgentId() != null && !agentId.equals(task.getAssigneeAgentId())) {
                throw new IllegalStateException("task #" + task.getTaskNumber()
                        + " is assigned to another agent; only the assignee can claim and complete it");
            }
            claimTask(taskId, agentId);
            task = requireTask(taskId);
        }
        if (agentId != null && task.getOwnerAgentId() != null && !agentId.equals(task.getOwnerAgentId())) {
            throw new IllegalStateException("task #" + task.getTaskNumber()
                    + " is owned by another agent; only the owner can complete it");
        }
        boolean toReview = Boolean.TRUE.equals(task.getRequireApproval());
        String target = toReview ? TeamTaskStatus.IN_REVIEW : TeamTaskStatus.COMPLETED;
        int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getStatus, target)
                .set(TeamTaskEntity::getResult, result)
                .set(TeamTaskEntity::getLockExpiresAt, null)
                .set(TeamTaskEntity::getProgressPercent, 100));
        if (rows != 1) {
            if (locked != null) return new Completion(false, List.of(), "TRANSITION_REJECTED");
            throw new IllegalStateException("task #" + task.getTaskNumber()
                    + " is " + task.getStatus() + " and cannot be completed");
        }
        recordEvent(task.getTeamId(), taskId,
                toReview ? TeamTaskEventEntity.IN_REVIEW : TeamTaskEventEntity.COMPLETED,
                agentId != null ? AUTHOR_AGENT : AUTHOR_SYSTEM,
                agentId != null ? String.valueOf(agentId) : null, null);
        List<Long> released = toReview ? List.of() : releaseDependents(task);
        projectTask(task);
        if (observe && decisionAdapter != null && decisionAdapter.enabled()) decisionAdapter.observeCompletion(task, target);
        return new Completion(true, released, target);
    }

    /** Human approval of an in_review task; releases dependents. */
    @Transactional
    public List<Long> approveTask(Long taskId) {
        TeamTaskEntity task = requireTask(taskId);
        int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_REVIEW)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.COMPLETED));
        if (rows != 1) {
            throw new IllegalStateException("task #" + task.getTaskNumber() + " is not awaiting review");
        }
        List<Long> released = releaseDependents(task);
        projectTask(task);
        return released;
    }

    /** Human rejection of an in_review task; cancels it and releases dependents. */
    @Transactional
    public List<Long> rejectTask(Long taskId, String reason) {
        TeamTaskEntity task = requireTask(taskId);
        int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_REVIEW)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.CANCELLED)
                .set(TeamTaskEntity::getReason, reason));
        if (rows != 1) {
            throw new IllegalStateException("task #" + task.getTaskNumber() + " is not awaiting review");
        }
        List<Long> released = releaseDependents(task);
        projectTask(task);
        return released;
    }

    /** Fail a task (blocker escalation, runner error, circuit breaker). Does NOT release dependents. */
    public boolean failTask(Long taskId, String reason) {
        TeamTaskEntity task = taskMapper.selectById(taskId);
        boolean failed = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .in(TeamTaskEntity::getStatus,
                        TeamTaskStatus.PENDING, TeamTaskStatus.IN_PROGRESS, TeamTaskStatus.STALE)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.FAILED)
                .set(TeamTaskEntity::getReason, reason)
                .set(TeamTaskEntity::getLockExpiresAt, null)) == 1;
        if (failed) {
            recordEvent(task == null ? null : task.getTeamId(), taskId,
                    TeamTaskEventEntity.FAILED, AUTHOR_SYSTEM, null, reason);
            projectTask(taskId);
        }
        return failed;
    }

    /** Settle one admission timeout atomically against the worker attempt that observed it. */
    @Transactional
    public String settleQueueTimeout(WorkerDecisionAdapter.Snapshot snapshot, DecisionTicket ticket) {
        TeamTaskEntity task = lockWorkerAttempt(snapshot.taskId(), snapshot);
        String status = null;
        if (task != null) {
            String reason = TeamRunView.MODEL_QUEUE_TIMEOUT;
            JSONObject metadata = parseMetadata(task.getMetadata());
            if (!metadata.getBool("queueRetryUsed", false) && task.getDispatchCount() < MAX_DISPATCHES) {
                metadata.set("queueRetryUsed", true);
                recordEvent(task.getTeamId(), task.getId(), TeamTaskEventEntity.FAILED, AUTHOR_SYSTEM, null, reason);
                if (!requeueLocked(task, reason, metadata)) {
                    throw new IllegalStateException("Lost locked queue timeout transition");
                }
                status = TeamTaskStatus.PENDING;
            } else if (failTask(task.getId(), reason)) {
                status = TeamTaskStatus.FAILED;
            }
        }
        if (decisionAdapter != null) decisionAdapter.outcome(ticket, status != null, status == null ? "STALE_ATTEMPT" : status);
        return status;
    }

    /** Cancel a non-terminal task; releases dependents so siblings are not deadlocked. */
    @Transactional
    public List<Long> cancelTask(Long taskId, String reason) {
        TeamTaskEntity task = requireTask(taskId);
        int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .notIn(TeamTaskEntity::getStatus,
                        TeamTaskStatus.COMPLETED, TeamTaskStatus.FAILED, TeamTaskStatus.CANCELLED)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.CANCELLED)
                .set(TeamTaskEntity::getReason, reason)
                .set(TeamTaskEntity::getLockExpiresAt, null));
        if (rows != 1) {
            throw new IllegalStateException("task #" + task.getTaskNumber() + " is already terminal");
        }
        List<Long> released = releaseDependents(task);
        projectTask(task);
        return released;
    }

    /** Human-requested retry only: explicitly grants a fresh dispatch budget. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean retryTask(Long taskId) {
        return retryTask(taskId, true, null);
    }

    /** Lead retries share the original task's budget and retain failure feedback. */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean retryTaskFromLead(Long taskId) {
        return retryTask(taskId, false, null);
    }

    public record Recovery(Long runId, Integer revision, String information) {}

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public boolean recoverTask(Long taskId, Recovery recovery) {
        if (recovery.runId() == null || recovery.revision() == null || recovery.revision() < 0
                || (recovery.information() != null && recovery.information().length() > 2000)) {
            throw new IllegalArgumentException("Invalid recovery request");
        }
        return retryTask(taskId, true, recovery);
    }

    private boolean retryTask(Long taskId, boolean resetBudget, Recovery recovery) {
        // Serialize retries for this task before validating its current roster.
        // READ_COMMITTED ensures validation stays fresh after the team-lock wait;
        // historical failed tasks must not resurrect work for removed members.
        TeamTaskEntity task = taskMapper.selectOne(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getId, taskId).last("FOR UPDATE"));
        if (task == null || task.getStatus() == null || !TeamTaskStatus.RETRYABLE.contains(task.getStatus())) return false;
        teamService.lockTeam(task.getTeamId());
        AgentTeamEntity team = teamService.getTeam(task.getTeamId());
        if (team == null || !TeamService.STATUS_ACTIVE.equals(team.getStatus())
                || task.getAssigneeAgentId() == null
                || task.getAssigneeAgentId().equals(team.getLeadAgentId())
                || !teamService.isMember(task.getTeamId(), task.getAssigneeAgentId())) return false;
        var update = Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .in(TeamTaskEntity::getStatus, TeamTaskStatus.FAILED, TeamTaskStatus.STALE)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.PENDING)
                .set(TeamTaskEntity::getOwnerAgentId, null)
                .set(TeamTaskEntity::getLockExpiresAt, null);
        JSONObject metadata = parseMetadata(task.getMetadata());
        if (!resetBudget && TeamRunView.MODEL_QUEUE_TIMEOUT.equals(task.getReason())
                && metadata.getBool("queueRetryUsed", false)) return false;
        metadata.set("retryCount", metadata.getInt("retryCount", 0) + 1);
        if (task.getReason() != null) metadata.set("retryReason", task.getReason());
        if (recovery != null) {
            if (!Objects.equals(task.getRunId(), recovery.runId())
                    || !recovery.revision().equals(metadata.getInt("recoveryRevision", 0))) return false;
            metadata.set("recoveryRevision", recovery.revision() + 1);
            if (recovery.information() != null && !recovery.information().isBlank()) {
                String previous = metadata.getStr("recoveryInformation", "");
                String information = (previous + "\n" + recovery.information().strip()).strip();
                metadata.set("recoveryInformation", information.substring(Math.max(0, information.length() - 6000)));
            }
            update.set(TeamTaskEntity::getProgressStep, null)
                    .set(TeamTaskEntity::getProgressPercent, 0);
        }
        if (recovery != null || task.getReason() != null) {
            update.set(TeamTaskEntity::getMetadata, metadata.toString());
        }
        if (resetBudget) {
            update.set(TeamTaskEntity::getReason, null).set(TeamTaskEntity::getDispatchCount, 0);
        } else {
            // Refuse exhausted attempts before changing the run's conclusion.
            if (task.getDispatchCount() == null || task.getDispatchCount() >= MAX_DISPATCHES) return false;
            // Keep the cap in the same conditional UPDATE as the state transition;
            // a read/check/write sequence would allow concurrent retries to race.
            update.lt(TeamTaskEntity::getDispatchCount, MAX_DISPATCHES);
        }
        // A failed task can leave a terminal conclusion that projection won't reopen.
        // A stale lease keeps the run active and needs no extra run lock on ordinary retries.
        Long runId = task.getRunId();
        boolean resumeRun = runId != null && (recovery != null || TeamTaskStatus.FAILED.equals(task.getStatus()));
        if (resumeRun && !runService.resumeForRecovery(runId)) return false;
        boolean retried = taskMapper.update(null, update) == 1;
        if (!retried && resumeRun) {
            throw new IllegalStateException("Task retry lost its locked row: " + taskId);
        }
        if (retried) {
            projectTask(taskId);
        }
        return retried;
    }

    /**
     * Requeue an automatically dispatched task whose member result is unusable.
     * Unlike a manual retry this deliberately preserves {@code dispatchCount},
     * so the existing dispatch circuit breaker remains the hard upper bound.
     */
    @Transactional
    public boolean requeueUnusableResult(Long taskId, String reason) {
        TeamTaskEntity task = taskMapper.selectOne(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getId, taskId).last("FOR UPDATE"));
        if (task == null || !TeamTaskStatus.IN_PROGRESS.equals(task.getStatus())) return false;
        return requeueLocked(task, reason, parseMetadata(task.getMetadata()));
    }

    private boolean requeueLocked(TeamTaskEntity task, String reason, JSONObject metadata) {
        Long taskId = task.getId();
        metadata.set("retryCount", metadata.getInt("retryCount", 0) + 1);
        metadata.set("retryReason", reason);
        boolean requeued = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.PENDING)
                .set(TeamTaskEntity::getOwnerAgentId, null)
                .set(TeamTaskEntity::getLockExpiresAt, null)
                .set(TeamTaskEntity::getMetadata, metadata.toString())
                .set(TeamTaskEntity::getReason, reason)) == 1;
        if (requeued) {
            recordEvent(task.getTeamId(), taskId,
                    TeamTaskEventEntity.RETRIED, AUTHOR_SYSTEM, null, reason);
            projectTask(taskId);
        }
        return requeued;
    }

    // ==================== progress / comments ====================

    /** Update progress and renew the execution lease in one shot. */
    public boolean updateProgress(Long taskId, Long agentId, Integer percent, String step) {
        TeamTaskEntity task = taskMapper.selectById(taskId);
        boolean updated = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .eq(agentId != null, TeamTaskEntity::getOwnerAgentId, agentId)
                .set(percent != null, TeamTaskEntity::getProgressPercent, percent)
                .set(step != null, TeamTaskEntity::getProgressStep, step)
                .set(TeamTaskEntity::getLockExpiresAt, newLease())) == 1;
        if (updated) {
            recordEvent(task == null ? null : task.getTeamId(), taskId,
                    TeamTaskEventEntity.PROGRESS, AUTHOR_AGENT,
                    agentId != null ? String.valueOf(agentId) : null,
                    (percent != null ? percent + "%" : "") + (step != null ? " — " + step : ""));
            projectTask(taskId);
        }
        return updated;
    }

    /** Park a running worker task until its guarded tool call receives a human decision. */
    public boolean parkForToolApproval(Long taskId, String pendingId, String summary) {
        if (pendingId == null || pendingId.isBlank()) {
            throw new IllegalArgumentException("pending approval id is required");
        }
        TeamTaskEntity task = taskMapper.selectById(taskId);
        if (task == null) {
            return false;
        }
        JSONObject metadata;
        try {
            metadata = task.getMetadata() == null || task.getMetadata().isBlank()
                    ? new JSONObject() : JSONUtil.parseObj(task.getMetadata());
        } catch (RuntimeException invalid) {
            metadata = new JSONObject();
        }
        String detail = summary == null || summary.isBlank()
                ? "Tool approval required" : summary.strip();
        metadata.set("toolApproval", new JSONObject()
                .set("pendingId", pendingId)
                .set("summary", detail));
        boolean parked = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .in(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS,
                        TeamTaskStatus.AWAITING_APPROVAL)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.AWAITING_APPROVAL)
                .set(TeamTaskEntity::getReason, detail)
                .set(TeamTaskEntity::getMetadata, metadata.toString())
                .set(TeamTaskEntity::getLockExpiresAt, null)) == 1;
        if (parked) {
            recordEvent(task.getTeamId(), taskId, TeamTaskEventEntity.AWAITING_APPROVAL,
                    AUTHOR_SYSTEM, null, pendingId + " — " + detail);
            projectTask(taskId);
        }
        return parked;
    }

    /** Resume the exact guarded tool request currently recorded on a parked task. */
    public boolean resumeAfterToolApproval(Long taskId, String pendingId) {
        if (pendingId == null || pendingId.isBlank()) {
            throw new IllegalArgumentException("pending approval id is required");
        }
        TeamTaskEntity task = requireTask(taskId);
        if (!TeamTaskStatus.AWAITING_APPROVAL.equals(task.getStatus())) {
            throw new IllegalStateException("task #" + task.getTaskNumber()
                    + " is not awaiting tool approval");
        }
        JSONObject metadata = parseMetadata(task.getMetadata());
        JSONObject approval = metadata.getJSONObject("toolApproval");
        String currentPendingId = approval == null ? null : approval.getStr("pendingId");
        if (!pendingId.equals(currentPendingId)) {
            throw new IllegalStateException("tool approval is no longer current for task #"
                    + task.getTaskNumber());
        }
        approval.set("replayInProgress", true);
        metadata.set("toolApproval", approval);
        boolean resumed = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.AWAITING_APPROVAL)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getOwnerAgentId, task.getAssigneeAgentId())
                .set(TeamTaskEntity::getReason, null)
                .set(TeamTaskEntity::getMetadata, metadata.toString())
                .set(TeamTaskEntity::getLockExpiresAt, newLease())) == 1;
        if (resumed) {
            projectTask(taskId);
        }
        return resumed;
    }

    /** Settle a parked guarded tool request as denied without executing it. */
    public boolean denyToolApproval(Long taskId, String pendingId, String requester) {
        TeamTaskEntity task = requireTask(taskId);
        if (!TeamTaskStatus.AWAITING_APPROVAL.equals(task.getStatus())) {
            throw new IllegalStateException("task #" + task.getTaskNumber()
                    + " is not awaiting tool approval");
        }
        JSONObject metadata = parseMetadata(task.getMetadata());
        JSONObject approval = metadata.getJSONObject("toolApproval");
        if (approval == null || !Objects.equals(pendingId, approval.getStr("pendingId"))) {
            throw new IllegalStateException("tool approval is no longer current for task #"
                    + task.getTaskNumber());
        }
        metadata.remove("toolApproval");
        String reason = "Tool request denied by "
                + (requester == null || requester.isBlank() ? "user" : requester);
        boolean denied = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.AWAITING_APPROVAL)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.FAILED)
                .set(TeamTaskEntity::getReason, reason)
                .set(TeamTaskEntity::getMetadata, metadata.toString())
                .set(TeamTaskEntity::getLockExpiresAt, null)) == 1;
        if (denied) {
            recordEvent(task.getTeamId(), taskId, TeamTaskEventEntity.FAILED,
                    AUTHOR_USER, requester, reason);
            projectTask(taskId);
        }
        return denied;
    }

    /** Durably stage a successful replay before consuming its approval. */
    public boolean stageToolReplayResult(Long taskId, String pendingId, String reply) {
        TeamTaskEntity task = requireTask(taskId);
        JSONObject metadata = parseMetadata(task.getMetadata());
        JSONObject currentApproval = metadata.getJSONObject("toolApproval");
        boolean settled = isReplaySettled(task);
        if ((!settled && !TeamTaskStatus.IN_PROGRESS.equals(task.getStatus()))
                || currentApproval == null
                || (settled && !currentApproval.getBool("replayInProgress", false))
                || !Objects.equals(pendingId, currentApproval.getStr("pendingId"))) {
            throw new IllegalStateException("tool approval is no longer current for task #"
                    + task.getTaskNumber());
        }
        JSONObject approval = new JSONObject()
                .set("pendingId", pendingId)
                .set("summary", "Approved tool completed; finalizing result")
                .set("replayResult", truncate(reply == null ? "" : reply,
                        MAX_STAGED_REPLAY_RESULT_CHARS));
        metadata.set("toolApproval", approval);
        var update = Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, task.getStatus())
                .eq(TeamTaskEntity::getMetadata, task.getMetadata())
                .set(TeamTaskEntity::getMetadata, metadata.toString());
        if (!settled) {
            update.set(TeamTaskEntity::getStatus, TeamTaskStatus.AWAITING_APPROVAL)
                    .set(TeamTaskEntity::getReason, "Approved tool completed; finalizing result")
                    .set(TeamTaskEntity::getLockExpiresAt, null);
        }
        boolean staged = taskMapper.update(null, update) == 1;
        if (staged) {
            projectTask(taskId);
        }
        return staged;
    }

    /** Park a failed replay without allowing an automatic second execution. */
    public boolean parkToolReplayUncertain(Long taskId, String pendingId, String detail) {
        TeamTaskEntity task = requireTask(taskId);
        JSONObject metadata = parseMetadata(task.getMetadata());
        JSONObject approval = metadata.getJSONObject("toolApproval");
        if (approval == null || !Objects.equals(pendingId, approval.getStr("pendingId"))) {
            return false;
        }
        approval.set("replayInProgress", false);
        approval.set("replayOutcomeUncertain", true);
        approval.set("summary", detail);
        metadata.set("toolApproval", approval);
        boolean parked = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.AWAITING_APPROVAL)
                .set(TeamTaskEntity::getReason, detail)
                .set(TeamTaskEntity::getMetadata, metadata.toString())
                .set(TeamTaskEntity::getLockExpiresAt, null)) == 1;
        if (parked) {
            recordEvent(task.getTeamId(), taskId, TeamTaskEventEntity.AWAITING_APPROVAL,
                    AUTHOR_SYSTEM, null, detail);
            projectTask(taskId);
        }
        return parked;
    }

    public String stagedToolReplayResult(TeamTaskEntity task) {
        JSONObject approval = task == null ? null : parseMetadata(task.getMetadata())
                .getJSONObject("toolApproval");
        return approval != null && approval.containsKey("replayResult")
                ? approval.getStr("replayResult", "") : null;
    }

    public boolean isToolReplayMessagePersisted(TeamTaskEntity task) {
        JSONObject approval = task == null ? null : parseMetadata(task.getMetadata())
                .getJSONObject("toolApproval");
        return approval != null && approval.getBool("messagePersisted", false);
    }

    public boolean isToolReplayOutcomeUncertain(TeamTaskEntity task) {
        JSONObject approval = task == null ? null : parseMetadata(task.getMetadata())
                .getJSONObject("toolApproval");
        return approval != null && approval.getBool("replayOutcomeUncertain", false);
    }

    public boolean markToolReplayMessagePersisted(Long taskId, String pendingId) {
        TeamTaskEntity task = requireTask(taskId);
        JSONObject metadata = parseMetadata(task.getMetadata());
        JSONObject approval = metadata.getJSONObject("toolApproval");
        if ((!TeamTaskStatus.AWAITING_APPROVAL.equals(task.getStatus()) && !isReplaySettled(task))
                || approval == null || !approval.containsKey("replayResult")
                || approval.getBool("messagePersisted", false) || !Objects.equals(pendingId, approval.getStr("pendingId"))) {
            return false;
        }
        approval.set("messagePersisted", true);
        metadata.set("toolApproval", approval);
        return taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, task.getStatus())
                .eq(TeamTaskEntity::getMetadata, task.getMetadata())
                .set(TeamTaskEntity::getMetadata, metadata.toString())) == 1;
    }

    static boolean isReplaySettled(TeamTaskEntity task) {
        return task != null && (TeamTaskStatus.COMPLETED.equals(task.getStatus())
                || TeamTaskStatus.IN_REVIEW.equals(task.getStatus()));
    }

    boolean clearSettledReplay(Long taskId, String pendingId) {
        TeamTaskEntity task = requireTask(taskId);
        JSONObject metadata = parseMetadata(task.getMetadata());
        JSONObject approval = metadata.getJSONObject("toolApproval");
        if (!isReplaySettled(task) || approval == null || !approval.containsKey("replayResult")
                || !Objects.equals(pendingId, approval.getStr("pendingId"))) {
            return false;
        }
        metadata.remove("toolApproval");
        return taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, task.getStatus())
                .eq(TeamTaskEntity::getMetadata, task.getMetadata())
                .set(TeamTaskEntity::getMetadata, metadata.toString())) == 1;
    }

    /** Stop an already-claimed replay after a failed execution attempt. */
    public boolean abortClaimedToolReplay(Long taskId, String pendingId, String requester) {
        TeamTaskEntity task = requireTask(taskId);
        if (!TeamTaskStatus.AWAITING_APPROVAL.equals(task.getStatus())) {
            throw new IllegalStateException("task #" + task.getTaskNumber()
                    + " is not awaiting replay recovery");
        }
        JSONObject metadata = parseMetadata(task.getMetadata());
        JSONObject approval = metadata.getJSONObject("toolApproval");
        if (approval == null || !Objects.equals(pendingId, approval.getStr("pendingId"))
                || approval.containsKey("replayResult")) {
            throw new IllegalStateException("tool replay is no longer abortable for task #"
                    + task.getTaskNumber());
        }
        metadata.remove("toolApproval");
        String actor = requester == null || requester.isBlank() ? "user" : requester;
        String reason = "Approved tool replay aborted by " + actor
                + "; the previous execution outcome may be uncertain";
        boolean aborted = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.AWAITING_APPROVAL)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.FAILED)
                .set(TeamTaskEntity::getReason, reason)
                .set(TeamTaskEntity::getMetadata, metadata.toString())
                .set(TeamTaskEntity::getLockExpiresAt, null)) == 1;
        if (aborted) {
            recordEvent(task.getTeamId(), taskId, TeamTaskEventEntity.FAILED,
                    AUTHOR_USER, requester, reason);
            projectTask(taskId);
        }
        return aborted;
    }

    private static String truncate(String value, int maxChars) {
        return value.length() <= maxChars ? value : value.substring(0, maxChars);
    }

    /** Reopen a settled worker task for one deliberate, task-scoped follow-up turn. */
    public boolean resumeForWorkerFeedback(Long taskId) {
        TeamTaskEntity task = requireTask(taskId);
        if (TeamTaskStatus.IN_PROGRESS.equals(task.getStatus())) {
            throw new IllegalStateException("worker task is already running");
        }
        if (TeamTaskStatus.AWAITING_APPROVAL.equals(task.getStatus())) {
            throw new IllegalStateException("resolve the pending tool approval before sending feedback");
        }
        if (TeamTaskStatus.CANCELLED.equals(task.getStatus())
                || TeamTaskStatus.PENDING.equals(task.getStatus())
                || TeamTaskStatus.BLOCKED.equals(task.getStatus())) {
            throw new IllegalStateException("task #" + task.getTaskNumber()
                    + " cannot accept worker feedback while " + task.getStatus());
        }
        boolean resumed = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .in(TeamTaskEntity::getStatus, TeamTaskStatus.COMPLETED, TeamTaskStatus.FAILED,
                        TeamTaskStatus.STALE, TeamTaskStatus.IN_REVIEW)
                .set(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getOwnerAgentId, task.getAssigneeAgentId())
                .set(TeamTaskEntity::getReason, null)
                .set(TeamTaskEntity::getLockExpiresAt, newLease())) == 1;
        if (resumed) {
            projectTask(taskId);
        }
        return resumed;
    }

    private static JSONObject parseMetadata(String raw) {
        if (raw == null || raw.isBlank()) {
            return new JSONObject();
        }
        try {
            return JSONUtil.parseObj(raw);
        } catch (RuntimeException invalid) {
            return new JSONObject();
        }
    }

    /** Extend the execution lease (runner heartbeat). */
    public void renewLock(Long taskId) {
        taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .set(TeamTaskEntity::getLockExpiresAt, newLease()));
    }

    /**
     * Add a comment. A blocker comment on an in_progress task auto-fails the
     * task; the caller (dispatch layer) is responsible for escalating to the
     * lead when this returns true.
     *
     * @return true when the comment was a blocker that failed the task
     */
    @Transactional
    public synchronized boolean addComment(Long taskId, String authorType, String authorId,
                                            String commentType, String content) {
        TeamTaskEntity task = requireTask(taskId);
        String normalizedType = commentType == null ? COMMENT_NOTE : commentType;
        String checkpointKey = checkpointEvidenceKey(content);
        if (COMMENT_NOTE.equals(normalizedType)
                && checkpointKey != null
                && checkpointTerminalTag(task) != null
                && hasCheckpointEvidence(taskId, checkpointKey)) {
            log.debug("Skipped duplicate checkpoint evidence {} on team task {}",
                    checkpointKey, taskId);
            return false;
        }
        TeamTaskCommentEntity comment = new TeamTaskCommentEntity();
        comment.setTaskId(taskId);
        comment.setTeamId(task.getTeamId());
        comment.setAuthorType(authorType);
        comment.setAuthorId(authorId);
        comment.setCommentType(normalizedType);
        comment.setContent(content);
        commentMapper.insert(comment);
        recordEvent(task.getTeamId(), taskId,
                COMMENT_BLOCKER.equals(comment.getCommentType())
                        ? TeamTaskEventEntity.BLOCKER : TeamTaskEventEntity.COMMENT,
                authorType, authorId, content);

        if (COMMENT_BLOCKER.equals(comment.getCommentType())) {
            boolean failed = failTask(taskId, "blocked: " + content);
            if (failed) {
                log.info("Team task {} auto-failed by blocker comment from {}:{}",
                        taskId, authorType, authorId);
            }
            return failed;
        }
        return false;
    }

    public List<TeamTaskCommentEntity> listComments(Long taskId) {
        return commentMapper.selectList(Wrappers.<TeamTaskCommentEntity>lambdaQuery()
                .eq(TeamTaskCommentEntity::getTaskId, taskId)
                .orderByAsc(TeamTaskCommentEntity::getCreateTime));
    }

    /** Persist a note once, using a semantic checkpoint key when present. */
    @Transactional
    public synchronized boolean addCommentOnce(Long taskId, String authorType, String authorId,
                                               String commentType, String content) {
        String checkpointKey = checkpointEvidenceKey(content);
        boolean exists = checkpointKey == null
                ? hasExactComment(taskId, content)
                : hasCheckpointEvidence(taskId, checkpointKey);
        if (exists) {
            return false;
        }
        addComment(taskId, authorType, authorId, commentType, content);
        return true;
    }

    private boolean hasExactComment(Long taskId, String content) {
        Long existing = commentMapper.selectCount(Wrappers.<TeamTaskCommentEntity>lambdaQuery()
                .eq(TeamTaskCommentEntity::getTaskId, taskId)
                .eq(TeamTaskCommentEntity::getContent, content));
        return existing != null && existing > 0;
    }

    private boolean hasCheckpointEvidence(Long taskId, String checkpointKey) {
        Long existing = commentMapper.selectCount(Wrappers.<TeamTaskCommentEntity>lambdaQuery()
                .eq(TeamTaskCommentEntity::getTaskId, taskId)
                .like(TeamTaskCommentEntity::getContent, checkpointKey));
        return existing != null && existing > 0;
    }

    static String checkpointEvidenceKey(String content) {
        if (content == null || content.isBlank()) {
            return null;
        }
        Matcher matcher = Pattern.compile("(?i)\\[checkpoint:(R\\d{3,})]\\s*acknowledged")
                .matcher(content);
        return matcher.find()
                ? "[checkpoint:" + matcher.group(1).toUpperCase() + "] acknowledged"
                : null;
    }

    // ==================== timeline events ====================

    /** Timeline detail cap, matching the column width. */
    static final int MAX_EVENT_DETAIL_CHARS = 1000;

    /**
     * Record a lifecycle moment on the task's timeline. Best-effort side
     * channel: any failure is logged and swallowed — a missing timeline row
     * is acceptable, a task transition broken by the audit trail is not.
     */
    public void recordEvent(Long teamId, Long taskId, String eventType,
                            String actorType, String actorId, String detail) {
        try {
            TeamTaskEventEntity event = new TeamTaskEventEntity();
            event.setTeamId(teamId);
            event.setTaskId(taskId);
            event.setEventType(eventType);
            event.setActorType(actorType);
            event.setActorId(actorId);
            event.setDetail(detail == null || detail.length() <= MAX_EVENT_DETAIL_CHARS
                    ? detail : detail.substring(0, MAX_EVENT_DETAIL_CHARS));
            eventMapper.insert(event);
        } catch (Exception e) {
            log.warn("Team task {} timeline event '{}' not recorded: {}",
                    taskId, eventType, e.getMessage());
        }
    }

    /** The task's timeline, oldest first. */
    public List<TeamTaskEventEntity> listEvents(Long taskId) {
        return eventMapper.selectList(Wrappers.<TeamTaskEventEntity>lambdaQuery()
                .eq(TeamTaskEventEntity::getTaskId, taskId)
                .orderByAsc(TeamTaskEventEntity::getCreateTime)
                .orderByAsc(TeamTaskEventEntity::getId));
    }

    // ==================== deliverables ====================

    /** Maximum deliverables per task; the board is a summary surface, not a file store. */
    static final int MAX_DELIVERABLES = 10;

    /** Download-path prefix of the generated-file cache — the only accepted deliverable URL form. */
    static final String GENERATED_FILE_PATH = "/api/v1/files/generated/";

    /** A produced-file reference surfaced on the task card. */
    public record Deliverable(String name, String url, String time) {
    }

    /**
     * Attach a produced-file reference to the task, stored under the
     * "deliverables" key of the task's metadata JSON.
     *
     * Single-writer assumption: only the task owner's run thread calls this
     * (tool-side gating) and no other code path writes metadata, so a plain
     * read-modify-write is safe. If a second metadata writer ever appears,
     * switch to a SQL-level JSON merge or optimistic locking.
     */
    @Transactional
    public void addDeliverable(Long taskId, Long agentId, String name, String url) {
        addDeliverableInternal(requireTask(taskId), agentId, name, url);
    }

    private void addDeliverableInternal(TeamTaskEntity task, Long agentId, String name, String url) {
        Long taskId = task.getId();
        if (TeamTaskStatus.isTerminal(task.getStatus())) {
            throw new IllegalStateException("task #" + task.getTaskNumber() + " is "
                    + task.getStatus() + "; deliverables can only be attached while it is active");
        }
        if (agentId != null && task.getOwnerAgentId() != null
                && !agentId.equals(task.getOwnerAgentId())) {
            throw new IllegalStateException("task #" + task.getTaskNumber()
                    + " is owned by another agent; only the owner can attach deliverables");
        }
        if (name == null || name.isBlank() || url == null || url.isBlank()) {
            throw new IllegalArgumentException("both name and url are required for a deliverable");
        }
        String trimmedUrl = url.trim();
        if (!isGeneratedFileUrl(trimmedUrl)) {
            throw new IllegalArgumentException("url must be a " + GENERATED_FILE_PATH
                    + " download link produced by a render tool; external links are not accepted");
        }

        JSONObject metadata = task.getMetadata() == null || task.getMetadata().isBlank()
                ? new JSONObject()
                : JSONUtil.parseObj(task.getMetadata());
        JSONArray deliverables = metadata.getJSONArray("deliverables");
        if (deliverables == null) {
            deliverables = new JSONArray();
        }
        for (Object item : deliverables) {
            if (item instanceof JSONObject existing
                    && trimmedUrl.equals(existing.getStr("url"))) {
                log.debug("Team task {} deliverable already attached: {}", taskId, trimmedUrl);
                return;
            }
        }
        if (deliverables.size() >= MAX_DELIVERABLES) {
            throw new IllegalStateException("task #" + task.getTaskNumber() + " already has "
                    + MAX_DELIVERABLES + " deliverables; consolidate outputs instead of adding more");
        }
        deliverables.add(new JSONObject()
                .set("name", name.trim())
                .set("url", trimmedUrl)
                .set("time", LocalDateTime.now().toString()));
        metadata.set("deliverables", deliverables);
        taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .set(TeamTaskEntity::getMetadata, metadata.toString()));
        recordEvent(task.getTeamId(), taskId, TeamTaskEventEntity.DELIVERABLE,
                AUTHOR_AGENT, agentId != null ? String.valueOf(agentId) : null, name.trim());
        log.info("Team task {} deliverable attached: {}", taskId, name.trim());
    }

    /** Parse the task's deliverable list; empty on missing/malformed metadata. */
    public List<Deliverable> listDeliverables(TeamTaskEntity task) {
        if (task == null || task.getMetadata() == null || task.getMetadata().isBlank()) {
            return List.of();
        }
        try {
            JSONArray arr = JSONUtil.parseObj(task.getMetadata())
                    .getJSONArray("deliverables");
            if (arr == null) {
                return List.of();
            }
            List<Deliverable> result = new ArrayList<>();
            for (Object entry : arr) {
                JSONObject obj = (JSONObject) entry;
                result.add(new Deliverable(obj.getStr("name"), obj.getStr("url"), obj.getStr("time")));
            }
            return result;
        } catch (Exception e) {
            return List.of();
        }
    }

    /** Accept the cache's relative download path, or an absolute URL whose path is one. */
    private static boolean isGeneratedFileUrl(String url) {
        if (url.startsWith(GENERATED_FILE_PATH)) {
            return true;
        }
        if (url.startsWith("http://") || url.startsWith("https://")) {
            try {
                String path = URI.create(url).getPath();
                return path != null && path.startsWith(GENERATED_FILE_PATH);
            } catch (Exception e) {
                return false;
            }
        }
        return false;
    }

    // ==================== dispatch support ====================

    /**
     * Reserve one dispatch attempt. Returns false — and auto-fails the task —
     * once the circuit-breaker cap is exhausted, so a task that keeps bouncing
     * cannot loop forever.
     */
    @Transactional
    public boolean tryAcquireDispatch(Long taskId) {
        int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                .eq(TeamTaskEntity::getId, taskId)
                .lt(TeamTaskEntity::getDispatchCount, MAX_DISPATCHES)
                .setSql("dispatch_count = dispatch_count + 1"));
        if (rows == 1) {
            return true;
        }
        boolean failed = failTask(taskId, "dispatch circuit breaker: exceeded "
                + MAX_DISPATCHES + " attempts");
        if (failed) {
            log.warn("Team task {} auto-failed by dispatch circuit breaker", taskId);
        }
        return false;
    }

    /**
     * Pending tasks eligible for dispatch, priority first. The dispatch layer
     * picks at most one per assignee so a member never runs two tasks at once.
     */
    public List<TeamTaskEntity> findDispatchable(Long teamId) {
        List<TeamTaskEntity> candidates = taskMapper.selectList(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getTeamId, teamId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.PENDING)
                .isNotNull(TeamTaskEntity::getAssigneeAgentId)
                .orderByDesc(TeamTaskEntity::getPriority)
                .orderByAsc(TeamTaskEntity::getCreateTime));
        Set<Long> runIds = candidates.stream()
                .map(TeamTaskEntity::getRunId)
                .filter(Objects::nonNull)
                .collect(Collectors.toSet());
        Set<Long> planningRunIds = runService.findPlanningRunIds(runIds);
        return candidates.stream()
                .filter(task -> task.getRunId() == null || !planningRunIds.contains(task.getRunId()))
                .toList();
    }

    /** Whether the agent is already executing a task in this team. */
    public boolean hasActiveTask(Long teamId, Long agentId) {
        return taskMapper.selectCount(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getTeamId, teamId)
                .eq(TeamTaskEntity::getOwnerAgentId, agentId)
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)) > 0;
    }

    /**
     * Mark in_progress tasks whose lease expired as stale. Returns the affected
     * tasks so a scheduler can escalate or retry them.
     */
    @Transactional
    public List<TeamTaskEntity> recoverStaleTasks() {
        List<TeamTaskEntity> expired = taskMapper.selectList(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                .isNotNull(TeamTaskEntity::getLockExpiresAt)
                .lt(TeamTaskEntity::getLockExpiresAt, LocalDateTime.now()));
        int staleCount = 0;
        int uncertainReplayCount = 0;
        for (TeamTaskEntity task : expired) {
            JSONObject metadata = parseMetadata(task.getMetadata());
            JSONObject approval = metadata.getJSONObject("toolApproval");
            if (approval != null && approval.getBool("replayInProgress", false)) {
                approval.set("replayInProgress", false);
                approval.set("replayOutcomeUncertain", true);
                approval.set("summary", "Approved tool replay was interrupted; outcome is uncertain");
                metadata.set("toolApproval", approval);
                String reason = "Approved tool replay lease expired; stop the replay or verify its outcome manually";
                int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                        .eq(TeamTaskEntity::getId, task.getId())
                        .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                        .set(TeamTaskEntity::getStatus, TeamTaskStatus.AWAITING_APPROVAL)
                        .set(TeamTaskEntity::getReason, reason)
                        .set(TeamTaskEntity::getMetadata, metadata.toString())
                        .set(TeamTaskEntity::getLockExpiresAt, null));
                if (rows == 1) {
                    uncertainReplayCount++;
                    recordEvent(task.getTeamId(), task.getId(),
                            TeamTaskEventEntity.AWAITING_APPROVAL,
                            AUTHOR_SYSTEM, null, reason);
                    projectTask(task);
                }
                continue;
            }
            int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                    .eq(TeamTaskEntity::getId, task.getId())
                    .eq(TeamTaskEntity::getStatus, TeamTaskStatus.IN_PROGRESS)
                    .set(TeamTaskEntity::getStatus, TeamTaskStatus.STALE)
                    .set(TeamTaskEntity::getReason, "execution lease expired"));
            if (rows == 1) {
                staleCount++;
                recordEvent(task.getTeamId(), task.getId(), TeamTaskEventEntity.STALE,
                        AUTHOR_SYSTEM, null, "execution lease expired");
                projectTask(task);
            }
        }
        if (staleCount > 0 || uncertainReplayCount > 0) {
            log.warn("Recovered expired team task leases: stale={}, replayOutcomeUncertain={}",
                    staleCount, uncertainReplayCount);
        }
        return expired;
    }

    // ==================== queries ====================

    public TeamTaskEntity getTask(Long taskId) {
        return taskMapper.selectById(taskId);
    }

    public List<TeamTaskEntity> listTasksByRun(Long runId) {
        return taskMapper.selectList(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getRunId, runId)
                .orderByAsc(TeamTaskEntity::getTaskNumber));
    }

    /**
     * Tasks created from a delegated plan's steps, ordered by creation. The
     * plan linkage lives in the task metadata JSON ({@code "planId"} written
     * as a string), matched with a LIKE — team boards are small and the
     * pattern includes the quoted key, so false positives are not a concern.
     */
    public List<TeamTaskEntity> listTasksByPlan(Long teamId, Long planId) {
        return taskMapper.selectList(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getTeamId, teamId)
                .like(TeamTaskEntity::getMetadata, "\"planId\":\"" + planId + "\"")
                .orderByAsc(TeamTaskEntity::getCreateTime));
    }

    /**
     * Locate the team's dedicated long-running checkpoint tracker, even when
     * the current checkpoint belongs to a later run. Highest priority and
     * newest creation win when historical tests left more than one candidate.
     */
    public Optional<TeamTaskEntity> findCheckpointTracker(Long teamId) {
        return Optional.ofNullable(taskMapper.selectOne(
                Wrappers.<TeamTaskEntity>lambdaQuery()
                        .eq(TeamTaskEntity::getTeamId, teamId)
                        .and(candidate -> candidate
                                .like(TeamTaskEntity::getSubject, "共享跟踪")
                                .or().like(TeamTaskEntity::getSubject, "检查点")
                                .or().like(TeamTaskEntity::getSubject, "checkpoint"))
                        .orderByDesc(TeamTaskEntity::getPriority)
                        .orderByDesc(TeamTaskEntity::getCreateTime)
                        .last("LIMIT 1")));
    }

    /** Terminal checkpoint tag declared by a long-running tracker, e.g. R300. */
    public String checkpointTerminalTag(TeamTaskEntity task) {
        if (task == null) {
            return null;
        }
        String description = task.getDescription() == null ? "" : task.getDescription();
        int contextStart = description.indexOf("[Plan context]");
        if (contextStart >= 0) {
            description = description.substring(0, contextStart);
        }
        String text = (task.getSubject() == null ? "" : task.getSubject()) + " " + description;
        String lower = text.toLowerCase();
        if (!text.contains("共享跟踪") && !text.contains("检查点")
                && !lower.contains("checkpoint")) {
            return null;
        }
        Matcher matcher = CHECKPOINT_RANGE.matcher(text);
        return matcher.find() ? "R" + matcher.group(2) : null;
    }

    public List<TeamTaskEntity> listTasks(Long teamId, List<String> statuses) {
        return listTasks(teamId, statuses, null, null);
    }

    /**
     * Board query with optional windowing. Terminal columns grow without
     * bound on long-lived teams, so the UI pages them (newest first) while
     * active columns stay unwindowed. LIMIT/OFFSET is valid across all three
     * supported dialects.
     */
    public List<TeamTaskEntity> listTasks(Long teamId, List<String> statuses,
                                          Integer limit, Integer offset) {
        return listTasks(teamId, statuses, limit, offset, null);
    }

    /** Board query optionally scoped to one run to avoid mixing history. */
    public List<TeamTaskEntity> listTasks(Long teamId, List<String> statuses,
                                          Integer limit, Integer offset, Long runId) {
        return taskMapper.selectList(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getTeamId, teamId)
                .eq(runId != null, TeamTaskEntity::getRunId, runId)
                .in(statuses != null && !statuses.isEmpty(), TeamTaskEntity::getStatus, statuses)
                .orderByDesc(TeamTaskEntity::getPriority)
                .orderByDesc(TeamTaskEntity::getCreateTime)
                .last(limit != null,
                        "LIMIT " + (limit == null ? 0 : Math.max(1, limit))
                                + " OFFSET " + (offset == null ? 0 : Math.max(0, offset))));
    }

    /** Per-status task counts for the board header, computed in the database. */
    public Map<String, Long> countByStatus(Long teamId) {
        return countByStatus(teamId, null);
    }

    public Map<String, Long> countByStatus(Long teamId, Long runId) {
        Map<String, Long> counts = new HashMap<>();
        taskMapper.selectMaps(Wrappers.<TeamTaskEntity>query()
                        .select("status", "count(*) as cnt")
                        .eq("team_id", teamId)
                        .eq(runId != null, "run_id", runId)
                        .eq("deleted", 0)
                        .groupBy("status"))
                .forEach(row -> counts.put(String.valueOf(row.get("status")),
                        ((Number) row.get("cnt")).longValue()));
        return counts;
    }

    // ==================== dependency release ====================

    /**
     * Release tasks blocked on the given task once ALL of their blockers have
     * reached a releasing status (completed / cancelled). Failed blockers keep
     * dependents blocked — a retry may still succeed.
     *
     * @return ids of tasks transitioned from blocked to pending
     */
    List<Long> releaseDependents(TeamTaskEntity finished) {
        List<TeamTaskEntity> blocked = taskMapper.selectList(Wrappers.<TeamTaskEntity>lambdaQuery()
                .eq(TeamTaskEntity::getTeamId, finished.getTeamId())
                .eq(TeamTaskEntity::getStatus, TeamTaskStatus.BLOCKED));
        if (blocked.isEmpty()) {
            return List.of();
        }
        List<Long> released = new ArrayList<>();
        for (TeamTaskEntity candidate : blocked) {
            List<Long> blockerIds = parseIdArray(candidate.getBlockedBy());
            if (!blockerIds.contains(finished.getId())) {
                continue;
            }
            boolean allReleased = blockerIds.stream().allMatch(id -> {
                if (Objects.equals(id, finished.getId())) {
                    return true;
                }
                TeamTaskEntity blocker = taskMapper.selectById(id);
                // A vanished blocker must not deadlock its dependents forever.
                return blocker == null
                        || TeamTaskStatus.RELEASES_DEPENDENTS.contains(blocker.getStatus());
            });
            if (!allReleased) {
                continue;
            }
            int rows = taskMapper.update(null, Wrappers.<TeamTaskEntity>lambdaUpdate()
                    .eq(TeamTaskEntity::getId, candidate.getId())
                    .eq(TeamTaskEntity::getStatus, TeamTaskStatus.BLOCKED)
                    .set(TeamTaskEntity::getStatus, TeamTaskStatus.PENDING));
            if (rows == 1) {
                released.add(candidate.getId());
                projectTask(candidate);
            }
        }
        if (!released.isEmpty()) {
            log.info("Task {} released {} dependent task(s): {}",
                    finished.getId(), released.size(), released);
        }
        return released;
    }

    // ==================== helpers ====================

    private TeamTaskEntity requireTask(Long taskId) {
        TeamTaskEntity task = taskMapper.selectById(taskId);
        if (task == null) {
            throw new IllegalArgumentException("team task not found: " + taskId);
        }
        return task;
    }

    private void projectTask(Long taskId) {
        try {
            projectionScheduler.scheduleTask(taskId);
        } catch (RuntimeException error) {
            log.warn("Team run projection failed after task {} changed: {}", taskId, error.getMessage());
        }
    }

    private void projectTask(TeamTaskEntity task) {
        if (task == null || task.getRunId() == null) {
            return;
        }
        try {
            projectionScheduler.scheduleRun(task.getRunId());
        } catch (RuntimeException error) {
            log.warn("Team run {} projection failed after task {} changed: {}",
                    task.getRunId(), task.getId(), error.getMessage());
        }
    }

    private static LocalDateTime newLease() {
        return LocalDateTime.now().plusMinutes(LOCK_MINUTES);
    }

    /** Ids are serialized as JSON strings to stay safe across the JS frontend. */
    private static String toJsonIdArray(List<Long> ids) {
        return JSONUtil.toJsonStr(ids.stream().map(String::valueOf).toList());
    }

    public static List<Long> parseIdArray(String json) {
        if (json == null || json.isBlank()) {
            return Collections.emptyList();
        }
        try {
            return JSONUtil.toList(json, String.class).stream()
                    .map(Long::valueOf)
                    .toList();
        } catch (Exception e) {
            return Collections.emptyList();
        }
    }
}
