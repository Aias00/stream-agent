package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;

import java.util.List;
import java.util.UUID;
import java.util.concurrent.*;
import java.util.stream.Stream;

class SandboxExecutionsTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f;
        final SandboxExecutions first, other;
        final ToolLedger ledger;

        Fixture(String database) {
            f = new DurableStoreTest.Fixture(database);
            ledger = new ToolLedger(f.db, f.store);
            first = new SandboxExecutions(f.db, f.store);
            var secondStore =
                    new DurableStore(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            new ObjectMapper());
            other = new SandboxExecutions(f.db, secondStore);
        }

        DurableStore.Run run() {
            var binding = DurableStoreTest.bind(f.store);
            var queued = f.store.accept(binding, DurableStoreTest.command(1, "sandbox"));
            return f.store.claim(queued.runId(), "worker-one", 60000);
        }

        String call(DurableStore.Run run) {
            String call =
                    ledger.start(
                                    run,
                                    1,
                                    "sandbox_fixture",
                                    "sandbox_execute",
                                    "{}",
                                    "fixture",
                                    true)
                            .id();
            f.db.update(
                    "INSERT INTO"
                        + " agent_tool_permit(call_id,permit_token,run_id,execution_epoch,tenant_key,tool_key,lease_until)"
                        + " VALUES(?,?,?,?,?,?,?)",
                    call,
                    UUID.randomUUID().toString(),
                    run.id(),
                    run.epoch(),
                    "tenant",
                    "sandbox",
                    f.store.now() + 60000);
            return call;
        }

        SandboxExecutions.Execution begin(DurableStore.Run run, String call) {
            return first.begin(
                    run, call, "daemon-one", System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
        }

        void due(String id) {
            f.db.update(
                    "UPDATE agent_sandbox_execution SET next_cleanup_at=0 WHERE execution_id=?",
                    id);
        }

        void expire(DurableStore.Run run) {
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
        }

        @Override
        public void close() {
            f.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void engineCleanupFencesLateCreateAdmissionWithoutDockerIO(String database) throws Exception {
        try (var n = new Fixture(database);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = n.run();
            var execution =
                    n.first.beginEngine(
                            run, "daemon-one", System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
            var gate = new CountDownLatch(1);
            var create =
                    threads.submit(
                            () -> {
                                gate.await();
                                try {
                                    n.first.requestEngineCreate(run, execution.id());
                                    return true;
                                } catch (CancellationException fenced) {
                                    return false;
                                }
                            });
            var cleanup =
                    threads.submit(
                            () -> {
                                gate.await();
                                return n.other.cleanupPreparedEngine(execution.id(), "");
                            });
            gate.countDown();
            boolean admitted = create.get(5, TimeUnit.SECONDS);
            assertNotEquals(admitted, cleanup.get(5, TimeUnit.SECONDS));
            if (admitted) {
                assertFalse(n.other.cleanupPreparedEngine(execution.id(), ""));
                assertEquals("STARTING", n.first.find(execution.id()).status());
            } else {
                assertEquals("CLEANED", n.first.find(execution.id()).status());
                assertThrows(
                        CancellationException.class,
                        () -> n.first.requestEngineCreate(run, execution.id()));
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void claimedPreparedCleanupRejectsOldWriterAndExpiredCleanupToken(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            var execution =
                    n.first.beginEngine(
                            run, "daemon-one", System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
            n.first.requestEngineCleanup(execution.id());
            String token = UUID.randomUUID().toString();
            assertTrue(n.other.claimCleanup(execution, "daemon-one", token));
            assertThrows(
                    CancellationException.class,
                    () -> n.first.requestEngineCreate(run, execution.id()));
            assertFalse(n.first.cleanupPreparedEngine(execution.id(), ""));
            n.f.db.update(
                    "UPDATE agent_sandbox_execution SET cleanup_lease_until=0 WHERE execution_id=?",
                    execution.id());
            assertFalse(n.other.cleanupPreparedEngine(execution.id(), token));
            String successor = UUID.randomUUID().toString();
            assertTrue(n.other.claimCleanup(execution, "daemon-one", successor));
            assertTrue(n.other.cleanupPreparedEngine(execution.id(), successor));
            assertEquals("CLEANED", n.first.find(execution.id()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void engineOwnershipIsDurableWithoutInventingToolCallsOrPermits(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            var execution =
                    n.first.beginEngine(
                            run, "daemon-one", System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
            assertEquals(execution, n.other.find(execution.id()));
            assertEquals(
                    0,
                    n.f.db.queryForObject("SELECT COUNT(*) FROM agent_tool_call", Integer.class));
            assertEquals(
                    0,
                    n.f.db.queryForObject("SELECT COUNT(*) FROM agent_tool_permit", Integer.class));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            n.other.beginEngine(
                                    run,
                                    "daemon-one",
                                    System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));
            assertEquals(0, n.other.reconcileCandidates("daemon-one", 8).size());
            n.expire(run);
            assertEquals(1, n.other.reconcileCandidates("daemon-one", 8).size());
            String token = UUID.randomUUID().toString();
            assertFalse(n.other.claimCleanup(execution, "daemon-two", token));
            assertTrue(n.other.claimCleanup(execution, "daemon-one", token));
            assertFalse(
                    n.first.claimCleanup(execution, "daemon-one", UUID.randomUUID().toString()));
            n.other.observed(execution.id(), token, "a".repeat(64));
            n.other.cleanupConfirmed(execution.id(), token);
            assertEquals("CLEANED", n.first.find(execution.id()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void engineRegistrationRejectsExpiredOwnerAndInvalidBudget(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            n.first.beginEngine(
                                    run,
                                    "daemon-one",
                                    System.nanoTime() + TimeUnit.DAYS.toNanos(2)));
            assertThrows(
                    CancellationException.class,
                    () -> n.first.beginEngine(run, "daemon-one", System.nanoTime() - 1));
            n.expire(run);
            assertThrows(
                    CancellationException.class,
                    () ->
                            n.first.beginEngine(
                                    run,
                                    "daemon-one",
                                    System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));
            assertEquals(
                    0,
                    n.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_sandbox_execution", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void journalCommitsPhysicalOwnershipAndBlocksReleaseBeforeExecutionStarts(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            String call = n.call(run);
            var execution = n.begin(run, call);
            assertEquals(execution, n.other.find(execution.id()));
            assertTrue(n.other.blocksPermitRelease(call));
            assertEquals("STARTING", execution.status());
            assertEquals(run.epoch(), execution.epoch());
            assertEquals(run.owner(), execution.owner());
            assertEquals(
                    "stream-agent-" + execution.id().replace("-", ""), execution.containerName());
            assertNotEquals("stream-agent-" + call.replace("-", ""), execution.containerName());
            assertTrue(execution.deadlineAt() > n.f.store.now());
            assertTrue(execution.deadlineAt() <= n.f.store.now() + 5000);
            assertThrows(
                    org.springframework.dao.DuplicateKeyException.class, () -> n.begin(run, call));
            assertEquals(
                    1,
                    n.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_sandbox_execution", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void missingPermitAndExpiredOwnerCannotStartAPhysicalAttempt(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            String call = n.call(run);
            n.f.db.update("DELETE FROM agent_tool_permit WHERE call_id=?", call);
            assertThrows(IllegalStateException.class, () -> n.begin(run, call));
            n.expire(run);
            assertThrows(CancellationException.class, () -> n.begin(run, call));
            assertEquals(
                    0,
                    n.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_sandbox_execution", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void restartAndOtherBackendCannotReapAStillLiveOwner(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            var execution = n.begin(run, n.call(run));
            n.first.running(execution.id());
            assertTrue(n.other.reconcileCandidates("daemon-one", 8).isEmpty());
            assertFalse(
                    n.other.claimCleanup(execution, "daemon-one", UUID.randomUUID().toString()));
            n.expire(run);
            assertTrue(n.other.reconcileCandidates("another-daemon", 8).isEmpty());
            assertFalse(
                    n.other.claimCleanup(
                            execution, "another-daemon", UUID.randomUUID().toString()));
            assertEquals(
                    List.of(execution.id()),
                    n.other.reconcileCandidates("daemon-one", 8).stream()
                            .map(SandboxExecutions.Execution::id)
                            .toList());
            assertTrue(n.other.claimCleanup(execution, "daemon-one", UUID.randomUUID().toString()));
            assertEquals("CLEANUP_PENDING", n.first.find(execution.id()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentReconcilersClaimOnlyOneCleanupWithoutRerunningUnknownTool(String database)
            throws Exception {
        try (var n = new Fixture(database);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = n.run();
            String call = n.call(run);
            var execution = n.begin(run, call);
            n.expire(run);
            n.f.db.update("UPDATE agent_tool_call SET status='UNKNOWN' WHERE call_id=?", call);
            var gate = new CountDownLatch(1);
            String firstToken = UUID.randomUUID().toString(),
                    otherToken = UUID.randomUUID().toString();
            var first =
                    threads.submit(
                            () -> {
                                gate.await();
                                return n.first.claimCleanup(execution, "daemon-one", firstToken);
                            });
            var other =
                    threads.submit(
                            () -> {
                                gate.await();
                                return n.other.claimCleanup(execution, "daemon-one", otherToken);
                            });
            gate.countDown();
            assertNotEquals(first.get(5, TimeUnit.SECONDS), other.get(5, TimeUnit.SECONDS));
            String token = first.get() ? firstToken : otherToken;
            assertTrue(n.first.blocksPermitRelease(call));
            n.other.observed(execution.id(), token, "a".repeat(64));
            n.other.cleanupConfirmed(execution.id(), token);
            assertFalse(n.first.blocksPermitRelease(call));
            assertEquals("CLEANED", n.first.find(execution.id()).status());
            assertEquals(
                    "UNKNOWN",
                    n.f.db.queryForObject(
                            "SELECT status FROM agent_tool_call WHERE call_id=?",
                            String.class,
                            call));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void pendingCleanupIsRetainedAndRetriesOnTheSameBackend(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            String call = n.call(run);
            var execution = n.begin(run, call);
            n.first.pending(execution.id(), "unobserved");
            assertTrue(n.other.blocksPermitRelease(call));
            assertTrue(n.other.reconcileCandidates("daemon-one", 8).isEmpty());
            n.due(execution.id());
            String token = UUID.randomUUID().toString();
            assertTrue(n.other.claimCleanup(execution, "daemon-one", token));
            n.other.pending(execution.id(), token, "error");
            assertTrue(n.first.blocksPermitRelease(call));
            n.other.observed(execution.id(), "a".repeat(64));
            assertThrows(
                    IllegalStateException.class,
                    () -> n.first.observed(execution.id(), "b".repeat(64)));
            assertEquals("a".repeat(64), n.other.find(execution.id()).containerId());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiredCleanupCannotClearANewerClaimOrReleaseItsCapacity(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            String call = n.call(run);
            var execution = n.begin(run, call);
            n.expire(run);
            String oldToken = UUID.randomUUID().toString(), newToken = UUID.randomUUID().toString();
            assertTrue(n.first.claimCleanup(execution, "daemon-one", oldToken));
            n.f.db.update(
                    "UPDATE agent_sandbox_execution SET cleanup_lease_until=0 WHERE execution_id=?",
                    execution.id());
            n.first.cleanupConfirmed(execution.id(), oldToken);
            assertTrue(n.first.blocksPermitRelease(call));
            assertTrue(n.other.claimCleanup(execution, "daemon-one", newToken));
            n.first.pending(execution.id(), oldToken, "error");
            n.first.cleanupConfirmed(execution.id(), oldToken);
            // The original execution thread has no cleanup claim and cannot overwrite its successor
            // either.
            n.first.pending(execution.id(), "error");
            n.first.cleanupConfirmed(execution.id());
            assertThrows(
                    IllegalStateException.class,
                    () -> n.first.observed(execution.id(), oldToken, "a".repeat(64)));
            assertTrue(n.first.blocksPermitRelease(call));
            assertEquals(
                    newToken,
                    n.f.db.queryForObject(
                            "SELECT cleanup_token FROM agent_sandbox_execution WHERE"
                                    + " execution_id=?",
                            String.class,
                            execution.id()));
            n.other.observed(execution.id(), newToken, "a".repeat(64));
            n.other.cleanupConfirmed(execution.id(), newToken);
            n.first.pending(execution.id(), oldToken, "error");
            assertEquals("CLEANED", n.first.find(execution.id()).status());
            assertFalse(n.first.blocksPermitRelease(call));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void manualConfirmationRequiresEvidenceMatchingBackendAndNoLiveOwner(String database) {
        try (var n = new Fixture(database)) {
            var run = n.run();
            String call = n.call(run);
            var execution = n.begin(run, call);
            n.first.pending(execution.id(), "unobserved");
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            n.first.manualCleanupConfirmed(
                                    execution.id(), "daemon-one", "operator", ""));
            assertFalse(
                    n.first.manualCleanupConfirmed(
                            execution.id(),
                            "daemon-one",
                            "operator",
                            "daemon inspected after quiescing creators"));
            n.expire(run);
            assertFalse(
                    n.first.manualCleanupConfirmed(
                            execution.id(),
                            "another-daemon",
                            "operator",
                            "daemon inspected after quiescing creators"));
            assertTrue(
                    n.other.manualCleanupConfirmed(
                            execution.id(),
                            "daemon-one",
                            "operator",
                            "daemon inspected after quiescing creators"));
            var audit =
                    n.f.db.queryForMap(
                            "SELECT cleanup_actor,cleanup_reason FROM agent_sandbox_execution WHERE"
                                    + " execution_id=?",
                            execution.id());
            assertEquals("operator", audit.get("cleanup_actor"));
            assertEquals("daemon inspected after quiescing creators", audit.get("cleanup_reason"));
            assertFalse(n.first.blocksPermitRelease(call));
        }
    }
}
