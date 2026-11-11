package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.gateway.http.DatabaseTasks;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

class DatabaseTasksAdmissionTest {
    @Test
    void completionCallbacksCanImmediatelySubmitNextWorkAtTheSameLimit() throws Exception {
        for (boolean failFirst : new boolean[] {false, true}) {
            var meters = new SimpleMeterRegistry();
            var tasks = new DatabaseTasks(1, meters);
            var release = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            try {
                var first =
                        tasks.call(
                                () -> {
                                    entered.countDown();
                                    release.await();
                                    if (failFirst) throw new IllegalStateException("first failed");
                                    return "first";
                                });
                var next =
                        (failFirst
                                        ? first.onErrorResume(
                                                IllegalStateException.class,
                                                e -> tasks.call(() -> "second"))
                                        : first.flatMap(value -> tasks.call(() -> "second")))
                                .toFuture();
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                release.countDown();
                assertEquals("second", next.get(3, TimeUnit.SECONDS));
                assertEquals(0, meters.get("agent.database.http.rejected").counter().count());
            } finally {
                release.countDown();
                tasks.close();
                meters.close();
            }
        }
    }

    @Test
    void applicationPropertyOverridesTheAdmissionLimit() {
        try (var context =
                new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new org.springframework.core.env.MapPropertySource(
                                    "fixture",
                                    java.util.Map.of("agent.database.http-concurrency", "3")));
            context.registerBean(
                    io.micrometer.core.instrument.MeterRegistry.class, SimpleMeterRegistry::new);
            context.register(DatabaseTasks.class);
            context.refresh();
            assertEquals(
                    3,
                    context.getBean(io.micrometer.core.instrument.MeterRegistry.class)
                            .get("agent.database.http.limit")
                            .gauge()
                            .value());
        }
    }

    @Test
    void cancelledHttpSubscriberCannotFreeCapacityWhileDatabaseWorkStillRuns() throws Exception {
        var meters = new SimpleMeterRegistry();
        var tasks = new DatabaseTasks(1, meters);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var finished = new CountDownLatch(1);
        var interrupted = new AtomicBoolean();
        try {
            var subscription =
                    tasks.call(
                                    () -> {
                                        entered.countDown();
                                        try {
                                            release.await();
                                            return "done";
                                        } catch (InterruptedException ex) {
                                            interrupted.set(true);
                                            throw ex;
                                        } finally {
                                            finished.countDown();
                                        }
                                    })
                            .subscribe();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            subscription.dispose();
            var error =
                    assertThrows(
                            ResponseStatusException.class,
                            () -> tasks.call(() -> "must not run").block());
            assertEquals(503, error.getStatusCode().value());
            assertFalse(interrupted.get());
            assertEquals(1, meters.get("agent.database.http.active").gauge().value());
            assertEquals(1, meters.get("agent.database.http.rejected").counter().count());
            release.countDown();
            assertTrue(finished.await(3, TimeUnit.SECONDS));
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (meters.get("agent.database.http.active").gauge().value() != 0
                    && System.nanoTime() < deadline) Thread.sleep(5);
            assertEquals("recovered", tasks.call(() -> "recovered").block(Duration.ofSeconds(3)));
            assertEquals(0, meters.get("agent.database.http.active").gauge().value());
        } finally {
            release.countDown();
            tasks.close();
            meters.close();
        }
    }

    @Test
    void workFailuresAndShutdownReleasePermits() {
        var meters = new SimpleMeterRegistry();
        var tasks = new DatabaseTasks(2, meters);
        try {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            tasks.call(
                                            () -> {
                                                throw new IllegalStateException("fixture");
                                            })
                                    .block());
            tasks.close();
            assertEquals(
                    503,
                    assertThrows(
                                    ResponseStatusException.class,
                                    () -> tasks.call(() -> "closed").block())
                            .getStatusCode()
                            .value());
            assertEquals(0, meters.get("agent.database.http.active").gauge().value());
            assertEquals(2, meters.get("agent.database.http.limit").gauge().value());
            assertEquals(1, meters.get("agent.database.http.rejected").counter().count());
        } finally {
            tasks.close();
            meters.close();
        }
    }

    @Test
    void invalidConcurrencyCannotStart() {
        assertThrows(IllegalArgumentException.class, () -> new DatabaseTasks(0, null));
        assertThrows(IllegalArgumentException.class, () -> new DatabaseTasks(1025, null));
    }
}
