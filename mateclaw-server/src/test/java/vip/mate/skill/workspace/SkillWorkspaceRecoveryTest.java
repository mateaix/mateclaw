package vip.mate.skill.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

class SkillWorkspaceRecoveryTest {
    @TempDir Path tmp;
    private SkillWorkspaceManager manager(Path root) {
        var props = new SkillWorkspaceProperties(); props.setRoot(root.toString());
        return new SkillWorkspaceManager(props, mock(ApplicationEventPublisher.class));
    }
    @Test void aliasSwappedAfterGuardCannotRetargetCapturedPackage() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("capture-race"));
        var manager = spy(manager(root));
        Path editable = Files.createDirectories(root.resolve("1/editable"));
        Files.writeString(editable.resolve("SKILL.md"), "editable");
        Path locked = Files.createDirectories(root.resolve("1/locked"));
        Files.writeString(locked.resolve("SKILL.md"), "locked");
        doAnswer(invocation -> {
            invocation.callRealMethod();
            Files.move(editable, editable.resolveSibling("original"));
            Files.createSymbolicLink(editable, locked);
            return null;
        }).when(manager).requireAgentMutationPath("editable", 1L, "update", null);
        var snapshot = manager.captureEvolutionPreimage("editable", 1L, "update", null);
        Files.delete(editable);
        Files.move(editable.resolveSibling("original"), editable);
        Files.writeString(locked.resolve("SKILL.md"), "newer locked content");
        snapshot.restore();
        assertEquals("newer locked content", Files.readString(locked.resolve("SKILL.md")));
        snapshot.materializeCurrent("current editable content".getBytes());
        assertEquals("current editable content", Files.readString(editable.resolve("SKILL.md")));
        assertEquals("newer locked content", Files.readString(locked.resolve("SKILL.md")));
    }
    @Test void parentAliasFailsClosedForRestoreAndCurrent() throws Exception {
        for (boolean current : new boolean[]{false, true}) {
            Path root = Files.createDirectories(tmp.resolve("r" + current));
            var manager = manager(root);
            Path skill = Files.createDirectories(root.resolve("1/editable/references"));
            Files.writeString(skill.resolve("file.txt"), "before");
            var snapshot = manager.captureEvolutionPreimage("editable", 1L, "write_file", "references/file.txt");
            Path victim = Files.createDirectories(tmp.resolve("locked" + current));
            Files.writeString(victim.resolve("file.txt"), "locked");
            Files.move(skill, skill.resolveSibling("old")); Files.createSymbolicLink(skill, victim);
            assertThrows(IOException.class, () -> { if (current) snapshot.materializeCurrent("current".getBytes()); else snapshot.restore(); });
            assertEquals("locked", Files.readString(victim.resolve("file.txt")));
            assertTrue(Files.exists(snapshot.backupLocation()));
        }
    }
    @Test void finalAliasFailsClosedForRestoreAndCurrent() throws Exception {
        for (boolean current : new boolean[]{false, true}) {
            Path root = Files.createDirectories(tmp.resolve("f" + current));
            var manager = manager(root); Path skill = Files.createDirectories(root.resolve("1/editable"));
            Path target = Files.writeString(skill.resolve("SKILL.md"), "before");
            var snapshot = manager.captureEvolutionPreimage("editable", 1L, "update", null);
            Path victim = Files.writeString(tmp.resolve("victim" + current), "locked");
            Files.delete(target); Files.createSymbolicLink(target, victim);
            assertThrows(IOException.class, () -> { if (current) snapshot.materializeCurrent("current".getBytes()); else snapshot.restore(); });
            assertEquals("locked", Files.readString(victim));
        }
    }
    @Test void syncMarkerAliasFailsClosed() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("marker")); var manager = manager(root);
        Path skill = Files.createDirectories(root.resolve("1/editable")); Files.writeString(skill.resolve("SKILL.md"), "before");
        var snapshot = manager.captureEvolutionPreimage("editable", 1L, "update", null);
        Path victim = Files.writeString(tmp.resolve("victim"), "locked");
        Files.createSymbolicLink(skill.resolve(vip.mate.skill.runtime.SkillContentReconciler.SYNC_MARKER), victim);
        assertThrows(IOException.class, snapshot::restore);
        assertThrows(IOException.class, () -> snapshot.materializeCurrent("new".getBytes()));
        assertEquals("locked", Files.readString(victim));
    }
    @Test void openedParentCannotBeRedirectedByDirectorySwap() throws Exception {
        try (var provider = Files.newDirectoryStream(tmp)) {
            org.junit.jupiter.api.Assumptions.assumeTrue(provider instanceof SecureDirectoryStream<?>,
                    "Descriptor-handle interleaving is exercised on providers exposing SecureDirectoryStream");
        }
        Path original = Files.createDirectories(tmp.resolve("opened"));
        Path target = Files.writeString(original.resolve("file.txt"), "before").toRealPath();
        Path victim = Files.createDirectories(tmp.resolve("locked"));
        Files.writeString(victim.resolve("file.txt"), "locked");
        try (var parent = SkillWorkspaceManager.EvolutionPreimage.SecureParent.open(target)) {
            Files.move(original, tmp.resolve("moved"));
            Files.createSymbolicLink(original, victim);
            parent.replace("restored".getBytes(), null);
            assertEquals("locked", Files.readString(victim.resolve("file.txt")));
            assertEquals("restored", Files.readString(tmp.resolve("moved/file.txt")));
            parent.replace(null, null);
            assertEquals("locked", Files.readString(victim.resolve("file.txt")));
            assertFalse(Files.exists(tmp.resolve("moved/file.txt")));
        }
    }
    @Test void missingParentFailsClosedAndKeepsBackup() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("missing")); var manager = manager(root);
        Path directory = Files.createDirectories(root.resolve("1/editable/references"));
        Files.writeString(directory.resolve("file.txt"), "before");
        var snapshot = manager.captureEvolutionPreimage("editable", 1L, "write_file", "references/file.txt");
        Files.delete(directory.resolve("file.txt")); Files.delete(directory);
        assertThrows(IOException.class, snapshot::restore);
        assertThrows(IOException.class, () -> snapshot.materializeCurrent("current".getBytes()));
        assertFalse(Files.exists(directory)); assertTrue(Files.exists(snapshot.backupLocation()));
    }
    @Test void removesOnlyInitiallyMissingEmptyDirectories() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("prune")); var manager = manager(root);
        Path skill = Files.createDirectories(root.resolve("1/editable"));
        var snapshot = manager.captureEvolutionPreimage("editable", 1L, "write_file", "references/nested/file.txt");
        Path nested = Files.createDirectories(skill.resolve("references/nested"));
        Files.writeString(nested.resolve("file.txt"), "new"); snapshot.restore();
        assertFalse(Files.exists(skill.resolve("references"))); assertTrue(Files.exists(skill));
        snapshot = manager.captureEvolutionPreimage("editable", 1L, "write_file", "references/nested/file.txt");
        nested = Files.createDirectories(skill.resolve("references/nested"));
        Files.writeString(nested.resolve("file.txt"), "new"); Files.writeString(nested.resolve("unrelated.txt"), "keep");
        snapshot.restore(); assertEquals("keep", Files.readString(nested.resolve("unrelated.txt")));
    }
    @Test void restoresProtocolMarkerAndCurrentRemovesIt() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("protocol")); var manager = manager(root);
        Path skill = Files.createDirectories(root.resolve("1/editable"));
        Path target = Files.writeString(skill.resolve("SKILL.md"), "before");
        Path marker = Files.writeString(skill.resolve(vip.mate.skill.runtime.SkillContentReconciler.SYNC_MARKER), "marker-before");
        var snapshot = manager.captureEvolutionPreimage("editable", 1L, "update", null);
        Files.writeString(target, "after"); Files.writeString(marker, "marker-after"); snapshot.restore();
        assertEquals("before", Files.readString(target)); assertEquals("marker-before", Files.readString(marker));
        snapshot.materializeCurrent("current".getBytes()); assertEquals("current", Files.readString(target));
        assertFalse(Files.exists(marker));
    }
    @Test void materializeCurrentPreservesRestrictiveAndExecutablePermissions() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("permissions")); var manager = manager(root);
        Path skill = Files.createDirectories(root.resolve("1/editable/references"));
        Path target = Files.writeString(skill.resolve("file.txt"), "before");
        var snapshot = manager.captureEvolutionPreimage("editable", 1L, "write_file", "references/file.txt");
        for (String mode : new String[]{"rw-------", "rwxr-xr-x", "r--r--r--"}) {
            Files.setPosixFilePermissions(target, PosixFilePermissions.fromString(mode));
            snapshot.materializeCurrent("current".getBytes());
            assertEquals("current", Files.readString(target));
            assertEquals(PosixFilePermissions.fromString(mode), Files.getPosixFilePermissions(target));
        }
    }
    @Test void restoresReadonlyAndMissingFilesThroughDeploymentAlias() throws Exception {
        Path root = Files.createDirectories(tmp.resolve("actual")); Path alias = Files.createSymbolicLink(tmp.resolve("configured"), root);
        var manager = manager(alias); Path skill = Files.createDirectories(root.resolve("1/editable/references"));
        Path target = Files.writeString(skill.resolve("file.txt"), "before");
        Files.setPosixFilePermissions(target, PosixFilePermissions.fromString("r--r--r--"));
        var snapshot = manager.captureEvolutionPreimage("editable", 1L, "write_file", "references/file.txt");
        Files.delete(target); Files.writeString(target, "after"); snapshot.restore();
        assertEquals("before", Files.readString(target));
        assertEquals(PosixFilePermissions.fromString("r--r--r--"), Files.getPosixFilePermissions(target));
        var absent = manager.captureEvolutionPreimage("editable", 1L, "write_file", "references/new.txt");
        Files.writeString(skill.resolve("new.txt"), "new"); absent.restore(); assertFalse(Files.exists(skill.resolve("new.txt")));
        absent.materializeCurrent("current".getBytes()); assertEquals("current", Files.readString(skill.resolve("new.txt")));
    }
}
