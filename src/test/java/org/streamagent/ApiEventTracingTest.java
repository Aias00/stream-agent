package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.api.ApiEventStreams;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.infrastructure.output.ApiEventNotifications;
import org.streamagent.proto.ServerEvent;

import reactor.test.StepVerifier;

import java.time.Duration;
import java.util.*;
import java.util.stream.Stream;

class ApiEventTracingTest {
    private static final String PARENT = "00-0123456789abcdef0123456789abcdef-0123456789abcdef-01";

    private static final class TestDatabase extends DatabaseTasks implements AutoCloseable {}

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static TaskTelemetry.Link link(String task) {
        return new TaskTelemetry.Link(
                PARENT, Map.of("api.task_id", task, "api.client_id", "alpha"), 1, 1);
    }

    private static String complete(AgentTaskCommandsTest.Fixture f) {
        String id = (String) f.submit("trace").get("id");
        var run = f.base.store.claim(f.run(id), "trace", 60000);
        assertNotNull(run);
        assertTrue(
                f.base.store.output(
                        run,
                        ServerEvent.newBuilder()
                                .setType("text.delta")
                                .setText("PRIVATE_PREVIEW")
                                .build()));
        f.base.store.complete(run, "{\"answer\":\"ok\"}");
        var sub = f.events.open(f.caller, id, null, true, 2, "private-consumer");
        try {
            f.events.read(sub, 0);
        } finally {
            f.events.close(sub);
        }
        return id;
    }

    private static TaskTelemetry telemetry(TaskTelemetry.Observation observation) {
        var telemetry = mock(TaskTelemetry.class);
        when(telemetry.start(anyString(), any(TaskTelemetry.Link.class))).thenReturn(observation);
        return telemetry;
    }

    @ParameterizedTest
    @MethodSource("databases")
    void subscriptionLoadsTaskTraceOnlyAfterAuthorization(String backend) throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f);
            var telemetry = mock(TaskTelemetry.class);
            var link = link(id);
            when(telemetry.loadRun(f.run(id))).thenReturn(link);
            ReflectionTestUtils.setField(f.events, "telemetry", telemetry);
            var subscription = f.events.open(f.caller, id, null, true, 2);
            try {
                assertSame(link, subscription.trace());
            } finally {
                f.events.close(subscription);
            }
            clearInvocations(telemetry);
            f.client("other");
            var other = f.access.authenticate(f.key("other").apiKey(), "tasks:read");
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.events.open(other, id, null, true, 2))
                            .status);
            verifyNoInteractions(telemetry);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void ackSuccessWaitsForOutermostCommitAndOuterRollbackNeverReportsSuccess(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f);
            var committed = mock(TaskTelemetry.Observation.class);
            var rolledBack = mock(TaskTelemetry.Observation.class);
            var telemetry = telemetry(committed);
            var link = link(id);
            when(telemetry.loadRun(f.run(id))).thenReturn(link);
            when(telemetry.start("agent.api.ack", link)).thenReturn(committed, rolledBack);
            ReflectionTestUtils.setField(f.events, "telemetry", telemetry);
            f.base.store.transaction(
                    () -> {
                        assertEquals(
                                "2",
                                f.events
                                        .ack(f.caller, id, "private-consumer", id + ":2", 2)
                                        .get("last_ack_seq"));
                        verify(committed, never()).close();
                        verify(committed, never()).tag("ack.outcome", "committed");
                        return true;
                    });
            verify(committed).tag("ack.outcome", "committed");
            verify(committed).close();
            verify(committed, never()).cancelled();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.events.ack(
                                                f.caller, id, "private-consumer", id + ":4", 2);
                                        verify(rolledBack, never()).close();
                                        throw new IllegalStateException("outer rollback");
                                    }));
            assertEquals(
                    "2",
                    f.events.consumer(f.caller, id, "private-consumer", 2).get("last_ack_seq"));
            verify(rolledBack).tag("ack.outcome", "rollback");
            verify(rolledBack, never()).tag("ack.outcome", "committed");
            verify(rolledBack).cancelled();
            verify(rolledBack).close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rejectedAckCannotLoadAnotherApplicationsTraceOrExportConsumerInput(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f);
            f.client("other");
            var other = f.access.authenticate(f.key("other").apiKey(), "tasks:read");
            var observation = mock(TaskTelemetry.Observation.class);
            var telemetry = telemetry(observation);
            ReflectionTestUtils.setField(f.events, "telemetry", telemetry);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.events.ack(
                                                    other,
                                                    id,
                                                    "SECRET/CONSUMER",
                                                    "SECRET_EVENT",
                                                    2))
                            .status);
            verify(telemetry, never()).loadRun(anyString());
            verify(telemetry)
                    .start(
                            eq("agent.api.ack"),
                            argThat(
                                    value ->
                                            value.parent().isEmpty()
                                                    && value.attributes().isEmpty()));
            verify(observation)
                    .error(argThat(failure -> "ACK_REJECTED".equals(failure.getMessage())));
            verify(observation).tag("ack.outcome", "rejected");
            verify(observation).close();
            verify(observation, never()).tag(anyString(), contains("SECRET"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tracingFailuresCannotChangeAckPersistenceOrSubscriptionLeaseCleanup(String backend)
            throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture(backend)) {
            String id = complete(f);
            var telemetry = mock(TaskTelemetry.class);
            when(telemetry.loadRun(anyString()))
                    .thenThrow(new IllegalStateException("tracer load unavailable"));
            when(telemetry.start(anyString(), any(TaskTelemetry.Link.class)))
                    .thenThrow(new IllegalStateException("tracer unavailable"));
            ReflectionTestUtils.setField(f.events, "telemetry", telemetry);
            var sub = f.events.open(f.caller, id, null, true, 2);
            assertNull(sub.trace());
            f.events.close(sub);
            assertEquals(
                    "2",
                    f.events
                            .ack(f.caller, id, "private-consumer", id + ":2", 2)
                            .get("last_ack_seq"));
            var observation = mock(TaskTelemetry.Observation.class);
            doThrow(new IllegalStateException("tag unavailable"))
                    .when(observation)
                    .tag(anyString(), anyString());
            doThrow(new IllegalStateException("close unavailable")).when(observation).close();
            doReturn(observation).when(telemetry).start(anyString(), any(TaskTelemetry.Link.class));
            assertEquals(
                    "4",
                    f.events
                            .ack(f.caller, id, "private-consumer", id + ":4", 2)
                            .get("last_ack_seq"));
            assertEquals(
                    "4",
                    f.events.consumer(f.caller, id, "private-consumer", 2).get("last_ack_seq"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_stream_lease", Integer.class));
        }
    }

    private static ApiTaskEvents.Subscription subscription(long high) {
        String task = UUID.randomUUID().toString();
        return new ApiTaskEvents.Subscription(
                UUID.randomUUID().toString(),
                task,
                new ApiAccess.Principal("alpha", "key", Set.of("tasks:read")),
                true,
                0,
                high,
                2,
                "PRIVATE_CONSUMER",
                link(task));
    }

    private static ApiEventStreams stream(
            ApiTaskEvents events,
            DatabaseTasks database,
            TaskTelemetry telemetry,
            Duration duration) {
        var streams =
                new ApiEventStreams(
                        events, database, duration, Duration.ofSeconds(5), Duration.ofSeconds(30));
        ReflectionTestUtils.setField(streams, "telemetry", telemetry);
        return streams;
    }

    @Test
    void oneSubscriptionSpanCountsOnlyPublisherHandoffAndSeparatesReplayFromLive() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(1);
            when(events.read(sub, 0))
                    .thenReturn(
                            new ApiTaskEvents.Batch(
                                    List.of(
                                            new ApiTaskEvents.Event(
                                                    1,
                                                    "task.preview",
                                                    Map.of("delta", "PRIVATE_PREVIEW")),
                                            new ApiTaskEvents.Event(
                                                    2,
                                                    "task.completed",
                                                    Map.of("status", "COMPLETED"))),
                                    2,
                                    true,
                                    null));
            var observation = mock(TaskTelemetry.Observation.class);
            var telemetry = telemetry(observation);
            var publisher = stream(events, database, telemetry, Duration.ofSeconds(10)).stream(sub);
            verifyNoInteractions(telemetry);
            StepVerifier.create(publisher, 0)
                    .then(() -> verify(telemetry).start("agent.api.events", sub.trace()))
                    .thenRequest(1)
                    .expectNextMatches(frame -> "connected".equals(frame.comment()))
                    .then(() -> verify(observation, never()).close())
                    .thenRequest(1)
                    .expectNextMatches(frame -> "task.preview".equals(frame.event()))
                    .then(() -> verify(observation, never()).close())
                    .thenRequest(1)
                    .expectNextMatches(frame -> "task.completed".equals(frame.event()))
                    .verifyComplete();
            verify(observation, timeout(1000)).close();
            verify(telemetry, times(1)).start(anyString(), any(TaskTelemetry.Link.class));
            verify(observation).tag("delivery_boundary", "publisher");
            verify(observation).tag("events.count", "2");
            verify(observation).tag("events.replayed", "1");
            verify(observation).tag("events.sequence.first", "1");
            verify(observation).tag("events.sequence.last", "2");
            verify(observation).tag("events.close_reason", "completed");
            verify(observation, never()).tag(anyString(), contains("PRIVATE"));
            verify(events).close(sub);
            assertEquals(0, notifications.subscribers());
        }
    }

    @Test
    void cancellationClosesOneSpanAndLeaseWithoutCountingUndemandedFrames() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(1);
            when(events.read(sub, 0))
                    .thenReturn(
                            new ApiTaskEvents.Batch(
                                    List.of(
                                            new ApiTaskEvents.Event(
                                                    1, "task.preview", Map.of("delta", "PRIVATE"))),
                                    1,
                                    false,
                                    null));
            var observation = mock(TaskTelemetry.Observation.class);
            var telemetry = telemetry(observation);
            StepVerifier.create(
                            stream(events, database, telemetry, Duration.ofSeconds(10)).stream(sub),
                            1)
                    .expectNextMatches(frame -> "connected".equals(frame.comment()))
                    .thenCancel()
                    .verify(Duration.ofSeconds(2));
            verify(observation, timeout(1000)).close();
            verify(observation).cancelled();
            verify(observation).tag("events.count", "0");
            verify(observation).tag("events.close_reason", "cancelled");
            verify(events, timeout(1000)).close(sub);
            assertEquals(0, notifications.subscribers());
        }
    }

    @Test
    void errorsAndDurationHaveDistinctBoundedCloseReasons() {
        for (boolean failure : List.of(false, true))
            try (var notifications = new ApiEventNotifications();
                    var database = new TestDatabase()) {
                var events = mock(ApiTaskEvents.class);
                when(events.notifications()).thenReturn(notifications);
                var sub = subscription(0);
                if (failure)
                    when(events.read(sub, 0))
                            .thenThrow(new ApiProblem(410, "EVENT_HISTORY_EXPIRED"));
                else
                    when(events.read(sub, 0))
                            .thenReturn(new ApiTaskEvents.Batch(List.of(), 0, false, null));
                var observation = mock(TaskTelemetry.Observation.class);
                var telemetry = telemetry(observation);
                var frames =
                        stream(
                                        events,
                                        database,
                                        telemetry,
                                        failure ? Duration.ofSeconds(10) : Duration.ofMillis(25))
                                .stream(sub)
                                .collectList()
                                .block(Duration.ofSeconds(2));
                assertNotNull(frames);
                verify(observation, timeout(1000)).close();
                verify(observation).tag("events.close_reason", failure ? "error" : "duration");
                verify(observation).tag("events.count", "0");
                if (failure) {
                    assertEquals("stream.error", frames.getLast().event());
                    verify(observation)
                            .error(
                                    argThat(
                                            value ->
                                                    "EVENT_DELIVERY_FAILED"
                                                            .equals(value.getMessage())));
                }
                verify(events).close(sub);
                assertEquals(0, notifications.subscribers());
            }
    }

    @Test
    void failingTracingCannotInterruptEventDeliveryOrLeaseRelease() {
        try (var notifications = new ApiEventNotifications();
                var database = new TestDatabase()) {
            var events = mock(ApiTaskEvents.class);
            when(events.notifications()).thenReturn(notifications);
            var sub = subscription(1);
            when(events.read(sub, 0))
                    .thenReturn(
                            new ApiTaskEvents.Batch(
                                    List.of(
                                            new ApiTaskEvents.Event(
                                                    1,
                                                    "task.completed",
                                                    Map.of("status", "COMPLETED"))),
                                    1,
                                    true,
                                    null));
            var observation = mock(TaskTelemetry.Observation.class);
            doThrow(new IllegalStateException("tracer unavailable"))
                    .when(observation)
                    .tag(anyString(), anyString());
            doThrow(new IllegalStateException("tracer unavailable")).when(observation).close();
            var frames =
                    stream(events, database, telemetry(observation), Duration.ofSeconds(10)).stream(
                                    sub)
                            .collectList()
                            .block(Duration.ofSeconds(2));
            assertNotNull(frames);
            assertEquals("task.completed", frames.getLast().event());
            verify(events, timeout(1000)).close(sub);
            assertEquals(0, notifications.subscribers());
        }
    }
}
