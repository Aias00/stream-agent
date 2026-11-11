package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.output.ActiveProjection;
import org.streamagent.infrastructure.output.ActiveProjectionSettings;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.output.OutputMaintenance;
import org.streamagent.infrastructure.output.OutputMaintenanceSettings;
import org.streamagent.infrastructure.output.RedisOutputCache;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ActiveProjectionTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final String A = "a".repeat(64), B = "b".repeat(64);

    static ActiveProjection node(DurableStoreTest.Fixture f) {
        return new ActiveProjection(
                f.db, f.store, new OutputMaintenanceSettings(), new ActiveProjectionSettings());
    }

    static ServerEvent append(DurableStoreTest.Fixture f, String session) {
        return f.store.sessionTransaction(
                session,
                () ->
                        f.store.append(
                                session,
                                ServerEvent.newBuilder().setType("text.delta").setText("fresh")));
    }

    static void due(DurableStoreTest.Fixture f) {
        f.db.update("UPDATE agent_output_active SET next_at=0");
    }

    @ParameterizedTest
    @MethodSource("databases")
    void coalescesPerDestinationAndRollbackCannotPublishAHint(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var active = node(f);
            active.register(A);
            active.register(B);
            String session = f.store.create("active").session_id();
            assertThrows(
                    IllegalStateException.class,
                    () -> f.store.append(session, ServerEvent.newBuilder().setType("text.delta")));
            append(f, session);
            append(f, session);
            assertEquals(
                    2,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_output_active", Integer.class));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.sessionTransaction(
                                    session,
                                    () -> {
                                        f.store.append(
                                                session,
                                                ServerEvent.newBuilder().setType("text.delta"));
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(2, f.store.highWater(session));
            assertEquals(
                    List.of(2L, 2L),
                    f.db.queryForList(
                            "SELECT target_seq FROM agent_output_active ORDER BY scope_key",
                            Long.class));
            var lease = active.claim(A);
            assertEquals(2, lease.target());
            append(f, session);
            assertTrue(active.finish(lease, 2, false));
            assertEquals(
                    2,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_output_active", Integer.class));
            due(f);
            var follow = active.claim(A);
            assertEquals(3, follow.target());
            assertTrue(active.finish(follow, 3, false));
            assertFalse(active.finish(lease, 99, false));
            assertEquals(
                    1,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_output_active", Integer.class));
            assertNotNull(active.claim(B));
            append(f, session);
            assertEquals(
                    2,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_output_active", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void oldTransactionViewStillFansOutToACommittedNewScope(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            String session = f.store.create("old-snapshot").session_id();
            var viewed = new CountDownLatch(1);
            var proceed = new CountDownLatch(1);
            var writer =
                    pool.submit(
                            () ->
                                    f.store.sessionTransaction(
                                            session,
                                            () -> {
                                                assertEquals(
                                                        0,
                                                        f.db.queryForObject(
                                                                "SELECT COUNT(*) FROM"
                                                                    + " agent_output_projection_scope",
                                                                Integer.class));
                                                viewed.countDown();
                                                await(proceed);
                                                return f.store.append(
                                                        session,
                                                        ServerEvent.newBuilder()
                                                                .setType("text.delta"));
                                            }));
            try {
                assertTrue(viewed.await(5, TimeUnit.SECONDS));
                node(f).register(A);
            } finally {
                proceed.countDown();
            }
            writer.get(5, TimeUnit.SECONDS);
            assertEquals(1, node(f).claim(A).target());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void laterCommitCannotBeSkippedByProcessingAnotherSessionFirst(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var active = node(f);
            active.register(A);
            String slow = f.store.create("slow").session_id(),
                    fast = f.store.create("fast").session_id();
            var written = new CountDownLatch(1);
            var commit = new CountDownLatch(1);
            var slowWrite =
                    pool.submit(
                            () ->
                                    f.store.sessionTransaction(
                                            slow,
                                            () -> {
                                                var event =
                                                        f.store.append(
                                                                slow,
                                                                ServerEvent.newBuilder()
                                                                        .setType("text.delta"));
                                                written.countDown();
                                                await(commit);
                                                return event;
                                            }));
            try {
                assertTrue(written.await(5, TimeUnit.SECONDS));
                append(f, fast);
                var first = active.claim(A);
                assertNotNull(first);
                assertEquals(fast, first.session());
                assertTrue(active.finish(first, 1, false));
            } finally {
                commit.countDown();
            }
            slowWrite.get(5, TimeUnit.SECONDS);
            var second = active.claim(A);
            assertEquals(slow, second.session());
            assertTrue(active.finish(second, 1, false));
            assertNull(active.claim(A));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiredOwnersAndSharedFailureBackoffCannotLosePendingWork(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var one = node(f);
            var two = node(f);
            one.register(A);
            String session = f.store.create("takeover").session_id();
            append(f, session);
            var old = one.claim(A);
            assertNull(two.claim(A));
            f.db.update("UPDATE agent_output_active SET lease_until=0");
            var replacement = two.claim(A);
            assertNotEquals(old.token(), replacement.token());
            assertFalse(one.finish(old, 1, false));
            assertTrue(two.finish(replacement, 0, true));
            assertNull(one.claim(A));
            due(f);
            var retry = one.claim(A);
            assertEquals(1, retry.failures());
            assertTrue(one.finish(retry, 1, false));
            assertNull(two.claim(A));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () -> {
                                        one.register(A);
                                        return null;
                                    }));
            assertThrows(
                    IllegalStateException.class, () -> f.store.transaction(() -> one.claim(A)));
            assertThrows(
                    IllegalStateException.class,
                    () -> f.store.transaction(() -> one.finish(old, 1, false)));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void registryIsBoundedAndExistingDestinationsRemainUsable(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (int i = 0; i < 8; i++) node(f).register(String.format("%064x", i));
            node(f).register("0".repeat(64));
            assertThrows(IllegalStateException.class, () -> node(f).register(A));
            assertEquals(
                    8,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_output_projection_scope", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void freshOutputUsesIndexedQueueWithoutScanningHistoricalSessions(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (int i = 0; i < 100; i++) f.store.create("history-" + i);
            var active = node(f);
            active.register(A);
            assertTrue(active.repairDue());
            String session = f.store.create("hot").session_id();
            append(f, session);
            var store = spy(f.store);
            var cache = mock(RedisOutputCache.class);
            when(cache.enabled()).thenReturn(true);
            when(cache.maintenanceScope()).thenReturn(A);
            var projected = new ArrayList<ServerEvent>();
            doAnswer(
                            call -> {
                                projected.add(call.getArgument(0));
                                return null;
                            })
                    .when(cache)
                    .put(any());
            var log =
                    new OutputLog(
                            store,
                            cache,
                            0,
                            new OutputMaintenance(f.db, f.store, new OutputMaintenanceSettings()),
                            active);
            log.project();
            assertEquals(f.store.events(session, 0, 100), projected);
            verify(store, never()).sessionPage(anyInt(), anyString(), anyInt());
            assertNull(active.claim(A));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void repairRetainsAReservedShareEvenWhileNewOutputKeepsArriving(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var settings = new OutputMaintenanceSettings();
            var active =
                    new ActiveProjection(f.db, f.store, settings, new ActiveProjectionSettings(2));
            active.register(A);
            String session = f.store.create("busy").session_id();
            var cache = mock(RedisOutputCache.class);
            when(cache.enabled()).thenReturn(true);
            when(cache.maintenanceScope()).thenReturn(A);
            var maintenance = spy(new OutputMaintenance(f.db, f.store, settings));
            var log = new OutputLog(f.store, cache, 0, maintenance, active);
            for (int i = 0; i < 4; i++) {
                append(f, session);
                log.project();
            }
            verify(maintenance, times(2)).claim(A, "projection");
            assertNull(active.claim(A));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void completionRechecksExpiryAfterWaitingForItsRowLock(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var active = node(f);
            active.register(A);
            append(f, f.store.create("expiry").session_id());
            var lease = active.claim(A);
            f.db.update("UPDATE agent_output_active SET lease_until=?", f.store.now() + 500);
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            var blocker =
                    pool.submit(
                            () ->
                                    f.store.transaction(
                                            () -> {
                                                f.db.queryForList(
                                                        "SELECT session_id FROM agent_output_active"
                                                                + " WHERE scope_key=? FOR UPDATE",
                                                        A);
                                                locked.countDown();
                                                await(release);
                                                return null;
                                            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            var finishing =
                    pool.submit(
                            () -> {
                                entered.countDown();
                                return active.finish(lease, 1, false);
                            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                Thread.sleep(700);
                assertFalse(finishing.isDone());
            } finally {
                release.countDown();
            }
            blocker.get(5, TimeUnit.SECONDS);
            assertFalse(finishing.get(5, TimeUnit.SECONDS));
            assertEquals(
                    1,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_output_active", Integer.class));
        }
    }

    static void await(CountDownLatch latch) {
        try {
            assertTrue(latch.await(8, TimeUnit.SECONDS));
        } catch (InterruptedException ex) {
            throw new RuntimeException(ex);
        }
    }
}
