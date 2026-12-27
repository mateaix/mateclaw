package vip.mate.team.service;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.TestPropertySource;
import vip.mate.MateClawApplication;
import vip.mate.agent.AgentService;
import vip.mate.agent.model.AgentEntity;
import vip.mate.exception.MateClawException;
import vip.mate.team.model.AgentTeamEntity;
import vip.mate.team.service.ReviewTeamTemplate.Request;

import java.util.Map;
import java.util.UUID;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@SpringBootTest(classes = MateClawApplication.class, webEnvironment = SpringBootTest.WebEnvironment.NONE)
@TestPropertySource(properties = {
        "spring.datasource.url=jdbc:h2:mem:review_template;MODE=MySQL;DATABASE_TO_LOWER=TRUE;CASE_INSENSITIVE_IDENTIFIERS=TRUE;DB_CLOSE_DELAY=-1",
        "spring.ai.dashscope.api-key=test-key"
})
class ReviewTeamTemplateTest {
    @Autowired private ReviewTeamTemplate template;
    @Autowired private AgentService agents;
    @Autowired private TeamContextBuilder context;

    @Test
    void reusesEmployeeHiresMissingSeatsAndReplaysTheCommittedRequest() {
        AgentEntity employee = new AgentEntity();
        employee.setWorkspaceId(1L);
        employee.setName("Review lead " + UUID.randomUUID());
        employee.setSystemPrompt("Existing employee instructions");
        Long lead = agents.createAgent(employee).getId();
        Request request = new Request(UUID.randomUUID(), Map.of("lead", lead.toString(), "delivery", "new", "risk", "new"));
        int before = agents.listAgentsByWorkspace(1L).size();
        AgentTeamEntity team = template.apply(1L, 1L, "admin", true, request);
        assertEquals(team.getId(), template.apply(1L, 1L, "admin", true, request).getId());
        assertEquals(before + 2, agents.listAgentsByWorkspace(1L).size());
        assertEquals(lead, team.getLeadAgentId());
        assertEquals("Existing employee instructions", agents.getAgent(lead).getSystemPrompt());
        assertTrue(context.buildTeamContext(lead).contains("核查风险、影响范围与回滚条件"));
        assertFalse(template.preview(1L, true).stream().flatMap(role -> role.candidates().stream())
                .anyMatch(candidate -> candidate.id().equals(lead)));
    }

    @Test
    void staleLastSeatRollsBackEarlierHires() {
        int before = agents.listAgentsByWorkspace(1L).size();
        Request request = new Request(UUID.randomUUID(), Map.of("lead", "new", "delivery", "new", "risk", "99999999"));
        assertThrows(MateClawException.class, () -> template.apply(1L, 1L, "admin", true, request));
        assertEquals(before, agents.listAgentsByWorkspace(1L).size());
    }
}
