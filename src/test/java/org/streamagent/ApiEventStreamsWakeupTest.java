package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.api.ApiEventStreams;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.output.ApiEventNotifications;

import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class ApiEventStreamsWakeupTest {
    private static final class TestMeters extends SimpleMeterRegistry implements AutoCloseable {}

    private static final class TestDatabase extends DatabaseTasks implements AutoCloseable {}

    private static ApiTaskEvents.Subscription subscription(long high) {
        return new ApiTaskEvents.Subscription(
                UUID.randomUUID().toString(),
                UUID.randomUUID().toString(),
                new ApiAccess.Principal("alpha", "key", Set.of("tasks:read")),
                true,
                0,
                high);
    }

    private static ApiTaskEvents.Batch empty() {
        return new ApiTaskEvents.Batch(List.of(), 0, false, null);
    }

    private static ApiTaskEvents.Batch preview() {
        return new ApiTaskEvents.Batch(
                List.of(
                        new ApiTaskEvents.Event(
                                1,
                                "task.preview",
                                Map.of("delta", "content"),
                                1,
                                1_000_000_000L,
                                System.nanoTime())),
                1,
                true,
                null);
    }

    private static ApiEventStreams stream(
            ApiTaskEvents events, DatabaseTasks database, Duration fallback) {
        return new ApiEventStreams(
                events, database, Duration.ofSeconds(10), Duration.ofSeconds(5), fallback);
    }

    @Test
    void commitDuringInitialSqlReadWakesAgainWithoutWaitingForFallback() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(0);
            var calls = new AtomicInteger();
            when(events.read(eq(sub), anyLong()))
                    .thenAnswer(
                            call -> {
                                if (calls.incrementAndGet() == 1) {
                                    notifications.committed(sub.taskId(), 1);
                                    return empty();
                                }
                                return preview();
                            });
            var frames =
                    stream(events, database, Duration.ofSeconds(30)).stream(sub)
                            .collectList()
                            .block(Duration.ofSeconds(2));
            assertNotNull(frames);
            assertEquals(
                    List.of("task.preview"),
                    frames.stream().map(frame -> frame.event()).filter(Objects::nonNull).toList());
            assertEquals(2, calls.get());
            assertEquals(0, notifications.subscribers());
            verify(events).close(sub);
        }
    }

    @Test
    void missedNotificationUsesFallbackAndRechecksAuthorization() {
        try (var meters = new TestMeters();
                var notifications = new ApiEventNotifications(null, false, "local", false, meters);
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(0);
            when(events.read(sub, 0)).thenReturn(empty(), preview());
            assertEquals(
                    2,
                    stream(events, database, Duration.ofMillis(20)).stream(sub)
                            .collectList()
                            .block(Duration.ofSeconds(2))
                            .size());
            verify(events, times(2)).read(sub, 0);
            assertEquals(
                    1,
                    meters.get("agent.api.events.read")
                            .tag("trigger", "fallback")
                            .counter()
                            .count());
            assertEquals(0, notifications.subscribers());
        }
    }

    @Test
    void byteLimitedPageContinuesImmediatelyWithoutWaitingForNotification() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(2);
            when(events.read(sub, 0))
                    .thenReturn(
                            new ApiTaskEvents.Batch(
                                    List.of(
                                            new ApiTaskEvents.Event(
                                                    1, "task.preview", Map.of("delta", "first"))),
                                    1,
                                    false,
                                    null,
                                    true));
            when(events.read(sub, 1))
                    .thenReturn(
                            new ApiTaskEvents.Batch(
                                    List.of(
                                            new ApiTaskEvents.Event(
                                                    2,
                                                    "task.completed",
                                                    Map.of("status", "COMPLETED"))),
                                    2,
                                    true,
                                    null));
            var frames =
                    stream(events, database, Duration.ofSeconds(30)).stream(sub)
                            .collectList()
                            .block(Duration.ofSeconds(2));
            assertEquals(
                    List.of("task.preview", "task.completed"),
                    frames.stream().map(frame -> frame.event()).filter(Objects::nonNull).toList());
            verify(events).read(sub, 0);
            verify(events).read(sub, 1);
            verify(events).close(sub);
        }
    }

    @Test
    void retentionExpiryDuringStreamIsNonRetryableAndReleasesSubscription() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(0);
            when(events.read(eq(sub), anyLong()))
                    .thenThrow(new ApiProblem(410, "EVENT_HISTORY_EXPIRED"));
            var frames =
                    stream(events, database, Duration.ofSeconds(30)).stream(sub)
                            .collectList()
                            .block(Duration.ofSeconds(2));
            assertEquals("stream.error", frames.getLast().event());
            assertEquals(
                    Map.of("code", "EVENT_HISTORY_EXPIRED", "retryable", false),
                    frames.getLast().data());
            assertNull(frames.getLast().id());
            assertEquals(0, notifications.subscribers());
            verify(events).close(sub);
        }
    }

    @Test
    void firstPreviewHistogramWaitsForDemandAndSeparatesHistoryFromLive() {
        for (long high : List.of(0L, 1L))
            try (var meters = new TestMeters();
                    var notifications =
                            new ApiEventNotifications(null, false, "local", false, meters);
                    var database = new TestDatabase()) {
                var events = mock(ApiTaskEvents.class);
                when(events.notifications()).thenReturn(notifications);
                var sub = subscription(high);
                when(events.read(sub, 0)).thenAnswer(ignored -> preview());
                StepVerifier.create(stream(events, database, Duration.ofSeconds(30)).stream(sub), 0)
                        .thenRequest(1)
                        .expectNextMatches(frame -> "connected".equals(frame.comment()))
                        .thenAwait(Duration.ofMillis(30))
                        .then(
                                () ->
                                        assertNull(
                                                meters.find(
                                                                "agent.api.events.first.preview.delivery")
                                                        .timer(),
                                                "Buffered frames are not delivered yet"))
                        .thenRequest(1)
                        .expectNextMatches(frame -> "task.preview".equals(frame.event()))
                        .verifyComplete();
                var timer =
                        meters.get("agent.api.events.first.preview.delivery")
                                .tag("mode", high == 0 ? "live" : "replay")
                                .timer();
                assertEquals(1, timer.count());
                assertTrue(timer.totalTime(java.util.concurrent.TimeUnit.SECONDS) >= 1);
                assertEquals(0, notifications.subscribers());
            }
    }

    @Test
    void renewalRevocationClosesIdleWatchWithoutWaitingForFallback() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(0);
            when(events.read(eq(sub), anyLong())).thenReturn(empty());
            doThrow(new ApiProblem(401, "API_KEY_REVOKED")).when(events).renew(sub);
            var streams =
                    new ApiEventStreams(
                            events,
                            database,
                            Duration.ofSeconds(10),
                            Duration.ofMillis(20),
                            Duration.ofSeconds(30));
            var frames = streams.stream(sub).collectList().block(Duration.ofSeconds(2));
            assertEquals("stream.error", frames.getLast().event());
            assertEquals("API_KEY_REVOKED", frames.getLast().data().get("code"));
            assertEquals(0, notifications.subscribers());
            verify(events).close(sub);
        }
    }

    @Test
    void cancellationDisposesWatchAndAdmissionLeaseAfterNotificationBurst() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(0);
            when(events.read(eq(sub), anyLong())).thenReturn(empty());
            StepVerifier.create(stream(events, database, Duration.ofSeconds(30)).stream(sub), 1)
                    .expectNextMatches(frame -> "connected".equals(frame.comment()))
                    .then(
                            () -> {
                                for (int i = 1; i <= 10000; i++)
                                    notifications.committed(sub.taskId(), i);
                                assertEquals(1, notifications.subscribers());
                            })
                    .thenCancel()
                    .verify(Duration.ofSeconds(2));
            assertEquals(0, notifications.subscribers());
            verify(events, timeout(1000)).close(sub);
        }
    }
}
