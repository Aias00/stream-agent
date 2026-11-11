package org.streamagent.infrastructure.output;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

import java.util.concurrent.*;
import java.util.function.*;

/** Protects database output reads, including high-water checks; admission never waits. */
@Component
public class OutputReadAdmission {
    public static final class Deferred extends RuntimeException {
        private final long retryMs;

        Deferred(long retryMs) {
            super("output read deferred", null, false, false);
            this.retryMs = retryMs;
        }

        public long retryMs() {
            return retryMs;
        }
    }

    private final OutputResilienceSettings settings;
    private final MeterRegistry meters;
    private final TokenBudget budget;
    private int inFlight;

    @org.springframework.beans.factory.annotation.Autowired
    public OutputReadAdmission(OutputResilienceSettings settings, MeterRegistry meters) {
        this(settings, meters, System::nanoTime);
    }

    public OutputReadAdmission(OutputResilienceSettings settings) {
        this(settings, null, System::nanoTime);
    }

    OutputReadAdmission(
            OutputResilienceSettings settings, MeterRegistry meters, LongSupplier clock) {
        this.settings = settings;
        this.meters = meters;
        this.budget =
                new TokenBudget(settings.fallbackReadsPerSecond(), settings.fallbackBurst(), clock);
        if (meters != null) meters.gauge("agent.output.fallback.inflight", this, v -> v.inFlight());
    }

    public <T> T read(Supplier<T> operation) {
        if (!acquire()) throw deferred();
        try {
            return operation.get();
        } finally {
            synchronized (this) {
                inFlight--;
            }
        }
    }

    public synchronized int inFlight() {
        return inFlight;
    }

    public Deferred deferred() {
        return new Deferred(
                settings.retryDelayMs()
                        + ThreadLocalRandom.current()
                                .nextLong(Math.max(1, settings.retryDelayMs() / 4)));
    }

    private synchronized boolean acquire() {
        if (inFlight >= settings.fallbackMaxConcurrent() || budget.reserve(1) == 0) {
            event("deferred");
            return false;
        }
        inFlight++;
        event("admitted");
        return true;
    }

    private void event(String outcome) {
        if (meters != null)
            meters.counter("agent.output.fallback.requests", "outcome", outcome).increment();
    }
}
