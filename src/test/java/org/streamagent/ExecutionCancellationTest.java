package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.ExecutionCancellation;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

class ExecutionCancellationTest {
    @Test
    void cancellationBeforeRegistrationDoesNotStartAnotherRequest() {
        var cancellation = new ExecutionCancellation();
        var started = new AtomicBoolean();
        cancellation.cancel();
        assertThrows(
                CancellationException.class,
                () ->
                        cancellation.await(
                                () -> {
                                    started.set(true);
                                    return Mono.just("late");
                                },
                                Duration.ofSeconds(1)));
        assertFalse(started.get());
    }

    @Test
    void cancellationWakesWaiterWithoutInterruptingIt() throws Exception {
        var cancellation = new ExecutionCancellation();
        var requested = new CountDownLatch(1);
        var upstreamCancelled = new AtomicBoolean();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var result =
                    threads.submit(
                            () -> {
                                assertThrows(
                                        CancellationException.class,
                                        () ->
                                                cancellation.await(
                                                        () ->
                                                                Mono.<String>never()
                                                                        .doOnSubscribe(
                                                                                ignored ->
                                                                                        requested
                                                                                                .countDown())
                                                                        .doOnCancel(
                                                                                () ->
                                                                                        upstreamCancelled
                                                                                                .set(
                                                                                                        true)),
                                                        Duration.ofSeconds(10)));
                                return Thread.currentThread().isInterrupted();
                            });
            assertTrue(requested.await(2, TimeUnit.SECONDS));
            cancellation.cancel();
            assertFalse(
                    result.get(2, TimeUnit.SECONDS),
                    "JDBC worker must never receive Thread.interrupt");
            assertTrue(upstreamCancelled.get());
        }
    }

    @Test
    void cancellationWakesStreamIteratorAndClosesItsSubscription() throws Exception {
        var cancellation = new ExecutionCancellation();
        var requested = new CountDownLatch(1);
        var upstreamCancelled = new AtomicBoolean();
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var result =
                    threads.submit(
                            () -> {
                                try (var stream =
                                        cancellation
                                                .guard(
                                                        Flux.<String>never()
                                                                .doOnSubscribe(
                                                                        ignored ->
                                                                                requested
                                                                                        .countDown())
                                                                .doOnCancel(
                                                                        () ->
                                                                                upstreamCancelled
                                                                                        .set(true)))
                                                .toStream(1)) {
                                    assertThrows(
                                            CancellationException.class,
                                            () -> stream.iterator().hasNext());
                                    return Thread.currentThread().isInterrupted();
                                }
                            });
            assertTrue(requested.await(2, TimeUnit.SECONDS));
            cancellation.cancel();
            assertFalse(result.get(2, TimeUnit.SECONDS));
            assertTrue(upstreamCancelled.get());
        }
    }
}
