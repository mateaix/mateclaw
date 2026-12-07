package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.test.util.ReflectionTestUtils;
import vip.mate.agent.runtime.dsh.DshRuntimeService;
import vip.mate.system.service.SettingCrypto;
import vip.mate.system.service.SystemSettingService;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.when;

class DshManagementPhaseOneTest {
    @TempDir Path root;

    @Test
    void executableAloneDoesNotClaimSdkOrModelReadiness() {
        var config = mock(DshRuntimeConfigService.class);
        when(config.resolve()).thenReturn(new DshRuntimeConfiguration("/bin/sh", "", root.toString(), "", "model", "secret"));
        when(config.revision()).thenReturn("r1");
        var runtime = mock(DshRuntimeService.class);
        when(runtime.testConnection(any())).thenReturn(Map.of("success", true));
        when(runtime.testTask(any())).thenReturn(Map.of("success", true));
        var management = new DshManagementService(config, mock(DshArtifactInstaller.class), mock(SystemSettingService.class));
        ReflectionTestUtils.setField(management, "runtime", runtime);
        assertEquals("INSTALLED_UNCONFIGURED", management.status().get("state"));
        assertEquals("INSTALLED_UNCHECKED", management.status().get("readiness"));
        management.testConnection();
        assertEquals("SDK_CONNECTED", management.status().get("readiness"));
        assertEquals("READY", management.status().get("state"));
        management.testTask();
        assertEquals("MODEL_VERIFIED", management.status().get("readiness"));
        when(config.revision()).thenReturn("r2");
        assertEquals("INSTALLED_UNCHECKED", management.status().get("readiness"));
        assertEquals("INSTALLED_UNCONFIGURED", management.status().get("state"));
    }

    @Test
    void persistedHistoryTracksOnlyCurrentRollbackAndSurvivesNewService() throws Exception {
        var fixture = fixture();
        var first = fixture.service().upgrade("0.2.2-rc.5", fixture.store().revision(), "first");
        assertEquals("COMPLETED", first.get("state"));
        assertEquals("true", fixture.service().history().getFirst().get("rollbackAvailable"));
        var second = fixture.service().upgrade("0.2.3-alpha.4", fixture.store().revision(), "second");
        var restarted = new DshUpgradeService(fixture.store(), fixture.config(), fixture.runtime(), fixture.installer(),
                new ObjectMapper(), Runnable::run);
        List<Map<String, String>> history = restarted.history();
        assertEquals(2, history.size());
        assertEquals(second.get("id"), history.getFirst().get("id"));
        assertEquals("true", history.getFirst().get("rollbackAvailable"));
        assertEquals("false", history.get(1).get("rollbackAvailable"));
        assertFalse(history.toString().contains("pid="));
        assertThrows(IllegalStateException.class, () -> restarted.rollback(first.get("id"), fixture.store().revision(), "stale-rollback"));
        String revision = fixture.store().revision();
        var rollback = restarted.rollback(second.get("id"), revision, "rollback");
        assertEquals("COMPLETED", rollback.get("state"));
        assertEquals(rollback.get("id"), restarted.rollback(second.get("id"), revision, "rollback").get("id"));
        assertEquals("0.2.2-rc.5", fixture.store().activeValues().get("dsh.runtime_version"));
        assertEquals(3, restarted.history().size());
    }

    @Test
    void staleRequestsFailBeforePreparingOrRecordingAnInstall() throws Exception {
        var fixture = fixture();
        assertThrows(IllegalStateException.class, () -> fixture.service().upgrade("0.2.2-rc.5", "outdated", "stale"));
        verify(fixture.installer(), never()).install(anyString(), any());
        assertTrue(fixture.service().history().isEmpty());
    }

    @Test
    void failedPreparationExposesAnActionableCodeWithoutPrivateDetails() throws Exception {
        var fixture = fixture();
        when(fixture.installer().install(anyString(), any()))
                .thenThrow(new IllegalStateException("dsh.install_failed: PRIVATE_CREDENTIAL_DETAIL"));
        var operation = fixture.service().upgrade("0.2.2-rc.5", fixture.store().revision(), "failed");
        assertEquals("FAILED", operation.get("state"));
        assertEquals("dsh.install_failed", operation.get("errorCode"));
        assertTrue(operation.get("message").contains("Node.js"));
        assertFalse(operation.toString().contains("PRIVATE_CREDENTIAL_DETAIL"));
        assertEquals("0.1.7-rc.2", fixture.store().activeValues().get("dsh.runtime_version"));
    }

    @Test
    void configurationSaveRetainsRollbackButChangingRuntimePathsInvalidatesIt() throws Exception {
        var fixture = fixture();
        var operation = fixture.service().upgrade("0.2.2-rc.5", fixture.store().revision(), "upgrade");
        fixture.store().updateActiveValues(Map.of("dsh.model_name", "new-model"));
        assertEquals("true", fixture.service().history().getFirst().get("rollbackAvailable"));
        var rollback = fixture.service().rollback(operation.get("id"), fixture.store().revision(), "after-save");
        assertEquals("COMPLETED", rollback.get("state"));
        assertEquals("0.1.7-rc.2", fixture.store().activeValues().get("dsh.runtime_version"));
        fixture.store().updateActiveValues(Map.of("dsh.executable_path", "/other/runtime"));
        assertEquals("false", fixture.service().history().getFirst().get("rollbackAvailable"));
        assertThrows(IllegalStateException.class, () -> fixture.service().rollback(rollback.get("id"),
                fixture.store().revision(), "changed-path"));
    }

    private Fixture fixture() throws Exception {
        var mapper = new ObjectMapper();
        var store = new DshGenerationStore(root.toString(), mapper, new SettingCrypto("test"));
        Path home = Files.createDirectory(root.resolve("old-homes"));
        Files.writeString(home.resolve("marker"), "original");
        store.updateActiveValues(Map.of("dsh.home_root", home.toString(), "dsh.runtime_version", "0.1.7-rc.2"));
        var config = mock(DshRuntimeConfigService.class);
        when(config.resolve()).thenReturn(new DshRuntimeConfiguration("/bin/sh", "", root.toString(), "", "model", ""));
        var runtime = mock(DshRuntimeService.class);
        doAnswer(invocation -> { ((Runnable) invocation.getArgument(0)).run(); return null; }).when(runtime).releaseHealthLease(any());
        when(runtime.testConnectionAtHome(any(), any())).thenReturn(Map.of("success", true));
        when(runtime.testTaskAtHome(any(), any())).thenReturn(Map.of("success", true));
        var installer = mock(DshPinnedInstaller.class);
        when(installer.install(anyString(), any())).thenAnswer(call -> new DshPinnedInstaller.Installation(
                call.getArgument(0), "darwin-arm64", "/bin/sh", "hash"));
        return new Fixture(store, config, runtime, installer,
                new DshUpgradeService(store, config, runtime, installer, mapper, Runnable::run));
    }

    private record Fixture(DshGenerationStore store, DshRuntimeConfigService config, DshRuntimeService runtime,
                           DshPinnedInstaller installer, DshUpgradeService service) {}
}
