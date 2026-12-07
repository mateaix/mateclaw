package vip.mate.agent.runtime.dsh.management;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DshInstallDiagnosticsTest {
    @TempDir Path root;

    @Test void inspectsWithoutCreatingInstallDirectory() {
        var report = diagnostics("v24.22.3", "11.19.1").inspect(release("^24.9.0", List.of("darwin-arm64")), root.resolve("not-created"));
        assertTrue(report.ready());
        assertEquals("1.2.3", report.targetVersion());
        assertFalse(Files.exists(root.resolve("not-created")));
        assertEquals("PASS", check(report, "disk").status());
    }

    @Test void validatesCaretOrAndGreaterEqualNodeRanges() {
        assertTrue(diagnostics("v22.4.0", "11.16.0").inspect(release("^22.0.0 || ^24.0.0", List.of("darwin-arm64")), root).ready());
        assertTrue(diagnostics("v26.0.0", "11.16.0").inspect(release(">=24.9.0", List.of("darwin-arm64")), root).ready());
        assertFalse(diagnostics("v25.0.0", "11.16.0").inspect(release("^24.9.0", List.of("darwin-arm64")), root).ready());
        assertFalse(diagnostics("v24.8.0", "11.16.0").inspect(release("^24.9.0", List.of("darwin-arm64")), root).ready());
    }

    @Test void unsupportedRangeNeverPassesEvenWithMatchingOrBranch() {
        var report = diagnostics("v24.22.3", "11.19.1").inspect(release("^24.0.0 || ~26.0.0", List.of("darwin-arm64")), root);
        assertFalse(report.ready());
        assertEquals("UNKNOWN", check(report, "node").status());
    }

    @Test void checksNpmAllowScriptsMinimumAndPlatform() {
        var report = diagnostics("v24.22.3", "11.15.0").inspect(release("^24.0.0", List.of("linux-x64")), root);
        assertFalse(report.ready());
        assertEquals("dsh.npm_version_unsupported", check(report, "npm").code());
        assertEquals("FAIL", check(report, "platform").status());
    }

    @Test void missingToolsHaveDistinctSafeCodes() {
        var diagnostics = new DshInstallDiagnostics(command -> { throw new IOException("SECRET PATH"); }, "Mac OS X", "aarch64");
        var report = diagnostics.inspect(release("^24.0.0", List.of("darwin-arm64")), root);
        assertEquals("dsh.node_missing", check(report, "node").code());
        assertEquals("dsh.npm_missing", check(report, "npm").code());
        assertFalse(report.toString().contains("SECRET"));
    }

    @Test void nonVersionOutputAndTimeoutAreSafeUnknowns() {
        var diagnostics = diagnostics("secret-token", "11.19.1");
        var report = diagnostics.inspect(release("^24.0.0", List.of("darwin-arm64")), root);
        assertFalse(report.ready());
        assertFalse(report.toString().contains("secret-token"));
        var timedOut = new DshInstallDiagnostics(command -> new DshInstallDiagnostics.CommandResult(-1, "", true), "Mac OS X", "aarch64");
        assertEquals("dsh.node_timeout", check(timedOut.inspect(release("^24.0.0", List.of("darwin-arm64")), root), "node").code());
    }

    @Test void interruptionRestoresFlagAndAborts() {
        var diagnostics = new DshInstallDiagnostics(command -> { throw new InterruptedException(); }, "Mac OS X", "aarch64");
        try {
            assertThrows(IllegalStateException.class, () -> diagnostics.inspect(release("^24.0.0", List.of("darwin-arm64")), root));
            assertTrue(Thread.currentThread().isInterrupted());
        } finally { Thread.interrupted(); }
    }

    @Test void existingFileCannotServeAsInstallDirectory() throws Exception {
        Path file = Files.writeString(root.resolve("file"), "untouched");
        var report = diagnostics("v24.22.3", "11.19.1").inspect(release("^24.0.0", List.of("darwin-arm64")), file.resolve("child"));
        assertFalse(report.ready());
        assertEquals("FAIL", check(report, "writable").status());
        assertEquals("untouched", Files.readString(file));
    }

    private DshInstallDiagnostics diagnostics(String node, String npm) {
        return new DshInstallDiagnostics(command -> new DshInstallDiagnostics.CommandResult(0, command.getFirst().equals("node") ? node : npm, false), "Mac OS X", "aarch64");
    }
    private DshReleaseCatalog.Release release(String range, List<String> platforms) {
        return new DshReleaseCatalog.Release("1.2.3", "next", "integrity", range, false, "official-npm", false, "sdk", platforms);
    }
    private DshInstallDiagnostics.Check check(DshInstallDiagnostics.Report report, String id) {
        return report.checks().stream().filter(value -> value.id().equals(id)).findFirst().orElseThrow();
    }
}
