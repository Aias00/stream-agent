package org.streamagent.infrastructure.output;

import java.util.function.LongSupplier;

/** Monotonic process-local budget; reservations may return only their unused portion. */
final class TokenBudget {
    private final int rate, capacity;
    private final LongSupplier clock;
    private long sampled;
    private double tokens;

    TokenBudget(int rate, int capacity, LongSupplier clock) {
        this.rate = rate;
        this.capacity = capacity;
        this.clock = clock;
        sampled = clock.getAsLong();
        tokens = capacity;
    }

    synchronized int reserve(int requested) {
        refill();
        int granted = (int) Math.min(requested, Math.floor(tokens));
        tokens -= granted;
        return granted;
    }

    synchronized void refund(int unused) {
        refill();
        tokens = Math.min(capacity, tokens + unused);
    }

    private void refill() {
        long now = clock.getAsLong();
        tokens = Math.min(capacity, tokens + Math.max(0, now - sampled) / 1_000_000_000d * rate);
        sampled = now;
    }
}
