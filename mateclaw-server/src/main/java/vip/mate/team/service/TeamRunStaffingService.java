package vip.mate.team.service;

import cn.hutool.json.JSONObject;
import cn.hutool.json.JSONUtil;
import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.model.AgentTeamMemberEntity;
import vip.mate.team.model.TeamRunEntity;
import vip.mate.team.model.TeamRunStatus;
import vip.mate.team.model.TeamRunView;
import vip.mate.team.model.TeamTaskCreateCommand;
import vip.mate.team.model.TeamTaskEntity;
import vip.mate.team.repository.AgentTeamMemberMapper;
import vip.mate.team.service.TeamDispatchPlan.StaffingRole;
import vip.mate.team.service.TeamTemplateCatalog.Seat;
import vip.mate.workspace.core.model.WorkspaceEntity;
import vip.mate.workspace.core.repository.WorkspaceMapper;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class TeamRunStaffingService {
    private final TeamRunService runs;
    private final TeamTaskService tasks;
    private final TeamService teams;
    private final AgentService agents;
    private final TeamRosterLifecycleService lifecycle;
    private final AgentTeamMemberMapper memberships;
    private final WorkspaceMapper workspaces;

    public record Employee(Long id, String name, String duty, boolean onTeam) {}
    public record Division(String subject, String title, String duty, String assignee) {}
    public record Options(StaffingRole role, List<Employee> employees, Long suggestedId, List<Division> division) {}
    public record Selection(String subject, String employee, UUID requestId) {}

    public Options options(Long workspace, Long runId, String subject) {
        TeamRunEntity run = runs.requireRun(runId, workspace);
        StaffingRole role = openRole(run, subject);
        AgentTeamEntity team = teams.getTeam(run.getTeamId(), workspace);
        List<AgentEntity> enabled = agents.listAgentsByWorkspace(workspace, true);
        Map<Long, Long> occupied = enabled.isEmpty() ? Map.of() : memberships.selectList(
                Wrappers.<AgentTeamMemberEntity>lambdaQuery().in(AgentTeamMemberEntity::getAgentId,
                        enabled.stream().map(AgentEntity::getId).toList())).stream()
                .collect(Collectors.toMap(AgentTeamMemberEntity::getAgentId, AgentTeamMemberEntity::getTeamId));
        List<AgentEntity> available = enabled.stream().filter(a -> !a.getId().equals(run.getLeadAgentId()))
                .filter(a -> !occupied.containsKey(a.getId()) || run.getTeamId().equals(occupied.get(a.getId()))).toList();
        Seat seat = new Seat("slot", role.title(), role.duty(), List.of(), false);
        var matches = TeamDutyMatcher.recommend(List.of(seat), available);
        var employees = matches.ranked().get("slot").stream().map(match -> {
            AgentEntity agent = match.employee();
            String id = agent.getId().toString();
            String duty = TeamCoordinatorPolicy.setting(team.getSettings(), "teamDuties", id);
            if (duty == null) duty = TeamCoordinatorPolicy.setting(team.getSettings(), "reviewDuties", id);
            return new Employee(agent.getId(), agent.getName(), duty == null ? agent.getDescription() : duty,
                    occupied.containsKey(agent.getId()));
        }).toList();
        Map<String, TeamTaskEntity> assignments = runs.tasksForRun(runId).stream()
                .collect(Collectors.toMap(TeamTaskEntity::getSubject, task -> task));
        Map<Long, String> names = agents.listAgentsByWorkspace(workspace).stream()
                .collect(Collectors.toMap(AgentEntity::getId, AgentEntity::getName));
        List<Division> division = TeamDispatchPlan.from(run).subjects().stream().map(slot -> {
            StaffingRole planned = TeamDispatchPlan.role(run, slot);
            TeamTaskEntity task = assignments.get(slot);
            return new Division(slot, planned == null ? slot : planned.title(),
                    planned != null ? planned.duty() : task == null ? slot : task.getDescription(),
                    task == null ? null : names.get(task.getAssigneeAgentId()));
        }).toList();
        return new Options(role, employees, matches.suggested().get("slot"), division);
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public TeamRunView assign(Long workspace, Long runId, Selection selection, Long creator, String username) {
        if (selection == null || selection.subject() == null || selection.employee() == null || selection.requestId() == null) {
            throw new MateClawException(400, "Select a role and an employee.");
        }
        TeamRunEntity run = runs.requireRun(runId, workspace);
        boolean hire = "new".equals(selection.employee());
        Long employeeId;
        try {
            employeeId = hire ? null : Long.valueOf(selection.employee());
        } catch (NumberFormatException invalid) {
            throw new MateClawException(400, "Invalid employee selection.");
        }
        if (hire) {
            workspaces.selectOne(Wrappers.<WorkspaceEntity>lambdaQuery().eq(WorkspaceEntity::getId, workspace).last("FOR UPDATE"));
        } else {
            requireEmployee(workspace, employeeId);
            lifecycle.lockAgents(List.of(employeeId));
        }
        teams.lockTeam(run.getTeamId());
        run = runs.requireRun(runId, workspace);
        for (TeamTaskEntity task : runs.tasksForRun(runId)) {
            if (!selection.subject().equals(task.getSubject())) continue;
            JSONObject previous = task.getMetadata() == null ? new JSONObject() : JSONUtil.parseObj(task.getMetadata());
            boolean sameHire = hire && "new".equals(previous.getStr("staffingChoice"))
                    && selection.requestId().toString().equals(previous.getStr("staffingRequest"));
            if (sameHire || Objects.equals(employeeId, task.getAssigneeAgentId())) {
                return runs.buildView(run);
            }
            throw new MateClawException(409, "This role already has an assignee.");
        }
        StaffingRole role = openRole(run, selection.subject());
        if (hire) {
            Set<String> names = agents.listAgentsByWorkspace(workspace).stream().map(AgentEntity::getName).collect(Collectors.toSet());
            AgentEntity employee = new AgentEntity();
            employee.setWorkspaceId(workspace);
            employee.setCreatorUserId(creator);
            String title = role.title();
            if (title.length() > 128) title = title.substring(0, Character.isHighSurrogate(title.charAt(127)) ? 127 : 128);
            employee.setName(TeamTemplateService.reserveName(title, names));
            // The current task briefing can contain one-off inputs and instructions.
            employee.setDescription(title);
            employeeId = agents.createAgent(employee).getId();
        } else {
            requireEmployee(workspace, employeeId);
        }
        if (employeeId.equals(run.getLeadAgentId())) throw new MateClawException(409, "Select a team member other than the lead.");
        if (!teams.isMember(run.getTeamId(), employeeId)) {
            teams.addMember(run.getTeamId(), workspace, employeeId, "member");
            AgentTeamEntity team = teams.getTeam(run.getTeamId(), workspace);
            JSONObject settings = team.getSettings() != null && JSONUtil.isTypeJSONObject(team.getSettings())
                    ? JSONUtil.parseObj(team.getSettings()) : new JSONObject();
            String field = settings.containsKey("reviewDuties") ? "reviewDuties" : "teamDuties";
            JSONObject duties = settings.getJSONObject(field);
            if (duties == null) duties = new JSONObject();
            duties.set(employeeId.toString(), role.title());
            teams.updateTeam(run.getTeamId(), workspace, null, null, new JSONObject().set(field, duties).toString());
        }
        String assignment = "The user assigned you the role " + role.title()
                + " on the progress card. Staffing is complete and dispatch is authorized. "
                + "Vacancy and confirmation language in the planning notes describes the state before assignment. "
                + "Execute your part now and return the result to the lead.";
        tasks.createTask(TeamTaskCreateCommand.builder().teamId(run.getTeamId()).runId(runId)
                .subject(role.subject()).description(role.duty()).constraints(assignment).username(username)
                .leadConversationId(run.getLeadConversationId()).assigneeAgentId(employeeId)
                .metadata(new JSONObject().set("staffingRequest", selection.requestId().toString())
                        .set("staffingChoice", selection.employee()).toString()).build());
        return runs.getRun(runId, workspace);
    }

    private StaffingRole openRole(TeamRunEntity run, String subject) {
        if (!TeamRunStatus.PLANNING.equals(run.getStatus())
                || !TeamDispatchPlan.from(run).unassigned(runs.tasksForRun(run.getId())).contains(subject)) {
            throw new MateClawException(409, "This role is no longer open.");
        }
        StaffingRole role = TeamDispatchPlan.role(run, subject);
        return role != null ? role : new StaffingRole(subject, subject, subject + "\n" + run.getObjective());
    }

    private void requireEmployee(Long workspace, Long employeeId) {
        AgentEntity employee = agents.getAgent(employeeId);
        if (employee == null || !workspace.equals(employee.getWorkspaceId()) || !Boolean.TRUE.equals(employee.getEnabled())) {
            throw new MateClawException(409, "Employee unavailable.");
        }
    }
}
