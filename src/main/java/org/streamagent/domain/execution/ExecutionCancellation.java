package org.streamagent.domain.execution;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Cancels reactive I/O and wakes its waiter without interrupting the worker's JDBC thread. */
public final class ExecutionCancellation implements BooleanSupplier {
    private final AtomicBoolean cancelled = new AtomicBoolean();
    private final Sinks.One<Boolean> signal = Sinks.one();

    public void cancel() {
        if (cancelled.compareAndSet(false, true)) signal.tryEmitValue(true);
    }

    @Override
    public boolean getAsBoolean() {
        return cancelled.get();
    }

    private static CancellationException failure() {
        return new CancellationException("execution cancelled");
    }

    public <T> T await(Supplier<Mono<T>> request, Duration timeout) {
        // Subscribe to cancellation before starting I/O, including a cancellation that arrived
        // before registration. The supplier still runs on the worker so reservations stay there.
        return Mono.defer(
                        () -> {
                            if (cancelled.get()) return Mono.error(failure());
                            return request.get();
                        })
                .takeUntilOther(signal.asMono())
                .switchIfEmpty(
                        Mono.defer(() -> cancelled.get() ? Mono.error(failure()) : Mono.empty()))
                .block(timeout);
    }

    public <T> Flux<T> guard(Flux<T> source) {
        return Flux.defer(() -> cancelled.get() ? Flux.<T>error(failure()) : source)
                .takeUntilOther(signal.asMono())
                .concatWith(
                        Flux.defer(() -> cancelled.get() ? Flux.error(failure()) : Flux.empty()));
    }
}
