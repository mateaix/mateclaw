package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Clock;
import java.util.HashMap;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Explicit disposable root; official metadata discovery only, no installation or user database. */
@EnabledIfEnvironmentVariable(named = "MATECLAW_DSH_CATALOG_ACCEPTANCE_ROOT", matches = ".+")
class DshCatalogRefreshAcceptanceTest {
    @Test void officialTagDiscoveryRetainsAllPinnedLocksAndCuratedRecommendation() throws Exception {
        Path parent = Path.of(System.getenv("MATECLAW_DSH_CATALOG_ACCEPTANCE_ROOT"));
        Files.createDirectories(parent);
        Path root = Files.createTempDirectory(parent, "catalog-");
        var mapper = new ObjectMapper();
        var catalog = new DshReleaseCatalog(root.toString(), mapper);
        Map<Path, String> original = new HashMap<>();
        for (var release : catalog.releases()) {
            Path descriptor = root.resolve("catalog/" + release.version() + ".release.json");
            Path lock = root.resolve("catalog/" + release.version() + ".lock.json");
            original.put(descriptor, Files.readString(descriptor));
            original.put(lock, Files.readString(lock));
        }
        String recommendation = catalog.recommendedVersion();
        var refresh = new DshCatalogRefreshService(catalog, new DshManagementPolicy(root.toString(), mapper),
                root.toString(), mapper, Clock.systemUTC(), Runnable::run, catalog::fetchDistributionTags);
        Map<String, Object> result = refresh.refresh();
        assertEquals("", result.get("errorCode"), result.toString());
        assertEquals(false, result.get("stale"));
        assertFalse(result.get("lastSuccessAt").toString().isBlank());
        assertFalse(result.get("discoveredVersions").toString().equals("[]"));
        assertEquals(recommendation, catalog.recommendedVersion());
        for (var entry : original.entrySet()) assertEquals(entry.getValue(), Files.readString(entry.getKey()));
        assertTrue(catalog.releases().size() >= 7);
        System.out.println("DSH_CATALOG_REFRESH_ACCEPTANCE_OK " + result);
    }
}
