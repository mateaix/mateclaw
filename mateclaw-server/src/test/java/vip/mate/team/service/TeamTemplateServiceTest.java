package vip.mate.team.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import org.springframework.transaction.annotation.Transactional;
import vip.mate.MateClawApplication;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.model.TeamRunCreateCommand;
import vip.mate.team.model.TeamTaskCreateCommand;
import vip.mate.team.service.TeamDispatchPlan.StaffingRole;
import vip.mate.team.service.TeamRunStaffingService.Selection;
import vip.mate.team.service.TeamTemplateService.Request;

import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(classes = MateClawApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:review_template;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.ai.dashscope.api-key=test-key"
})
class TeamTemplateServiceTest {
    @Autowired private TeamTemplateService template;
    @Autowired private AgentService agents;
    @Autowired private TeamContextBuilder context;

    @Autowired private TeamService teams;
    @Autowired private TeamTemplateCatalog catalog;

    @Test
    void usesExistingRosterAndPreservesItsReviewerAndWorkspaceBoundary() {
        Long host = employee("Chair");
        Long specialist = employee("Analyst");
        Long available = employee("Analyst II");
        AgentTeamEntity source = teams.createTeam(1L, "Board", "", host, List.of(), "admin");
        teams.addMember(source.getId(), 1L, specialist, "reviewer");
        String key = "team-" + source.getId();
        assertTrue(catalog.list(1L, true).stream().anyMatch(entry -> entry.id().equals(key)));
        assertThrows(MateClawException.class, () -> template.preview(2L, key, true));
        var roles = template.preview(1L, key, true);
        var reviewer = roles.stream().filter(role -> !role.key().equals("lead")).findFirst().orElseThrow();
        assertEquals(available, reviewer.suggestedId());
        Request request = new Request(UUID.randomUUID(), Map.of("lead", "new", reviewer.key(), available.toString()));
        AgentTeamEntity copy = template.apply(1L, 1L, "admin", key, true, request);
        assertEquals(copy.getId(), template.apply(1L, 1L, "admin", key, true, request).getId());
        assertEquals("Board 2", copy.getName());
        assertTrue(teams.listMembers(copy.getId()).stream().anyMatch(member ->
                available.equals(member.getAgentId()) && "reviewer".equals(member.getRole())));
        assertEquals(host, teams.getTeam(source.getId()).getLeadAgentId());
        assertFalse(catalog.list(1L, true).stream().anyMatch(entry -> entry.id().equals("team-" + copy.getId())));
    }

    private Long employee(String name) {
        AgentEntity agent = new AgentEntity();
        agent.setWorkspaceId(1L);
        agent.setName(name);
        return agents.createAgent(agent).getId();
    }

    @Test
    void reusesEmployeeHiresMissingSeatsAndReplaysTheCommittedRequest() {
        AgentEntity employee = new AgentEntity();
        employee.setWorkspaceId(1L);
        employee.setName("Review lead " + UUID.randomUUID());
        employee.setSystemPrompt("Existing employee instructions");
        Long lead = agents.createAgent(employee).getId();
        Request request = new Request(UUID.randomUUID(), Map.of("lead", lead.toString(), "delivery", "new", "risk", "new"));
        int before = agents.listAgentsByWorkspace(1L).size();
        AgentTeamEntity team = template.apply(1L, 1L, "admin", "proposal-review", true, request);
        assertEquals(team.getId(), template.apply(1L, 1L, "admin", "proposal-review", true, request).getId());
        assertEquals(before + 2, agents.listAgentsByWorkspace(1L).size());
        assertEquals(lead, team.getLeadAgentId());
        assertEquals("Existing employee instructions", agents.getAgent(lead).getSystemPrompt());
        assertTrue(context.buildTeamContext(lead).contains("核查风险、影响范围与回滚条件"));
        assertFalse(template.preview(1L, "proposal-review", true).stream().flatMap(role -> role.candidates().stream())
                .anyMatch(candidate -> candidate.id().equals(lead)));
    }

    @Autowired private TeamRunStaffingService staffing;
    @Autowired private TeamRunService runs;
    @Autowired private TeamTaskService tasks;

    @Test
    void cardStaffingKeepsRolesIsolatedAndConcurrentHiringCreatesOneEmployee() throws Exception {
        Long lead = employee("Board chair");
        Long available = employee("Available accountant");
        Long unavailable = employee("Another chair");
        teams.createTeam(1L, "Other committee", "", unavailable, List.of(), "admin");
        var team = teams.createTeam(1L, "Staffing committee", "", lead, List.of(), "admin");
        var roles = List.of(new StaffingRole("A", "Budget reviewer", "Add 60 and 40."),
                new StaffingRole("B", "Cost analyst", "Add 45 and 35."));
        List<String> subjects = List.of("A", "B");
        assertThrows(IllegalArgumentException.class, () -> TeamDispatchPlan.metadata(subjects, null, roles));
        String plan = TeamDispatchPlan.metadata(subjects, "Approve dispatch?", roles);
        var run = runs.startRun(TeamRunCreateCommand.builder().workspaceId(1L).teamId(team.getId())
                .leadAgentId(lead).leadConversationId("staffing-" + UUID.randomUUID())
                .objective("Choose the activity within 90.").metadata(plan).build());
        Long id = run.getId();
        var options = staffing.options(1L, id, "A");
        assertEquals(2, options.division().size());
        assertTrue(options.employees().stream().anyMatch(e -> e.id().equals(available)));
        assertFalse(options.employees().stream().anyMatch(e -> e.id().equals(unavailable) || e.id().equals(lead)));
        assertThrows(IllegalArgumentException.class, () -> staffing.options(2L, id, "A"));
        assertThrows(IllegalStateException.class, () -> tasks.createTask(TeamTaskCreateCommand.builder()
                .teamId(team.getId()).runId(id).createdByAgentId(lead).subject("A").assigneeAgentId(available).build()));

        var reuse = new Selection("A", available.toString(), UUID.randomUUID());
        staffing.assign(1L, id, reuse, 1L, "admin");
        staffing.assign(1L, id, reuse, 1L, "admin");
        var remaining = staffing.options(1L, id, "B");
        assertEquals("Available accountant", remaining.division().getFirst().assignee());
        int before = agents.listAgentsByWorkspace(1L).size();
        var hire = new Selection("B", "new", UUID.randomUUID());
        var start = new CountDownLatch(1);
        Callable<String> submit = () -> {
            start.await();
            return staffing.assign(1L, id, hire, 1L, "admin").status();
        };
        try (var pool = Executors.newFixedThreadPool(2)) {
            var first = pool.submit(submit);
            var second = pool.submit(submit);
            start.countDown();
            assertEquals("planning", first.get(10, TimeUnit.SECONDS));
            assertEquals("planning", second.get(10, TimeUnit.SECONDS));
        }
        assertThrows(MateClawException.class, () -> staffing.assign(1L, id,
                new Selection("B", "new", UUID.randomUUID()), 1L, "admin"));
        assertEquals(before + 1, agents.listAgentsByWorkspace(1L).size());
        assertEquals(3, teams.listMembers(team.getId()).size());
        assertEquals(2, runs.tasksForRun(id).size());
        assertTrue(runs.tasksForRun(id).stream().allMatch(task -> task.getMetadata().contains("Staffing is complete")));
        assertTrue(context.buildTeamContext(available).contains("Budget reviewer"));
        assertEquals(1, runs.getRun(id, 1L).attentionItems().size());
        assertTrue(runs.tasksForRun(id).stream().allMatch(t -> t.getDispatchCount() == 0));
    }

    @Test
    @Transactional
    void lastStaffingChoiceReleasesAnAutomaticPlanAndReplaysAfterSealing() {
        Long lead = employee("Auto chair");
        var team = teams.createTeam(1L, "Auto committee", "", lead, List.of(), "admin");
        var role = new StaffingRole("Check cost", "Accountant", "Review today's activity costs.");
        String metadata = TeamDispatchPlan.metadata(null, "auto", List.of(role));
        var run = runs.startRun(TeamRunCreateCommand.builder().workspaceId(1L).teamId(team.getId())
                .leadAgentId(lead).leadConversationId("auto-" + UUID.randomUUID())
                .objective("Review the costs").metadata(metadata).build());
        var selection = new Selection(role.subject(), "new", UUID.randomUUID());
        var first = staffing.assign(1L, run.getId(), selection, 1L, "admin");
        var replay = staffing.assign(1L, run.getId(), selection, 1L, "admin");
        assertEquals("running", first.status());
        assertEquals(first.tasks().getFirst().id(), replay.tasks().getFirst().id());
        assertEquals(1, replay.tasks().size());
        assertTrue(replay.attentionItems().isEmpty());
    }

    @Test
    void staleLastSeatRollsBackEarlierHires() {
        int before = agents.listAgentsByWorkspace(1L).size();
        Request request = new Request(UUID.randomUUID(), Map.of("lead", "new", "delivery", "new", "risk", "99999999"));
        assertThrows(MateClawException.class, () -> template.apply(1L, 1L, "admin", "proposal-review", true, request));
        assertEquals(before, agents.listAgentsByWorkspace(1L).size());
    }
}
