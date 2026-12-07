package vip.mate.agent.runtime.dsh.management;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.core.annotation.AnnotatedElementUtils;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.bind.annotation.RequestMapping;
import vip.mate.agent.runtime.dsh.DshProcessSupervisor;
import vip.mate.workspace.core.annotation.RequireGlobalAdmin;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DshManagementControllerPhaseOneTest {
    private final DshUpgradeService upgrades = mock(DshUpgradeService.class);
    private MockMvc mvc;

    @BeforeEach
    void setup() {
        mvc = MockMvcBuilders.standaloneSetup(new DshManagementController(mock(DshManagementService.class),
                upgrades, mock(DshProcessSupervisor.class))).build();
        when(upgrades.recommendedVersion()).thenReturn("0.2.2-rc.5");
        when(upgrades.status()).thenReturn(Map.of("configRevision", "revision"));
        when(upgrades.upgrade(anyString(), anyString(), anyString())).thenAnswer(call ->
                Map.of("id", "operation", "state", "QUEUED", "targetVersion", call.getArgument(0)));
    }

    @Test
    void diagnosesSelectedVersionWithoutStartingAnUpgrade() throws Exception {
        when(upgrades.diagnostics("0.2.2-rc.5")).thenReturn(new DshInstallDiagnostics.Report(
                "0.2.2-rc.5", "2026-12-06T00:00:00Z", false,
                List.of(new DshInstallDiagnostics.Check("node", "FAIL", "dsh.node_missing", "", "^24.9.0", "Node missing", "Install Node"))));
        mvc.perform(post("/api/v1/admin/dsh/diagnostics").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetVersion\":\"0.2.2-rc.5\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.ready").value(false))
                .andExpect(jsonPath("$.data.checks[0].code").value("dsh.node_missing"));
        verify(upgrades).diagnostics("0.2.2-rc.5");
    }

    @Test
    void emptyLegacyInstallUsesServerRecommendationAndExplicitInstallUsesChosenVersion() throws Exception {
        mvc.perform(post("/api/v1/admin/dsh/install")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.targetVersion").value("0.2.2-rc.5"));
        mvc.perform(post("/api/v1/admin/dsh/install").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetVersion\":\"1.2.3\",\"expectedRevision\":\"revision\",\"idempotencyKey\":\"chosen\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.targetVersion").value("1.2.3"));
        verify(upgrades).upgrade(eq("1.2.3"), eq("revision"), eq("chosen"));
        mvc.perform(post("/api/v1/admin/dsh/upgrades").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"targetVersion\":\"1.2.3\",\"expectedRevision\":\"revision\",\"idempotencyKey\":\"alias\"}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.id").value("operation"));
    }

    @Test
    void historyIsAnArrayAndEveryHttpManagementEndpointRequiresGlobalAdmin() throws Exception {
        when(upgrades.history()).thenReturn(List.of(Map.of("id", "saved", "state", "COMPLETED", "rollbackAvailable", "true")));
        mvc.perform(get("/api/v1/admin/dsh/upgrades")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data[0].id").value("saved"))
                .andExpect(jsonPath("$.data[0].rollbackAvailable").value("true"));
        for (Method method : DshManagementController.class.getDeclaredMethods()) {
            if (AnnotatedElementUtils.hasAnnotation(method, RequestMapping.class))
                assertTrue(method.isAnnotationPresent(RequireGlobalAdmin.class), method.getName());
        }
    }
    @Test
    void invalidVersionReceivesAUsefulClientErrorWithoutRawExceptionText() throws Exception {
        when(upgrades.addVersion("latest")).thenThrow(new IllegalArgumentException("dsh.exact_version_required: PRIVATE_DETAIL"));
        mvc.perform(post("/api/v1/admin/dsh/catalog/versions").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"version\":\"latest\"}"))
                .andExpect(status().isBadRequest()).andExpect(jsonPath("$.code").value(400))
                .andExpect(result -> assertTrue(result.getResponse().getContentAsString().contains("exact version")))
                .andExpect(result -> assertTrue(!result.getResponse().getContentAsString().contains("PRIVATE_DETAIL")));
    }

}
