package vip.mate.team.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import vip.mate.team.model.TeamRunEntity;
import vip.mate.team.model.TeamTaskEntity;

import java.util.List;
import java.util.Set;
import java.util.stream.Collectors;

/** Immutable assignment slots declared by the lead before staging a chat batch. */
public record TeamDispatchPlan(List<String> subjects, String question) {
    public static String metadata(List<String> subjects, String question) {
        if (subjects == null || subjects.isEmpty()) return null;
        if (subjects.stream().anyMatch(s -> s == null || s.isBlank() || s.trim().length() > 255)) {
            throw new IllegalArgumentException("Each planned subject must be a short, non-empty task title");
        }
        List<String> slots = subjects.stream().map(String::trim).distinct().toList();
        if (slots.size() != subjects.size()) throw new IllegalArgumentException("Duplicate planned subject");
        JSONObject metadata = new JSONObject().set("plannedSubjects", slots);
        if (question != null && !question.isBlank()) metadata.set("dispatchQuestion", question.trim());
        return metadata.toString();
    }

    public static TeamDispatchPlan from(TeamRunEntity run) {
        if (run.getMetadata() == null || !JSONUtil.isTypeJSONObject(run.getMetadata())) return new TeamDispatchPlan(List.of(), null);
        JSONObject metadata = JSONUtil.parseObj(run.getMetadata());
        var subjects = metadata.getJSONArray("plannedSubjects");
        return new TeamDispatchPlan(subjects == null ? List.of() : subjects.toList(String.class), metadata.getStr("dispatchQuestion"));
    }

    public List<String> unassigned(List<TeamTaskEntity> tasks) {
        Set<String> assigned = tasks.stream().filter(task -> task.getAssigneeAgentId() != null)
                .map(TeamTaskEntity::getSubject).collect(Collectors.toSet());
        return subjects.stream().filter(subject -> !assigned.contains(subject)).toList();
    }
}
