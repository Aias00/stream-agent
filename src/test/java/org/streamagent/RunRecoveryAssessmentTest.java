package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.persistence.ToolLedger;

import java.util.UUID;

class RunRecoveryAssessmentTest {
    @Test
    void queuedRunningRecoveredAndCompletedHaveDistinctActions() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "recover")).runId();
            assertEquals(
                    "WAIT_FOR_WORKER",
                    f.store.recoveryAssessment(binding.sessionId(), id).action());
            var old = f.store.claim(id, "old", 10000);
            assertEquals(
                    "WAIT_FOR_EXECUTION_OR_LEASE_RECOVERY",
                    f.store.recoveryAssessment(binding.sessionId(), id).action());
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            f.store.recoverExpired();
            var assessment = f.store.recoveryAssessment(binding.sessionId(), id);
            assertEquals("EXPLICIT_RETRY_NEW_RUN", assessment.action());
            assertTrue(assessment.retry_requires_new_run());
            assertFalse(assessment.checkpoint_resume_supported());
            f.store.complete(old, "stale");
            assertEquals("", f.store.run(id).output());
            var retry =
                    f.store.accept(
                            binding,
                            new org.streamagent.infrastructure.persistence.DurableStore.Command(
                                    UUID.randomUUID().toString(), 2, "run.retry", "", id, null));
            var current = f.store.claim(retry.runId(), "new", 10000);
            f.store.complete(current, "done");
            assertEquals(
                    "REPLAY_COMMITTED_OUTPUT",
                    f.store.recoveryAssessment(binding.sessionId(), current.id()).action());
            assertFalse(
                    f.store
                            .recoveryAssessment(binding.sessionId(), current.id())
                            .retry_requires_new_run());
        }
    }

    @Test
    void recoveredWritesRequireReconciliationAndAssessmentIsReadOnly() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "write")).runId();
            var run = f.store.claim(id, "old", 10000);
            var ledger = new ToolLedger(f.db, f.store);
            var completed = ledger.start(run, 1, "first", "write_one", "{}", "schema", true);
            ledger.finish(run, completed.id(), "COMPLETED", "{}", "");
            ledger.start(run, 2, "second", "write_two", "{}", "schema", true);
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            f.store.recoverExpired();
            var assessment = f.store.recoveryAssessment(binding.sessionId(), id);
            assertEquals("RECONCILE_BUSINESS_EFFECTS_BEFORE_RETRY", assessment.action());
            assertEquals(1, assessment.completed_writes());
            assertEquals(1, assessment.uncertain_writes());
            assertEquals(assessment, f.store.recoveryAssessment(binding.sessionId(), id));
            assertEquals(
                    "UNKNOWN",
                    f.db.queryForObject(
                            "SELECT status FROM agent_tool_call WHERE run_id=? AND ordinal=2",
                            String.class,
                            id));
            assertEquals(1, f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @Test
    void completedWriteAloneStillRequiresBusinessCheckAndOtherSessionsCannotInspect() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id =
                    f.store
                            .accept(binding, DurableStoreTest.command(1, "write then crash"))
                            .runId();
            var run = f.store.claim(id, "old", 10000);
            var ledger = new ToolLedger(f.db, f.store);
            var call = ledger.start(run, 1, "first", "write_one", "{}", "schema", true);
            ledger.finish(run, call.id(), "COMPLETED", "{}", "");
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            f.store.recoverExpired();
            assertEquals(
                    "RECONCILE_BUSINESS_EFFECTS_BEFORE_RETRY",
                    f.store.recoveryAssessment(binding.sessionId(), id).action());
            var other = DurableStoreTest.bind(f.store);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.store.recoveryAssessment(other.sessionId(), id));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.store.recoveryAssessment(
                                    binding.sessionId(), UUID.randomUUID().toString()));
        }
    }
}
