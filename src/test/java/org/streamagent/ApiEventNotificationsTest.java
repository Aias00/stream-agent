package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.streamagent.infrastructure.output.ApiEventNotifications;
import org.streamagent.proto.ServerEvent;

import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class ApiEventNotificationsTest {
    @Test
    void cancellingAnSseWatchDoesNotDropAnErrorDuringResourceCleanup() {
        try (var notifications = new ApiEventNotifications()) {
            var watch = notifications.watch(UUID.randomUUID().toString());
            StepVerifier.create(
                            reactor.core.publisher.Flux.using(
                                    () -> watch,
                                    resource ->
                                            resource.awaitChange(
                                                            resource.version(),
                                                            Duration.ofSeconds(30))
                                                    .flux(),
                                    ApiEventNotifications.Watch::close))
                    .thenAwait(Duration.ofMillis(10))
                    .thenCancel()
                    .verifyThenAssertThat()
                    .hasNotDroppedErrors();
            assertEquals(0, notifications.subscribers());
        }
    }

    private static final class TestMeters extends SimpleMeterRegistry implements AutoCloseable {}

    @Test
    void notificationsBeforeOrDuringWaitAreNotLostAndBurstsDoNotQueueFrames() {
        try (var notifications = new ApiEventNotifications();
                var watch = notifications.watch(UUID.randomUUID().toString())) {
            String task = UUID.randomUUID().toString();
            try (var target = notifications.watch(task)) {
                long before = target.version();
                for (int i = 1; i <= 10000; i++) notifications.committed(task, i);
                assertTrue(
                        target.awaitChange(before, Duration.ofSeconds(30))
                                .block(Duration.ofSeconds(1)));
                assertEquals(0, watch.version(), "Unrelated tasks must not wake this observer");
                var next = target.awaitChange(target.version(), Duration.ofSeconds(30)).toFuture();
                assertFalse(next.isDone());
                notifications.committed(task, 10001);
                assertTrue(next.join());
                // A single observation consumes every coalesced notification, regardless of burst
                // size.
                assertFalse(
                        target.awaitChange(target.version(), Duration.ofMillis(5))
                                .block(Duration.ofSeconds(1)));
            }
            assertEquals(1, notifications.subscribers());
        }
    }

    @Test
    void fallbackCompletionCanSynchronouslyReenterTheWaiter() {
        try (var notifications = new ApiEventNotifications();
                var watch = notifications.watch(UUID.randomUUID().toString())) {
            StepVerifier.withVirtualTime(
                            () ->
                                    watch.awaitChange(watch.version(), Duration.ofSeconds(1))
                                            .repeat(2))
                    .thenAwait(Duration.ofSeconds(3))
                    .expectNext(false, false, false)
                    .verifyComplete();
        }
    }

    @Test
    void fallbackRacingWithSignalStillAllowsTheNextWait() throws Exception {
        try (var notifications = new ApiEventNotifications();
                var timer = Executors.newSingleThreadScheduledExecutor()) {
            String task = UUID.randomUUID().toString();
            try (var watch = notifications.watch(task)) {
                for (int i = 1; i <= 50; i++) {
                    long sequence = i, version = watch.version();
                    var future = watch.awaitChange(version, Duration.ofMillis(1)).toFuture();
                    timer.schedule(
                                    () -> notifications.committed(task, sequence),
                                    1,
                                    TimeUnit.MILLISECONDS)
                            .get(1, TimeUnit.SECONDS);
                    assertNotNull(future.get(1, TimeUnit.SECONDS));
                    assertFalse(
                            watch.awaitChange(watch.version(), Duration.ofMillis(1))
                                    .block(Duration.ofSeconds(1)));
                }
            }
        }
    }

    @Test
    void observersAndPendingRedisPublicationsRemainBoundedWhenRedisStalls() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        when(redis.convertAndSend(anyString(), anyString()))
                .thenAnswer(
                        call -> {
                            entered.countDown();
                            try {
                                release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new IllegalStateException("publisher stopped", interrupted);
                            }
                            throw new IllegalStateException("offline");
                        });
        try (var meters = new TestMeters();
                var notifications = new ApiEventNotifications(redis, true, "test", false, meters)) {
            notifications.start();
            var watches = new ArrayList<ApiEventNotifications.Watch>();
            try {
                for (int i = 0; i < 128; i++)
                    watches.add(notifications.watch(UUID.randomUUID().toString()));
                assertThrows(
                        IllegalStateException.class,
                        () -> notifications.watch(UUID.randomUUID().toString()));
                notifications.committed(UUID.randomUUID().toString(), 1);
                assertTrue(entered.await(1, TimeUnit.SECONDS));
                assertTimeout(
                        Duration.ofSeconds(1),
                        () -> {
                            for (int i = 0; i < 2000; i++)
                                notifications.committed(UUID.randomUUID().toString(), i + 1);
                        });
                assertEquals(256, notifications.pendingPublications());
                assertTrue(
                        meters.get("agent.api.events.wakeup")
                                        .tags("source", "redis", "outcome", "dropped")
                                        .counter()
                                        .count()
                                > 0);
            } finally {
                release.countDown();
                watches.forEach(ApiEventNotifications.Watch::close);
            }
            assertEquals(0, notifications.subscribers());
        }
    }

    @Test
    void publicProjectionSignalsOnlyAfterItsNativeTransactionCommits() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            String task =
                    (String) f.tasks.submit(caller, "notification-commit", f.request()).get("id");
            String runId =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var run = f.base.store.claim(runId, "worker", 60000);
            assertNotNull(run);
            try (var watch = f.events.notifications().watch(task)) {
                long initial = watch.version();
                var delta =
                        ServerEvent.newBuilder().setType("text.delta").setText("preview").build();
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                f.base.store.sessionTransaction(
                                        run.sessionId(),
                                        () -> {
                                            assertTrue(f.base.store.output(run, delta));
                                            assertEquals(initial, watch.version());
                                            throw new IllegalStateException("rollback");
                                        }));
                assertEquals(initial, watch.version());
                f.base.store.sessionTransaction(
                        run.sessionId(),
                        () -> {
                            assertTrue(f.base.store.output(run, delta));
                            assertEquals(initial, watch.version());
                            return true;
                        });
                assertEquals(initial + 1, watch.version());
                var subscription = f.events.open(caller, task, null, true);
                try {
                    var event = f.events.read(subscription, 0).events().getLast();
                    assertTrue(event.createdAt() > 0);
                    assertTrue(event.ageAtReadNanos() >= 0);
                } finally {
                    f.events.close(subscription);
                }
            }
        }
    }
}
