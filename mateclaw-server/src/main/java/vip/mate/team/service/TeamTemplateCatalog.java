package vip.mate.team.service;

import lombok.RequiredArgsConstructor;
import org.springframework.stereotype.Component;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.model.AgentTeamMemberEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

@Component
@RequiredArgsConstructor
public class TeamTemplateCatalog {
    static final String REVIEW = "proposal-review";
    private final TeamService teams;
    private final AgentService agents;

    public record Entry(String id, String name, String description) {}
    record Seat(String key, String title, String duty, List<String> hints, boolean reviewer, String matchDuty) {
        Seat(String key, String title, String duty, List<String> hints, boolean reviewer) {
            this(key, title, duty, hints, reviewer, duty);
        }

        boolean eligible(AgentEntity agent) {
            String runtime = agent.getRuntimeType();
            return !"lead".equals(key) || runtime == null || runtime.isBlank() || "native".equalsIgnoreCase(runtime);
        }
    }
    record Definition(Entry entry, List<Seat> seats) {}

    private static Entry reviewEntry(boolean zh) {
        return new Entry(REVIEW, zh ? "方案评审团" : "Proposal review team",
                zh ? "比较方案的可行性和风险，给出有依据的建议。" : "Compare feasibility and risk, then recommend a proposal.");
    }

    private static Definition review(boolean zh) {
        return new Definition(reviewEntry(zh), List.of(
                new Seat("lead", zh ? "评审主持人" : "Review lead",
                        zh ? "分派评审，汇总分歧与建议。" : "Assign reviews and summarize disagreements and recommendations.",
                        List.of("主持", "协调", "通用助手", "coordinator", "review lead", "general assistant"), false),
                new Seat("delivery", zh ? "交付评审员" : "Delivery reviewer",
                        zh ? "比较交付时间、实施成本与可行性。" : "Compare delivery time, implementation cost and feasibility.",
                        List.of("交付", "项目", "规划", "delivery", "planner", "project manager"), false),
                new Seat("risk", zh ? "风险评审员" : "Risk reviewer",
                        zh ? "核查风险、影响范围与回滚条件。" : "Assess risk, impact and rollback requirements.",
                        List.of("风险", "风控", "risk", "reliability"), false)));
    }

    public List<Entry> list(Long workspace, boolean zh) {
        List<Entry> entries = new ArrayList<>();
        entries.add(reviewEntry(zh));
        teams.listTeams(workspace).stream().filter(this::source).map(this::entry).forEach(entries::add);
        return entries;
    }

    Definition resolve(Long workspace, String key, boolean zh) {
        if (REVIEW.equals(key)) return review(zh);
        if (!key.matches("team-[0-9]{1,19}")) throw missing();
        long id;
        try {
            id = Long.parseLong(key.substring(5));
        } catch (NumberFormatException invalid) {
            throw missing();
        }
        AgentTeamEntity team = teams.getTeam(id, workspace);
        if (team == null || !source(team)) throw missing();
        List<Seat> seats = new ArrayList<>();
        for (AgentTeamMemberEntity member : teams.listMembers(id)) {
            AgentEntity employee = agents.getAgent(member.getAgentId());
            if (employee == null || !Objects.equals(workspace, employee.getWorkspaceId())) throw missing();
            boolean lead = member.getAgentId().equals(team.getLeadAgentId());
            String name = employee.getName();
            String duty = TeamCoordinatorPolicy.setting(team.getSettings(), "teamDuties", member.getAgentId().toString());
            if (duty == null) duty = TeamCoordinatorPolicy.setting(team.getSettings(), "reviewDuties", member.getAgentId().toString());
            if (duty == null || duty.isBlank()) duty = employee.getDescription();
            String matchDuty = duty;
            if (lead) {
                String leadDuty = zh ? "负责主持、派工与汇总。" : "Lead the team, delegate and consolidate results.";
                duty = duty == null || duty.isBlank() ? leadDuty : leadDuty + " " + duty;
            } else if (duty == null || duty.isBlank()) {
                duty = zh ? "完成分派的任务并提交结论。" : "Complete assigned work and report findings.";
            }
            seats.add(new Seat(lead ? "lead" : "seat-" + member.getId(), name, duty,
                    List.of(), "reviewer".equals(member.getRole()), matchDuty));
        }
        if (seats.stream().noneMatch(seat -> seat.key().equals("lead"))) throw missing();
        return new Definition(entry(team), seats);
    }

    private boolean source(AgentTeamEntity team) {
        return TeamCoordinatorPolicy.setting(team.getSettings(), "templateId") == null
                && TeamCoordinatorPolicy.setting(team.getSettings(), "reviewRequestId") == null;
    }

    private Entry entry(AgentTeamEntity team) {
        return new Entry("team-" + team.getId(), team.getName(), team.getDescription());
    }

    private MateClawException missing() {
        return new MateClawException(404, "Team template unavailable.");
    }
}
