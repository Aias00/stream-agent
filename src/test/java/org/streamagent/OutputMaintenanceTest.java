package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.output.ActiveProjection;
import org.streamagent.infrastructure.output.ActiveProjectionSettings;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.output.OutputMaintenance;
import org.streamagent.infrastructure.output.OutputMaintenanceSettings;
import org.streamagent.infrastructure.output.OutputReadAdmission;
import org.streamagent.infrastructure.output.OutputResilienceSettings;
import org.streamagent.infrastructure.output.ProjectionRate;
import org.streamagent.infrastructure.output.ProjectionRateSettings;
import org.streamagent.infrastructure.output.RedisOutputCache;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.stream.Stream;

class OutputMaintenanceTest {
    static ActiveProjection legacyActive() {
        var active = org.mockito.Mockito.mock(ActiveProjection.class);
        org.mockito.Mockito.when(active.repairDue()).thenReturn(true);
        return active;
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sessionPagesHaveStableBoundedCoverageAndDiscoverNewSessionsAfterWrap(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (int i = 0; i < 7; i++) f.store.create("page_" + i);
            var expected = f.store.sessions();
            var actual = new ArrayList<String>();
            String cursor = "";
            for (int i = 0; i < 4; i++) {
                var page = f.store.sessionPage(cursor, 2);
                assertTrue(page.size() <= 2);
                actual.addAll(page);
                cursor = page.getLast();
            }
            assertEquals(expected, actual);
            assertTrue(f.store.sessionPage(cursor, 2).isEmpty());
            var added = f.store.create("new_session");
            assertTrue(f.store.sessionPage("", 1024).contains(added.session_id()));
            assertThrows(IllegalArgumentException.class, () -> f.store.sessionPage("", 0));
            assertThrows(IllegalArgumentException.class, () -> f.store.sessionPage("", 1025));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void projectionBoundsBothSessionsAndEventsAndEventuallyCatchesUp(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (int i = 0; i < 5; i++) {
                var binding = DurableStoreTest.bind(f.store);
                f.store.accept(binding, DurableStoreTest.command(1, "one"));
                f.store.accept(binding, DurableStoreTest.command(2, "two"));
            }
            var cache = mock(RedisOutputCache.class);
            when(cache.enabled()).thenReturn(true);
            when(cache.maintenanceScope()).thenReturn("a".repeat(64));
            var tails = new HashMap<String, Long>();
            var projected = new HashMap<String, List<ServerEvent>>();
            when(cache.last(anyString()))
                    .thenAnswer(call -> tails.getOrDefault(call.getArgument(0), 0L));
            doAnswer(
                            call -> {
                                assertFalse(
                                        org.springframework.transaction.support
                                                .TransactionSynchronizationManager
                                                .isActualTransactionActive());
                                ServerEvent event = call.getArgument(0);
                                tails.put(event.getSessionId(), event.getServerSeq());
                                projected
                                        .computeIfAbsent(
                                                event.getSessionId(), ignored -> new ArrayList<>())
                                        .add(event);
                                return null;
                            })
                    .when(cache)
                    .put(any());
            var log =
                    new OutputLog(
                            f.store,
                            cache,
                            0,
                            2,
                            1,
                            new OutputMaintenance(f.db, f.store, new OutputMaintenanceSettings()),
                            new ActiveProjection(
                                    f.db,
                                    f.store,
                                    new OutputMaintenanceSettings(),
                                    new ActiveProjectionSettings(1)));
            log.project();
            verify(cache, atMost(2)).last(anyString());
            verify(cache, atMost(2)).put(any());
            for (int i = 0; i < 160; i++) {
                f.db.update("UPDATE agent_output_maintenance SET next_at=next_at-1000");
                log.project();
            }
            for (String session : f.store.sessions())
                assertEquals(f.store.events(session, 0, 100), projected.get(session));
        }
    }

    @Test
    void failingSessionDoesNotStarveOtherSessionsAndIsRetriedAfterWrap() {
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        var maintenance = mock(OutputMaintenance.class);
        when(cache.enabled()).thenReturn(true);
        when(cache.maintenanceScope()).thenReturn("a".repeat(64));
        var first = new OutputMaintenance.Lease("a".repeat(64), "projection", 15, "one", "", 0, 0);
        var next = new OutputMaintenance.Lease(first.scope(), first.kind(), 15, "two", "a", 1, 0);
        when(maintenance.claim(first.scope(), "projection")).thenReturn(first, next);
        when(maintenance.hasBudget(any())).thenReturn(true);
        when(store.sessionPage(15, "", 2)).thenReturn(List.of("a", "b"));
        when(store.sessionPage(15, "a", 2)).thenReturn(List.of("b"));
        when(cache.last("a")).thenThrow(new IllegalStateException("unavailable"));
        when(store.events("b", 0, 1)).thenReturn(List.of());
        var log = new OutputLog(store, cache, 0, 2, 1, maintenance, legacyActive());
        log.project();
        log.project();
        verify(cache).last("a");
        verify(cache).last("b");
        verify(maintenance).finish(first, "a", false, true);
        verify(maintenance).finish(next, "b", true, false);
        verify(store, never()).sessions();
    }

    @Test
    void exhaustedBudgetDoesNotAdvancePastUntouchedSessions() {
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        var maintenance = mock(OutputMaintenance.class);
        when(cache.enabled()).thenReturn(true);
        when(cache.maintenanceScope()).thenReturn("a".repeat(64));
        var lease =
                new OutputMaintenance.Lease(
                        "a".repeat(64), "projection", 0, "token", "cursor", 0, 0);
        when(maintenance.claim(lease.scope(), lease.kind())).thenReturn(lease);
        when(store.sessionPage(0, "cursor", 2)).thenReturn(List.of("session"));
        new OutputLog(store, cache, 0, 2, 1, maintenance, legacyActive()).project();
        verify(maintenance).finish(lease, "cursor", false, false);
        verify(cache, never()).last(anyString());
        verify(cache, never()).put(any());
    }

    @Test
    void fullCacheBatchAvoidsDatabaseReadsButPartialBatchesStillCheckAuthoritativeTail() {
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        when(cache.enabled()).thenReturn(true);
        var first = ServerEvent.newBuilder().setSessionId("session").setServerSeq(1).build();
        var second = first.toBuilder().setServerSeq(2).build();
        when(cache.read("session", 0, 1)).thenReturn(List.of(first));
        var log = new OutputLog(store, cache, 0, mock(OutputMaintenance.class), legacyActive());
        assertEquals(List.of(first), log.read("session", 0, 1));
        verifyNoInteractions(store);
        when(cache.read("session", 0, 2)).thenReturn(List.of(first));
        when(store.highWater("session")).thenReturn(2L);
        when(store.events("session", 0, 2)).thenReturn(List.of(first, second));
        assertEquals(List.of(first, second), log.read("session", 0, 2));
        verify(store).highWater("session");
        when(store.highWater("session")).thenReturn(1L);
        assertEquals(List.of(first), log.read("session", 0, 2));
    }

    @Test
    void checkpointSkipsCaughtUpReadersAndValidatesPartialCacheAgainstItsKnownTail() {
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        var log = new OutputLog(store, cache, 0, mock(OutputMaintenance.class), legacyActive());
        assertTrue(log.read("session", 5, 32, 5).isEmpty());
        verifyNoInteractions(store, cache);
        when(cache.enabled()).thenReturn(true);
        var first = ServerEvent.newBuilder().setSessionId("session").setServerSeq(6).build();
        var second = first.toBuilder().setServerSeq(7).build();
        when(cache.read("session", 5, 2)).thenReturn(List.of(first, second));
        assertEquals(List.of(first, second), log.read("session", 5, 32, 7));
        verifyNoInteractions(store);
        when(cache.read("session", 5, 2)).thenReturn(List.of(first));
        when(store.events("session", 5, 2)).thenReturn(List.of(first, second));
        assertEquals(List.of(first, second), log.read("session", 5, 32, 7));
        verify(store).events("session", 5, 2);
        verify(store, never()).highWater(anyString());
        when(cache.read("session", 5, 2)).thenThrow(new IllegalStateException("redis unavailable"));
        assertEquals(List.of(first, second), log.read("session", 5, 32, 7));
    }

    @Test
    void cleanupHasIndependentBoundedCursorAndHonorsRoleAndRetention() {
        var store = mock(DurableStore.class);
        var cache = mock(RedisOutputCache.class);
        var maintenance = mock(OutputMaintenance.class);
        var lease = new OutputMaintenance.Lease("0".repeat(64), "cleanup", 15, "token", "b", 0, 0);
        when(maintenance.claim(lease.scope(), "cleanup")).thenReturn(lease);
        when(maintenance.hasBudget(lease)).thenReturn(true);
        when(store.sessionPage(15, "b", 2)).thenReturn(List.of("c"));
        var log = new OutputLog(store, cache, 1000, 2, 1, maintenance, legacyActive());
        log.cleanup();
        verify(store).trim("c", 1000);
        verify(maintenance).finish(lease, "c", true, false);
        clearInvocations(store, maintenance);
        new OutputLog(store, cache, 0, 2, 1, maintenance, legacyActive()).cleanup();
        verifyNoInteractions(store, maintenance);
        var deployment = mock(org.streamagent.bootstrap.deployment.DeploymentSettings.class);
        var gatewayLog =
                new OutputLog(
                        store,
                        cache,
                        1000,
                        deployment,
                        2,
                        1,
                        maintenance,
                        new OutputReadAdmission(new OutputResilienceSettings()),
                        new ProjectionRate(new ProjectionRateSettings()),
                        legacyActive());
        gatewayLog.cleanup();
        gatewayLog.project();
        verifyNoInteractions(store, maintenance);
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutputLog(store, cache, 0, 0, 1, maintenance, legacyActive()));
        assertThrows(
                IllegalArgumentException.class,
                () -> new OutputLog(store, cache, -1, 1, 1, maintenance, legacyActive()));
    }
}
