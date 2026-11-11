package org.streamagent.infrastructure.observability;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

class FirstOutputTelemetryTest {
    @Test
    void modelAndCommitIntervalsAreSeparateAndIgnoreWallClockCorrections() {
        var registry = new SimpleMeterRegistry();
        var nanos = new AtomicLong();
        var wall = new AtomicLong(100000);
        var telemetry = new FirstOutputTelemetry(registry, nanos::get, wall::get);
        var run = telemetry.track("run", "session", 7, "");
        var request = run.request();
        nanos.addAndGet(1_250_000_000);
        wall.set(1000);
        request.text();
        run.text();
        nanos.addAndGet(30_000_000);
        wall.set(900000);
        run.committed();
        nanos.addAndGet(2_000_000_000);
        request.text();
        run.text();
        run.committed();
        var model =
                registry.get("agent.first.output.latency").tag("stage", "model_first_text").timer();
        var commit =
                registry.get("agent.first.output.latency")
                        .tag("stage", "first_text_to_commit")
                        .timer();
        assertEquals(1, model.count());
        assertEquals(1250, model.totalTime(TimeUnit.MILLISECONDS), 0.001);
        assertEquals(1, commit.count());
        assertEquals(30, commit.totalTime(TimeUnit.MILLISECONDS), 0.001);
        registry.getMeters()
                .forEach(
                        meter ->
                                assertEquals(
                                        1,
                                        meter.getId().getTags().size(),
                                        "Task/session IDs must not become metric dimensions"));
    }

    @Test
    void toolOnlyAndFailedRequestsProduceNoZeroTtftAndLaterTurnsHaveTheirOwnClock() {
        var registry = new SimpleMeterRegistry();
        var nanos = new AtomicLong();
        var telemetry = new FirstOutputTelemetry(registry, nanos::get, () -> 100000);
        var run = telemetry.track("run", "session", 1, "");
        run.request();
        run.committed();
        nanos.addAndGet(5_000_000_000L);
        var second = run.request();
        nanos.addAndGet(150_000_000);
        second.text();
        run.committed();
        nanos.addAndGet(500_000_000);
        var third = run.request();
        nanos.addAndGet(50_000_000);
        third.text();
        run.committed();
        assertEquals(
                2,
                registry.get("agent.first.output.latency")
                        .tag("stage", "model_first_text")
                        .timer()
                        .count());
        assertEquals(
                200,
                registry.get("agent.first.output.latency")
                        .tag("stage", "model_first_text")
                        .timer()
                        .totalTime(TimeUnit.MILLISECONDS),
                0.001);
        assertEquals(
                1,
                registry.get("agent.first.output.latency")
                        .tag("stage", "first_text_to_commit")
                        .timer()
                        .count());
    }

    @Test
    void receiptWithoutSuccessfulCommitDoesNotReportDurabilityAndEpochsAreIndependent() {
        var registry = new SimpleMeterRegistry();
        var nanos = new AtomicLong();
        var telemetry = new FirstOutputTelemetry(registry, nanos::get, () -> 100000);
        var lost = telemetry.track("run", "session", 1, "");
        lost.request().text();
        assertEquals(
                0,
                registry.get("agent.first.output.latency")
                        .tag("stage", "first_text_to_commit")
                        .timer()
                        .count());
        var replacement = telemetry.track("run", "session", 2, "");
        var request = replacement.request();
        nanos.addAndGet(500_000_000);
        request.text();
        nanos.addAndGet(10_000_000);
        replacement.committed();
        assertEquals(
                1,
                registry.get("agent.first.output.latency")
                        .tag("stage", "first_text_to_commit")
                        .timer()
                        .count());
        assertEquals(
                10,
                registry.get("agent.first.output.latency")
                        .tag("stage", "first_text_to_commit")
                        .timer()
                        .totalTime(TimeUnit.MILLISECONDS),
                0.001);
    }
}
