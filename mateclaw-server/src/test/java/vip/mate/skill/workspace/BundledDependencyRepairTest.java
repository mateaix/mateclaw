package vip.mate.skill.workspace;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.ApplicationEventPublisher;
import vip.mate.skill.model.SkillEntity;
import vip.mate.skill.model.SkillFileEntity;
import vip.mate.skill.runtime.SkillSecurityService;
import vip.mate.skill.service.SkillFileService;
import vip.mate.skill.service.SkillService;
import vip.mate.skill.workspace.bundle.SkillBundleMaterializer;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class BundledDependencyRepairTest {
    private static final String NAME = "research-paper-writing";
    private static final String REF = "references/experiment-patterns.md";
    private final SkillSecurityService scanner = new SkillSecurityService();

    private boolean flagged(String content) {
        return scanner.scanContent(content, NAME).getFindings().stream()
                .anyMatch(f -> "UNSAFE_DEPENDENCY".equals(f.getRuleId()));
    }

    @Test
    void scansInstallationCommentsButNotWarnings() {
        for (String command : List.of("# pip install krippendorffs-alpha",
                "python -m pip install --user Krippendorffs_Alpha==0.0.1",
                "uv pip install blogwatcher-cli", "npx tsc --noEmit", "npx -y get-shit-done-cc")) {
            assertTrue(flagged(command), command);
        }
        assertFalse(flagged("# Never install krippendorffs-alpha.\n# pip install krippendorff"));
        assertFalse(flagged("npm install typescript"));
    }

    @Test
    void checksAllBundledSkillText() throws IOException {
        try (var paths = Files.walk(Path.of("src/main/resources/skills"))) {
            for (Path file : paths.filter(Files::isRegularFile).toList()) {
                if (file.toString().matches(".*[.](md|sh|py|js|ts|yaml|yml|json|txt|html)$")) {
                    assertFalse(flagged(Files.readString(file)), file.toString());
                }
            }
        }
    }

    @Test
    void keepsEditedAndLockedManifests() throws IOException {
        var skill = new SkillEntity();
        skill.setName("ascii-art");
        skill.setBuiltin(true);
        String bundled = Files.readString(Path.of("src/main/resources/skills/ascii-art/SKILL.md"));
        String original = bundled.replace("# Use an active project virtual environment.\npython3 -m pip install pyfiglet",
                "pip install pyfiglet --break-system-packages -q");
        skill.setSkillContent(original);
        assertFalse(BundledDependencyRepair.preserveManifest(skill, bundled));
        skill.setLocked(true);
        assertTrue(BundledDependencyRepair.preserveManifest(skill, bundled));
        skill.setLocked(false);
        skill.setSkillContent(original + "my notes");
        assertTrue(BundledDependencyRepair.preserveManifest(skill, bundled));
        skill.setBuiltin(false);
        skill.setSkillContent(original);
        assertTrue(BundledDependencyRepair.preserveManifest(skill, bundled));
    }

    @Test
    void repairsPristineCopiesAndPreservesEditsAndLocks(@TempDir Path root) throws IOException {
        var skill = new SkillEntity();
        skill.setName(NAME);
        skill.setWorkspaceId(1L);
        skill.setId(715L);
        skill.setBuiltin(true);
        var settings = new SkillWorkspaceProperties();
        settings.setRoot(root.toString());
        var publisher = mock(ApplicationEventPublisher.class);
        var manager = new SkillWorkspaceManager(settings, publisher);
        var service = mock(SkillService.class);
        var files = mock(SkillFileService.class);
        when(service.findByName(NAME)).thenReturn(skill);
        var bundles = new BundledSkillSyncer(settings, manager, new SkillBundleMaterializer(), publisher, service, files);
        var sync = new SkillFileSyncer(service, files, manager, settings);
        var row = new SkillFileEntity();
        row.setFilePath(REF);
        when(files.listBySkillId(715L)).thenReturn(List.of(row));
        when(files.upsertBytes(eq(715L), eq(REF), any(byte[].class))).thenAnswer(call -> {
            byte[] bytes = call.getArgument(2);
            row.setContent(new String(bytes, StandardCharsets.UTF_8));
            row.setSha256(SkillFileService.sha256Hex(bytes));
            return row;
        });
        Path dir = Files.createDirectories(root.resolve("1").resolve(NAME));
        Path target = dir.resolve(REF);
        Files.createDirectories(target.getParent());
        Path manifest = Files.writeString(dir.resolve("SKILL.md"), "custom manifest");
        String fixed = Files.readString(Path.of("src/main/resources/skills", NAME, REF));
        String old = fixed.replace("# Never install the unrelated PyPI name krippendorffs-alpha.\n"
                + "# python -m pip install krippendorff", "# pip install krippendorffs-alpha");
        row.setContent(old);
        Files.writeString(target, old);
        skill.setLocked(true);
        bundles.sync();
        sync.syncOne(skill);
        assertEquals(old, row.getContent());
        assertEquals(old, Files.readString(target));
        skill.setLocked(false);
        bundles.sync();
        sync.syncOne(skill);
        assertEquals(fixed, row.getContent());
        assertEquals(fixed, Files.readString(target));
        assertEquals("custom manifest", Files.readString(manifest));
        row.setContent(old);
        Files.writeString(target, old + "manual");
        bundles.sync();
        sync.syncOne(skill);
        assertEquals(old + "manual", Files.readString(target));
        assertEquals(old + "manual", row.getContent());
        row.setContent("database edit");
        bundles.sync();
        sync.syncOne(skill);
        assertEquals("database edit", row.getContent());
        assertEquals(old + "manual", Files.readString(target));
    }
}
