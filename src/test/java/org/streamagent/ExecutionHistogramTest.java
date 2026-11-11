package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.prometheusmetrics.*;
import io.micrometer.tracing.*;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;

import java.util.*;
import java.util.concurrent.TimeUnit;

class ExecutionHistogramTest {
    @Test
    void slowTasksHaveFiniteBucketsAndIdentifiersNeverBecomeMetricLabels() {
        var tracer = mock(Tracer.class);
        var builder = mock(Span.Builder.class, RETURNS_SELF);
        var span = mock(Span.class);
        var context = mock(TraceContext.class);
        when(tracer.spanBuilder()).thenReturn(builder);
        when(builder.start()).thenReturn(span);
        when(span.context()).thenReturn(context);
        when(context.traceId()).thenReturn("a".repeat(32));
        when(context.spanId()).thenReturn("b".repeat(16));
        var meters = new PrometheusMeterRegistry(PrometheusConfig.DEFAULT);
        try {
            var telemetry = new ExecutionTelemetry(tracer, meters);
            long end = System.currentTimeMillis();
            telemetry
                    .detachedAt(
                            "agent.run",
                            "",
                            Map.of(
                                    "run.id",
                                    "private-run",
                                    "session.id",
                                    "private-session",
                                    "user.id",
                                    "private-user"),
                            end - 90000)
                    .closeAt(end);
            telemetry.modelGeneration(
                    ExecutionTelemetry.ModelGenerationOutcome.SUCCESS,
                    TimeUnit.SECONDS.toNanos(90));
            for (String name :
                    List.of("agent.operation.duration", "agent.model.generation.duration")) {
                var timer = meters.get(name).timer();
                assertEquals(1, timer.count());
                assertTrue(
                        Arrays.stream(timer.takeSnapshot().histogramCounts())
                                .anyMatch(
                                        bucket ->
                                                Double.isFinite(bucket.bucket())
                                                        && bucket.bucket()
                                                                >= TimeUnit.SECONDS.toNanos(90)
                                                        && bucket.count() == 1),
                        name + " cannot represent a slow request");
                assertTrue(
                        timer.getId().getTags().stream()
                                .allMatch(
                                        tag ->
                                                Set.of("operation", "outcome")
                                                        .contains(tag.getKey())));
            }
            String exported = meters.scrape();
            assertFalse(exported.contains("private-run"));
            assertFalse(exported.contains("private-session"));
            assertFalse(exported.contains("private-user"));
        } finally {
            meters.close();
        }
    }
}
