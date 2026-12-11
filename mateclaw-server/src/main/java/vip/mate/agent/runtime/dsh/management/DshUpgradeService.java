package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.stereotype.Service;
import vip.mate.agent.runtime.dsh.DshRuntimeService;
import vip.mate.workspace.core.service.MemberFileIsolation;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileVisitResult;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.SimpleFileVisitor;
import java.nio.file.StandardCopyOption;
import java.nio.file.attribute.BasicFileAttributes;
import java.security.MessageDigest;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Asynchronous, journaled preparation and activation of isolated runtime generations. */
@Service
public class DshUpgradeService {
    private final DshGenerationStore store;
    private final DshRuntimeConfigService config;
    private final DshRuntimeService runtime;
    private final DshPinnedInstaller installer;
    private final ObjectMapper mapper;
    private final Executor executor;
    private final DshManagementPolicy policy;
    private final AtomicBoolean cleanupRetryRunning = new AtomicBoolean();
    private final Map<String, PendingFailure> pendingFailures = new ConcurrentHashMap<>();

    @Autowired
    public DshUpgradeService(DshGenerationStore store, DshRuntimeConfigService config,
                             DshRuntimeService runtime, DshPinnedInstaller installer, ObjectMapper mapper,
                             DshManagementPolicy policy) {
        this(store, config, runtime, installer, mapper, task -> Thread.ofVirtual().name("dsh-upgrade").start(task), policy);
    }

    public DshUpgradeService(DshGenerationStore store, DshRuntimeConfigService config,
                             DshRuntimeService runtime, DshPinnedInstaller installer, ObjectMapper mapper) {
        this(store, config, runtime, installer, mapper, task -> Thread.ofVirtual().name("dsh-upgrade").start(task), null);
    }

    DshUpgradeService(DshGenerationStore store, DshRuntimeConfigService config,
                      DshRuntimeService runtime, DshPinnedInstaller installer, ObjectMapper mapper, Executor executor) {
        this(store, config, runtime, installer, mapper, executor, null);
    }

    DshUpgradeService(DshGenerationStore store, DshRuntimeConfigService config,
                      DshRuntimeService runtime, DshPinnedInstaller installer, ObjectMapper mapper,
                      Executor executor, DshManagementPolicy policy) {
        this.store = store; this.config = config; this.runtime = runtime; this.installer = installer;
        this.mapper = mapper; this.executor = executor; this.policy = policy;
    }

    public Map<String, Object> status() {
        Map<String, Object> result = new HashMap<>();
        result.put("configRevision", store.revision());
        result.put("activeGeneration", store.activeGeneration());
        result.put("activeRuntimeGeneration", store.activeRuntimeGeneration());
        result.put("activeVersion", store.activeValues().getOrDefault("dsh.runtime_version", "unknown"));
        result.put("catalog", releases());
        result.put("recommendedVersion", recommendedVersion());
        result.put("supportStatus", "CANDIDATE_REQUIRES_VALIDATION");
        List<Map<String, String>> history = history();
        result.put("history", history);
        result.put("currentOperation", history.stream().filter(value -> !terminal(value.get("state"))).findFirst().orElse(Map.of()));
        return result;
    }

    public List<DshReleaseCatalog.Release> releases() {
        var releases = installer.releases();
        return releases == null || releases.isEmpty() ? DshReleaseCatalog.bootstrapReleases() : releases;
    }

    public String recommendedVersion() {
        String recommended = installer.recommendedVersion();
        if (recommended != null && !recommended.isBlank()) return recommended;
        return releases().getFirst().version();
    }

    public DshReleaseCatalog.Release addVersion(String version) throws Exception {
        return installer.addVersion(version);
    }

    public DshInstallDiagnostics.Report diagnostics(String version) {
        return installer.diagnostics(version, store.root());
    }

    public List<Map<String, String>> history() {
        retryCleanup();
        String active = store.activeRuntimeGeneration();
        return store.operations().stream().map(operation -> publicOperation(operation, active)).toList();
    }

    public Map<String, String> upgrade(String targetVersion, String expectedRevision, String idempotencyKey) {
        installer.validateTarget(targetVersion);
        return submit("upgrade", targetVersion, "", expectedRevision, idempotencyKey);
    }

    public Map<String, String> rollback(String originalOperation, String expectedRevision, String idempotencyKey) {
        Map<String, String> original = store.operation(originalOperation);
        if (!"COMPLETED".equals(original.get("state")) || original.getOrDefault("previousGeneration", "").isBlank()) {
            throw new IllegalStateException("dsh.rollback_unavailable");
        }
        if (idempotencyKey == null || !idempotencyKey.matches("[a-zA-Z0-9-]{1,100}")) throw new IllegalArgumentException("dsh.invalid_idempotency_key");
        Map<String, String> prior = null;
        try { prior = operation(digest("rollback:" + idempotencyKey)); }
        catch (IllegalArgumentException missing) {
            if (!"dsh.operation_missing".equals(missing.getMessage())) throw missing;
        }
        if (prior != null) {
            if (!original.get("previousGeneration").equals(prior.get("restoreGeneration"))
                    || !prior.get("expectedRevision").equals(expectedRevision)) throw new IllegalStateException("dsh.idempotency_conflict");
            return prior;
        }
        if (!original.get("candidateGeneration").equals(store.activeRuntimeGeneration())) {
            throw new IllegalStateException("dsh.rollback_generation_changed");
        }
        String previous = original.get("previousGeneration");
        return submit("rollback", store.generationValues(previous).getOrDefault("dsh.runtime_version", "unknown"),
                previous, expectedRevision, idempotencyKey);
    }

    public Map<String, String> operation(String id) {
        retryCleanup();
        return publicOperation(store.operation(id), store.activeRuntimeGeneration());
    }

    private void retryCleanup() {
        if (!cleanupRetryRunning.compareAndSet(false, true)) return;
        try {
            Thread.ofVirtual().name("dsh-upgrade-cleanup-retry").start(() -> {
                try { runtime.retryPendingHealthCleanup(); }
                catch (RuntimeException ignored) { /* Keep the admission gate until a later removal retry succeeds. */ }
                finally {
                    try { pendingFailures.values().forEach(PendingFailure::attempt); }
                    finally { cleanupRetryRunning.set(false); }
                }
            });
        } catch (RuntimeException ignored) {
            cleanupRetryRunning.set(false);
        }
    }

    private static boolean terminal(String state) {
        return "COMPLETED".equals(state) || "FAILED".equals(state) || "INTERRUPTED".equals(state);
    }

    private static Map<String, String> publicOperation(Map<String, String> operation, String active) {
        Map<String, String> result = new HashMap<>();
        for (String field : List.of("id", "kind", "targetVersion", "restoreGeneration", "expectedRevision", "state",
                "createdAt", "updatedAt", "candidateGeneration", "previousGeneration", "message", "handshakeStatus",
                "handshakeCheckedAt", "taskStatus", "taskCheckedAt", "homesChecked", "errorCode", "installStage", "installStageUpdatedAt",
                "precheckStatus", "precheckCheckedAt", "checkConcurrency", "blockedAt", "unblockedAt", "blockedDurationMs", "cleanupPending")) {
            if (operation.containsKey(field)) result.put(field, operation.get(field));
        }
        boolean rollback = "COMPLETED".equals(operation.get("state"))
                && !operation.getOrDefault("previousGeneration", "").isBlank()
                && active.equals(operation.get("candidateGeneration"));
        result.put("rollbackAvailable", Boolean.toString(rollback));
        return result;
    }

    private Map<String, String> submit(String kind, String version, String restore, String revision, String key) {
        if (MemberFileIsolation.isEnabled()) throw new SecurityException("DSH runtime is unavailable in member file isolation mode");
        if (key == null || !key.matches("[a-zA-Z0-9-]{1,100}")) throw new IllegalArgumentException("dsh.invalid_idempotency_key");
        String id = digest(kind + ":" + key);
        Map<String, String> op = DshGenerationStore.owner();
        op.putAll(Map.of("id", id, "kind", kind, "targetVersion", version, "restoreGeneration", restore,
                "expectedRevision", revision == null ? "" : revision, "state", "QUEUED", "createdAt", Instant.now().toString()));
        op.put("checkConcurrency", Integer.toString(policy == null ? 2 : policy.values().checkConcurrency()));
        op.put("cleanupPending", "false");
        if (store.createOperation(id, op)) executor.execute(() -> run(new HashMap<>(op)));
        Map<String, String> existing = operation(id);
        if (!version.equals(existing.get("targetVersion")) || !op.get("expectedRevision").equals(existing.get("expectedRevision"))
                || !restore.equals(existing.get("restoreGeneration"))) throw new IllegalStateException("dsh.idempotency_conflict");
        return existing;
    }

    private void run(Map<String, String> op) {
        String id = op.get("id");
        boolean gate = false;
        List<CompletableFuture<Void>> cleanups = Collections.synchronizedList(new ArrayList<>());
        try {
            String candidate = "run-" + UUID.randomUUID();
            op.put("candidateGeneration", candidate);
            Path directory = store.root().resolve("releases").resolve(candidate);
            transition(op, "PREPARING", "Preparing an isolated candidate");
            DshPinnedInstaller.Installation installation = null;
            if (op.get("kind").equals("upgrade")) {
                try (var progress = installer.trackProgress(stage -> {
                    op.put("installStage", stage);
                    op.put("installStageUpdatedAt", Instant.now().toString());
                    store.saveOperation(id, op);
                })) {
                    installation = installer.install(op.get("targetVersion"), directory.resolve("package"));
                }
            }
            Map<String, String> precheckValues = op.get("kind").equals("rollback")
                    ? new HashMap<>(store.generationValues(op.get("restoreGeneration"))) : snapshot(config.resolve());
            if (!op.get("kind").equals("rollback")) precheckValues.putAll(store.activeValues());
            applyInstallation(precheckValues, installation);
            Path precheckHome = Files.createDirectories(directory.resolve("precheck-home"));
            precheckValues.put("dsh.home_root", precheckHome.toString());
            snapshotPatches(precheckValues, directory.resolve("precheck-patches"));
            transition(op, "PRECHECKING", "Checking SDK and model in an independent candidate home");
            CheckResult precheck = checkHome(DshRuntimeConfigResolver.resolve(precheckValues, Map.of(), Map.of()), precheckHome, cleanups);
            op.put("precheckStatus", precheck.error() == null ? "PASSED" : "FAILED");
            op.put("precheckCheckedAt", Instant.now().toString());
            store.saveOperation(id, op);
            if (precheck.error() != null) throw precheck.error();
            store.beginUpgrade(id, op.get("expectedRevision"));
            gate = true;
            op.put("blockedAt", Instant.now().toString());
            transition(op, "DRAINING", "Waiting for active DSH turns; new DSH turns are temporarily blocked");
            if (!store.awaitDrained(Duration.ofSeconds(60))) throw new IllegalStateException("dsh.drain_timeout");
            Map<String, String> current = snapshot(config.resolve());
            current.putAll(store.activeValues());
            String previous = store.activeGeneration();
            if (previous.isBlank()) {
                previous = "baseline-" + UUID.randomUUID();
                store.saveSnapshot(id, previous, current);
            }
            op.put("previousGeneration", previous);
            Map<String, String> candidateValues = op.get("kind").equals("rollback")
                    ? store.generationValues(op.get("restoreGeneration")) : new HashMap<>(current);
            Path source = Path.of(candidateValues.get("dsh.home_root")).toAbsolutePath().normalize();
            Path home = directory.resolve("homes");
            transition(op, "SNAPSHOTTING", "Copying runtime data; original homes remain unchanged");
            copyHome(source, home);
            candidateValues.put("dsh.home_root", home.toString());
            snapshotPatches(candidateValues, directory.resolve("patches"));
            applyInstallation(candidateValues, installation);
            transition(op, "CHECKING", "Checking candidate SDK and model task");
            DshRuntimeConfiguration resolved = DshRuntimeConfigResolver.resolve(candidateValues, Map.of(), Map.of());
            List<Path> homes = new ArrayList<>();
            try (var paths = Files.walk(home)) {
                paths.filter(path -> path.getFileName().toString().equals("profiles") && Files.isDirectory(path))
                        .map(Path::getParent).forEach(homes::add);
            }
            if (homes.isEmpty()) homes.add(Files.createDirectories(home.resolve("candidate-check")));
            List<CheckResult> results = checkHomes(resolved, homes, Integer.parseInt(op.get("checkConcurrency")), cleanups);
            op.put("handshakeStatus", results.stream().allMatch(CheckResult::handshakePassed) ? "PASSED" : "FAILED");
            op.put("handshakeCheckedAt", Instant.now().toString());
            op.put("taskStatus", results.stream().allMatch(CheckResult::taskPassed) ? "PASSED" : "FAILED");
            op.put("taskCheckedAt", Instant.now().toString());
            op.put("homesChecked", Long.toString(results.stream().filter(CheckResult::taskAttempted).count()));
            store.saveOperation(id, op);
            for (CheckResult result : results) if (result.error() != null) throw result.error();
            if (results.size() != homes.size() || cleanups.stream().anyMatch(cleanup -> !cleanup.isDone()))
                throw new IllegalStateException("dsh.candidate_model_check_failed");
            transition(op, "ACTIVATING", "Candidate checks passed; committing generation");
            store.activate(id, candidate, candidateValues);
            transition(op, "COMPLETED", "Version and home switched together; old generation retained");
        } catch (Exception error) {
            if (error instanceof InterruptedException) Thread.currentThread().interrupt();
            failAfterCleanup(op, error, gate, cleanups);
            return;
        }
        try { releaseGate(op, gate); }
        catch (RuntimeException error) { failAfterCleanup(op, error, gate, cleanups); }
    }

    private void applyInstallation(Map<String, String> values, DshPinnedInstaller.Installation installation) {
        if (installation == null) return;
        values.put("dsh.executable_path", installation.executablePath());
        values.put("dsh.runtime_version", installation.version());
        values.put("dsh.platform", installation.platform());
        values.put("dsh.integrity", installation.integrity());
        String profile = installer.profileForVersion(installation.version());
        values.put("dsh.profile", profile == null || profile.isBlank() ? "sdk" : profile);
        values.put("dsh.cordis_config_path", "");
    }

    private record CheckResult(boolean handshakePassed, boolean taskPassed, boolean taskAttempted, Exception error) {}

    private CheckResult checkHome(DshRuntimeConfiguration configuration, Path home,
                                  List<CompletableFuture<Void>> cleanups) {
        boolean handshake = false;
        boolean taskAttempted = false;
        try {
            handshake = healthCall(() -> runtime.testConnectionAtHome(configuration, home), cleanups);
            if (!handshake) throw new IllegalStateException("dsh.candidate_handshake_failed");
            taskAttempted = true;
            if (!healthCall(() -> runtime.testTaskAtHome(configuration, home), cleanups))
                throw new IllegalStateException("dsh.candidate_model_check_failed");
            return new CheckResult(true, true, true, null);
        } catch (Exception error) {
            return new CheckResult(handshake, false, taskAttempted, error);
        }
    }

    private boolean healthCall(Supplier<Map<String, Object>> check, List<CompletableFuture<Void>> cleanups) {
        CompletableFuture<Void> cleaned = new CompletableFuture<>();
        cleanups.add(cleaned);
        Map<String, Object> result;
        try { result = check.get(); }
        finally {
            // Consume the runtime ThreadLocal before this worker starts any other check.
            runtime.releaseHealthLease(() -> cleaned.complete(null));
        }
        return Boolean.TRUE.equals(result.get("success")) && cleaned.isDone();
    }

    private List<CheckResult> checkHomes(DshRuntimeConfiguration configuration, List<Path> homes, int concurrency,
                                         List<CompletableFuture<Void>> cleanups) {
        int workers = Math.min(homes.size(), Math.max(1, Math.min(4, concurrency)));
        ExecutorService pool = Executors.newFixedThreadPool(workers, Thread.ofVirtual().name("dsh-candidate-check-", 0).factory());
        ConcurrentLinkedQueue<CheckResult> results = new ConcurrentLinkedQueue<>();
        AtomicInteger next = new AtomicInteger();
        AtomicBoolean failed = new AtomicBoolean();
        List<Future<?>> tasks = new ArrayList<>();
        boolean interrupted = false;
        try {
            for (int i = 0; i < workers; i++) tasks.add(pool.submit(() -> {
                while (!failed.get()) {
                    int index = next.getAndIncrement();
                    if (index >= homes.size() || failed.get()) return;
                    CheckResult result = checkHome(configuration, homes.get(index), cleanups);
                    if (result.error() != null) failed.set(true);
                    results.add(result);
                }
            }));
        } finally {
            pool.shutdown();
            // Do not cancel siblings: their processes and ThreadLocal cleanup ownership must drain normally.
            for (Future<?> task : tasks) {
                boolean finished = false;
                while (!finished) {
                    try { task.get(); finished = true; }
                    catch (InterruptedException error) { interrupted = true; failed.set(true); }
                    catch (Exception error) {
                        failed.set(true); finished = true;
                        results.add(new CheckResult(false, false, false, new IllegalStateException("dsh.candidate_model_check_failed")));
                    }
                }
            }
            boolean terminated = false;
            while (!terminated) {
                try { terminated = pool.awaitTermination(1, TimeUnit.SECONDS); }
                catch (InterruptedException error) { interrupted = true; }
            }
            if (interrupted) {
                Thread.currentThread().interrupt();
                results.add(new CheckResult(false, false, false, new InterruptedException("Candidate checks interrupted")));
            }
        }
        return List.copyOf(results);
    }

    private void failAfterCleanup(Map<String, String> op, Exception error, boolean gate,
                                  List<CompletableFuture<Void>> cleanups) {
        CompletableFuture<Void> allCleaned = CompletableFuture.allOf(cleanups.toArray(CompletableFuture[]::new));
        PendingFailure pending = new PendingFailure(op, error, gate, allCleaned);
        pendingFailures.put(op.get("id"), pending);
        if (!allCleaned.isDone()) pending.markPending();
        pending.finishing.set(false);
        // Register only after every worker has exited. A failed journal write remains retryable from status polls.
        allCleaned.thenRun(pending::attempt);
    }

    private final class PendingFailure {
        private final Map<String, String> operation;
        private final Exception error;
        private final boolean gate;
        private final CompletableFuture<Void> cleaned;
        private final AtomicBoolean finishing = new AtomicBoolean(true);
        private boolean committed;

        private PendingFailure(Map<String, String> operation, Exception error, boolean gate, CompletableFuture<Void> cleaned) {
            this.operation = operation; this.error = error; this.gate = gate; this.cleaned = cleaned;
            this.committed = "COMPLETED".equals(operation.get("state"));
        }

        private void markPending() {
            operation.put("cleanupPending", "true");
            operation.put("errorCode", DshManagementErrors.from(error).code());
            try {
                transition(operation, "CLEANUP_PENDING", "Waiting for candidate cleanup and operation recovery; active generation retained");
            } catch (RuntimeException ignored) { /* Retain the finalizer and admission gate for a later journal retry. */ }
        }

        private void attempt() {
            if (pendingFailures.get(operation.get("id")) != this || !cleaned.isDone()
                    || !finishing.compareAndSet(false, true)) return;
            try {
                if (pendingFailures.get(operation.get("id")) != this) return;
                finishFailure(operation, error, gate, committed);
                pendingFailures.remove(operation.get("id"), this);
            } catch (RuntimeException ignored) {
                committed |= "COMPLETED".equals(operation.get("state"));
                markPending();
            } finally {
                finishing.set(false);
            }
        }
    }

    private void finishFailure(Map<String, String> op, Exception error, boolean gate, boolean committed) {
        op.put("cleanupPending", "false");
        if (committed || op.getOrDefault("candidateGeneration", "!").equals(store.activeRuntimeGeneration())) {
            op.remove("errorCode");
            transition(op, "COMPLETED", "Activation committed; recovered completion record");
        } else {
            DshManagementErrors.Failure failure = DshManagementErrors.from(error);
            op.put("errorCode", failure.code());
            transition(op, "FAILED", failure.message());
        }
        releaseGate(op, gate);
    }

    private void releaseGate(Map<String, String> op, boolean gate) {
        if (!gate) return;
        store.finishUpgrade(op.get("id"));
        Instant unblocked = op.containsKey("unblockedAt") ? Instant.parse(op.get("unblockedAt")) : Instant.now();
        op.put("unblockedAt", unblocked.toString());
        op.put("blockedDurationMs", Long.toString(Math.max(0, Duration.between(Instant.parse(op.get("blockedAt")), unblocked).toMillis())));
        store.saveOperation(op.get("id"), op);
    }

    private Map<String, String> snapshot(DshRuntimeConfiguration c) throws IOException {
        Map<String, String> values = new HashMap<>();
        values.put("dsh.executable_path", c.executablePath());
        values.put("dsh.cordis_config_path", c.cordisConfigPath());
        values.put("dsh.working_directory", c.workingDirectory());
        values.put("dsh.base_url", c.baseUrl());
        values.put("dsh.model_name", c.modelName());
        values.put("dsh.api_key", c.apiKey());
        values.put("dsh.profile", c.profile());
        values.put("dsh.reasoning_effort", c.reasoningEffort());
        values.put("dsh.session_mode", c.sessionMode());
        values.put("dsh.patch_paths", mapper.writeValueAsString(c.patchPaths()));
        values.put("dsh.home_root", c.homeRoot());
        values.replaceAll((k, v) -> v == null ? "" : v);
        return values;
    }

    private void snapshotPatches(Map<String, String> values, Path destination) throws IOException {
        List<String> patches = mapper.readValue(values.getOrDefault("dsh.patch_paths", "[]"), new TypeReference<>() {});
        List<String> copied = new ArrayList<>();
        for (int i = 0; i < patches.size(); i++) {
            Path path = Path.of(patches.get(i));
            if (!path.isAbsolute() || Files.isSymbolicLink(path) || !Files.isRegularFile(path)) throw new IOException("Unsafe patch");
            Files.createDirectories(destination);
            Path target = destination.resolve(i + ".yml");
            Files.copy(path, target);
            copied.add(target.toString());
        }
        values.put("dsh.patch_paths", mapper.writeValueAsString(copied));
    }

    static void copyHome(Path source, Path destination) throws IOException {
        source = source.toAbsolutePath().normalize();
        destination = destination.toAbsolutePath().normalize();
        if (destination.startsWith(source) || source.startsWith(destination)) throw new IOException("Overlapping home snapshot");
        if (Files.isSymbolicLink(source)) throw new IOException("Home symlinks require explicit migration");
        Files.createDirectories(destination);
        if (!Files.exists(source)) return;
        final Path from = source;
        final Path to = destination;
        Files.walkFileTree(source, new SimpleFileVisitor<>() {
            @Override public FileVisitResult preVisitDirectory(Path dir, BasicFileAttributes attrs) throws IOException {
                Files.createDirectories(to.resolve(from.relativize(dir))); return FileVisitResult.CONTINUE;
            }
            @Override public FileVisitResult visitFile(Path file, BasicFileAttributes attrs) throws IOException {
                if (!attrs.isRegularFile() || Files.isSymbolicLink(file)) throw new IOException("Home symlinks and special files require explicit migration");
                Files.copy(file, to.resolve(from.relativize(file)), StandardCopyOption.COPY_ATTRIBUTES);
                return FileVisitResult.CONTINUE;
            }
        });
    }

    private void transition(Map<String, String> op, String state, String message) {
        op.put("state", state); op.put("message", message); op.put("updatedAt", Instant.now().toString());
        store.saveOperation(op.get("id"), op);
    }
    private static String digest(String text) {
        try { return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8))); }
        catch (Exception error) { throw new IllegalStateException(error); }
    }
}
