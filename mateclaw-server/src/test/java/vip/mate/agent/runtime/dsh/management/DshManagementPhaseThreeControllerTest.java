package vip.mate.agent.runtime.dsh.management;

import org.junit.jupiter.api.Test;
import org.springframework.http.MediaType;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import vip.mate.agent.runtime.dsh.DshProcessSupervisor;

import java.util.Map;

import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.put;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

class DshManagementPhaseThreeControllerTest {
    @Test void exposesLocalRefreshStateAndEditablePolicyWithoutChangingRuntime() throws Exception {
        var upgrades = mock(DshUpgradeService.class);
        var refresh = mock(DshCatalogRefreshService.class);
        var policy = mock(DshManagementPolicy.class);
        when(refresh.status(true)).thenReturn(Map.of("stale", true, "refreshing", false));
        when(refresh.refresh()).thenReturn(Map.of("stale", true, "refreshing", true));
        when(policy.values()).thenReturn(new DshManagementPolicy.Values(true, 60, 2));
        when(policy.update(new DshManagementPolicy.Values(false, 30, 1)))
                .thenReturn(new DshManagementPolicy.Values(false, 30, 1));
        when(upgrades.recommendedVersion()).thenReturn("0.2.2-rc.5");
        var mvc = MockMvcBuilders.standaloneSetup(new DshManagementController(mock(DshManagementService.class),
                upgrades, mock(DshProcessSupervisor.class), policy, refresh)).build();
        mvc.perform(get("/api/v1/admin/dsh/catalog")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.refresh.stale").value(true));
        mvc.perform(post("/api/v1/admin/dsh/catalog/refresh")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.refreshing").value(true));
        mvc.perform(get("/api/v1/admin/dsh/policy")).andExpect(status().isOk())
                .andExpect(jsonPath("$.data.checkConcurrency").value(2));
        mvc.perform(put("/api/v1/admin/dsh/policy").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"refreshEnabled\":false,\"refreshIntervalMinutes\":30,\"checkConcurrency\":1}"))
                .andExpect(status().isOk()).andExpect(jsonPath("$.data.refreshIntervalMinutes").value(30));
    }
}
