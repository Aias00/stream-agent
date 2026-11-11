package org.streamagent.infrastructure.output;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class OutputResilienceTest {
    static ActiveProjection legacyActive() {
        var active = org.mockito.Mockito.mock(ActiveProjection.class);
        org.mockito.Mockito.when(active.repairDue()).thenReturn(true);
        return active;
    }

    static OutputResilienceSettings settings() {
        return new OutputResilienceSettings(1, 2, 1000, 4000, 1, 2, 2, 100);
    }

    @Test
    void outageAllowsOneProbeAndFencesLateSuccesses() throws Exception {
        var clock = new AtomicLong();
        var meters = new SimpleMeterRegistry();
        var gate = new CacheAccess(settings(), meters, clock::get);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var old =
                    pool.submit(
                            () ->
                                    gate.call(
                                            () -> {
                                                started.countDown();
                                                await(release);
                                                return "old";
                                            }));
            assertTrue(started.await(3, TimeUnit.SECONDS));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            gate.call(
                                    () -> {
                                        throw new IllegalStateException("offline");
                                    }));
            assertTrue(gate.open());
            release.countDown();
            assertEquals("old", old.get(3, TimeUnit.SECONDS));
            assertTrue(gate.open());
            var calls = new AtomicInteger();
            assertThrows(CacheAccess.Unavailable.class, () -> gate.call(calls::incrementAndGet));
            assertEquals(0, calls.get());
            clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
            var probing = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            var probe =
                    pool.submit(
                            () ->
                                    gate.call(
                                            () -> {
                                                probing.countDown();
                                                await(resume);
                                                return "healthy";
                                            }));
            assertTrue(probing.await(3, TimeUnit.SECONDS));
            for (int i = 0; i < 100; i++)
                assertThrows(
                        CacheAccess.Unavailable.class, () -> gate.call(calls::incrementAndGet));
            resume.countDown();
            assertEquals("healthy", probe.get(3, TimeUnit.SECONDS));
            assertFalse(gate.open());
            assertEquals(1, gate.call(calls::incrementAndGet));
            assertEquals(0, gate.inFlight());
            assertEquals(
                    101,
                    meters.counter("agent.output.cache.requests", "outcome", "bypassed").count());
        }
    }

    @Test
    void oldFailureCannotReopenCircuitAfterAHealthyProbe() throws Exception {
        var clock = new AtomicLong();
        var gate = new CacheAccess(settings(), null, clock::get);
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var old =
                    pool.submit(
                            () ->
                                    gate.call(
                                            () -> {
                                                started.countDown();
                                                await(release);
                                                throw new IllegalStateException("late failure");
                                            }));
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                gate.call(
                                        () -> {
                                            throw new IllegalStateException();
                                        }));
                clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
                assertEquals("healthy", gate.call(() -> "healthy"));
                assertFalse(gate.open());
            } finally {
                release.countDown();
            }
            assertThrows(ExecutionException.class, () -> old.get(3, TimeUnit.SECONDS));
            assertFalse(gate.open());
            assertEquals(0, gate.inFlight());
        }
    }

    @Test
    void activatedTransportOnlyPermitsAProbeAndCannotDeclareSuccess() {
        var gate = new CacheAccess(settings(), null, () -> 0L);
        assertThrows(
                IllegalStateException.class,
                () ->
                        gate.call(
                                () -> {
                                    throw new IllegalStateException();
                                }));
        assertTrue(gate.projectionPaused());
        gate.transportReady();
        assertTrue(gate.open());
        assertFalse(gate.projectionPaused());
        assertThrows(
                IllegalStateException.class,
                () ->
                        gate.call(
                                () -> {
                                    throw new IllegalStateException();
                                }));
        assertTrue(gate.open());
        assertTrue(gate.projectionPaused());
    }

    @Test
    void activatedTransportFencesAnOldInFlightProbeFailure() throws Exception {
        var clock = new AtomicLong();
        var gate = new CacheAccess(settings(), null, clock::get);
        assertThrows(
                IllegalStateException.class,
                () ->
                        gate.call(
                                () -> {
                                    throw new IllegalStateException();
                                }));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var old =
                    pool.submit(
                            () ->
                                    gate.call(
                                            () -> {
                                                started.countDown();
                                                await(release);
                                                throw new IllegalStateException("old socket");
                                            }));
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                gate.transportReady();
                assertTrue(gate.open());
                assertEquals("healthy", gate.call(() -> "healthy"));
                assertFalse(gate.open());
            } finally {
                release.countDown();
            }
            assertThrows(ExecutionException.class, () -> old.get(3, TimeUnit.SECONDS));
            assertFalse(gate.open());
            assertEquals(0, gate.inFlight());
        }
    }

    @Test
    void failedProbesBackOffAndSuccessRestoresInitialDelay() {
        var clock = new AtomicLong();
        var gate = new CacheAccess(settings(), null, clock::get);
        var calls = new AtomicInteger();
        Runnable fail =
                () ->
                        assertThrows(
                                IllegalStateException.class,
                                () ->
                                        gate.call(
                                                () -> {
                                                    calls.incrementAndGet();
                                                    throw new IllegalStateException();
                                                }));
        fail.run();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        fail.run();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertThrows(CacheAccess.Unavailable.class, () -> gate.call(() -> "too soon"));
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertEquals("ok", gate.call(() -> "ok"));
        fail.run();
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        assertEquals("ok", gate.call(() -> "ok"));
        assertEquals(3, calls.get());
    }

    @Test
    void healthyCacheConcurrencyIsBoundedAndBusyDoesNotTripCircuit() throws Exception {
        var gate = new CacheAccess(settings());
        var started = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var jobs = new ArrayList<Future<Integer>>();
            for (int i = 0; i < 2; i++)
                jobs.add(
                        pool.submit(
                                () ->
                                        gate.call(
                                                () -> {
                                                    started.countDown();
                                                    await(release);
                                                    return 1;
                                                })));
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                assertThrows(CacheAccess.Unavailable.class, () -> gate.call(() -> 0));
                assertFalse(gate.open());
                assertEquals(2, gate.inFlight());
            } finally {
                release.countDown();
            }
            for (var job : jobs) assertEquals(1, job.get(3, TimeUnit.SECONDS));
            assertEquals(0, gate.inFlight());
        }
    }

    @Test
    void fallbackLimitsInflightAndRateWithoutWaitingAndReleasesAfterFailure() throws Exception {
        var clock = new AtomicLong();
        var meters = new SimpleMeterRegistry();
        var gate = new OutputReadAdmission(settings(), meters, clock::get);
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var started = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var work =
                    pool.submit(
                            () ->
                                    gate.read(
                                            () -> {
                                                started.countDown();
                                                await(release);
                                                return 1;
                                            }));
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                var ex = assertThrows(OutputReadAdmission.Deferred.class, () -> gate.read(() -> 0));
                assertTrue(ex.retryMs() >= 100 && ex.retryMs() < 125);
            } finally {
                release.countDown();
            }
            assertEquals(1, work.get(3, TimeUnit.SECONDS));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            gate.read(
                                    () -> {
                                        throw new IllegalStateException();
                                    }));
            assertEquals(0, gate.inFlight());
            assertThrows(OutputReadAdmission.Deferred.class, () -> gate.read(() -> 0));
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
            assertEquals(2, gate.read(() -> 2));
            assertThrows(OutputReadAdmission.Deferred.class, () -> gate.read(() -> 0));
            assertEquals(
                    3,
                    meters.counter("agent.output.fallback.requests", "outcome", "admitted")
                            .count());
        }
    }

    @Test
    void partialCacheHighWaterAndEventsShareAdmissionWhileFullCacheHitsBypassIt() {
        var clock = new AtomicLong();
        var reads = new OutputReadAdmission(settings(), null, clock::get);
        reads.read(() -> null);
        reads.read(() -> null);
        var store =
                org.mockito.Mockito.mock(
                        org.streamagent.infrastructure.persistence.DurableStore.class);
        var cache = org.mockito.Mockito.mock(RedisOutputCache.class);
        org.mockito.Mockito.when(cache.enabled()).thenReturn(true);
        org.mockito.Mockito.when(cache.read("s", 0, 2)).thenReturn(List.of());
        var log =
                new OutputLog(
                        store,
                        cache,
                        0,
                        64,
                        128,
                        org.mockito.Mockito.mock(OutputMaintenance.class),
                        reads,
                        legacyActive());
        assertThrows(OutputReadAdmission.Deferred.class, () -> log.read("s", 0, 2));
        org.mockito.Mockito.verifyNoInteractions(store);
        assertThrows(OutputReadAdmission.Deferred.class, () -> log.read("s", 0, 2, 2));
        org.mockito.Mockito.verifyNoInteractions(store);
        var event =
                org.streamagent.proto.ServerEvent.newBuilder()
                        .setSessionId("s")
                        .setServerSeq(1)
                        .build();
        org.mockito.Mockito.when(cache.read("s", 0, 1)).thenReturn(List.of(event));
        assertEquals(List.of(event), log.read("s", 0, 1));
        assertTrue(log.read("s", 2, 32, 2).isEmpty());
        org.mockito.Mockito.verifyNoInteractions(store);
        clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(500));
        org.mockito.Mockito.when(store.highWater("s")).thenReturn(1L);
        org.mockito.Mockito.when(cache.read("s", 0, 2)).thenReturn(List.of(event));
        assertEquals(List.of(event), log.read("s", 0, 2));
        org.mockito.Mockito.verify(store).highWater("s");
        org.mockito.Mockito.verify(store, org.mockito.Mockito.never())
                .events(
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.anyLong(),
                        org.mockito.ArgumentMatchers.anyInt());
    }

    static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new RuntimeException(ex);
        }
    }
}
