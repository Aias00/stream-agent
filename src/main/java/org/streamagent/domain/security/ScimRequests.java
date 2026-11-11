package org.streamagent.domain.security;

import org.springframework.stereotype.Component;

import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Per-process, no-queue ingress; cancellation never frees a running JDBC operation's permit. */
@Component
public final class ScimRequests {
    private final ScimAccess access;
    private final Semaphore permits;
    private final ScimSettings settings;
    private final java.util.function.LongSupplier clock;
    private long window;
    private int global;
    private final Map<String, Integer> tenants = new HashMap<>();

    @org.springframework.beans.factory.annotation.Autowired
    public ScimRequests(ScimAccess access, io.micrometer.core.instrument.MeterRegistry meters) {
        this(access, System::nanoTime, meters);
    }

    ScimRequests(ScimAccess access, java.util.function.LongSupplier clock) {
        this(access, clock, null);
    }

    private ScimRequests(
            ScimAccess access,
            java.util.function.LongSupplier clock,
            io.micrometer.core.instrument.MeterRegistry meters) {
        this.access = access;
        this.clock = clock;
        settings = access.settings();
        permits = new Semaphore(settings.httpConcurrency());
        if (meters != null) {
            meters.gauge(
                    "agent.scim.http.active",
                    permits,
                    p -> settings.httpConcurrency() - p.availablePermits());
            meters.gauge("agent.scim.http.limit", this, r -> settings.httpConcurrency());
        }
    }

    private synchronized void global() {
        long now = clock.getAsLong() / 60_000_000_000L;
        if (now != window) {
            window = now;
            global = 0;
            tenants.clear();
        }
        if (global >= settings.globalRequestsPerMinute()) throw new ScimProtocol.Invalid(429, "");
        global++;
    }

    private synchronized void tenant(String tenant) {
        int count = tenants.getOrDefault(tenant, 0);
        if (count >= settings.tenantRequestsPerMinute()) throw new ScimProtocol.Invalid(429, "");
        tenants.put(tenant, count + 1);
    }

    public <T> Mono<T> call(
            String tenant, List<String> headers, Function<Permit, Mono<T>> operation) {
        return Mono.defer(
                () -> {
                    if (!access.enabled()) access.authorize(tenant, headers);
                    global();
                    access.authorize(tenant, headers);
                    tenant(tenant);
                    if (!permits.tryAcquire()) return Mono.error(new ScimProtocol.Invalid(503, ""));
                    var permit = new Permit();
                    return Mono.defer(() -> operation.apply(permit))
                            .doFinally(signal -> permit.cancel());
                });
    }

    public final class Permit {
        private final AtomicInteger state = new AtomicInteger();

        private Permit() {}

        public <T> T run(Callable<T> work) throws Exception {
            if (!state.compareAndSet(0, 1)) throw new CancellationException();
            try {
                return work.call();
            } finally {
                state.set(2);
                permits.release();
            }
        }

        private void cancel() {
            if (state.compareAndSet(0, 2)) permits.release();
        }
    }
}
