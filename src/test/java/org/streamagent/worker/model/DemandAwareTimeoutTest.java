package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;

import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;

class DemandAwareTimeoutTest {
    private static final Duration FIRST = Duration.ofSeconds(5),
            IDLE = Duration.ofSeconds(2),
            VERIFY = Duration.ofSeconds(5);

    @Test
    void firstAndIdleTimeoutsCarryDifferentPublicFailureCodes() {
        StepVerifier.withVirtualTime(() -> DemandAwareTimeout.apply(Flux.never(), FIRST, IDLE), 1)
                .thenAwait(FIRST)
                .expectErrorSatisfies(
                        e ->
                                assertEquals(
                                        "MODEL_FIRST_RESPONSE_TIMEOUT",
                                        org.streamagent.domain.model.ModelFailure.find(e).code()))
                .verify(VERIFY);
        StepVerifier.withVirtualTime(
                        () ->
                                DemandAwareTimeout.apply(
                                        Flux.concat(Flux.just(1), Flux.never()), FIRST, IDLE),
                        2)
                .expectNext(1)
                .thenAwait(IDLE)
                .expectErrorSatisfies(
                        e ->
                                assertEquals(
                                        "MODEL_IDLE_TIMEOUT",
                                        org.streamagent.domain.model.ModelFailure.find(e).code()))
                .verify(VERIFY);
    }

    @Test
    void additionalDemandDoesNotRestartTheFirstResponseDeadline() {
        StepVerifier.withVirtualTime(() -> DemandAwareTimeout.apply(Flux.never(), FIRST, IDLE), 1)
                .thenAwait(Duration.ofSeconds(3))
                .thenRequest(7)
                .thenAwait(Duration.ofSeconds(2))
                .expectError(TimeoutException.class)
                .verify(VERIFY);
    }

    @Test
    void additionalDemandDoesNotRestartAnIdleDeadline() {
        StepVerifier.withVirtualTime(
                        () ->
                                DemandAwareTimeout.apply(
                                        Flux.concat(Flux.just(1), Flux.never()), FIRST, IDLE),
                        2)
                .expectNext(1)
                .thenAwait(Duration.ofSeconds(1))
                .thenRequest(7)
                .thenAwait(Duration.ofSeconds(1))
                .expectError(TimeoutException.class)
                .verify(VERIFY);
    }

    @Test
    void forwardsExactlyTheGrantedDemandAndUsesIdleAfterResumption() {
        var requested = new AtomicLong();
        var source = TestPublisher.<Integer>create();
        StepVerifier.withVirtualTime(
                        () ->
                                DemandAwareTimeout.apply(
                                        source.flux().doOnRequest(requested::addAndGet),
                                        FIRST,
                                        IDLE),
                        VirtualTimeScheduler::create,
                        0)
                .thenAwait(Duration.ofSeconds(30))
                .then(() -> assertEquals(0, requested.get()))
                .thenRequest(1)
                .then(() -> source.next(1))
                .expectNext(1)
                .thenAwait(Duration.ofSeconds(30))
                .then(() -> assertEquals(1, requested.get()))
                .thenRequest(2)
                .then(() -> assertEquals(3, requested.get()))
                .thenAwait(IDLE)
                .expectError(TimeoutException.class)
                .verify(VERIFY);
        source.assertCancelled();
    }

    @Test
    void synchronousDeliveryAndReentrantRequestDoNotSpendIdleTime() {
        var clock = VirtualTimeScheduler.create();
        try {
            var source = TestPublisher.<Integer>create();
            var errors = new AtomicReference<Throwable>();
            var received = new AtomicInteger();
            var subscriber =
                    new BaseSubscriber<Integer>() {
                        @Override
                        protected void hookOnSubscribe(Subscription subscription) {
                            request(1);
                        }

                        @Override
                        protected void hookOnNext(Integer value) {
                            received.incrementAndGet();
                            request(1);
                            clock.advanceTimeBy(Duration.ofSeconds(30));
                            assertNull(
                                    errors.get(),
                                    "the timer must be suspended until downstream onNext returns");
                        }

                        @Override
                        protected void hookOnError(Throwable failure) {
                            errors.set(failure);
                        }
                    };
            new DemandAwareTimeout<>(source.flux(), FIRST, IDLE, clock).subscribe(subscriber);
            source.next(1);
            assertEquals(1, received.get());
            assertNull(errors.get());
            clock.advanceTimeBy(Duration.ofSeconds(1));
            assertNull(errors.get());
            clock.advanceTimeBy(Duration.ofSeconds(1));
            assertInstanceOf(TimeoutException.class, errors.get());
            source.assertCancelled();
        } finally {
            clock.dispose();
        }
    }

    @Test
    void cancellationRemovesThePendingClockAndCancelsTheSourceOnce() {
        var clock = VirtualTimeScheduler.create();
        try {
            var cancels = new AtomicInteger();
            var errors = new AtomicInteger();
            var subscriber =
                    new BaseSubscriber<Integer>() {
                        @Override
                        protected void hookOnSubscribe(Subscription subscription) {
                            request(1);
                        }

                        @Override
                        protected void hookOnError(Throwable failure) {
                            errors.incrementAndGet();
                        }
                    };
            new DemandAwareTimeout<>(
                            Flux.<Integer>never().doOnCancel(cancels::incrementAndGet),
                            FIRST,
                            IDLE,
                            clock)
                    .subscribe(subscriber);
            subscriber.cancel();
            subscriber.cancel();
            clock.advanceTimeBy(Duration.ofDays(1));
            assertEquals(1, cancels.get());
            assertEquals(0, errors.get());
        } finally {
            clock.dispose();
        }
    }

    @Test
    void aSourceTerminalCannotBeFollowedByATimeout() {
        for (boolean fail : List.of(false, true)) {
            var clock = VirtualTimeScheduler.create();
            try {
                var source = TestPublisher.<Integer>create();
                var signals = new CopyOnWriteArrayList<String>();
                var subscriber =
                        new BaseSubscriber<Integer>() {
                            @Override
                            protected void hookOnSubscribe(Subscription subscription) {
                                request(1);
                            }

                            @Override
                            protected void hookOnError(Throwable failure) {
                                signals.add(failure.getMessage());
                            }

                            @Override
                            protected void hookOnComplete() {
                                signals.add("complete");
                            }
                        };
                new DemandAwareTimeout<>(source.flux(), FIRST, IDLE, clock).subscribe(subscriber);
                if (fail) source.error(new IllegalStateException("source failure"));
                else source.complete();
                clock.advanceTimeBy(Duration.ofDays(1));
                assertEquals(List.of(fail ? "source failure" : "complete"), signals);
            } finally {
                clock.dispose();
            }
        }
    }

    @Test
    void concurrentRequestsAndClockAdvancementCannotTimeoutABlockedOnNext() throws Exception {
        var clock = VirtualTimeScheduler.create();
        try {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var errors = new AtomicReference<Throwable>();
            var source = TestPublisher.<Integer>create();
            var subscriber =
                    new BaseSubscriber<Integer>() {
                        @Override
                        protected void hookOnSubscribe(Subscription subscription) {
                            request(1);
                        }

                        @Override
                        protected void hookOnNext(Integer value) {
                            entered.countDown();
                            try {
                                assertTrue(release.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException failure) {
                                Thread.currentThread().interrupt();
                                throw new AssertionError(failure);
                            }
                        }

                        @Override
                        protected void hookOnError(Throwable failure) {
                            errors.set(failure);
                        }
                    };
            new DemandAwareTimeout<>(source.flux(), FIRST, IDLE, clock).subscribe(subscriber);
            var delivery = Thread.ofVirtual().start(() -> source.next(1));
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                subscriber.request(3);
                clock.advanceTimeBy(Duration.ofSeconds(30));
                assertNull(errors.get());
                release.countDown();
                delivery.join(5000);
                assertFalse(delivery.isAlive());
                clock.advanceTimeBy(IDLE);
                assertInstanceOf(TimeoutException.class, errors.get());
                source.assertCancelled();
            } finally {
                release.countDown();
                subscriber.cancel();
                delivery.join(5000);
            }
        } finally {
            clock.dispose();
        }
    }

    @Test
    void cancellationWhileDeliveringPreventsRearmingTheIdleClock() throws Exception {
        var clock = VirtualTimeScheduler.create();
        try {
            var source = TestPublisher.<Integer>create();
            var errors = new AtomicInteger();
            var completed = new AtomicInteger();
            var subscriber =
                    new BaseSubscriber<Integer>() {
                        @Override
                        protected void hookOnSubscribe(Subscription subscription) {
                            request(2);
                        }

                        @Override
                        protected void hookOnNext(Integer value) {
                            cancel();
                            clock.advanceTimeBy(Duration.ofSeconds(30));
                        }

                        @Override
                        protected void hookOnError(Throwable failure) {
                            errors.incrementAndGet();
                        }

                        @Override
                        protected void hookOnComplete() {
                            completed.incrementAndGet();
                        }
                    };
            new DemandAwareTimeout<>(source.flux(), FIRST, IDLE, clock).subscribe(subscriber);
            source.next(1);
            clock.advanceTimeBy(Duration.ofDays(1));
            source.assertCancelled();
            assertEquals(0, errors.get());
            assertEquals(0, completed.get());
        } finally {
            clock.dispose();
        }
    }

    @Test
    void cancellationRacingTheDeadlineCancelsOnceAndHasAtMostOneTerminal() throws Exception {
        for (int attempt = 0; attempt < 32; attempt++) {
            var clock = VirtualTimeScheduler.create();
            try {
                var cancels = new AtomicInteger();
                var failures = new AtomicInteger();
                var start = new CountDownLatch(1);
                var subscriber =
                        new BaseSubscriber<Integer>() {
                            @Override
                            protected void hookOnSubscribe(Subscription subscription) {
                                request(1);
                            }

                            @Override
                            protected void hookOnError(Throwable failure) {
                                assertInstanceOf(TimeoutException.class, failure);
                                failures.incrementAndGet();
                            }
                        };
                new DemandAwareTimeout<>(
                                Flux.<Integer>never().doOnCancel(cancels::incrementAndGet),
                                FIRST,
                                IDLE,
                                clock)
                        .subscribe(subscriber);
                var cancel =
                        Thread.ofVirtual()
                                .start(
                                        () -> {
                                            await(start);
                                            subscriber.cancel();
                                        });
                var timeout =
                        Thread.ofVirtual()
                                .start(
                                        () -> {
                                            await(start);
                                            clock.advanceTimeBy(FIRST);
                                        });
                start.countDown();
                cancel.join(5000);
                timeout.join(5000);
                assertFalse(cancel.isAlive());
                assertFalse(timeout.isAlive());
                clock.advanceTimeBy(Duration.ofDays(1));
                assertEquals(1, cancels.get());
                assertTrue(failures.get() <= 1);
            } finally {
                clock.dispose();
            }
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException failure) {
            Thread.currentThread().interrupt();
            throw new AssertionError(failure);
        }
    }
}
