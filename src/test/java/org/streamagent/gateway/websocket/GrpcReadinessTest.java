package org.streamagent.gateway.websocket;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class GrpcReadinessTest {
    @Test
    void alreadyWritableSendsSynchronouslyWithoutAReadinessCallback() {
        var gate = new GrpcReadiness(() -> true, Duration.ofSeconds(2));
        var sent = new AtomicInteger();
        var result = gate.await().doOnSuccess(ignored -> sent.incrementAndGet()).toFuture();
        assertTrue(result.isDone());
        assertEquals(1, sent.get());
    }

    @Test
    void blockedSenderWaitsAndAdvisoryCallbacksMustStillCheckReadiness() throws Exception {
        var writable = new AtomicBoolean();
        var gate = new GrpcReadiness(writable::get, Duration.ofSeconds(2));
        var result = gate.await().toFuture();
        assertFalse(result.isDone());
        gate.signal();
        assertFalse(result.isDone());
        writable.set(true);
        gate.signal();
        assertNull(result.get(1, TimeUnit.SECONDS));
    }

    @Test
    void callbackBetweenInitialCheckAndRegistrationCannotBeLost() {
        var writable = new AtomicBoolean();
        var checks = new AtomicInteger();
        var reference = new AtomicReference<GrpcReadiness>();
        var gate =
                new GrpcReadiness(
                        () -> {
                            if (checks.getAndIncrement() == 0) {
                                writable.set(true);
                                reference.get().signal();
                                return false;
                            }
                            return writable.get();
                        },
                        Duration.ofSeconds(2));
        reference.set(gate);
        assertTrue(gate.await().toFuture().isDone());
    }

    @Test
    void blockedSenderRetainsDeadline() throws Exception {
        var gate = new GrpcReadiness(() -> false, Duration.ofMillis(100));
        var result = gate.await().toFuture();
        var error = assertThrows(ExecutionException.class, () -> result.get(2, TimeUnit.SECONDS));
        assertInstanceOf(TimeoutException.class, error.getCause());
    }

    @Test
    void cancellationDoesNotLeaveAWaiterForTheFollowingMessage() throws Exception {
        var writable = new AtomicBoolean();
        var gate = new GrpcReadiness(writable::get, Duration.ofSeconds(2));
        var old = gate.await().toFuture();
        assertTrue(old.cancel(true));
        var next = gate.await().toFuture();
        assertFalse(next.isDone());
        writable.set(true);
        gate.signal();
        assertNull(next.get(1, TimeUnit.SECONDS));
        assertTrue(old.isCancelled());
    }

    @Test
    void staleReadySignalRearmsWithoutLosingTheFollowingCallback() throws Exception {
        var writable = new AtomicBoolean();
        var readyChecks = new AtomicInteger();
        var gate =
                new GrpcReadiness(
                        () -> {
                            if (writable.get() && readyChecks.incrementAndGet() == 2) {
                                writable.set(false);
                                return false;
                            }
                            return writable.get();
                        },
                        Duration.ofSeconds(2));
        var result = gate.await().toFuture();
        writable.set(true);
        gate.signal();
        assertFalse(result.isDone());
        writable.set(true);
        gate.signal();
        assertNull(result.get(1, TimeUnit.SECONDS));
    }
}
