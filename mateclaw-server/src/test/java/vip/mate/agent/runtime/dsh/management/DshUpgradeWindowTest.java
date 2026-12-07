package vip.mate.agent.runtime.dsh.management;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import vip.mate.agent.runtime.dsh.DshRuntimeService;
import vip.mate.system.service.SettingCrypto;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.doAnswer;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.spy;
import static org.mockito.Mockito.when;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;

class DshUpgradeWindowTest {
    @TempDir Path root;

    @Test
    void cleanupRetriesDoNotBlockStatusAndRemainSingleFlight() throws Exception {
        Fixture f = fixture(1);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch returned = new CountDownLatch(1);
        doAnswer(invocation -> {
            entered.countDown();
            assertTrue(release.await(5, TimeUnit.SECONDS));
            return null;
        }).when(f.runtime).retryPendingHealthCleanup();
        Thread poll = Thread.ofVirtual().start(() -> {
            f.service.history();
            returned.countDown();
        });
        try {
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            assertTrue(returned.await(1, TimeUnit.SECONDS), "Status must not wait for Docker cleanup I/O");
            f.service.history();
            f.service.status();
            verify(f.runtime, times(1)).retryPendingHealthCleanup();
        } finally { release.countDown(); poll.join(5000); }
    }

    @Test
    void precheckUsesDisposableHomeAndKeepsOldRuntimeAvailable() throws Exception {
        Fixture f = fixture(2);
        AtomicInteger calls = new AtomicInteger();
        when(f.runtime.testConnectionAtHome(any(), any())).thenAnswer(invocation -> {
            if (calls.getAndIncrement() == 0) {
                Path home = invocation.getArgument(1);
                assertFalse(home.startsWith(f.home));
                assertFalse(Files.exists(home.resolve("w/a/state")));
                try (var lease = f.store.acquireLease("precheck", "admission")) { assertNotNull(lease); }
                return Map.of("success", false);
            }
            return Map.of("success", true);
        });
        Map<String, String> op = f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "precheck");
        assertEquals("FAILED", op.get("state"));
        assertEquals("FAILED", op.get("precheckStatus"));
        assertFalse(op.containsKey("blockedAt"));
        assertEquals("old", Files.readString(f.home.resolve("w/a/state")));
    }

    @Test
    void precheckReadsSnapshottedPatches() throws Exception {
        Fixture f = fixture(1);
        Path patch = Files.writeString(root.resolve("candidate.yml"), "original-patch");
        f.store.updateActiveValues(Map.of("dsh.patch_paths", "[\"" + patch + "\"]"));
        when(f.runtime.testConnectionAtHome(any(), any())).thenAnswer(invocation -> {
            DshRuntimeConfiguration configuration = invocation.getArgument(0);
            Path copied = Path.of(configuration.patchPaths().getFirst());
            assertFalse(copied.equals(patch));
            assertEquals("original-patch", Files.readString(copied));
            assertTrue(copied.startsWith(f.store.root().resolve("releases")));
            return Map.of("success", true);
        });
        Map<String, String> op = f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "patches");
        assertEquals("COMPLETED", op.get("state"));
        assertEquals("original-patch", Files.readString(patch));
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 4})
    void checksAllHomesWithBoundedParallelismAndRecordsWindow(int concurrency) throws Exception {
        Fixture f = fixture(5, concurrency);
        CountDownLatch pair = new CountDownLatch(concurrency);
        AtomicInteger running = new AtomicInteger();
        AtomicInteger maximum = new AtomicInteger();
        AtomicInteger checked = new AtomicInteger();
        when(f.runtime.testTaskAtHome(any(), any())).thenAnswer(invocation -> {
            Path home = invocation.getArgument(1);
            if (!Files.exists(home.resolve("profiles"))) return Map.of("success", true);
            int concurrent = running.incrementAndGet();
            maximum.accumulateAndGet(concurrent, Math::max);
            pair.countDown();
            assertTrue(pair.await(3, TimeUnit.SECONDS));
            checked.incrementAndGet();
            running.decrementAndGet();
            return Map.of("success", true);
        });
        Map<String, String> op = f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "parallel");
        assertEquals("COMPLETED", op.get("state"));
        assertEquals(5, checked.get());
        assertEquals(concurrency, maximum.get());
        assertEquals("5", op.get("homesChecked"));
        assertEquals(Integer.toString(concurrency), op.get("checkConcurrency"));
        assertNotNull(op.get("blockedAt"));
        assertNotNull(op.get("unblockedAt"));
        assertTrue(Long.parseLong(op.get("blockedDurationMs")) >= 0);
    }

    @Test
    void failureDrainsOtherWorkersBeforeReopeningAdmission() throws Exception {
        Fixture f = fixture(3);
        CountDownLatch slowStarted = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch failed = new CountDownLatch(1);
        AtomicInteger checks = new AtomicInteger();
        when(f.runtime.testTaskAtHome(any(), any())).thenAnswer(invocation -> {
            Path home = invocation.getArgument(1);
            if (!Files.exists(home.resolve("profiles"))) return Map.of("success", true);
            int number = checks.incrementAndGet();
            if (number == 1) {
                slowStarted.countDown();
                assertTrue(release.await(5, TimeUnit.SECONDS));
            } else {
                assertTrue(slowStarted.await(3, TimeUnit.SECONDS));
                failed.countDown();
                return Map.of("success", false);
            }
            return Map.of("success", true);
        });
        AtomicReference<Map<String, String>> result = new AtomicReference<>();
        Thread upgrade = Thread.ofVirtual().start(() -> result.set(f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "failure")));
        try {
            assertTrue(failed.await(5, TimeUnit.SECONDS));
            assertThrows(IllegalStateException.class, () -> f.store.acquireLease("blocked", "worker"));
        } finally { release.countDown(); upgrade.join(8000); }
        assertFalse(upgrade.isAlive());
        assertEquals("FAILED", result.get().get("state"));
        assertEquals(2, checks.get());
        try (var lease = f.store.acquireLease("released", "worker")) { assertNotNull(lease); }
    }

    @Test
    void configurationChangedDuringPrecheckNeverBlocksAdmission() throws Exception {
        Fixture f = fixture(1);
        when(f.runtime.testTaskAtHome(any(), any())).thenAnswer(invocation -> {
            f.store.updateActiveValues(Map.of("dsh.model_name", "changed"));
            return Map.of("success", true);
        });
        Map<String, String> op = f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "stale");
        assertEquals("FAILED", op.get("state"));
        assertEquals("dsh.stale_configuration", op.get("errorCode"));
        assertFalse(op.containsKey("blockedAt"));
        try (var lease = f.store.acquireLease("released", "stale")) { assertNotNull(lease); }
    }

    @Test
    void deferredHealthCleanupRetainsGateUntilEveryCallbackFinishes() throws Exception {
        Fixture f = fixture(2);
        ConcurrentLinkedQueue<Runnable> cleanups = new ConcurrentLinkedQueue<>();
        CountDownLatch started = new CountDownLatch(2);
        ThreadLocal<Boolean> failed = ThreadLocal.withInitial(() -> false);
        when(f.runtime.testTaskAtHome(any(), any())).thenAnswer(invocation -> {
            Path home = invocation.getArgument(1);
            if (!Files.exists(home.resolve("profiles"))) return Map.of("success", true);
            started.countDown();
            assertTrue(started.await(3, TimeUnit.SECONDS));
            failed.set(true);
            return Map.of("success", false);
        });
        doAnswer(invocation -> {
            Runnable callback = invocation.getArgument(0);
            if (failed.get()) { failed.remove(); cleanups.add(callback); }
            else callback.run();
            return null;
        }).when(f.runtime).releaseHealthLease(any());
        Map<String, String> op = f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "cleanup");
        assertEquals("true", op.get("cleanupPending"));
        assertFalse(op.containsKey("unblockedAt"));
        assertEquals(2, cleanups.size());
        cleanups.remove().run();
        assertEquals("CLEANUP_PENDING", f.store.operation(op.get("id")).get("state"));
        assertThrows(IllegalStateException.class, () -> f.store.acquireLease("blocked", "cleanup"));
        cleanups.remove().run();
        Map<String, String> completed = f.service.operation(op.get("id"));
        assertEquals("FAILED", completed.get("state"));
        assertEquals("false", completed.get("cleanupPending"));
        assertNotNull(completed.get("unblockedAt"));
        try (var lease = f.store.acquireLease("released", "cleanup")) { assertNotNull(lease); }
    }

    @Test
    void transientFinalizationFailureCanBeRetriedWithoutReleasingGateEarly() throws Exception {
        Fixture f = fixture(1);
        AtomicReference<Runnable> cleanup = new AtomicReference<>();
        ThreadLocal<Boolean> failed = ThreadLocal.withInitial(() -> false);
        when(f.runtime.testTaskAtHome(any(), any())).thenAnswer(invocation -> {
            Path home = invocation.getArgument(1);
            if (!Files.exists(home.resolve("profiles"))) return Map.of("success", true);
            failed.set(true);
            return Map.of("success", false);
        });
        doAnswer(invocation -> {
            if (failed.get()) { failed.remove(); cleanup.set(invocation.getArgument(0)); }
            else ((Runnable) invocation.getArgument(0)).run();
            return null;
        }).when(f.runtime).releaseHealthLease(any());
        AtomicInteger terminalWrites = new AtomicInteger();
        CountDownLatch gateReleased = new CountDownLatch(1);
        doAnswer(invocation -> {
            Map<String, String> values = invocation.getArgument(1);
            if ("FAILED".equals(values.get("state")) && terminalWrites.incrementAndGet() == 1)
                throw new IllegalStateException("transient journal write failure");
            Object result = invocation.callRealMethod();
            if (values.containsKey("unblockedAt")) gateReleased.countDown();
            return result;
        }).when(f.store).saveOperation(anyString(), any());
        Map<String, String> op = f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "journal-retry");
        cleanup.get().run();
        assertEquals("CLEANUP_PENDING", f.store.operation(op.get("id")).get("state"));
        assertThrows(IllegalStateException.class, () -> f.store.acquireLease("blocked", "journal"));
        for (int poll = 0; poll < 30 && gateReleased.getCount() != 0; poll++) {
            f.service.history();
            gateReleased.await(100, TimeUnit.MILLISECONDS);
        }
        assertEquals(0, gateReleased.getCount());
        assertEquals("FAILED", f.store.operation(op.get("id")).get("state"));
        assertEquals("false", f.store.operation(op.get("id")).get("cleanupPending"));
        try (var lease = f.store.acquireLease("released", "journal")) { assertNotNull(lease); }
    }

    @Test
    void successfulCommitRetriesMetricsWithoutChangingCommittedGeneration() throws Exception {
        Fixture f = fixture(1);
        AtomicBoolean allowMetrics = new AtomicBoolean();
        AtomicReference<String> firstUnblockedAt = new AtomicReference<>();
        CountDownLatch metricsSaved = new CountDownLatch(1);
        doAnswer(invocation -> {
            Map<String, String> values = invocation.getArgument(1);
            if (values.containsKey("unblockedAt")) {
                firstUnblockedAt.compareAndSet(null, values.get("unblockedAt"));
                if (!allowMetrics.get()) throw new IllegalStateException("transient metrics journal failure");
            }
            Object result = invocation.callRealMethod();
            if (values.containsKey("unblockedAt") && "COMPLETED".equals(values.get("state"))) metricsSaved.countDown();
            return result;
        }).when(f.store).saveOperation(anyString(), any());
        Map<String, String> op;
        try {
            op = assertDoesNotThrow(() -> f.service.upgrade("0.2.3-alpha.4", f.store.revision(), "metrics-retry"));
        } finally { allowMetrics.set(true); }
        String committed = f.store.activeRuntimeGeneration();
        for (int poll = 0; poll < 30 && metricsSaved.getCount() != 0; poll++) {
            f.service.history();
            metricsSaved.await(100, TimeUnit.MILLISECONDS);
        }
        assertEquals(0, metricsSaved.getCount());
        Map<String, String> completed = f.store.operation(op.get("id"));
        assertEquals("COMPLETED", completed.get("state"));
        assertEquals("false", completed.get("cleanupPending"));
        assertEquals(firstUnblockedAt.get(), completed.get("unblockedAt"));
        assertNotNull(completed.get("blockedDurationMs"));
        assertEquals(committed, f.store.activeRuntimeGeneration());
        assertEquals("old", Files.readString(Path.of(f.store.activeValues().get("dsh.home_root")).resolve("w/a/state")));
        assertEquals("old", Files.readString(f.home.resolve("w/a/state")));
    }

    private Fixture fixture(int homes) throws Exception { return fixture(homes, 2); }

    private Fixture fixture(int homes, int concurrency) throws Exception {
        ObjectMapper mapper = new ObjectMapper();
        DshGenerationStore store = spy(new DshGenerationStore(root.resolve("store").toString(), mapper, new SettingCrypto("test")));
        Path home = Files.createDirectories(root.resolve("original"));
        for (int i = 0; i < homes; i++) Files.createDirectories(home.resolve("w/" + (char) ('a' + i) + "/profiles"));
        Files.writeString(home.resolve("w/a/state"), "old");
        store.updateActiveValues(Map.of("dsh.home_root", home.toString(), "dsh.runtime_version", "0.1.7-rc.2"));
        DshRuntimeConfigService config = mock(DshRuntimeConfigService.class);
        when(config.resolve()).thenReturn(new DshRuntimeConfiguration("/bin/dsh", "", root.toString(), "", "model", "", "sdk", List.of(), home.toString()));
        DshRuntimeService runtime = mock(DshRuntimeService.class);
        when(runtime.testConnectionAtHome(any(), any())).thenReturn(Map.of("success", true));
        when(runtime.testTaskAtHome(any(), any())).thenReturn(Map.of("success", true));
        doAnswer(invocation -> { ((Runnable) invocation.getArgument(0)).run(); return null; }).when(runtime).releaseHealthLease(any());
        DshPinnedInstaller installer = mock(DshPinnedInstaller.class);
        when(installer.install(anyString(), any())).thenReturn(new DshPinnedInstaller.Installation("0.2.3-alpha.4", "darwin-arm64", "/bin/dsh", "hash"));
        DshManagementPolicy policy = mock(DshManagementPolicy.class);
        when(policy.values()).thenReturn(new DshManagementPolicy.Values(true, 60, concurrency));
        return new Fixture(store, runtime, home, new DshUpgradeService(store, config, runtime, installer, mapper, Runnable::run, policy));
    }

    private record Fixture(DshGenerationStore store, DshRuntimeService runtime, Path home, DshUpgradeService service) {}
}
