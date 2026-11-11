package org.streamagent.infrastructure.output;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class ProjectionRateTest {
    static ActiveProjection legacyActive() {
        var active = org.mockito.Mockito.mock(ActiveProjection.class);
        org.mockito.Mockito.when(active.repairDue()).thenReturn(true);
        return active;
    }

    @Test
    void unusedReservationsReturnOnceButAttemptedWritesRemainCharged() throws Exception {
        var clock = new AtomicLong();
        var rate = new ProjectionRate(new ProjectionRateSettings(1, 2), null, clock::get);
        var grant = rate.reserve(2);
        grant.attempt();
        assertEquals(0, rate.reserve(1).remaining());
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = new ArrayList<Future<?>>();
            for (int i = 0; i < 20; i++) calls.add(pool.submit(grant::close));
            for (var call : calls) call.get(3, TimeUnit.SECONDS);
        }
        assertThrows(IllegalStateException.class, grant::attempt);
        try (var remaining = rate.reserve(2)) {
            assertEquals(1, remaining.remaining());
            remaining.attempt();
        }
        assertEquals(0, rate.reserve(1).remaining());
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        try (var refilled = rate.reserve(2)) {
            assertEquals(1, refilled.remaining());
        }
    }

    @Test
    void quotaExhaustionDoesNotScanOrAdvancePastAnUntouchedSession() {
        var clock = new AtomicLong();
        var meters = new SimpleMeterRegistry();
        var rate = new ProjectionRate(new ProjectionRateSettings(1, 1), meters, clock::get);
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        var maintenance = mock(OutputMaintenance.class);
        String scope = "a".repeat(64);
        when(cache.enabled()).thenReturn(true);
        when(cache.maintenanceScope()).thenReturn(scope);
        when(maintenance.hasBudget(any())).thenReturn(true);
        var first = new OutputMaintenance.Lease(scope, "projection", 15, "one", "", 0, 0);
        var second = new OutputMaintenance.Lease(scope, "projection", 15, "two", "f0", 0, 0);
        when(maintenance.claim(scope, "projection")).thenReturn(first, second);
        when(store.sessionPage(15, "", 2)).thenReturn(List.of("f0", "f1"));
        when(store.sessionPage(15, "f0", 2)).thenReturn(List.of("f1"));
        var one = ServerEvent.newBuilder().setSessionId("f0").setServerSeq(1).build();
        var two = one.toBuilder().setSessionId("f1").build();
        when(store.events("f0", 0, 1)).thenReturn(List.of(one));
        when(store.events("f1", 0, 1)).thenReturn(List.of(two));
        var log =
                new OutputLog(
                        store,
                        cache,
                        0,
                        2,
                        128,
                        maintenance,
                        new OutputReadAdmission(new OutputResilienceSettings()),
                        rate,
                        legacyActive());
        log.project();
        verify(cache).put(one);
        verify(cache, never()).put(two);
        verify(maintenance).finish(first, "f0", false, false);
        clearInvocations(store, maintenance, cache);
        log.project();
        verifyNoInteractions(store, maintenance);
        verify(cache, never()).last(anyString());
        clock.addAndGet(TimeUnit.SECONDS.toNanos(1));
        log.project();
        verify(cache).put(two);
        verify(maintenance).finish(second, "f1", true, false);
        assertEquals(
                2,
                meters.counter("agent.output.projection.budget", "outcome", "attempted").count());
        assertEquals(
                1, meters.counter("agent.output.projection.budget", "outcome", "limited").count());
    }

    @Test
    void failedWriteIsChargedAndDoesNotCauseImmediateRetry() {
        var rate = new ProjectionRate(new ProjectionRateSettings(1, 1), null, () -> 0L);
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        var maintenance = mock(OutputMaintenance.class);
        String scope = "a".repeat(64);
        var lease = new OutputMaintenance.Lease(scope, "projection", 15, "token", "", 0, 0);
        when(cache.enabled()).thenReturn(true);
        when(cache.maintenanceScope()).thenReturn(scope);
        when(maintenance.claim(scope, "projection")).thenReturn(lease);
        when(maintenance.hasBudget(lease)).thenReturn(true);
        when(store.sessionPage(15, "", 2)).thenReturn(List.of("f0"));
        var event = ServerEvent.newBuilder().setSessionId("f0").setServerSeq(1).build();
        when(store.events("f0", 0, 1)).thenReturn(List.of(event));
        doThrow(new IllegalStateException("cache failure")).when(cache).put(event);
        var log =
                new OutputLog(
                        store,
                        cache,
                        0,
                        2,
                        128,
                        maintenance,
                        new OutputReadAdmission(new OutputResilienceSettings()),
                        rate,
                        legacyActive());
        log.project();
        verify(maintenance).finish(lease, "f0", false, true);
        clearInvocations(store, maintenance, cache);
        log.project();
        verifyNoInteractions(store, maintenance);
        verify(cache, never()).put(any());
    }

    @Test
    void emptyAndFailedClaimsReturnUnusedBudgetAndCooldownSkipsCoordination() {
        var rate = new ProjectionRate(new ProjectionRateSettings(1, 1), null, () -> 0L);
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        var maintenance = mock(OutputMaintenance.class);
        when(cache.enabled()).thenReturn(true);
        when(cache.maintenanceScope()).thenReturn("a".repeat(64));
        var log =
                new OutputLog(
                        store,
                        cache,
                        0,
                        2,
                        128,
                        maintenance,
                        new OutputReadAdmission(new OutputResilienceSettings()),
                        rate,
                        legacyActive());
        log.project();
        log.project();
        verify(maintenance, times(2)).claim(anyString(), anyString());
        when(maintenance.claim(anyString(), anyString()))
                .thenThrow(new IllegalStateException("database"));
        assertThrows(IllegalStateException.class, log::project);
        try (var grant = rate.reserve(1)) {
            assertEquals(1, grant.remaining());
        }
        clearInvocations(store, maintenance);
        when(cache.projectionPaused()).thenReturn(true);
        log.project();
        verifyNoInteractions(store, maintenance);
    }
}
