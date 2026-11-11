package org.streamagent.worker.model;

import org.reactivestreams.Subscription;

import reactor.core.CoreSubscriber;
import reactor.core.Disposable;
import reactor.core.Exceptions;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Operators;
import reactor.core.scheduler.Scheduler;
import reactor.core.scheduler.Schedulers;
import reactor.util.context.Context;

import java.time.Duration;
import java.util.Objects;
import java.util.concurrent.TimeUnit;

/** Times outstanding source demand, excluding backpressure and synchronous downstream delivery. */
final class DemandAwareTimeout<T> extends Flux<T> {
    private final Flux<T> source;
    private final long firstNanos, idleNanos;
    private final Scheduler scheduler;

    static <T> Flux<T> apply(Flux<T> source, Duration first, Duration idle) {
        return new DemandAwareTimeout<>(source, first, idle, null);
    }

    /** An explicit scheduler is useful for deterministic concurrency tests. */
    DemandAwareTimeout(Flux<T> source, Duration first, Duration idle, Scheduler scheduler) {
        this.source = Objects.requireNonNull(source);
        firstNanos = first.toNanos();
        idleNanos = idle.toNanos();
        this.scheduler = scheduler;
        if (firstNanos <= 0 || idleNanos <= 0)
            throw new IllegalArgumentException("positive stream timeouts required");
    }

    @Override
    public void subscribe(CoreSubscriber<? super T> actual) {
        // Resolve at subscription, like Reactor's timeout operator, including virtual-time
        // subscriptions.
        var worker = (scheduler == null ? Schedulers.parallel() : scheduler).createWorker();
        source.subscribe(new Watch<>(actual, worker, firstNanos, idleNanos));
    }

    private record Terminal(Throwable failure) {}

    private static final class Watch<T> implements CoreSubscriber<T>, Subscription {
        private final CoreSubscriber<? super T> actual;
        private final Scheduler.Worker worker;
        private final long firstNanos, idleNanos;
        private Subscription upstream;
        // This lock protects bookkeeping only: source and downstream callbacks run outside it.
        private long requested, timerVersion;
        private int delivering;
        private boolean firstSeen, done, cancelled;
        private Disposable timer;
        private Terminal terminal;

        Watch(
                CoreSubscriber<? super T> actual,
                Scheduler.Worker worker,
                long firstNanos,
                long idleNanos) {
            this.actual = actual;
            this.worker = worker;
            this.firstNanos = firstNanos;
            this.idleNanos = idleNanos;
        }

        @Override
        public Context currentContext() {
            return actual.currentContext();
        }

        @Override
        public void onSubscribe(Subscription subscription) {
            if (Operators.validate(upstream, subscription)) {
                upstream = subscription;
                actual.onSubscribe(this);
            }
        }

        @Override
        public void request(long count) {
            if (!Operators.validate(count)) return;
            Throwable failure;
            synchronized (this) {
                if (done) return;
                requested = Operators.addCap(requested, count);
                // More demand cannot extend an already-running first/idle deadline.
                failure = arm();
            }
            if (failure != null) {
                finish(failure, true);
                return;
            }
            // No prefetch, buffer, second subscription or retry: exactly the caller's demand.
            upstream.request(count);
        }

        @Override
        public void onNext(T value) {
            boolean discard, overflow;
            synchronized (this) {
                discard = done;
                overflow = !discard && requested == 0;
                if (!discard && !overflow) {
                    disarm();
                    firstSeen = true;
                    if (requested != Long.MAX_VALUE) requested--;
                    delivering++;
                }
            }
            if (discard || overflow) {
                Operators.onDiscard(value, currentContext());
                if (overflow)
                    finish(
                            Exceptions.failWithOverflow("source produced without stream demand"),
                            true);
                return;
            }
            try {
                actual.onNext(value);
            } catch (Throwable failure) {
                Exceptions.throwIfFatal(failure);
                finish(Operators.onOperatorError(failure, currentContext()), true);
            } finally {
                Terminal signal;
                Throwable failure;
                synchronized (this) {
                    delivering--;
                    signal = takeTerminal();
                    // request() can be reentrant from onNext. Arm only after delivery fully
                    // returns.
                    failure = arm();
                }
                emit(signal);
                if (failure != null) finish(failure, true);
            }
        }

        @Override
        public void onError(Throwable failure) {
            finish(failure, false);
        }

        @Override
        public void onComplete() {
            finish(null, false);
        }

        private void finish(Throwable failure, boolean cancelSource) {
            Terminal signal;
            boolean dropped;
            synchronized (this) {
                dropped = done;
                if (!dropped) {
                    done = true;
                    disarm();
                    terminal = new Terminal(failure);
                }
                signal = dropped ? null : takeTerminal();
            }
            if (dropped) {
                if (failure != null) Operators.onErrorDropped(failure, currentContext());
                return;
            }
            if (cancelSource) upstream.cancel();
            worker.dispose();
            emit(signal);
        }

        @Override
        public void cancel() {
            boolean cancelSource;
            synchronized (this) {
                if (cancelled) return;
                cancelled = true;
                cancelSource = !done;
                done = true;
                terminal = null;
                disarm();
            }
            if (cancelSource) upstream.cancel();
            worker.dispose();
        }

        /** Called with the state lock. There is at most one timer and no queued payload. */
        private Throwable arm() {
            if (done || delivering != 0 || requested == 0 || timer != null) return null;
            long version = ++timerVersion;
            try {
                timer =
                        worker.schedule(
                                () -> expired(version),
                                firstSeen ? idleNanos : firstNanos,
                                TimeUnit.NANOSECONDS);
                return null;
            } catch (RuntimeException failure) {
                return failure;
            }
        }

        private void disarm() {
            timerVersion++;
            if (timer != null) {
                timer.dispose();
                timer = null;
            }
        }

        private void expired(long version) {
            Terminal signal;
            synchronized (this) {
                if (done || delivering != 0 || requested == 0 || version != timerVersion) return;
                done = true;
                disarm();
                terminal =
                        new Terminal(
                                new org.streamagent.domain.model.ModelStreamTimeout(!firstSeen));
                signal = takeTerminal();
            }
            upstream.cancel();
            worker.dispose();
            emit(signal);
        }

        private Terminal takeTerminal() {
            if (cancelled || delivering != 0) return null;
            var result = terminal;
            terminal = null;
            return result;
        }

        private void emit(Terminal signal) {
            if (signal == null) return;
            if (signal.failure() == null) actual.onComplete();
            else actual.onError(signal.failure());
        }
    }
}
