package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Path;
import java.nio.file.Files;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DshReleaseCatalogTest {
    @Test void readsBootstrapMetadataWithoutCreatingCatalog(@TempDir Path root) {
        var catalog = new DshReleaseCatalog(root.resolve("absent").toString(), new ObjectMapper());
        assertEquals("0.2.2-rc.5", catalog.readOnlyRelease("0.2.2-rc.5").version());
        assertTrue(!Files.exists(root.resolve("absent")));
        assertThrows(IllegalArgumentException.class, () -> catalog.readOnlyRelease("9.9.9"));
        assertTrue(!Files.exists(root.resolve("absent")));
    }

    @Test void diagnosticsCanReportBlockedStorageWithoutInitializingCatalog(@TempDir Path root) throws Exception {
        Path file = Files.writeString(root.resolve("blocked"), "file");
        var installer = new DshPinnedInstaller(new ObjectMapper(), new DshReleaseCatalog(file.toString(), new ObjectMapper()));
        var report = installer.diagnostics("0.2.2-rc.5", file.resolve("candidate"));
        assertTrue(!report.ready());
        assertTrue(report.checks().stream().anyMatch(check -> "dsh.install_root_unwritable".equals(check.code())));
        assertEquals("file", Files.readString(file));
    }

    @Test void bootstrapLocksBecomeDurableCatalogEntries(@TempDir Path root) throws Exception {
        var catalog = new DshReleaseCatalog(root.toString(), new ObjectMapper());
        assertEquals("0.2.2-rc.5", catalog.recommendedVersion());
        assertEquals(7, catalog.releases().size());
        Path lock = catalog.prepare("0.2.2-rc.5");
        assertTrue(lock.startsWith(root.resolve("catalog")));
        assertEquals("^24.9.0", catalog.release("0.2.2-rc.5").nodeRange());
        assertTrue(catalog.release("0.2.2-rc.5").managedPatch());
    }
    @Test void officialMetadataPersistsWithoutInstalling(@TempDir Path root) throws Exception {
        var mapper = new ObjectMapper();
        var catalog = new DshReleaseCatalog(root.toString(), mapper) {
            @Override protected String fetchMetadata(String version) {
                return "{\"name\":\"@deepseek-ai/dsh\",\"version\":\"1.2.3\",\"engines\":{\"node\":\">=24.9.0\"},\"dist\":{\"tarball\":\"https://registry.npmjs.org/@deepseek-ai/dsh/-/dsh-1.2.3.tgz\",\"integrity\":\"sha512-" + "A".repeat(86) + "==\"}}";
            }
        };
        var release = catalog.addVersion("1.2.3");
        assertEquals(">=24.9.0", release.nodeRange());
        assertEquals("official-npm", release.source());
        assertTrue(!release.prepared());
        assertEquals(release, new DshReleaseCatalog(root.toString(), mapper).release("1.2.3"));
        assertEquals(release, new DshReleaseCatalog(root.toString(), mapper).readOnlyRelease("1.2.3"));
    }
    @Test void existingExactDescriptorCannotBeReplacedByRegistryChanges(@TempDir Path root) throws Exception {
        var first = fakeCatalog(root, new AtomicInteger(), false, false);
        var original = first.addVersion("1.2.3");
        var changedRegistry = new DshReleaseCatalog(root.toString(), new ObjectMapper()) {
            @Override protected String fetchMetadata(String version) {
                throw new AssertionError("Existing exact descriptor must not be fetched again");
            }
        };
        assertEquals(original, changedRegistry.addVersion("1.2.3"));
    }

    @Test void rootDependencyMustBindTheExactSdkVersion(@TempDir Path root) throws Exception {
        var catalog = fakeCatalog(root, new AtomicInteger(), false, false);
        catalog.addVersion("1.2.3");
        Path lock = catalog.prepare("1.2.3");
        var mapper = new ObjectMapper();
        var value = mapper.readTree(lock.toFile());
        var dependencies = (ObjectNode) value.path("packages").path("").path("dependencies");
        dependencies.put("@deepseek-ai/dsh", "^1.2.3");
        mapper.writeValue(lock.toFile(), value);
        assertThrows(IllegalArgumentException.class, () -> catalog.prepare("1.2.3"));
    }

    @Test void freezesFirstValidatedDependencyGraphAndNeverResolvesItAgain(@TempDir Path root) throws Exception {
        var count = new AtomicInteger();
        var catalog = fakeCatalog(root, count, false, false);
        catalog.addVersion("1.2.3");
        Path lock = catalog.prepare("1.2.3");
        String frozen = Files.readString(lock);
        assertEquals(lock, catalog.prepare("1.2.3"));
        assertEquals(1, count.get());
        assertEquals(frozen, Files.readString(lock));
        assertTrue(catalog.release("1.2.3").prepared());
    }

    @Test void rejectsMismatchedSdkIntegrityBeforePublishingLock(@TempDir Path root) throws Exception {
        var catalog = fakeCatalog(root, new AtomicInteger(), true, false);
        catalog.addVersion("1.2.3");
        assertThrows(IllegalArgumentException.class, () -> catalog.prepare("1.2.3"));
        assertTrue(!Files.exists(root.resolve("catalog/1.2.3.lock.json")));
    }

    @Test void newLifecycleScriptsRequirePolicyBeforePublishingLock(@TempDir Path root) throws Exception {
        var catalog = fakeCatalog(root, new AtomicInteger(), false, true);
        catalog.addVersion("1.2.3");
        var error = assertThrows(IllegalArgumentException.class, () -> catalog.prepare("1.2.3"));
        assertTrue(error.getMessage().contains("install_script_policy_required"));
        assertTrue(!Files.exists(root.resolve("catalog/1.2.3.lock.json")));
    }

    @Test void rejectsSymlinkedMetadataAndCatalogDirectories(@TempDir Path root) throws Exception {
        var catalog = new DshReleaseCatalog(root.toString(), new ObjectMapper());
        catalog.releases();
        Path file = root.resolve("catalog/0.2.2-rc.5.release.json");
        Path other = root.resolve("external.json");
        Files.move(file, other);
        Files.createSymbolicLink(file, other);
        assertThrows(IllegalStateException.class, () -> catalog.release("0.2.2-rc.5"));
        Path next = Files.createDirectory(root.resolve("next"));
        Files.createSymbolicLink(next.resolve("catalog"), root.resolve("catalog"));
        assertThrows(IllegalStateException.class, () -> new DshReleaseCatalog(next.toString(), new ObjectMapper()).releases());
    }

    private static DshReleaseCatalog fakeCatalog(Path root, AtomicInteger count, boolean wrongIntegrity, boolean unknownScript) {
        var mapper = new ObjectMapper();
        return new DshReleaseCatalog(root.toString(), mapper) {
            @Override protected String fetchMetadata(String version) throws Exception {
                return mapper.writeValueAsString(Map.of("name", "@deepseek-ai/dsh", "version", version,
                        "dist", Map.of("tarball", "https://registry.npmjs.org/@deepseek-ai/dsh/-/dsh-" + version + ".tgz", "integrity", integrity("A"))));
            }
            @Override protected void resolveLock(Path staging) throws Exception {
                count.incrementAndGet();
                var sdk = Map.of("version", "1.2.3", "resolved", "https://registry.npmjs.org/@deepseek-ai/dsh/-/dsh-1.2.3.tgz",
                        "integrity", integrity(wrongIntegrity ? "B" : "A"));
                var dependency = Map.of("version", "1.0.0", "resolved", "https://registry.npmjs.org/unknown/-/unknown-1.0.0.tgz",
                        "integrity", integrity("A"), "hasInstallScript", unknownScript);
                mapper.writeValue(staging.resolve("package-lock.json").toFile(), Map.of("lockfileVersion", 3, "packages", Map.of(
                        "", Map.of("dependencies", Map.of("@deepseek-ai/dsh", "1.2.3")),
                        "node_modules/@deepseek-ai/dsh", sdk, "node_modules/unknown", dependency)));
            }
        };
    }

    private static String integrity(String character) { return "sha512-" + character.repeat(86) + "=="; }

    @Test void refusesSelectorsAndUntrustedLocksBeforeNetwork(@TempDir Path root) {
        var catalog = new DshReleaseCatalog(root.toString(), new ObjectMapper());
        for (String selector : new String[]{"latest", "^1.2.3", "https://evil.test/a", "1.2.3/../../x", "01.2.3"})
            assertThrows(IllegalArgumentException.class, () -> catalog.addVersion(selector));
        assertThrows(IllegalArgumentException.class, () -> catalog.validateLock(new ObjectMapper().readTree(
                "{\"packages\":{\"node_modules/x\":{\"resolved\":\"https://evil.test/x.tgz\",\"integrity\":\"sha512-a\"}}}")));
    }
}
