package vip.mate.team.service;

import org.junit.jupiter.api.Test;
import vip.mate.agent.model.AgentEntity;
import vip.mate.team.service.TeamTemplateCatalog.Seat;

import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;

class TeamDutyMatcherTest {
    @Test
    void dutyBeatsTitleAcrossLanguagesAndUnknownSpecialtyStaysVacant() {
        var planner = seat("plan", "Task Planner", "Breaks complex goals into executable steps");
        var editor = seat("edit", "Editor", "Edits feature articles for publication");
        var nameOnly = employee(1, "Task Planner II", "审核进项发票");
        var specialist = employee(2, "执行秘书", "把复杂目标拆成可执行步骤");
        var matches = TeamDutyMatcher.recommend(List.of(planner, editor), List.of(nameOnly, specialist));
        assertEquals(Map.of("plan", 2L), matches.suggested());
        assertEquals(Map.of(), TeamDutyMatcher.recommend(List.of(planner), List.of(nameOnly)).suggested());
        assertEquals(2L, matches.ranked().get("plan").getFirst().employee().getId());
    }

    @Test
    void matchesBilingualResponsibilitiesEvenWithUnrelatedEmployeeNames() {
        List<Seat> seats = List.of(
                seat("lead", "内容工作室", "公众号图文编辑、配图和排版"),
                seat("plan", "Task Planner", "Breaks complex goals into executable steps"),
                seat("support", "General Assistant", "Day-to-day questions, data analysis, and tool calling"),
                seat("analysis", "Reasoning Analyst", "Visible reasoning and thorough deliberation"));
        List<AgentEntity> staff = List.of(employee(1, "小乔", "日常问答和数据分析"),
                employee(2, "阿远", "把复杂目标拆成可执行步骤"), employee(3, "明明", "分步思考与推理"));
        assertEquals(Map.of("plan", 2L, "support", 1L, "analysis", 3L),
                TeamDutyMatcher.recommend(seats, staff).suggested());
    }

    @Test
    void jointAssignmentReservesTheOnlyRiskSpecialistAndRespectsLeadEligibility() {
        var budget = seat("lead", "Chair", "会议预算");
        var risk = seat("risk", "Risk officer", "供应商风控");
        var flexible = employee(1, "甲", "预算、风控");
        var budgetOnly = employee(2, "乙", "预算");
        var external = employee(3, "Chair", "会议预算");
        external.setRuntimeType("dsh");
        var matches = TeamDutyMatcher.recommend(List.of(budget, risk), List.of(external, budgetOnly, flexible));
        assertEquals(Map.of("lead", 2L, "risk", 1L), matches.suggested());
        assertFalse(matches.ranked().get("lead").stream().anyMatch(item -> item.employee() == external));
    }

    @Test
    void matchesUncataloguedResponsibilitiesAndAvoidsPartialEnglishTitleMatches() {
        var seat = seat("one", "Art", "维护冷链运输台账");
        var worker = employee(2, "仓库文员", "登记冷链运输台账");
        var other = employee(1, "Cartographer", null);
        assertEquals(Map.of("one", 2L), TeamDutyMatcher.recommend(List.of(seat), List.of(other, worker)).suggested());
        assertEquals(Map.of(), TeamDutyMatcher.recommend(List.of(seat), List.of(other)).suggested());
    }

    private Seat seat(String key, String title, String duty) {
        return new Seat(key, title, duty, List.of(), false);
    }

    private AgentEntity employee(long id, String name, String duty) {
        AgentEntity employee = new AgentEntity();
        employee.setId(id);
        employee.setName(name);
        employee.setDescription(duty);
        return employee;
    }
}
