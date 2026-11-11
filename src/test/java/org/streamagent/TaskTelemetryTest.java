package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.infrastructure.observability.*;

import java.util.*;
import java.util.concurrent.*;

class TaskTelemetryTest {
    static final String PARENT = "00-" + "a".repeat(32) + "-" + "b".repeat(16) + "-01";

    @Test
    void displayNameDoesNotChangeMetricDimensions() {
        var tracer = mock(Tracer.class);
        var builder = mock(Span.Builder.class, RETURNS_SELF);
        var span = mock(Span.class);
        var context = mock(TraceContext.class);
        when(tracer.spanBuilder()).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("a".repeat(32));
        when(context.spanId()).thenReturn("b".repeat(16));
        when(tracer.withSpan(span)).thenReturn(() -> {});
        var meters = new SimpleMeterRegistry();
        var telemetry = new ExecutionTelemetry(tracer, meters);
        try (var scope =
                telemetry.open(
                        "agent.run", "", Map.of("langfuse.trace.name", "apache/shenyu #123"))) {}
        verify(builder).name("apache/shenyu #123");
        verify(builder).tag("agent.operation.name", "agent.run");
        assertEquals(
                1, meters.get("agent.operations").tag("operation", "agent.run").counter().count());
        assertTrue(
                meters.getMeters().stream()
                        .noneMatch(m -> m.getId().toString().contains("shenyu")));
    }

    @Test
    void taskNameIsExplicitAndSafeAndOutputContainsOnlyReferences() throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture("h2")) {
            String task = (String) f.submit("named-trace").get("id"), run = f.run(task);
            f.base.db.update(
                    "UPDATE agent_api_task SET business_reference_json=? WHERE task_id=?",
                    "{\"trace_name\":\"apache/shenyu #123 · PR review\",\"secret\":\"PRIVATE\"}",
                    task);
            var helper = new TaskTelemetry(f.base.db, mock(ExecutionTelemetry.class));
            var link = helper.loadRun(run);
            assertEquals(
                    "apache/shenyu #123 · PR review", link.attributes().get("langfuse.trace.name"));
            var span = mock(ExecutionTelemetry.Scope.class);
            helper.input(span, link);
            verify(span)
                    .tag(
                            eq("langfuse.trace.input"),
                            argThat(v -> v.contains(task) && !v.contains("PRIVATE")));
            var claimed = f.base.store.claim(run, "worker", 60000);
            f.base.store.complete(claimed, "{\"answer\":\"PRIVATE_RESULT\"}");
            helper.output(span, run, claimed.epoch());
            verify(span)
                    .tag(
                            eq("langfuse.trace.output"),
                            argThat(
                                    v ->
                                            v.contains("COMPLETED")
                                                    && v.contains("VALIDATED")
                                                    && !v.contains("PRIVATE")));
            f.base.db.update(
                    "UPDATE agent_api_task SET business_reference_json=? WHERE task_id=?",
                    "{\"trace_name\":\"bad\\nname\"}",
                    task);
            assertNotEquals(
                    "bad\nname", helper.loadRun(run).attributes().get("langfuse.trace.name"));
        }
    }

    @Test
    void durableLinkContainsOnlyCorrelationAndUsesLatestQueueTransition() throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture("h2")) {
            String task = (String) f.submit("task-trace").get("id"), run = f.run(task);
            f.base.db.update(
                    "UPDATE agent_run SET trace_parent=?,input_text='PRIVATE_INPUT' WHERE run_id=?",
                    PARENT,
                    run);
            var telemetry = new TaskTelemetry(f.base.db, mock(ExecutionTelemetry.class));
            var link = telemetry.loadRun(run);
            assertEquals(PARENT, link.parent());
            assertEquals(task, link.attributes().get("api.task_id"));
            assertEquals("service-client", link.attributes().get("api.client_id"));
            assertEquals("2", link.attributes().get("api.protocol_version"));
            assertFalse(link.attributes().toString().contains("PRIVATE"));
            assertTrue(link.queuedAt() >= link.createdAt());
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> link.attributes().put("prompt", "PRIVATE_INPUT"));
            var claimed = f.base.store.claim(run, "worker", 60000);
            assertNotNull(claimed);
            f.base.store.complete(claimed, "{\"answer\":\"ok\"}");
            var state = telemetry.completionState(run, claimed.epoch());
            assertTrue(state.epochMatches());
            assertEquals("COMPLETED", state.runStatus());
            assertEquals("VALIDATED", state.resultValidation());
            assertFalse(telemetry.completionState(run, claimed.epoch() + 1).epochMatches());
            assertNotNull(telemetry.outputPosition(run, claimed.epoch()));
            assertNull(telemetry.outputPosition(run, claimed.epoch() + 1));
        }
    }

    @Test
    void businessCorrelationIsExplicitScopedAndExcludesOtherReferences() throws Exception {
        try (var f = new AgentTaskCommandsTest.Fixture("h2")) {
            String task = (String) f.submit("business-trace").get("id"), run = f.run(task);
            var helper = new TaskTelemetry(f.base.db, mock(ExecutionTelemetry.class));
            f.base.db.update(
                    "UPDATE agent_api_task SET business_reference_json=? WHERE task_id=?",
                    "{\"correlation_id\":\"event-123\",\"step_id\":\"part-1\",\"secret\":\"PRIVATE_VALUE\"}",
                    task);
            var first = helper.loadRun(run).attributes();
            assertEquals("event-123", first.get("business.correlation_id"));
            assertEquals("part-1", first.get("langfuse.observation.metadata.business_step_id"));
            assertTrue(first.get("langfuse.session.id").matches("business-[0-9a-f]{64}"));
            assertFalse(first.toString().contains("PRIVATE_VALUE"));
            String secondTask = (String) f.submit("business-trace-other-step").get("id"),
                    secondRun = f.run(secondTask);
            f.base.db.update(
                    "UPDATE agent_api_task SET business_reference_json=? WHERE task_id=?",
                    "{\"correlation_id\":\"event-123\",\"step_id\":\"final\"}",
                    secondTask);
            assertEquals(
                    first.get("langfuse.session.id"),
                    helper.loadRun(secondRun).attributes().get("langfuse.session.id"));
            assertEquals("final", helper.loadRun(secondRun).attributes().get("business.step_id"));
            f.base.db.update(
                    "UPDATE agent_session SET user_id='other-user' WHERE session_id=(SELECT"
                            + " session_id FROM agent_run WHERE run_id=?)",
                    run);
            assertNotEquals(
                    first.get("langfuse.session.id"),
                    helper.loadRun(run).attributes().get("langfuse.session.id"));
            f.base.db.update(
                    "UPDATE agent_api_task SET business_reference_json=? WHERE task_id=?",
                    "{\"correlation_id\":\"not an identifier\"}",
                    task);
            assertFalse(helper.loadRun(run).attributes().containsKey("langfuse.session.id"));
            assertEquals(task, helper.loadRun(run).attributes().get("api.task_id"));
        }
    }

    @Test
    void observerAndLookupFailuresDegradeWithoutChangingTheCaller() {
        var db = mock(JdbcTemplate.class);
        var telemetry = mock(ExecutionTelemetry.class);
        var helper = new TaskTelemetry(db, telemetry);
        when(db.queryForList(anyString(), any(Object[].class)))
                .thenThrow(new IllegalStateException("PRIVATE_DB_FAILURE"));
        when(telemetry.detached(anyString(), anyString(), anyMap()))
                .thenThrow(new IllegalStateException("PRIVATE_EXPORT_FAILURE"));
        when(telemetry.context()).thenThrow(new IllegalStateException("PRIVATE_CONTEXT"));
        assertDoesNotThrow(
                () -> {
                    assertEquals("", helper.context());
                    assertTrue(helper.loadRun("run").attributes().isEmpty());
                    assertNull(helper.outputPosition("run", 1));
                    assertNull(helper.completionState("run", 1));
                    var observation = helper.start("agent.test", TaskTelemetry.emptyLink(PARENT));
                    assertEquals(PARENT, observation.parent());
                    observation.tag("status", "success");
                    observation.error(new Exception("PRIVATE_ERROR"));
                    observation.cancelled();
                    observation.close();
                });
    }

    @Test
    void historicalIntervalEndsAtDatabaseTimestampAndConcurrentCloseIsIdempotent()
            throws Exception {
        var tracer = mock(Tracer.class);
        var builder = mock(Span.Builder.class, RETURNS_SELF);
        var span = mock(Span.class);
        var context = mock(TraceContext.class);
        when(tracer.spanBuilder()).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("a".repeat(32));
        when(context.spanId()).thenReturn("b".repeat(16));
        var meters = new SimpleMeterRegistry();
        try (var executor = Executors.newFixedThreadPool(4)) {
            var telemetry = new ExecutionTelemetry(tracer, meters);
            long start = System.currentTimeMillis() - 10000;
            var queue = telemetry.detachedAt("agent.task.queue", "", Map.of(), start);
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 16; i++)
                futures.add(executor.submit(() -> queue.closeAt(start + 123)));
            for (var future : futures) future.get(5, TimeUnit.SECONDS);
            verify(span, times(1)).end(start + 123, TimeUnit.MILLISECONDS);
            verify(span, never()).end();
            assertEquals(
                    123,
                    meters.get("agent.operation.duration")
                            .tag("operation", "agent.task.queue")
                            .timer()
                            .totalTime(TimeUnit.MILLISECONDS),
                    .001);
            queue.tag("late", "ignored");
            queue.error("late_error");
            verify(span, never()).tag("late", "ignored");
            verify(span, never()).tag("error.type", "late_error");
        } finally {
            meters.close();
        }
    }

    @Test
    void metadataIsScopedImmutableAndNotInheritedByUnrelatedThreads() throws Exception {
        assertTrue(ExecutionTelemetry.correlation().isEmpty());
        var source = new HashMap<>(Map.of("api.task_id", "outer"));
        try (var outer = ExecutionTelemetry.withCorrelation(source);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            source.put("api.task_id", "changed");
            assertEquals("outer", ExecutionTelemetry.correlation().get("api.task_id"));
            assertTrue(
                    executor.submit(ExecutionTelemetry::correlation)
                            .get(5, TimeUnit.SECONDS)
                            .isEmpty());
            try (var inner = ExecutionTelemetry.withCorrelation(Map.of("api.task_id", "inner"))) {
                assertEquals("inner", ExecutionTelemetry.correlation().get("api.task_id"));
            }
            assertEquals("outer", ExecutionTelemetry.correlation().get("api.task_id"));
        }
        assertTrue(ExecutionTelemetry.correlation().isEmpty());
    }
}
