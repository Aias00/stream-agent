package org.streamagent.infrastructure.observability;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.Timer;

import org.springframework.stereotype.Component;

import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.function.Supplier;

/** Fixed stages only: no SQL, exception text, tenant, user, session or run labels. */
@Component
public final class WorkerObservations {
    public enum Stage {
        QUEUE,
        DISPATCH,
        CLAIM,
        TRACE_CONTEXT,
        POLICY,
        CONTEXT,
        AUTHORIZATION,
        OUTPUT,
        COMPLETE,
        TRANSACTION,
        TRANSACTION_BODY,
        COMMIT
    }

    private final Timer[][] timers = new Timer[Stage.values().length][3];

    public WorkerObservations(MeterRegistry meters) {
        for (var stage : Stage.values())
            for (int outcome = 0; outcome < 3; outcome++)
                timers[stage.ordinal()][outcome] =
                        Timer.builder("agent.worker.phase")
                                .tags(
                                        "stage",
                                        stage.name().toLowerCase(java.util.Locale.ROOT),
                                        "outcome",
                                        new String[] {"success", "error", "cancelled"}[outcome])
                                .minimumExpectedValue(java.time.Duration.ofMillis(1))
                                .maximumExpectedValue(java.time.Duration.ofMinutes(5))
                                .publishPercentileHistogram()
                                .register(meters);
    }

    public <T> T measure(Stage stage, Supplier<T> action) {
        long start = System.nanoTime();
        int outcome = 0;
        try {
            return action.get();
        } catch (CancellationException failure) {
            outcome = 2;
            throw failure;
        } catch (RuntimeException | Error failure) {
            outcome = 1;
            throw failure;
        } finally {
            timers[stage.ordinal()][outcome].record(
                    Math.max(0, System.nanoTime() - start), TimeUnit.NANOSECONDS);
        }
    }

    public void record(Stage stage, long nanos) {
        record(stage, nanos, false);
    }

    public void record(Stage stage, long nanos, boolean failed) {
        timers[stage.ordinal()][failed ? 1 : 0].record(Math.max(0, nanos), TimeUnit.NANOSECONDS);
    }

    public static <T> T measure(WorkerObservations observations, Stage stage, Supplier<T> action) {
        return observations == null ? action.get() : observations.measure(stage, action);
    }
}
