package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executor;

/** Asynchronous metadata discovery; never resolves dependencies or changes the active runtime. */
@Component
public class DshCatalogRefreshService {
    @FunctionalInterface interface TagSource { String fetch() throws Exception; }
    private final DshReleaseCatalog catalog;
    private final DshManagementPolicy policy;
    private final ObjectMapper mapper;
    private final Path statePath;
    private final Clock clock;
    private final Executor executor;
    private final TagSource tags;
    private boolean refreshing;
    private Instant lastAttemptAt;
    private Instant lastSuccessAt;
    private String errorCode = "";
    private List<String> discoveredVersions = List.of();

    @Autowired
    public DshCatalogRefreshService(DshReleaseCatalog catalog, DshManagementPolicy policy,
            @Value("${mateclaw.agent.runtime.dsh.install-root:${user.home}/.mateclaw/runtimes/deepseek-harness}") String root,
            ObjectMapper mapper) {
        this(catalog, policy, root, mapper, Clock.systemUTC(),
                task -> Thread.ofVirtual().name("dsh-catalog-refresh").start(task), catalog::fetchDistributionTags);
    }

    DshCatalogRefreshService(DshReleaseCatalog catalog, DshManagementPolicy policy, String root,
            ObjectMapper mapper, Clock clock, Executor executor, TagSource tags) {
        this.catalog = catalog;
        this.policy = policy;
        this.mapper = mapper;
        this.statePath = Path.of(root).toAbsolutePath().normalize().resolve("catalog-refresh.json");
        this.clock = clock;
        this.executor = executor;
        this.tags = tags;
        load();
    }

    public synchronized Map<String, Object> status(boolean triggerIfStale) {
        var values = policy.values();
        boolean stale = expired(lastSuccessAt, values.refreshIntervalMinutes());
        if (triggerIfStale && stale && values.refreshEnabled()
                && expired(lastAttemptAt, values.refreshIntervalMinutes())) start();
        return snapshot(stale);
    }

    public synchronized Map<String, Object> refresh() {
        start();
        return snapshot(expired(lastSuccessAt, policy.values().refreshIntervalMinutes()));
    }

    private boolean expired(Instant timestamp, int minutes) {
        return timestamp == null || !clock.instant().isBefore(timestamp.plus(Duration.ofMinutes(minutes)));
    }

    private void start() {
        if (refreshing) return;
        refreshing = true;
        lastAttemptAt = clock.instant();
        errorCode = "";
        try { executor.execute(this::runRefresh); }
        catch (RuntimeException error) {
            refreshing = false;
            errorCode = "dsh.catalog_refresh_failed";
        }
    }

    private void runRefresh() {
        try {
            String body = tags.fetch();
            if (body == null || body.length() > 1024 * 1024) throw new IOException("invalid tags");
            JsonNode document = mapper.readTree(body);
            if (document == null || !document.isObject() || document.size() > 16)
                throw new IOException("invalid tags");
            var versions = new LinkedHashSet<String>();
            for (JsonNode value : document) {
                if (!value.isTextual()) throw new IOException("invalid tags");
                DshReleaseCatalog.exactVersion(value.textValue());
                versions.add(value.textValue());
                if (versions.size() > 8) throw new IOException("too many versions");
            }
            // All selectors are validated before any metadata lookup. Existing entries are immutable.
            catalog.addVersions(List.copyOf(versions));
            Instant success = clock.instant();
            List<String> found = List.copyOf(versions);
            // Disk durability must not hold the monitor used by local status requests.
            persist(success, found, "");
            synchronized (this) {
                lastSuccessAt = success;
                discoveredVersions = found;
                errorCode = "";
            }
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            Instant previousSuccess;
            List<String> previousVersions;
            synchronized (this) {
                errorCode = "dsh.catalog_refresh_failed";
                previousSuccess = lastSuccessAt;
                previousVersions = discoveredVersions;
            }
            try { persist(previousSuccess, previousVersions, "dsh.catalog_refresh_failed"); }
            catch (IOException ignored) { /* Preserve the previous durable last-good state. */ }
        } finally {
            synchronized (this) { refreshing = false; }
        }
    }

    private Map<String, Object> snapshot(boolean stale) {
        var result = new LinkedHashMap<String, Object>();
        result.put("refreshing", refreshing);
        result.put("stale", stale);
        result.put("lastAttemptAt", lastAttemptAt == null ? "" : lastAttemptAt.toString());
        result.put("lastSuccessAt", lastSuccessAt == null ? "" : lastSuccessAt.toString());
        result.put("errorCode", errorCode);
        result.put("discoveredVersions", discoveredVersions);
        return Map.copyOf(result);
    }

    private void load() {
        if (!Files.exists(statePath)) return;
        try {
            if (Files.isSymbolicLink(statePath) || Files.size(statePath) > 16384) throw new IOException("invalid state");
            JsonNode state = mapper.readTree(Files.readAllBytes(statePath));
            Instant attempt = timestamp(state.path("lastAttemptAt").asText());
            Instant success = timestamp(state.path("lastSuccessAt").asText());
            JsonNode found = state.path("discoveredVersions");
            if (!state.isObject() || !found.isArray() || found.size() > 8) throw new IOException("invalid state");
            var versions = new ArrayList<String>();
            for (JsonNode value : found) {
                if (!value.isTextual()) throw new IOException("invalid version");
                DshReleaseCatalog.exactVersion(value.textValue());
                versions.add(value.textValue());
            }
            lastAttemptAt = attempt;
            lastSuccessAt = success;
            discoveredVersions = List.copyOf(versions);
            errorCode = "dsh.catalog_refresh_failed".equals(state.path("errorCode").asText())
                    ? "dsh.catalog_refresh_failed" : "";
        } catch (Exception error) { errorCode = "dsh.catalog_refresh_state_invalid"; }
    }

    private static Instant timestamp(String text) { return text.isEmpty() ? null : Instant.parse(text); }

    private void persist(Instant success, List<String> versions, String code) throws IOException {
        Files.createDirectories(statePath.getParent());
        if (Files.isSymbolicLink(statePath) || Files.isSymbolicLink(statePath.getParent())) throw new IOException("invalid state path");
        var state = Map.of("lastAttemptAt", lastAttemptAt == null ? "" : lastAttemptAt.toString(),
                "lastSuccessAt", success == null ? "" : success.toString(),
                "discoveredVersions", versions, "errorCode", code);
        Path temporary = Files.createTempFile(statePath.getParent(), ".catalog-refresh-", ".json");
        try {
            Files.write(temporary, mapper.writeValueAsBytes(state));
            try (var file = FileChannel.open(temporary, StandardOpenOption.WRITE)) { file.force(true); }
            Files.move(temporary, statePath, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally { Files.deleteIfExists(temporary); }
    }
}
