package vip.mate.team.service;

import com.baomidou.mybatisplus.core.toolkit.Wrappers;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;
import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.model.AgentTeamMemberEntity;
import vip.mate.team.repository.AgentTeamMemberMapper;
import vip.mate.team.service.TeamTemplateCatalog.Definition;
import vip.mate.team.service.TeamTemplateCatalog.Seat;
import vip.mate.workspace.core.model.WorkspaceEntity;
import vip.mate.workspace.core.repository.WorkspaceMapper;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.stream.Collectors;

@Service
@RequiredArgsConstructor
public class TeamTemplateService {
    private final TeamTemplateCatalog catalog;
    private final TeamService teams;
    private final AgentService agents;
    private final TeamRosterLifecycleService lifecycle;
    private final AgentTeamMemberMapper members;
    private final WorkspaceMapper workspaces;

    public record Candidate(Long id, String name) {}
    public record Role(String key, String title, String duty, List<Candidate> candidates, Long suggestedId) {}
    public record Request(UUID requestId, Map<String, String> assignments) {}

    public List<Role> preview(Long workspace, String key, boolean zh) {
        Definition template = catalog.resolve(workspace, key, zh);
        List<AgentEntity> available = available(workspace);
        List<Role> roles = new ArrayList<>();
        Set<Long> suggested = new HashSet<>();
        for (Seat seat : template.seats()) {
            List<AgentEntity> eligible = available.stream().filter(a -> eligible(seat, a)).toList();
            Long suggestion = eligible.stream().filter(a -> !suggested.contains(a.getId()))
                    .filter(a -> {
                        String text = (a.getName() + " " + a.getTags()).toLowerCase(Locale.ROOT);
                        return seat.hints().stream().anyMatch(text::contains);
                    }).map(AgentEntity::getId).findFirst().orElse(null);
            if (suggestion != null) suggested.add(suggestion);
            roles.add(new Role(seat.key(), seat.title(), seat.duty(),
                    eligible.stream().map(a -> new Candidate(a.getId(), a.getName())).toList(), suggestion));
        }
        return roles;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentTeamEntity apply(Long workspace, Long creator, String username, String key, boolean zh, Request request) {
        if (request.requestId() == null || request.assignments() == null) {
            throw new MateClawException(400, "Select an employee for each role.");
        }
        if (workspaces.selectOne(Wrappers.<WorkspaceEntity>lambdaQuery()
                .eq(WorkspaceEntity::getId, workspace).last("FOR UPDATE")) == null) {
            throw new MateClawException(404, "Workspace not found.");
        }
        List<AgentTeamEntity> workspaceTeams = teams.listTeams(workspace);
        for (AgentTeamEntity team : workspaceTeams) {
            String original = TeamCoordinatorPolicy.setting(team.getSettings(), "templateId");
            boolean review = original == null || TeamTemplateCatalog.REVIEW.equals(original);
            String requestField = review ? "reviewRequestId" : "templateRequestId";
            if (username.equals(team.getCreatedBy()) && request.requestId().toString()
                    .equals(TeamCoordinatorPolicy.setting(team.getSettings(), requestField))) {
                if (key.equals(original == null ? TeamTemplateCatalog.REVIEW : original)) return team;
                throw new MateClawException(409, "Request already used for another template.");
            }
        }
        Definition template = catalog.resolve(workspace, key, zh);
        if (!request.assignments().keySet().equals(template.seats().stream().map(Seat::key).collect(Collectors.toSet()))) {
            throw new MateClawException(409, "Team roles changed. Check your selections.");
        }
        Map<String, Long> existing = new LinkedHashMap<>();
        for (Seat seat : template.seats()) {
            String value = request.assignments().get(seat.key());
            if ("new".equals(value)) continue;
            try {
                existing.put(seat.key(), Long.valueOf(value));
            } catch (NumberFormatException invalid) {
                throw new MateClawException(400, "Invalid employee selection.");
            }
        }
        if (new HashSet<>(existing.values()).size() != existing.size()) {
            throw new MateClawException(400, "Select a different employee for each role.");
        }
        List<AgentEntity> workspaceAgents = agents.listAgentsByWorkspace(workspace);
        Set<Long> workspaceIds = workspaceAgents.stream().map(AgentEntity::getId).collect(Collectors.toSet());
        lifecycle.lockAgents(existing.values().stream().filter(workspaceIds::contains).toList());
        Map<Long, AgentEntity> available = available(workspace).stream()
                .collect(Collectors.toMap(AgentEntity::getId, a -> a));
        Set<String> names = workspaceAgents.stream().map(AgentEntity::getName)
                .collect(Collectors.toSet());
        ObjectNode settings = JsonNodeFactory.instance.objectNode();
        settings.put("coordinatorMode", true);
        settings.put("templateId", key);
        boolean review = TeamTemplateCatalog.REVIEW.equals(key);
        settings.put(review ? "reviewRequestId" : "templateRequestId", request.requestId().toString());
        ObjectNode duties = settings.putObject(review ? "reviewDuties" : "teamDuties");
        Map<String, Long> assigned = new LinkedHashMap<>();
        for (Seat seat : template.seats()) {
            String title = seat.title();
            String duty = seat.duty();
            AgentEntity agent;
            if (existing.containsKey(seat.key())) {
                agent = available.get(existing.get(seat.key()));
                if (agent == null || !eligible(seat, agent)) {
                    throw new MateClawException(409, title + (zh ? "：所选员工已不可用，请重新选择。" : ": employee unavailable. Select another."));
                }
            } else {
                agent = new AgentEntity();
                agent.setName(reserveName(title, names));
                agent.setDescription(duty);
                agent.setWorkspaceId(workspace);
                agent.setCreatorUserId(creator);
                agent.setSystemPrompt(title + (zh ? "：" : ": ") + duty);
                agent = agents.createAgent(agent);
            }
            assigned.put(seat.key(), agent.getId());
            duties.put(agent.getId().toString(), title + " — " + duty);
        }
        List<Long> memberIds = template.seats().stream().filter(seat -> !"lead".equals(seat.key()) && !seat.reviewer())
                .map(seat -> assigned.get(seat.key())).toList();
        Set<String> teamNames = workspaceTeams.stream().map(AgentTeamEntity::getName).collect(Collectors.toSet());
        String teamName = reserveName(template.entry().name(), teamNames);
        AgentTeamEntity team = teams.createTeam(workspace, teamName, template.entry().description(),
                assigned.get("lead"), memberIds, username);
        for (Seat seat : template.seats()) {
            if (seat.reviewer()) teams.addMember(team.getId(), workspace, assigned.get(seat.key()), "reviewer");
        }
        return teams.updateTeam(team.getId(), workspace, null, null, settings.toString());
    }

    private static String reserveName(String base, Set<String> names) {
        String name = base;
        for (int n = 2; !names.add(name); n++) {
            String suffix = " " + n;
            int end = Math.min(base.length(), 128 - suffix.length());
            if (end > 0 && Character.isHighSurrogate(base.charAt(end - 1))) end--;
            name = base.substring(0, end) + suffix;
        }
        return name;
    }

    private List<AgentEntity> available(Long workspace) {
        List<AgentEntity> enabled = agents.listAgentsByWorkspace(workspace, true);
        if (enabled.isEmpty()) return List.of();
        Set<Long> occupied = members.selectList(Wrappers.<AgentTeamMemberEntity>lambdaQuery()
                        .in(AgentTeamMemberEntity::getAgentId, enabled.stream().map(AgentEntity::getId).toList()))
                .stream().map(AgentTeamMemberEntity::getAgentId).collect(Collectors.toSet());
        return enabled.stream().filter(a -> !occupied.contains(a.getId())).toList();
    }

    private boolean eligible(Seat seat, AgentEntity agent) {
        return !"lead".equals(seat.key()) || agent.getRuntimeType() == null
                || agent.getRuntimeType().isBlank() || "native".equalsIgnoreCase(agent.getRuntimeType());
    }
}
