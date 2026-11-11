package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.output.OutputMaintenance;
import org.streamagent.infrastructure.output.OutputMaintenanceSettings;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class OutputLeaseTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final String SCOPE = "a".repeat(64);

    static OutputMaintenance node(DurableStoreTest.Fixture f) {
        return new OutputMaintenance(f.db, f.store, new OutputMaintenanceSettings());
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentNodesClaimDisjointShardsAndExpiredOwnerCannotCommit(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var one = node(f);
            var two = node(f);
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<OutputMaintenance.Lease>>();
            for (int i = 0; i < 16; i++) {
                var n = i % 2 == 0 ? one : two;
                futures.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    return n.claim(SCOPE, "projection");
                                }));
            }
            start.countDown();
            var leases = new ArrayList<OutputMaintenance.Lease>();
            var shards = new HashSet<Integer>();
            for (var future : futures) {
                var lease = future.get(20, TimeUnit.SECONDS);
                if (lease != null) {
                    assertTrue(shards.add(lease.shard()));
                    leases.add(lease);
                }
            }
            while (leases.size() < 16) {
                var lease = two.claim(SCOPE, "projection");
                assertNotNull(lease);
                assertTrue(shards.add(lease.shard()));
                leases.add(lease);
            }
            assertNull(one.claim(SCOPE, "projection"));
            var old = leases.getFirst();
            f.db.update(
                    "UPDATE agent_output_maintenance SET lease_until=? WHERE scope_key=? AND"
                            + " shard_id=?",
                    f.store.now() - 1,
                    SCOPE,
                    old.shard());
            assertFalse(one.finish(old, "stale", false, false));
            var replacement = two.claim(SCOPE, "projection");
            assertEquals(old.shard(), replacement.shard());
            assertNotEquals(old.token(), replacement.token());
            assertFalse(one.finish(old, "stale", false, false));
            assertTrue(two.finish(replacement, "checkpoint", false, false));
            assertEquals("checkpoint", one.claim(SCOPE, "projection").cursor());
            // Independent cache destinations and cleanup never share projection leases.
            assertNotNull(two.claim("b".repeat(64), "projection"));
            assertNotNull(two.claim(SCOPE, "cleanup"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void leaseExpiryIsRecheckedAfterWaitingForTheCompletionRowLock(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var node = node(f);
            var lease = node.claim(SCOPE, "projection");
            f.db.update(
                    "UPDATE agent_output_maintenance SET lease_until=? WHERE scope_key=? AND"
                            + " shard_id=?",
                    f.store.now() + 500,
                    SCOPE,
                    lease.shard());
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var entered = new CountDownLatch(1);
            var blocker =
                    pool.submit(
                            () ->
                                    f.store.transaction(
                                            () -> {
                                                f.db.queryForList(
                                                        "SELECT shard_id FROM"
                                                                + " agent_output_maintenance WHERE"
                                                                + " scope_key=? AND shard_id=? FOR"
                                                                + " UPDATE",
                                                        SCOPE,
                                                        lease.shard());
                                                locked.countDown();
                                                try {
                                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException ex) {
                                                    throw new RuntimeException(ex);
                                                }
                                                return null;
                                            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            var completion =
                    pool.submit(
                            () -> {
                                entered.countDown();
                                return node.finish(lease, "expired", false, false);
                            });
            try {
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                Thread.sleep(700);
                assertFalse(completion.isDone());
            } finally {
                release.countDown();
            }
            blocker.get(5, TimeUnit.SECONDS);
            assertFalse(completion.get(5, TimeUnit.SECONDS));
            assertEquals(
                    "",
                    f.db.queryForObject(
                            "SELECT cursor_id FROM agent_output_maintenance WHERE scope_key=? AND"
                                    + " shard_id=?",
                            String.class,
                            SCOPE,
                            lease.shard()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failureBackoffIsSharedAndFreshTransactionsAreRequired(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var one = node(f);
            var two = node(f);
            var held = new ArrayList<OutputMaintenance.Lease>();
            for (int i = 0; i < 16; i++) held.add(one.claim(SCOPE, "projection"));
            var first = held.getFirst();
            assertTrue(one.finish(first, "bad-session", false, true));
            assertNull(two.claim(SCOPE, "projection"));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT failures FROM agent_output_maintenance WHERE scope_key=? AND"
                                    + " shard_id=?",
                            Integer.class,
                            SCOPE,
                            first.shard()));
            f.db.update(
                    "UPDATE agent_output_maintenance SET next_at=0 WHERE scope_key=? AND"
                            + " shard_id=?",
                    SCOPE,
                    first.shard());
            var retry = two.claim(SCOPE, "projection");
            assertEquals("bad-session", retry.cursor());
            assertEquals(1, retry.failures());
            assertTrue(two.finish(retry, "last", true, false));
            assertEquals(
                    "",
                    f.db.queryForObject(
                            "SELECT cursor_id FROM agent_output_maintenance WHERE scope_key=? AND"
                                    + " shard_id=?",
                            String.class,
                            SCOPE,
                            first.shard()));
            assertNull(one.claim(SCOPE, "projection"));
            assertThrows(
                    IllegalStateException.class,
                    () -> f.store.transaction(() -> one.claim(SCOPE, "projection")));
            assertThrows(
                    IllegalStateException.class,
                    () -> f.store.transaction(() -> one.finish(first, "", false, false)));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void primaryKeyShardsHaveNoGapsOrDuplicates(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            for (int i = 0; i < 100; i++) f.store.create("range-" + i);
            var found = new ArrayList<String>();
            for (int shard = 0; shard < 16; shard++) {
                String cursor = "";
                while (true) {
                    var page = f.store.sessionPage(shard, cursor, 3);
                    found.addAll(page);
                    if (page.isEmpty()) break;
                    cursor = page.getLast();
                }
            }
            assertEquals(f.store.sessions(), found);
            assertEquals(100, new HashSet<>(found).size());
            assertThrows(IllegalArgumentException.class, () -> f.store.sessionPage(16, "", 1));
        }
    }
}
