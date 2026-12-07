package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DshAlpha4CompatibilityTest {
    private static final String VERSION = "0.2.3-alpha.4";
    private static final String INTEGRITY = "sha512-3kGUvztI16kWRm0ThLscWnwH5fPRJeN2I0Ajue+hiTBZPNttctUuW64nP3NpHPELADD8OZG86e6qiyBvKkoIlA==";

    @Test
    void alpha4HasAnExactReviewedLockWithoutRemovingRollbackCandidates() throws Exception {
        assertEquals("alpha", DshPinnedInstaller.release(VERSION).channel());
        assertEquals(INTEGRITY, DshPinnedInstaller.release(VERSION).integrity());
        assertEquals("0.2.0-rc.1", DshPinnedInstaller.catalog().getFirst().version());
        for (String old : List.of("0.1.7-rc.2", "0.2.0-rc.1", "0.2.1-rc.2", "0.2.2-rc.1", "0.2.2-rc.5", "0.2.3-alpha.2")) {
            assertDoesNotThrow(() -> DshPinnedInstaller.release(old));
        }
        try (var input = getClass().getResourceAsStream("/dsh/locks/" + VERSION + ".json")) {
            assertNotNull(input);
            var packages = new ObjectMapper().readTree(input).path("packages");
            assertEquals(VERSION, packages.path("").path("dependencies").path("@deepseek-ai/dsh").asText());
            assertEquals(INTEGRITY, packages.path("node_modules/@deepseek-ai/dsh").path("integrity").asText());
        }
    }

    @Test
    void alpha4RequiresReviewedNode24PatchAndRejectsUnverifiedMajors() {
        assertDoesNotThrow(() -> DshPinnedInstaller.requireNodeVersion(VERSION, "v24.22.3"));
        assertDoesNotThrow(() -> DshPinnedInstaller.requireNodeVersion(VERSION, "v24.23.0"));
        for (String node : List.of("v24.22.2", "v24.9.0", "v22.20.0", "v26.13.1", "v24.22.3-pre")) {
            assertThrows(IllegalStateException.class, () -> DshPinnedInstaller.requireNodeVersion(VERSION, node));
        }
    }

    @Test
    void alpha4LauncherAppliesHostPoliciesAndPreservesAdministratorArguments(@TempDir Path temp) throws Exception {
        Path upstream = temp.resolve("node_modules/.bin/dsh");
        Files.createDirectories(upstream.getParent());
        Files.writeString(upstream, "#!/bin/sh\nprintf '%s\\n' \"$@\"\n");
        assertTrue(upstream.toFile().setExecutable(true));
        Path executable = DshPinnedInstaller.managedExecutable(temp, VERSION);
        assertEquals(temp.resolve("bin/dsh"), executable);
        assertFalse(Files.isSymbolicLink(executable));
        Process process = new ProcessBuilder(executable.toString(), "--profile", "sdk", "--patch", "admin patch.yml").start();
        var lines = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8).lines().toList();
        assertEquals(0, process.waitFor());
        assertEquals(List.of("--patch", temp.resolve("mateclaw-sdk.patch.yml").toString(), "--profile", "sdk", "--patch", "admin patch.yml"), lines);
    }
}
