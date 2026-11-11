package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class RunExecutionJournalTest {
    @Test
    void recoveryKeepsEveryTransitionAndExecutionAttempt() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id =
                    f.store.accept(binding, DurableStoreTest.command(1, "private input")).runId();
            var first = f.store.claim(id, "first", 10000);
            f.store.step(first, "LLM", "RUNNING");
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            f.store.recoverExpired(32, 250, 2);
            var second = f.store.claim(id, "second", 10000);
            f.store.step(second, "LLM", "RUNNING");
            f.store.step(second, "LLM", "COMPLETED");
            f.store.complete(second, "private answer");
            var history = f.store.executionHistory(binding.sessionId(), id, 0, 100);
            var runs =
                    f.db.queryForList(
                            "SELECT to_status FROM agent_run_transition WHERE run_id=? AND"
                                    + " kind='RUN' ORDER BY transition_id",
                            String.class,
                            id);
            assertEquals(
                    List.of(
                            "CREATED",
                            "RUNNING",
                            "RECOVERY_REQUIRED",
                            "CREATED",
                            "RUNNING",
                            "COMPLETED"),
                    runs);
            var attempts =
                    f.db.queryForList(
                            "SELECT status FROM agent_run_attempt WHERE run_id=? ORDER BY"
                                    + " execution_epoch",
                            String.class,
                            id);
            assertEquals(List.of("RECOVERY_REQUIRED", "COMPLETED"), attempts);
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT COUNT(DISTINCT execution_epoch) FROM agent_run_transition WHERE"
                                    + " run_id=? AND kind='STEP'",
                            Integer.class,
                            id));
            assertEquals(1, history.get("recovery_attempts"));
            assertFalse(history.toString().contains("private input"));
            assertFalse(history.toString().contains("private answer"));
            int count =
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_transition WHERE run_id=?",
                            Integer.class,
                            id);
            f.store.complete(first, "stale");
            f.store.complete(second, "duplicate");
            assertEquals(
                    count,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_transition WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    @Test
    void rollbackDoesNotLeaveAuditOrIncrementTransitionCounter() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var telemetry = mock(ExecutionTelemetry.class);
            ReflectionTestUtils.setField(f.store, "telemetry", telemetry);
            var binding = DurableStoreTest.bind(f.store);
            clearInvocations(telemetry);
            var command = DurableStoreTest.command(1, "rollback");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () -> {
                                        f.store.accept(binding, command);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_transition", Integer.class));
            verify(telemetry, never()).event(eq("task.transition"), anyString());
            String id = f.store.accept(binding, command).runId();
            f.store.accept(binding, command);
            verify(telemetry, times(1)).event("task.transition", "created");
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_transition WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    @Test
    void rolledBackRecoveryKeepsOldAttemptAndDoesNotCountDecision() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var telemetry = mock(ExecutionTelemetry.class);
            ReflectionTestUtils.setField(f.store, "telemetry", telemetry);
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "recover")).runId();
            f.store.claim(id, "worker", 10000);
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            clearInvocations(telemetry);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () -> {
                                        f.store.recoverExpired(32, 250, 2);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals("RUNNING", f.store.run(id).status());
            assertEquals(
                    "RUNNING",
                    f.db.queryForObject(
                            "SELECT status FROM agent_run_attempt WHERE run_id=?",
                            String.class,
                            id));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            id));
            verify(telemetry, never()).event(eq("worker.recovery.decision"), anyString());
            f.store.recoverExpired(32, 250, 2);
            verify(telemetry).event("worker.recovery.decision", "requeued");
        }
    }

    @Test
    void failureCancellationRetryLineageAndPaginationAreDurable() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "input")).runId();
            var run = f.store.claim(id, "worker", 10000);
            f.store.step(run, "LLM", "RUNNING");
            f.store.fail(run, "sensitive provider detail");
            var retry =
                    f.store.accept(
                            binding,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(), 2, "run.retry", "", id, null));
            assertEquals(
                    id,
                    f.store
                            .executionHistory(binding.sessionId(), retry.runId(), 0, 100)
                            .get("retry_of_run"));
            f.store.accept(
                    binding,
                    new DurableStore.Command(
                            UUID.randomUUID().toString(), 3, "interrupt", "", retry.runId(), null));
            assertEquals(
                    "CANCELLED",
                    f.store
                            .executionHistory(binding.sessionId(), retry.runId(), 0, 100)
                            .get("status"));
            var first = f.store.executionHistory(binding.sessionId(), id, 0, 1);
            assertEquals(true, first.get("has_more"));
            var next =
                    f.store.executionHistory(
                            binding.sessionId(),
                            id,
                            ((Number) first.get("next_after")).longValue(),
                            100);
            assertEquals(false, next.get("has_more"));
            assertFalse(next.toString().contains("sensitive provider detail"));
            assertEquals(
                    "FAILED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_run_attempt WHERE run_id=?",
                            String.class,
                            id));
            var other = DurableStoreTest.bind(f.store);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.store.executionHistory(other.sessionId(), id, 0, 100));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.store.executionHistory(binding.sessionId(), id, 0, 201));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.store.executionHistory(binding.sessionId(), id, -1, 100));
        }
    }
}
