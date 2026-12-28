package vip.mate.agentgraph;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import vip.mate.agentgraph.config.AgentGraphConfiguration;
import vip.mate.agentgraph.config.AgentGraphProperties;
import vip.mate.agentgraph.config.AgentGraphProperties.Execution;
import vip.mate.agentgraph.controller.AgentGraphFeaturesController;
import vip.mate.agentgraph.controller.AgentGraphFeaturesController.Features;
import vip.mate.agentgraph.engine.AgentGraphExecutor;

import java.time.Duration;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentGraphConfigurationTest {
    private final ApplicationContextRunner context = new ApplicationContextRunner()
            .withUserConfiguration(AgentGraphConfiguration.class, AgentGraphFeaturesController.class);

    @Test
    void masterSwitchWinsAndChildSwitchesAreIndependent() {
        context.run(ctx -> {
            assertFalse(ctx.containsBean("agentGraphExecutor"));
            assertEquals(new Features(false, false, false), ctx.getBean(AgentGraphFeaturesController.class).features().getData());
            assertEquals(new Execution(10, 256, 300, 120), ctx.getBean(AgentGraphProperties.class).execution());
        });
        for (boolean enabled : new boolean[]{false, true}) {
            for (boolean chat : new boolean[]{false, true}) {
                for (boolean api : new boolean[]{false, true}) {
                    context.withPropertyValues("mateclaw.agent-graph.enabled=" + enabled,
                            "mateclaw.agent-graph.chat-enabled=" + chat,
                            "mateclaw.agent-graph.open-api.enabled=" + api,
                            "mateclaw.agent-graph.execution.max-steps=42").run(ctx -> {
                        assertEquals(enabled, ctx.containsBean("agentGraphExecutor"));
                        assertEquals(42, ctx.getBean(AgentGraphProperties.class).execution().maxSteps());
                        assertEquals(new Features(enabled, enabled && chat, enabled && api),
                                ctx.getBean(AgentGraphFeaturesController.class).features().getData());
                    });
                }
            }
        }
    }

    @Test
    void limitsQueueAndStepsAndReleasesCancelledSlot() throws Exception {
        assertThrows(IllegalArgumentException.class, () -> new Execution(0, 1, 5, 1));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = new AgentGraphExecutor(new Execution(1, 1, 10, 2))) {
            var first = pool.submit(budget -> {
                started.countDown();
                try {
                    return release.await(6, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return false;
                }
            });
            assertTrue(started.await(3, TimeUnit.SECONDS));
            var queued = pool.submit(budget -> false);
            assertThrows(RejectedExecutionException.class, () -> pool.submit(budget -> false));
            assertTrue(queued.cancel(true));
            var next = pool.submit(budget -> {
                assertTrue(Thread.currentThread().getName().startsWith("agent-graph-run-"));
                assertEquals(Duration.ofSeconds(2), assertDoesNotThrow(budget::reserveStep));
                assertThrows(IllegalStateException.class, budget::reserveStep);
                return true;
            });
            release.countDown();
            assertTrue(first.get(3, TimeUnit.SECONDS));
            assertTrue(next.get(3, TimeUnit.SECONDS));
        }
    }

    @Test
    void deadlineInterruptsWorkAndBoundsNodeTimeout() throws Exception {
        var interrupted = new CountDownLatch(1);
        try (var pool = new AgentGraphExecutor(new Execution(1, 1, 1, 30))) {
            var result = pool.submit(budget -> {
                try {
                    assertTrue(budget.reserveStep().compareTo(Duration.ofSeconds(1)) <= 0);
                    new CountDownLatch(1).await(8, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                    interrupted.countDown();
                    Thread.currentThread().interrupt();
                } catch (TimeoutException e) {
                    throw new AssertionError(e);
                }
                return false;
            });
            var failure = assertThrows(ExecutionException.class, () -> result.get(5, TimeUnit.SECONDS));
            assertInstanceOf(TimeoutException.class, failure.getCause());
            assertTrue(interrupted.await(2, TimeUnit.SECONDS));
        }
    }
}
