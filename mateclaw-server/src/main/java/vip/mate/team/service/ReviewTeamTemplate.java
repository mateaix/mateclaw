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
public class ReviewTeamTemplate {
    private final TeamService teams;
    private final AgentService agents;
    private final TeamRosterLifecycleService lifecycle;
    private final AgentTeamMemberMapper members;
    private final WorkspaceMapper workspaces;

    private record Seat(String key, String zh, String en, String dutyZh, String dutyEn, List<String> hints) {}
    private static final List<Seat> SEATS = List.of(
            new Seat("lead", "评审主持人", "Review lead", "分派评审，汇总分歧与建议。", "Assign reviews and summarize disagreements and recommendations.",
                    List.of("主持", "协调", "通用助手", "coordinator", "review lead", "general assistant")),
            new Seat("delivery", "交付评审员", "Delivery reviewer", "比较交付时间、实施成本与可行性。", "Compare delivery time, implementation cost and feasibility.",
                    List.of("交付", "项目", "规划", "delivery", "planner", "project manager")),
            new Seat("risk", "风险评审员", "Risk reviewer", "核查风险、影响范围与回滚条件。", "Assess risk, impact and rollback requirements.",
                    List.of("风险", "风控", "risk", "reliability")));

    public record Candidate(Long id, String name) {}
    public record Role(String key, String title, String duty, List<Candidate> candidates, Long suggestedId) {}
    public record Request(UUID requestId, Map<String, String> assignments) {}

    public List<Role> preview(Long workspace, boolean zh) {
        List<AgentEntity> available = available(workspace);
        List<Role> roles = new ArrayList<>();
        Set<Long> suggested = new HashSet<>();
        for (Seat seat : SEATS) {
            List<AgentEntity> eligible = available.stream().filter(a -> eligible(seat, a)).toList();
            Long suggestion = eligible.stream().filter(a -> !suggested.contains(a.getId()))
                    .filter(a -> {
                        String text = (a.getName() + " " + a.getTags()).toLowerCase(Locale.ROOT);
                        return seat.hints().stream().anyMatch(text::contains);
                    }).map(AgentEntity::getId).findFirst().orElse(null);
            if (suggestion != null) suggested.add(suggestion);
            roles.add(new Role(seat.key(), zh ? seat.zh() : seat.en(), zh ? seat.dutyZh() : seat.dutyEn(),
                    eligible.stream().map(a -> new Candidate(a.getId(), a.getName())).toList(), suggestion));
        }
        return roles;
    }

    @Transactional(isolation = Isolation.READ_COMMITTED)
    public AgentTeamEntity apply(Long workspace, Long creator, String username, boolean zh, Request request) {
        if (request.requestId() == null || request.assignments() == null
                || !request.assignments().keySet().equals(Set.of("lead", "delivery", "risk"))) {
            throw new MateClawException(400, "Select an employee for each review role.");
        }
        if (workspaces.selectOne(Wrappers.<WorkspaceEntity>lambdaQuery()
                .eq(WorkspaceEntity::getId, workspace).last("FOR UPDATE")) == null) {
            throw new MateClawException(404, "Workspace not found.");
        }
        for (AgentTeamEntity team : teams.listTeams(workspace)) {
            if (username.equals(team.getCreatedBy()) && request.requestId().toString()
                    .equals(TeamCoordinatorPolicy.setting(team.getSettings(), "reviewRequestId"))) return team;
        }
        Map<String, Long> existing = new LinkedHashMap<>();
        for (Seat seat : SEATS) {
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
        settings.put("reviewRequestId", request.requestId().toString());
        ObjectNode duties = settings.putObject("reviewDuties");
        Map<String, Long> assigned = new LinkedHashMap<>();
        for (Seat seat : SEATS) {
            String title = zh ? seat.zh() : seat.en();
            String duty = zh ? seat.dutyZh() : seat.dutyEn();
            AgentEntity agent;
            if (existing.containsKey(seat.key())) {
                agent = available.get(existing.get(seat.key()));
                if (agent == null || !eligible(seat, agent)) {
                    throw new MateClawException(409, title + (zh ? "：所选员工已不可用，请重新选择。" : ": employee unavailable. Select another."));
                }
            } else {
                agent = new AgentEntity();
                String name = title;
                for (int n = 2; !names.add(name); n++) name = title + " " + n;
                agent.setName(name);
                agent.setDescription(duty);
                agent.setWorkspaceId(workspace);
                agent.setCreatorUserId(creator);
                agent.setSystemPrompt(title + (zh ? "：" : ": ") + duty);
                agent = agents.createAgent(agent);
            }
            assigned.put(seat.key(), agent.getId());
            duties.put(agent.getId().toString(), title + " — " + duty);
        }
        AgentTeamEntity team = teams.createTeam(workspace, zh ? "方案评审团" : "Proposal review team",
                zh ? "比较方案的可行性和风险，给出有依据的建议。" : "Compare feasibility and risk, then recommend a proposal.",
                assigned.get("lead"), List.of(assigned.get("delivery"), assigned.get("risk")), username);
        return teams.updateTeam(team.getId(), workspace, null, null, settings.toString());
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
