package org.streamagent.infrastructure.output;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

import java.util.function.LongSupplier;

/** Charges attempted cache writes, including failures, without waiting or queueing. */
@Component
public class ProjectionRate {
    private final TokenBudget budget;
    private final MeterRegistry meters;

    @org.springframework.beans.factory.annotation.Autowired
    public ProjectionRate(ProjectionRateSettings settings, MeterRegistry meters) {
        this(settings, meters, System::nanoTime);
    }

    public ProjectionRate(ProjectionRateSettings settings) {
        this(settings, null, System::nanoTime);
    }

    ProjectionRate(ProjectionRateSettings settings, MeterRegistry meters, LongSupplier clock) {
        budget = new TokenBudget(settings.eventsPerSecond(), settings.burst(), clock);
        this.meters = meters;
    }

    public Grant reserve(int requested) {
        if (requested < 1 || requested > 1024)
            throw new IllegalArgumentException("invalid projection reservation");
        int count = budget.reserve(requested);
        if (count == 0) event("limited");
        return new Grant(count);
    }

    public final class Grant implements AutoCloseable {
        private int remaining;
        private boolean closed;

        private Grant(int remaining) {
            this.remaining = remaining;
        }

        public synchronized int remaining() {
            return remaining;
        }

        public synchronized void attempt() {
            if (closed || remaining == 0)
                throw new IllegalStateException("projection grant exhausted");
            remaining--;
            event("attempted");
        }

        @Override
        public synchronized void close() {
            if (!closed) {
                closed = true;
                budget.refund(remaining);
                remaining = 0;
            }
        }
    }

    private void event(String outcome) {
        if (meters != null)
            meters.counter("agent.output.projection.budget", "outcome", outcome).increment();
    }
}
