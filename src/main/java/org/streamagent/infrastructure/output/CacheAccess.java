package org.streamagent.infrastructure.output;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.stereotype.Component;

import java.util.concurrent.TimeUnit;
import java.util.function.*;

/** Per-process cache bulkhead and generation-fenced circuit breaker. No waiting queue. */
@Component
public class CacheAccess {
    public static final class Unavailable extends RuntimeException {
        private Unavailable() {
            super("output cache temporarily unavailable", null, false, false);
        }
    }

    private static final Unavailable UNAVAILABLE = new Unavailable();
    private final OutputResilienceSettings settings;
    private final MeterRegistry meters;
    private final LongSupplier clock;
    private int inFlight, failures, openAttempts;
    private long generation, until;
    private State state = State.CLOSED;

    private enum State {
        CLOSED,
        OPEN,
        PROBE
    }

    private record Permit(long generation, boolean probe) {}

    @org.springframework.beans.factory.annotation.Autowired
    public CacheAccess(OutputResilienceSettings settings, MeterRegistry meters) {
        this(settings, meters, System::nanoTime);
    }

    public CacheAccess(OutputResilienceSettings settings) {
        this(settings, null, System::nanoTime);
    }

    CacheAccess(OutputResilienceSettings settings, MeterRegistry meters, LongSupplier clock) {
        this.settings = settings;
        this.meters = meters;
        this.clock = clock;
        if (meters != null) {
            meters.gauge("agent.output.cache.inflight", this, v -> v.inFlight());
            meters.gauge("agent.output.cache.open", this, v -> v.open() ? 1 : 0);
        }
    }

    public <T> T call(Supplier<T> operation) {
        Permit permit = acquire();
        if (permit == null) throw UNAVAILABLE;
        boolean success = false;
        try {
            T value = operation.get();
            success = true;
            return value;
        } finally {
            complete(permit, success);
        }
    }

    /**
     * Activation is a reason to probe again, never proof of cache health. Fence old socket
     * callbacks.
     */
    public synchronized void transportReady() {
        generation++;
        failures = 0;
        if (state != State.CLOSED) {
            state = State.OPEN;
            until = clock.getAsLong();
        }
        if (meters != null) meters.counter("agent.output.cache.transport.activations").increment();
    }

    public synchronized boolean projectionPaused() {
        return inFlight >= settings.cacheMaxConcurrent()
                || state == State.PROBE
                || state == State.OPEN && clock.getAsLong() - until < 0;
    }

    public synchronized boolean open() {
        return state != State.CLOSED;
    }

    public synchronized int inFlight() {
        return inFlight;
    }

    private synchronized Permit acquire() {
        if (inFlight >= settings.cacheMaxConcurrent()) {
            event("busy");
            return null;
        }
        if (state == State.PROBE || state == State.OPEN && clock.getAsLong() - until < 0) {
            event("bypassed");
            return null;
        }
        boolean probe = state == State.OPEN;
        if (probe) {
            state = State.PROBE;
            generation++;
        }
        inFlight++;
        event("attempted");
        return new Permit(generation, probe);
    }

    private synchronized void complete(Permit permit, boolean success) {
        inFlight--;
        event(success ? "success" : "error");
        if (permit.generation() != generation) return;
        if (success) {
            failures = 0;
            if (permit.probe()) {
                state = State.CLOSED;
                generation++;
                openAttempts = 0;
            }
        } else if (permit.probe() || ++failures >= settings.cacheFailureThreshold()) {
            state = State.OPEN;
            generation++;
            openAttempts = Math.min(20, openAttempts + 1);
            long delay =
                    Math.min(
                            settings.cacheMaxOpenMs(),
                            settings.cacheOpenMs() * (1L << Math.min(19, openAttempts - 1)));
            until = clock.getAsLong() + TimeUnit.MILLISECONDS.toNanos(delay);
        }
    }

    private void event(String outcome) {
        if (meters != null)
            meters.counter("agent.output.cache.requests", "outcome", outcome).increment();
    }
}
