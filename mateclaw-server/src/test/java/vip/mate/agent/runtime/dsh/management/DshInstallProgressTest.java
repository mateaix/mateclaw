package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vip.mate.agent.runtime.dsh.DshRuntimeService;
import vip.mate.system.service.SettingCrypto;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.never;
import static org.mockito.ArgumentMatchers.any;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import java.nio.file.Files;

class DshInstallProgressTest {
    @TempDir Path root;

    @Test
    void failedEnvironmentCheckNeverPreparesOrCreatesCandidate() throws Exception {
        var mapper = new ObjectMapper();
        var catalog = mock(DshReleaseCatalog.class);
        var release = DshReleaseCatalog.bootstrapReleases().getFirst();
        when(catalog.readOnlyRelease(release.version())).thenReturn(release);
        var diagnostics = mock(DshInstallDiagnostics.class);
        when(diagnostics.inspect(any(), any())).thenReturn(new DshInstallDiagnostics.Report(release.version(), "now", false,
                List.of(new DshInstallDiagnostics.Check("node", "FAIL", "dsh.node_missing", "", "^24", "missing", "install"))));
        var installer = new DshPinnedInstaller(mapper, catalog, diagnostics);
        Path candidate = root.resolve("candidate");
        var error = assertThrows(IllegalStateException.class, () -> installer.install(release.version(), candidate));
        assertTrue(error.getMessage().startsWith("dsh.node_missing"));
        assertFalse(Files.exists(candidate));
        verify(catalog, never()).prepare(any());
    }

    @Test
    void environmentFailuresHaveSpecificSafeRecoveryMessages() {
        assertEquals("Install Node.js and restart the backend so its PATH includes node.",
                DshManagementErrors.from(new IllegalStateException("dsh.node_missing: SECRET")).message());
        assertEquals("Install npm 11.16.0 or newer and restart the backend so its PATH includes npm.",
                DshManagementErrors.from(new IllegalStateException("dsh.npm_missing: SECRET")).message());
        assertFalse(DshManagementErrors.from(new IllegalStateException("dsh.install_root_unwritable: SECRET")).message().contains("SECRET"));
    }

    @Test
    void scopedListenerRestoresPreviousObserverAndNeverLeaksToNextInstall() {
        var installer = new DshPinnedInstaller(new ObjectMapper());
        List<String> first = new ArrayList<>();
        List<String> nested = new ArrayList<>();
        try (var scope = installer.trackProgress(first::add)) {
            installer.installStage("RESOLVING");
            try (var inner = installer.trackProgress(nested::add)) {
                installer.installStage("INSTALLING");
            }
            installer.installStage("VERIFYING");
        }
        installer.installStage("NOT_OBSERVED");
        assertEquals(List.of("RESOLVING", "VERIFYING"), first);
        assertEquals(List.of("INSTALLING"), nested);
    }

    @Test
    void journalRetainsLastInstallStageAfterFailureAndRecreationWithoutBlockingRuntime() {
        var mapper = new ObjectMapper();
        var store = new DshGenerationStore(root.toString(), mapper, new SettingCrypto("test"));
        var installer = new DshPinnedInstaller(mapper) {
            @Override public void validateTarget(String version) { }
            @Override public Installation install(String version, Path prefix) {
                installStage("INSTALLING");
                throw new IllegalStateException("dsh.npm_missing: PRIVATE_TOKEN");
            }
        };
        var service = new DshUpgradeService(store, mock(DshRuntimeConfigService.class),
                mock(DshRuntimeService.class), installer, mapper, Runnable::run);
        var operation = service.upgrade("0.2.2-rc.5", store.revision(), "phase-two");
        assertEquals("FAILED", operation.get("state"));
        assertEquals("INSTALLING", operation.get("installStage"));
        assertNotNull(operation.get("installStageUpdatedAt"));
        assertEquals("dsh.npm_missing", operation.get("errorCode"));
        assertFalse(operation.get("message").contains("PRIVATE_TOKEN"));
        assertEquals(operation.get("installStage"), service.history().getFirst().get("installStage"));
        var restored = new DshGenerationStore(root.toString(), mapper, new SettingCrypto("test"));
        assertEquals("INSTALLING", restored.operation(operation.get("id")).get("installStage"));
        try (var lease = store.acquireLease("workspace", "agent")) { assertNotNull(lease); }
    }
}
