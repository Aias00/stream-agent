package org.streamagent.gateway.websocket;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

/** One serialized sender per RPC; gRPC readiness callbacks may arrive on another thread. */
final class GrpcReadiness {
    private final BooleanSupplier writable;
    private final Duration timeout;
    private final AtomicReference<Sinks.One<Boolean>> waiter = new AtomicReference<>();

    GrpcReadiness(BooleanSupplier writable, Duration timeout) {
        this.writable = writable;
        this.timeout = timeout;
    }

    void signal() {
        if (writable.getAsBoolean()) {
            var current = waiter.get();
            if (current != null) current.tryEmitValue(true);
        }
    }

    Mono<Void> await() {
        return Mono.defer(
                () -> {
                    if (writable.getAsBoolean()) return Mono.empty();
                    return Mono.defer(
                                    () -> {
                                        var current = Sinks.<Boolean>one();
                                        waiter.set(current);
                                        // Register before checking again so an earlier onReady
                                        // cannot be lost.
                                        signal();
                                        return current.asMono()
                                                .filter(ignored -> writable.getAsBoolean())
                                                .doFinally(
                                                        ignored ->
                                                                waiter.compareAndSet(
                                                                        current, null));
                                    })
                            .repeatWhenEmpty(repeat -> repeat)
                            .timeout(timeout)
                            .then();
                });
    }
}
