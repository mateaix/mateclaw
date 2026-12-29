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
    public record StaffingRole(String subject, String title, String duty) {}

    public static StaffingRole role(TeamRunEntity run, String subject) {
        if (run.getMetadata() == null) return null;
        JSONObject roles = JSONUtil.parseObj(run.getMetadata()).getJSONObject("staffingRoles");
        JSONObject role = roles == null ? null : roles.getJSONObject(subject);
        return role == null ? null : new StaffingRole(subject, role.getStr("title"), role.getStr("duty"));
    }

    public static String metadata(List<String> subjects, String question) {
        return metadata(subjects, question, null);
    }

    public static String metadata(List<String> subjects, String question, List<StaffingRole> roles) {
        if (subjects == null || subjects.isEmpty()) {
            if (roles == null || roles.isEmpty()) return null;
            if (roles.stream().anyMatch(role -> role == null)) throw new IllegalArgumentException("Missing staffing role");
            subjects = roles.stream().map(StaffingRole::subject).toList();
        }
        if (subjects.stream().anyMatch(s -> s == null || s.isBlank() || s.trim().length() > 255)) {
            throw new IllegalArgumentException("Each planned subject must be a short, non-empty task title");
        }
        List<String> slots = subjects.stream().map(String::trim).distinct().toList();
        if (slots.size() != subjects.size()) throw new IllegalArgumentException("Duplicate planned subject");
        JSONObject metadata = new JSONObject().set("plannedSubjects", slots);
        if (roles != null && !roles.isEmpty()) {
            if (question == null || question.isBlank()) {
                throw new IllegalArgumentException("For staffingRoles, start_run.text must state the user's dispatch choice: "
                        + "a specific yes/no question if they asked to confirm before dispatch, or 'auto' if staffing alone authorizes dispatch.");
            }
            JSONObject staffing = new JSONObject();
            for (StaffingRole role : roles) {
                if (role == null || !slots.contains(role.subject()) || staffing.containsKey(role.subject())
                        || role.title() == null || role.title().isBlank() || role.title().length() > 128
                        || role.duty() == null || role.duty().isBlank() || role.duty().length() > 4000) {
                    throw new IllegalArgumentException("Each staffing role needs a unique planned subject, job title and duty.");
                }
                staffing.set(role.subject(), new JSONObject().set("title", role.title().strip()).set("duty", role.duty().strip()));
            }
            metadata.set("staffingRoles", staffing);
        }
        boolean autoAfterStaffing = roles != null && !roles.isEmpty() && "auto".equalsIgnoreCase(question.trim());
        if (question != null && !question.isBlank() && !autoAfterStaffing) metadata.set("dispatchQuestion", question.trim());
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
