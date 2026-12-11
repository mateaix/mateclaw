package vip.mate.agent.runtime.dsh;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import vip.mate.agent.runtime.dsh.management.DshRuntimeConfigResolver;
import vip.mate.agent.runtime.dsh.management.DshRuntimeConfiguration;
import java.util.List;

import java.nio.file.Path;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DshRuntimeContinuityTest {
    @TempDir Path home;

    @Test void oldConfigurationKeepsFreshModeAndInheritedReasoning() {
        var config = DshRuntimeConfigResolver.resolve(Map.of(), Map.of(), Map.of());
        assertEquals("fresh", config.sessionMode());
        assertEquals("inherit", config.reasoningEffort());
    }

    @Test void rejectsInvalidSettingsInsteadOfSilentlyIgnoringThem() {
        assertThrows(IllegalArgumentException.class, () -> DshRuntimeConfigResolver.resolve(
                Map.of("dsh.session_mode", "automatic"), Map.of(), Map.of()));
        assertThrows(IllegalArgumentException.class, () -> DshRuntimeConfigResolver.resolve(
                Map.of("dsh.reasoning_effort", "unknown"), Map.of(), Map.of()));
    }

    @Test void resumeIdentitySurvivesRestartAndRejectsConcurrentOwnership() throws Exception {
        String id;
        try (var session = DshSessionRecord.open(home, "conversation", home, "runtime")) {
            assertFalse(session.existing());
            id = session.id();
            assertThrows(Exception.class, () -> DshSessionRecord.open(home, "conversation", home, "runtime"));
            session.persist();
        }
        try (var restored = DshSessionRecord.open(home, "conversation", home, "runtime")) {
            assertTrue(restored.existing());
            assertEquals(id, restored.id());
        }
        assertThrows(Exception.class, () -> DshSessionRecord.open(home, "conversation", home, "changed-runtime"));
    }

    @Test void unacknowledgedAllocationDoesNotBecomeResumable() throws Exception {
        String allocated;
        try (var pending = DshSessionRecord.open(home, "pending", home, "runtime")) { allocated = pending.id(); }
        try (var retry = DshSessionRecord.open(home, "pending", home, "runtime")) {
            assertFalse(retry.existing());
            assertFalse(allocated.equals(retry.id()));
            retry.close();
        }
    }

    @Test void freshModeResetsNativeContextAndDoesNotReuseAnOldRecord() throws Exception {
        String old;
        try (var session = DshSessionRecord.open(home, "c", home, "old")) { old = session.id(); session.persist(); }
        try (var fresh = DshSessionRecord.open(home, "c", home, "new", true)) {
            assertFalse(fresh.existing());
        }
        try (var next = DshSessionRecord.open(home, "c", home, "new")) {
            assertFalse(next.existing());
            assertFalse(old.equals(next.id()));
        }
    }

    @Test void sameInitializeParametersApplyToChatAndHealthWithRequestPrecedence() {
        var config = new DshRuntimeConfiguration("", "", "", "", "", "", "sdk", List.of(), home.toString(), "high", "fresh");
        assertEquals("low", DshRuntimeService.initializeParams(config, home, "model", 123, "low").get("reasoningEffort"));
        assertEquals("high", DshRuntimeService.initializeParams(config, home, "model", 123, "inherit").get("reasoningEffort"));
        assertEquals(123, DshRuntimeService.initializeParams(config, home, "model", 123, "inherit").get("maxTokens"));
        assertThrows(IllegalArgumentException.class, () -> DshRuntimeService.initializeParams(config, home, "model", 123, "invalid"));
    }

    @Test void sdkDiagnosticsDistinguishProtocolFromReleaseVersion() throws Exception {
        var mapper = new ObjectMapper();
        var report = DshSdkCompatibility.inspect(mapper.readTree("{\"serverInfo\":{\"name\":\"deepseek-harness-sdk-runtime\",\"version\":\"0.0.1\"}}"));
        assertEquals("COMPATIBLE", report.get("status"));
        assertEquals("0.0.1", report.get("protocolVersion"));
        assertThrows(Exception.class, () -> DshSdkCompatibility.inspect(mapper.readTree("{\"serverInfo\":{\"name\":\"deepseek-harness-sdk-runtime\",\"version\":\"9.0\"}}")));
        assertThrows(Exception.class, () -> DshSdkCompatibility.inspect(mapper.readTree("{}")));
    }
}
