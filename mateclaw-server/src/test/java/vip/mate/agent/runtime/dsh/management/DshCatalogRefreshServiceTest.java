package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class DshCatalogRefreshServiceTest {
    @Test void statusIsLocalAndRefreshIsSingleFlightAndDurable(@TempDir Path root) throws Exception {
        var mapper = new ObjectMapper();
        var policy = new DshManagementPolicy(root.toString(), mapper);
        var queue = new ArrayList<Runnable>();
        var calls = new AtomicInteger();
        var service = service(root, policy, queue, () -> { calls.incrementAndGet(); return "{\"latest\":\"1.2.3\",\"next\":\"1.2.3\"}"; });
        assertEquals(true, service.status(false).get("stale"));
        assertEquals(0, calls.get());
        assertEquals(true, service.status(true).get("refreshing"));
        service.refresh();
        assertEquals(1, queue.size());
        queue.removeFirst().run();
        assertEquals(1, calls.get());
        assertEquals(false, service.status(false).get("stale"));
        assertEquals(List.of("1.2.3"), service.status(false).get("discoveredVersions"));
        assertEquals(false, Files.exists(root.resolve("catalog/1.2.3.lock.json")));
        var restarted = service(root, policy, queue, () -> { throw new AssertionError("local read"); });
        assertEquals(service.status(false), restarted.status(false));
        restarted.status(true);
        assertTrue(queue.isEmpty());
    }

    @Test void failureRetainsLastGoodAndDoesNotExposeRawErrors(@TempDir Path root) throws Exception {
        var policy = new DshManagementPolicy(root.toString(), new ObjectMapper());
        var queue = new ArrayList<Runnable>();
        var service = service(root, policy, queue, () -> "{\"latest\":\"1.2.3\"}");
        service.refresh(); queue.removeFirst().run();
        var good = service.status(false);
        var failing = service(root, policy, queue, () -> { throw new Exception("SECRET https://credential@host"); });
        failing.refresh(); queue.removeFirst().run();
        assertEquals(good.get("lastSuccessAt"), failing.status(false).get("lastSuccessAt"));
        assertEquals(good.get("discoveredVersions"), failing.status(false).get("discoveredVersions"));
        assertEquals("dsh.catalog_refresh_failed", failing.status(false).get("errorCode"));
        assertFalse(failing.status(false).toString().contains("SECRET"));
    }

    @Test void validatesAllSelectorsBeforeMetadataAndBoundsTagCount(@TempDir Path root) throws Exception {
        var policy = new DshManagementPolicy(root.toString(), new ObjectMapper());
        for (String tags : List.of("{\"latest\":\"1.2.3\",\"next\":\"^1.2.3\"}", "[]", "{\"a\":42}")) {
            var queue = new ArrayList<Runnable>();
            var service = service(root, policy, queue, () -> tags);
            service.refresh(); queue.removeFirst().run();
            assertEquals("dsh.catalog_refresh_failed", service.status(false).get("errorCode"));
            assertFalse(Files.exists(root.resolve("catalog/1.2.3.release.json")));
        }
    }

    @Test void disabledPolicyStillAllowsExplicitRefreshAndTtlChangesApply(@TempDir Path root) throws Exception {
        var policy = new DshManagementPolicy(root.toString(), new ObjectMapper());
        policy.update(new DshManagementPolicy.Values(false, 60, 2));
        var queue = new ArrayList<Runnable>();
        var service = service(root, policy, queue, () -> "{\"latest\":\"1.2.3\"}");
        service.status(true);
        assertTrue(queue.isEmpty());
        service.refresh(); queue.removeFirst().run();
        policy.update(new DshManagementPolicy.Values(true, 5, 2));
        var later = new DshCatalogRefreshService(new DshReleaseCatalog(root.toString(), new ObjectMapper()),
                policy, root.toString(), new ObjectMapper(),
                Clock.fixed(Instant.parse("2026-12-07T12:06:00Z"), ZoneOffset.UTC), queue::add, () -> "{}");
        assertEquals(true, later.status(true).get("stale"));
        assertEquals(1, queue.size());
    }

    @Test void corruptStateIsSafeAndDoesNotExposeStoredText(@TempDir Path root) throws Exception {
        Files.writeString(root.resolve("catalog-refresh.json"), "{SECRET");
        var service = service(root, new DshManagementPolicy(root.toString(), new ObjectMapper()),
                new ArrayList<>(), () -> "{}");
        assertEquals(true, service.status(false).get("stale"));
        assertEquals("dsh.catalog_refresh_state_invalid", service.status(false).get("errorCode"));
        assertFalse(service.status(false).toString().contains("SECRET"));
    }

    @Test void existingDescriptorAndLockRemainByteIdentical(@TempDir Path root) throws Exception {
        var policy = new DshManagementPolicy(root.toString(), new ObjectMapper());
        var catalog = new DshReleaseCatalog(root.toString(), new ObjectMapper());
        catalog.releases();
        Path descriptor = root.resolve("catalog/0.2.2-rc.5.release.json");
        Path lock = root.resolve("catalog/0.2.2-rc.5.lock.json");
        String metadata = Files.readString(descriptor);
        String frozen = Files.readString(lock);
        var queue = new ArrayList<Runnable>();
        var service = service(root, policy, queue, () -> "{\"latest\":\"0.2.2-rc.5\"}");
        service.refresh(); queue.removeFirst().run();
        assertEquals(metadata, Files.readString(descriptor));
        assertEquals(frozen, Files.readString(lock));
        assertEquals("0.2.2-rc.5", catalog.recommendedVersion());
    }

    @Test void rejectsOversizedTagAndVersionSetsBeforeAnyMetadata(@TempDir Path root) throws Exception {
        var policy = new DshManagementPolicy(root.toString(), new ObjectMapper());
        for (int count : List.of(9, 17)) {
            var document = new ObjectMapper().createObjectNode();
            for (int i = 0; i < count; i++) document.put("tag" + i, count == 17 ? "1.2.3" : "1.2." + i);
            var queue = new ArrayList<Runnable>();
            var service = service(root, policy, queue, document::toString);
            service.refresh(); queue.removeFirst().run();
            assertEquals("dsh.catalog_refresh_failed", service.status(false).get("errorCode"));
            assertFalse(Files.exists(root.resolve("catalog")));
        }
    }

    @Test void laterMetadataFailurePublishesNoEarlierDescriptor(@TempDir Path root) throws Exception {
        var mapper = new ObjectMapper();
        var policy = new DshManagementPolicy(root.toString(), mapper);
        var catalog = new DshReleaseCatalog(root.toString(), mapper) {
            @Override protected String fetchMetadata(String version) throws Exception {
                if (version.equals("1.2.4")) throw new Exception("SECRET registry failure");
                return "{\"name\":\"@deepseek-ai/dsh\",\"version\":\"1.2.3\",\"dist\":{\"tarball\":\"https://registry.npmjs.org/a.tgz\",\"integrity\":\"sha512-" + "A".repeat(86) + "==\"}}";
            }
        };
        var queue = new ArrayList<Runnable>();
        var service = new DshCatalogRefreshService(catalog, policy, root.toString(), mapper,
                Clock.systemUTC(), queue::add, () -> "{\"latest\":\"1.2.3\",\"next\":\"1.2.4\"}");
        service.refresh(); queue.removeFirst().run();
        assertEquals("dsh.catalog_refresh_failed", service.status(false).get("errorCode"));
        assertFalse(Files.exists(root.resolve("catalog/1.2.3.release.json")));
        assertEquals("", service.status(false).get("lastSuccessAt"));
    }

    private DshCatalogRefreshService service(Path root, DshManagementPolicy policy, List<Runnable> queue,
                                              DshCatalogRefreshService.TagSource tags) {
        var mapper = new ObjectMapper();
        var catalog = new DshReleaseCatalog(root.toString(), mapper) {
            @Override protected String fetchMetadata(String version) {
                return "{\"name\":\"@deepseek-ai/dsh\",\"version\":\"" + version + "\",\"dist\":{\"tarball\":\"https://registry.npmjs.org/a.tgz\",\"integrity\":\"sha512-" + "A".repeat(86) + "==\"}}";
            }
        };
        return new DshCatalogRefreshService(catalog, policy, root.toString(), mapper,
                Clock.fixed(Instant.parse("2026-12-07T12:00:00Z"), ZoneOffset.UTC), queue::add, tags);
    }
}
