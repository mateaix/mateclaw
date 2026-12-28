package vip.mate.team.model;

import java.time.LocalDateTime;
import java.util.LinkedHashSet;
import java.util.List;

/** Stable read projection for a team run and its tasks. */
public record TeamRunView(
        Long id,
        Long teamId,
        Long workspaceId,
        Long leadAgentId,
        String leadConversationId,
        Long originMessageId,
        String title,
        String objective,
        String status,
        String finalSummary,
        String stopReason,
        String metadata,
        LocalDateTime startedAt,
        LocalDateTime completedAt,
        LocalDateTime createTime,
        LocalDateTime updateTime,
        String projectionCompleteness,
        String outcomeQuality,
        List<Deliverable> deliverables,
        List<MemberContribution> contributions,
        List<AttentionItem> attentionItems,
        Liveness liveness,
        Metrics metrics,
        Progress progress,
        List<Task> tasks,
        List<MemberActivity> memberActivity
) {

    /** Compatibility constructor retained while clients adopt the canonical projection fields. */
    public TeamRunView(Long id, Long teamId, Long workspaceId, Long leadAgentId,
                       String leadConversationId, Long originMessageId, String title,
                       String objective, String status, String finalSummary, String stopReason,
                       String metadata, LocalDateTime startedAt, LocalDateTime completedAt,
                       LocalDateTime createTime, LocalDateTime updateTime, Progress progress,
                       List<Task> tasks) {
        this(id, teamId, workspaceId, leadAgentId, leadConversationId, originMessageId, title,
                objective, status, finalSummary, stopReason, metadata, startedAt, completedAt,
                createTime, updateTime, "full", null, List.of(), List.of(), List.of(), null, null,
                progress, tasks, List.of());
    }

    public static final String MODEL_QUEUE_TIMEOUT = "MODEL_QUEUE_TIMEOUT";

    public record MemberActivity(Long taskId, Long agentId, String subject, String state, String retryReason, int retryCount) {}

    /** The same lightweight entry is used by the team roster and paginated history. */
    public Entry getEntry() {
        var attention = new LinkedHashSet<String>();
        var retrying = new LinkedHashSet<String>();
        if (!TeamRunStatus.CANCELLED.equals(status) && !TeamRunStatus.COMPLETED.equals(status)) {
            for (var member : contributions) {
                if (TeamTaskStatus.RETRYABLE.contains(member.status())) attention.add(member.subject());
                if (member.recovered() && (TeamTaskStatus.PENDING.equals(member.status())
                        || TeamTaskStatus.IN_PROGRESS.equals(member.status()))) retrying.add(member.subject());
            }
            for (var item : attentionItems) {
                if ("action".equals(item.severity())) {
                    String subject = contributions.stream().filter(member -> member.taskId().equals(item.taskId()))
                            .map(MemberContribution::subject).findFirst().orElse(item.message());
                    attention.add(subject);
                }
            }
        }
        List<InterruptedTask> interrupted = TeamRunStatus.CANCELLED.equals(status) || TeamRunStatus.COMPLETED.equals(status)
                || TeamRunStatus.PLANNING.equals(status) ? List.of() : tasks.stream()
                .filter(task -> TeamTaskStatus.RETRYABLE.contains(task.status()))
                .map(task -> new InterruptedTask(task.id(), task.subject(), task.status(), task.reason(), task.conversationId()))
                .toList();
        List<String> vacantSubjects = TeamRunStatus.PLANNING.equals(status) ? attentionItems.stream()
                .filter(item -> "missing_assignee".equals(item.type())).map(AttentionItem::message).toList() : List.of();
        String dispatchQuestion = TeamRunStatus.PLANNING.equals(status) ? attentionItems.stream()
                .filter(item -> "dispatch_confirmation".equals(item.type())).map(AttentionItem::message)
                .findFirst().orElse(null) : null;
        return new Entry(id, teamId, leadAgentId, leadConversationId, title, status,
                List.copyOf(attention), List.copyOf(retrying), finalSummary != null && !finalSummary.isBlank(), interrupted,
                vacantSubjects, dispatchQuestion, memberActivity);
    }

    public record Entry(Long id, Long teamId, Long leadAgentId, String leadConversationId,
                        String title, String status, List<String> attention, List<String> retrying,
                        boolean hasConclusion, List<InterruptedTask> interruptedTasks,
                        List<String> vacantSubjects, String dispatchQuestion, List<MemberActivity> memberActivity) {}

    public record InterruptedTask(Long id, String subject, String status, String reason, String conversationId) {}

    public record Progress(int total, int done, int failed, int inReview, int percent) {
    }

    public record Deliverable(String id, String name, String url, String type,
                              List<Long> sourceTaskIds, List<Long> sourceAgentIds,
                              LocalDateTime createdAt, String verificationStatus) {
    }

    public record MemberContribution(Long taskId, Long agentId, String subject, String status,
                                     Long durationSeconds, LocalDateTime lastActivityAt,
                                     String resultSummary, String conversationId, boolean recovered) {
    }

    public record AttentionItem(String id, String type, String severity, int priority, Long taskId,
                                String message, LocalDateTime createdAt) {
    }

    public record Liveness(String state, LocalDateTime lastActivityAt) {
    }

    public record Metrics(Long durationSeconds, int totalTasks, int completedTasks,
                          int failedTasks, int deliverableCount) {
    }

    public record Task(
            Long id,
            Long teamId,
            Long runId,
            Integer taskNumber,
            String subject,
            String description,
            String status,
            Integer priority,
            String taskType,
            Long assigneeAgentId,
            Long ownerAgentId,
            String blockedBy,
            Boolean requireApproval,
            Integer progressPercent,
            String progressStep,
            String result,
            String reason,
            String conversationId,
            String metadata,
            LocalDateTime createTime,
            LocalDateTime updateTime
    ) {

        public static Task from(TeamTaskEntity task) {
            return new Task(task.getId(), task.getTeamId(), task.getRunId(), task.getTaskNumber(),
                    task.getSubject(), task.getDescription(), task.getStatus(), task.getPriority(),
                    task.getTaskType(), task.getAssigneeAgentId(), task.getOwnerAgentId(),
                    task.getBlockedBy(), task.getRequireApproval(), task.getProgressPercent(),
                    task.getProgressStep(), task.getResult(), task.getReason(), task.getConversationId(),
                    task.getMetadata(), task.getCreateTime(), task.getUpdateTime());
        }

        public static Task summaryFrom(TeamTaskEntity task) {
            return new Task(task.getId(), task.getTeamId(), task.getRunId(), task.getTaskNumber(),
                    task.getSubject(), null, task.getStatus(), task.getPriority(), task.getTaskType(),
                    task.getAssigneeAgentId(), task.getOwnerAgentId(), task.getBlockedBy(),
                    task.getRequireApproval(), task.getProgressPercent(), task.getProgressStep(), null,
                    task.getReason(), task.getConversationId(), null, task.getCreateTime(),
                    task.getUpdateTime());
        }
    }
}
