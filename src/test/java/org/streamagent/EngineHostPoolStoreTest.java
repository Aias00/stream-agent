package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real H2 transactions on independent JDBC connections; no store/clock/SQL mocks. */
class EngineHostPoolStoreTest {
    static final String HASH = "a".repeat(64),
            CONTAINER = "b".repeat(64),
            EMPTY_STDERR = "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855";
    static final Admission ADMISSION =
            new Admission(
                    "pi@1.5.2",
                    "sha256:" + HASH,
                    HASH,
                    HASH,
                    Map.of("route", "synthetic", "grant", "readonly"),
                    Set.of());

    static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f;
        final String controller = UUID.randomUUID().toString();
        final EngineHostPoolStore ledger;

        Fixture() {
            this(1, 2, 100);
        }

        Fixture(int hosts, int slots, int tasks) {
            this("h2", hosts, slots, tasks);
        }

        Fixture(String backend, int hosts, int slots, int tasks) {
            f = new DurableStoreTest.Fixture(backend);
            ledger = ledger(controller, hosts, slots, tasks);
            client("client-a");
        }

        EngineHostPoolStore ledger(String controller, int hosts, int slots, int tasks) {
            return new EngineHostPoolStore(
                    f.db,
                    f.store,
                    new ObjectMapper(),
                    new Configuration(
                            "test-b",
                            HASH,
                            "owned-daemon",
                            controller,
                            hosts,
                            slots,
                            15000,
                            300000,
                            3600000,
                            tasks));
        }

        void client(String id) {
            long at = f.store.now();
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                        + " VALUES(?,?,'test',TRUE,1,'[]','[]',20,4,100,10000,120,?,?)",
                    id,
                    id,
                    at,
                    at);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_key(key_id,client_id,secret_hash,scopes_json,expires_at,created_at)"
                        + " VALUES(?,?,?,'[]',?,?)",
                    id + "-key",
                    id,
                    HASH,
                    at + 120000,
                    at);
        }

        DurableStore.Run run() {
            return run("tenant-a", "client-a", "{\"tenant\":\"business-a\"}");
        }

        DurableStore.Run run(String tenant, String client, String business) {
            var credentials = f.store.create(UUID.randomUUID().toString());
            f.db.update(
                    "UPDATE agent_session SET tenant_id=?,user_id='same-user' WHERE session_id=?",
                    tenant,
                    credentials.session_id());
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var accepted = f.store.accept(binding, DurableStoreTest.command(1, "synthetic"));
            var run = f.store.claim(accepted.runId(), UUID.randomUUID().toString(), 120000);
            long at = f.store.now();
            String id = UUID.randomUUID().toString();
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_task(task_id,client_id,key_id,idempotency_hash,request_hash,capability_id,capability_version,session_id,run_id,definition_json,business_reference_json,deadline,created_at)"
                        + " VALUES(?,?,?,?,?,'pi-readonly','1',?,?,'{}',?,?,?)",
                    id,
                    client,
                    client + "-key",
                    id,
                    id,
                    run.sessionId(),
                    run.id(),
                    business,
                    at + 120000,
                    at);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_business_tenant(client_id,tenant_hash,business_tenant,created_at)"
                        + " VALUES(?,?,'owned-tenant',?) ON DUPLICATE KEY UPDATE"
                        + " tenant_hash=tenant_hash",
                    client,
                    HASH,
                    at);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                        + " VALUES(?, ?,?,'owned-subject',?) ON DUPLICATE KEY UPDATE"
                        + " subject_hash=subject_hash",
                    client,
                    HASH,
                    HASH,
                    at);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_session_scope(session_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash)"
                        + " VALUES(?,?,'owned-tenant','owned-subject',?,?)",
                    run.sessionId(),
                    client,
                    HASH,
                    HASH);
            return run;
        }

        Lease running(DurableStore.Run run) {
            var l = ledger.acquire(run, ADMISSION);
            if (l.host().state().equals("PROVISIONING"))
                assertTrue(ledger.ready(l, run, CONTAINER));
            assertTrue(ledger.running(l, run));
            return l;
        }

        public void close() {
            f.close();
        }
    }

    Fixture fixture() {
        return fixture(1, 2, 100);
    }

    Fixture fixture(int hosts, int slots, int tasks) {
        return new Fixture(hosts, slots, tasks);
    }

    @Test
    void exactlyTwoContendingRunsAcquireDistinctSlotsAndThirdGetsImmediateBackpressure()
            throws Exception {
        try (var x = fixture()) {
            // Provision one host first, then race independent connections for the free slots.
            var first = x.run();
            var initial = x.running(first);
            assertTrue(x.ledger.release(initial, first, "{}", 0, EMPTY_STDERR));
            var runs = List.of(x.run(), x.run(), x.run(), x.run(), x.run(), x.run());
            var barrier = new CyclicBarrier(runs.size());
            var acquired = new ConcurrentLinkedQueue<Lease>();
            var rejected = new AtomicInteger();
            try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
                var futures =
                        runs.stream()
                                .map(
                                        r ->
                                                executor.submit(
                                                        () -> {
                                                            barrier.await(5, TimeUnit.SECONDS);
                                                            try {
                                                                acquired.add(
                                                                        x.ledger.acquire(
                                                                                r, ADMISSION));
                                                            } catch (EngineEvent.Failure e) {
                                                                assertEquals(
                                                                        EngineEvent.Code
                                                                                .BACKPRESSURE,
                                                                        e.code());
                                                                rejected.incrementAndGet();
                                                            }
                                                            return null;
                                                        }))
                                .toList();
                for (var future : futures) future.get(10, TimeUnit.SECONDS);
            }
            assertEquals(2, acquired.size());
            assertEquals(4, rejected.get());
            assertEquals(Set.of(0, 1), new HashSet<>(acquired.stream().map(Lease::slot).toList()));
            assertEquals(2, x.ledger.activeCount(x.ledger.host(0)));
            assertEquals(
                    3,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_engine_pool_lease", Integer.class));
        }
    }

    @Test
    void duplicateRunCannotAcquireEitherAnotherSlotOrAnotherPool() {
        try (var x = fixture()) {
            var run = x.run();
            x.running(run);
            assertThrows(CancellationException.class, () -> x.ledger.acquire(run, ADMISSION));
            var other =
                    new EngineHostPoolStore(
                            x.f.db,
                            x.f.store,
                            new ObjectMapper(),
                            new Configuration(
                                    "other-b",
                                    HASH,
                                    "owned-daemon",
                                    x.controller,
                                    1,
                                    2,
                                    15000,
                                    300000,
                                    3600000,
                                    100));
            assertThrows(CancellationException.class, () -> other.acquire(run, ADMISSION));
            assertEquals(
                    1,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_engine_pool_slot WHERE active_run_id IS NOT"
                                    + " NULL",
                            Integer.class));
            assertEquals("EMPTY", other.host(0).state());
            assertEquals(0, other.host(0).generation());
        }
    }

    @Test
    void outerRollbackRestoresHostSlotLeaseAndTaskAccountingAtomically() {
        try (var x = fixture()) {
            var run = x.run();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            x.f.store.transaction(
                                    () -> {
                                        x.ledger.acquire(run, ADMISSION);
                                        throw new IllegalStateException("force outer rollback");
                                    }));
            assertEquals("EMPTY", x.ledger.host(0).state());
            assertEquals(0, x.ledger.host(0).generation());
            assertEquals(0, x.ledger.host(0).tasks());
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_engine_pool_lease", Integer.class));
            assertEquals(1, x.ledger.acquire(run, ADMISSION).generation());
        }
    }

    @Test
    void failedLeaseInsertRollsBackSlotReservationInsteadOfLeavingHalfAcquiredSlot() {
        try (var x = fixture()) {
            var run = x.run();
            var l = x.running(run);
            assertTrue(x.ledger.release(l, run, "{}", 0, EMPTY_STDERR));
            var other = x.run();
            x.f.db.execute(
                    "ALTER TABLE agent_engine_pool_lease ADD CONSTRAINT reject_fixture CHECK"
                            + " (run_id<>'"
                            + other.id()
                            + "')");
            // MySQL 8.4 reports CHECK as HY000/3819; Spring's default translator
            // leaves it uncategorized. Assert the actual injected constraint, not
            // a dialect-specific Spring subclass, then verify every rollback invariant.
            var failure =
                    assertThrows(
                            org.springframework.dao.DataAccessException.class,
                            () -> x.ledger.acquire(other, ADMISSION));
            var sql = assertInstanceOf(java.sql.SQLException.class, failure.getMostSpecificCause());
            assertTrue(
                    ("23513".equals(sql.getSQLState()) && sql.getErrorCode() == 23513)
                            || ("HY000".equals(sql.getSQLState()) && sql.getErrorCode() == 3819));
            assertTrue(sql.getMessage().toLowerCase(Locale.ROOT).contains("reject_fixture"));
            assertEquals(0, x.ledger.activeCount(x.ledger.host(0)));
            assertEquals(1, x.ledger.host(0).tasks());
            assertEquals(
                    1,
                    x.f.db.queryForObject(
                            "SELECT MAX(lease_generation) FROM agent_engine_pool_slot",
                            Integer.class));
        }
    }

    @Test
    void tenantClientBusinessToolsModelGrantDefinitionAndScopeChangesNeverShareHost() {
        try (var x = fixture()) {
            var run = x.run();
            x.running(run);
            x.client("client-b");
            var different =
                    List.of(
                            x.run("tenant-b", "client-a", "{\"tenant\":\"business-a\"}"),
                            x.run("tenant-a", "client-b", "{\"tenant\":\"business-a\"}"),
                            x.run("tenant-a", "client-a", "{\"tenant\":\"business-b\"}"));
            for (var next : different) assertBackpressure(() -> x.ledger.acquire(next, ADMISSION));
            var next = x.run();
            assertBackpressure(
                    () ->
                            x.ledger.acquire(
                                    next,
                                    new Admission(
                                            "pi@1.5.2",
                                            "sha256:" + HASH,
                                            HASH,
                                            HASH,
                                            Map.of("route", "different"),
                                            Set.of())));
            assertBackpressure(
                    () ->
                            x.ledger.acquire(
                                    next,
                                    new Admission(
                                            "pi@1.5.2",
                                            "sha256:" + HASH,
                                            HASH,
                                            HASH,
                                            ADMISSION.modelRoute(),
                                            Set.of("resource_read"))));
            x.f.db.update(
                    "UPDATE agent_api_task SET definition_json='{\"version\":2}' WHERE run_id=?",
                    next.id());
            assertBackpressure(() -> x.ledger.acquire(next, ADMISSION));
            x.f.db.update(
                    "UPDATE agent_api_task SET definition_json='{}' WHERE run_id=?", next.id());
            x.f.db.update(
                    "UPDATE agent_api_client SET scopes_json='[\"other\"]',revision=2 WHERE"
                            + " client_id='client-a'");
            assertBackpressure(() -> x.ledger.acquire(next, ADMISSION));
            assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
            assertEquals(1, x.ledger.host(0).tasks());
        }
    }

    @Test
    void revokedClientKeyAndExpiredRunCannotReserveOrSettleOrRelease() {
        try (var x = fixture()) {
            var run = x.run();
            var l = x.running(run);
            x.f.db.update(
                    "UPDATE agent_run SET execution_epoch=execution_epoch+1 WHERE run_id=?",
                    run.id());
            assertThrows(
                    CancellationException.class, () -> x.ledger.settle(l, run, "ACCEPTED", HASH));
            assertThrows(
                    CancellationException.class,
                    () -> x.ledger.release(l, run, "{}", 0, EMPTY_STDERR));
            assertEquals("UNSETTLED", x.ledger.state(l).outcome());
            assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
            var next = x.run();
            x.f.db.update("UPDATE agent_api_key SET revoked=TRUE WHERE client_id='client-a'");
            assertThrows(CancellationException.class, () -> x.ledger.acquire(next, ADMISSION));
            x.f.db.update("UPDATE agent_api_key SET revoked=FALSE WHERE client_id='client-a'");
            x.f.db.update("UPDATE agent_api_client SET enabled=FALSE WHERE client_id='client-a'");
            assertThrows(CancellationException.class, () -> x.ledger.acquire(next, ADMISSION));
        }
    }

    @Test
    void staleReleaseAndSettlementCannotAffectReusedSlotAndIdentityHistoryNeverChanges() {
        try (var x = fixture()) {
            var a = x.run();
            var l = x.running(a);
            var identity =
                    x.f.db.queryForMap(
                            "SELECT * FROM agent_engine_pool_lease WHERE lease_id=?", l.id());
            assertTrue(x.ledger.settle(l, a, "ACCEPTED", HASH));
            assertTrue(x.ledger.release(l, a, "{}", 0, EMPTY_STDERR));
            var b = x.run();
            var newer = x.running(b);
            assertEquals(l.slot(), newer.slot());
            assertEquals(l.generation() + 1, newer.generation());
            assertFalse(x.ledger.release(l, a, "{}", 0, EMPTY_STDERR));
            assertFalse(x.ledger.settle(l, a, "REJECTED", CONTAINER));
            assertEquals(
                    identity,
                    x.f.db.queryForMap(
                            "SELECT * FROM agent_engine_pool_lease WHERE lease_id=?", l.id()));
            assertEquals("RUNNING", x.ledger.state(newer).state());
            assertEquals("UNSETTLED", x.ledger.state(newer).outcome());
            assertThrows(CancellationException.class, () -> x.ledger.acquire(a, ADMISSION));
        }
    }

    @Test
    void restartRetainsUnknownAndOnlyExactAbsenceProofPermitsMonotonicNewHostGeneration() {
        try (var x = fixture()) {
            var a = x.run();
            var l = x.running(a);
            var before = x.ledger.host(0);
            var restarted = x.ledger(UUID.randomUUID().toString(), 1, 2, 100);
            assertBackpressure(() -> restarted.acquire(x.run(), ADMISSION));
            x.f.db.update("UPDATE agent_engine_pool_host SET lease_until=0 WHERE pool_id='test-b'");
            assertEquals(1, restarted.reconcileExpired());
            assertEquals("UNKNOWN", restarted.host(0).state());
            assertEquals("UNKNOWN", restarted.state(l).state());
            assertFalse(x.ledger.heartbeat(before));
            assertFalse(x.ledger.release(l, a, "{}", 0, EMPTY_STDERR));
            assertFalse(restarted.disposed(restarted.host(0), "c".repeat(64), HASH));
            assertBackpressure(() -> restarted.acquire(x.run(), ADMISSION));
            assertTrue(restarted.disposed(restarted.host(0), CONTAINER, HASH));
            assertEquals("UNSETTLED", restarted.state(l).outcome());
            var b = x.run();
            var next = restarted.acquire(b, ADMISSION);
            assertEquals(before.generation() + 1, next.host().generation());
            assertNotEquals(before.id(), next.host().id());
            assertEquals(l.generation() + 1, next.generation());
            assertFalse(x.ledger.quarantine(before));
            assertFalse(x.ledger.disposed(before, CONTAINER, HASH));
        }
    }

    @Test
    void drainOnTaskAgeOrIdleNeverReleasesOrRemovesHealthyPeer() {
        try (var x = fixture(1, 2, 2)) {
            var a = x.run();
            var b = x.run();
            var l = x.running(a);
            var peer = x.running(b);
            x.ledger.retireExpired();
            assertEquals("DRAINING", x.ledger.host(0).state());
            assertFalse(x.ledger.beginRemoval(x.ledger.host(0)));
            assertTrue(x.ledger.release(l, a, "{}", 0, EMPTY_STDERR));
            assertEquals("RUNNING", x.ledger.state(peer).state());
            assertFalse(x.ledger.beginRemoval(x.ledger.host(0)));
            assertTrue(x.ledger.release(peer, b, "{}", 0, EMPTY_STDERR));
            assertTrue(x.ledger.beginRemoval(x.ledger.host(0)));
            assertEquals("REMOVING", x.ledger.host(0).state());
        }
    }

    @Test
    void configConflictAndGenerationOverflowFailClosedWithoutPartialRows() {
        try (var x = fixture()) {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new EngineHostPoolStore(
                                    x.f.db,
                                    x.f.store,
                                    new ObjectMapper(),
                                    new Configuration(
                                            "test-b",
                                            CONTAINER,
                                            "owned-daemon",
                                            x.controller,
                                            1,
                                            2,
                                            15000,
                                            300000,
                                            3600000,
                                            100)));
            x.f.db.update("UPDATE agent_engine_pool_host SET host_generation=?", Long.MAX_VALUE);
            var run = x.run();
            assertThrows(IllegalStateException.class, () -> x.ledger.acquire(run, ADMISSION));
            assertEquals("EMPTY", x.ledger.host(0).state());
            assertEquals(0, x.ledger.activeCount(x.ledger.host(0)));
        }
    }

    @Test
    void waitingAcquisitionObservesRevocationAfterClientLockAndNeverReservesSlot()
            throws Exception {
        try (var x = fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = x.run();
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var revoker =
                    executor.submit(
                            () ->
                                    x.f.store.transaction(
                                            () -> {
                                                x.f.db.queryForList(
                                                        "SELECT client_id FROM agent_api_client"
                                                                + " WHERE client_id='client-a' FOR"
                                                                + " UPDATE");
                                                locked.countDown();
                                                try {
                                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException e) {
                                                    throw new RuntimeException(e);
                                                }
                                                x.f.db.update(
                                                        "UPDATE agent_api_client SET enabled=FALSE"
                                                                + " WHERE client_id='client-a'");
                                                return null;
                                            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            var started = new CountDownLatch(1);
            var acquire =
                    executor.submit(
                            () -> {
                                started.countDown();
                                return x.ledger.acquire(run, ADMISSION);
                            });
            try {
                assertTrue(started.await(5, TimeUnit.SECONDS));
                assertThrows(TimeoutException.class, () -> acquire.get(100, TimeUnit.MILLISECONDS));
                assertEquals(0, x.ledger.activeCount(x.ledger.host(0)));
            } finally {
                release.countDown();
            }
            revoker.get(5, TimeUnit.SECONDS);
            var failure =
                    assertThrows(ExecutionException.class, () -> acquire.get(5, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, failure.getCause());
            assertEquals("EMPTY", x.ledger.host(0).state());
            assertEquals(0, x.ledger.host(0).tasks());
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_engine_pool_lease", Integer.class));
        }
    }

    @Test
    void authorityAndPartitionDriftAlsoFenceSettlementAndReleaseWithoutTouchingPeer() {
        try (var x = fixture()) {
            var run = x.run();
            var peer = x.run();
            var l = x.running(run);
            var p = x.running(peer);
            x.f.db.update("UPDATE agent_api_client SET revision=2 WHERE client_id='client-a'");
            assertFalse(x.ledger.settle(l, run, "ACCEPTED", HASH));
            assertFalse(x.ledger.release(l, run, "{}", 0, EMPTY_STDERR));
            assertEquals("UNSETTLED", x.ledger.state(l).outcome());
            assertEquals("RUNNING", x.ledger.state(p).state());
            assertEquals(2, x.ledger.activeCount(x.ledger.host(0)));
        }
    }

    @Test
    void authenticatedBusinessScopeAndMissingScopeCannotShareOnIdenticalCallerReferences() {
        try (var x = fixture()) {
            var first = x.run();
            x.running(first);
            var different = x.run();
            x.f.db.update(
                    "INSERT INTO"
                        + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                        + " VALUES('client-a',?,?,'other-owned-subject',?)",
                    HASH,
                    CONTAINER,
                    x.f.store.now());
            x.f.db.update(
                    "UPDATE agent_api_session_scope SET"
                            + " business_subject='other-owned-subject',subject_hash=? WHERE"
                            + " session_id=?",
                    CONTAINER,
                    different.sessionId());
            assertBackpressure(() -> x.ledger.acquire(different, ADMISSION));
            var absent = x.run();
            x.f.db.update(
                    "DELETE FROM agent_api_session_scope WHERE session_id=?", absent.sessionId());
            assertBackpressure(() -> x.ledger.acquire(absent, ADMISSION));
            assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
        }
    }

    @Test
    void quarantineCannotBeDowngradedToOrdinaryDrainOrReused() {
        try (var x = fixture()) {
            var run = x.run();
            var lease = x.running(run);
            var h = x.ledger.host(0);
            assertTrue(x.ledger.quarantine(h));
            assertFalse(x.ledger.drain(h));
            assertEquals("QUARANTINED", x.ledger.host(0).state());
            assertBackpressure(() -> x.ledger.acquire(x.run(), ADMISSION));
            assertEquals("RUNNING", x.ledger.state(lease).state());
        }
    }

    @Test
    void foreignIdlePartitionDrainsWithoutQueueingOrConsumingARejectedRunLease() {
        try (var x = fixture()) {
            var a = x.run();
            var prior = x.running(a);
            assertTrue(x.ledger.release(prior, a, "{}", 0, EMPTY_STDERR));
            var next = x.run("other-tenant", "client-a", "{\"tenant\":\"business-a\"}");
            assertBackpressure(() -> x.ledger.acquire(next, ADMISSION));
            assertEquals("DRAINING", x.ledger.host(0).state());
            assertEquals(0, x.ledger.activeCount(x.ledger.host(0)));
            assertEquals(1, x.ledger.host(0).tasks());
            assertEquals(
                    0,
                    x.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_engine_pool_lease WHERE run_id=?",
                            Integer.class,
                            next.id()));
            assertTrue(x.ledger.beginRemoval(x.ledger.host(0)));
            var removing = x.ledger.host(0);
            assertTrue(x.ledger.disposed(removing, CONTAINER, HASH));
            var lease = x.ledger.acquire(next, ADMISSION);
            assertEquals(removing.generation() + 1, lease.host().generation());
            assertNotEquals(removing.id(), lease.host().id());
        }
    }

    static void assertBackpressure(org.junit.jupiter.api.function.Executable action) {
        var e = assertThrows(EngineEvent.Failure.class, action);
        assertEquals(EngineEvent.Code.BACKPRESSURE, e.code());
    }
}
