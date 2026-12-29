package vip.mate.llm.failover;

import org.junit.jupiter.api.Test;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProviderRequestAdmissionTest {
    @Test
    void differentProvidersProceedAndQueueTimeoutDoesNotDamageHealth() throws Exception {
        var props = new ProviderHealthProperties();
        props.setAdmissionTimeoutMs(20);
        var tracker = new ProviderHealthTracker(props);
        try (var first = tracker.acquireRequest("a", () -> false);
             var independent = tracker.acquireRequest("b", () -> false)) {
            assertNotNull(first);
            assertNotNull(independent);
            assertNull(tracker.acquireRequest("a", () -> false));
            assertTrue(tracker.snapshot().isEmpty());
        }
        try (var reused = tracker.acquireRequest("a", () -> false)) {
            assertNotNull(reused, "Closing the first stream must release its permit");
        }
    }

    @Test
    void onlyAContendedWorkerShowsQueueAndOnlyAWaitThatExpiresShowsTimeout() throws Exception {
        var props = new ProviderHealthProperties();
        props.setAdmissionTimeoutMs(250);
        var tracker = new ProviderHealthTracker(props);
        var states = new ArrayList<Boolean>();
        try (var worker = tracker.observeAdmission("worker", () -> states.add(tracker.isQueued("worker")))) {
            try (var occupied = tracker.acquireRequest("p", () -> false)) {
                assertNotNull(occupied);
                assertNull(tracker.acquireRequest("p", () -> false, "worker"));
            }
            assertEquals(ProviderHealthTracker.AdmissionState.TIMED_OUT, worker.state());
            assertEquals(List.of(true, false), states);
            try (var available = tracker.acquireRequest("p", () -> false, "worker")) {
                assertNotNull(available);
                assertEquals(ProviderHealthTracker.AdmissionState.ACTIVE, worker.state());
            }
        }
        assertFalse(tracker.isQueued("worker"));
    }

    @Test
    void queuedCancellationDoesNotStealOrLeakCapacity() throws Exception {
        var tracker = new ProviderHealthTracker(new ProviderHealthProperties());
        var cancel = new AtomicBoolean();
        try (var workers = Executors.newSingleThreadExecutor();
             var first = tracker.acquireRequest("a", () -> false)) {
            var entered = new CountDownLatch(1);
            var future = workers.submit(() -> {
                entered.countDown();
                return tracker.acquireRequest("a", cancel::get);
            });
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            cancel.set(true);
            var failure = assertThrows(ExecutionException.class, () -> future.get(1, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, failure.getCause());
        }
        try (var reused = tracker.acquireRequest("a", () -> false)) {
            assertNotNull(reused);
        }
    }
}
