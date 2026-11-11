package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;

class AutomaticRunRecoveryTest {
    @Test
    void restartReusesTranscriptFencesOldOwnerAndStopsAtDurableLimit() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "input")).runId();
            var old = f.store.claim(id, "old", 10000);
            f.store.transcript(old, "saved transcript");
            assertEquals(0, f.store.recoverExpired(32, 250, 2));
            expire(f, id);
            assertEquals(1, f.store.recoverExpired(32, 250, 2));
            assertEquals("CREATED", f.store.run(id).status());
            assertFalse(f.store.renew(old, 10000));
            f.store.complete(old, "stale");
            assertEquals("", f.store.run(id).output());
            var next = f.store.claim(id, "new", 10000);
            assertEquals("saved transcript", next.text());
            assertTrue(next.epoch() > old.epoch());
            expire(f, id);
            f.store.recoverExpired(32, 250, 2);
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            id));
            f.store.claim(id, "third", 10000);
            expire(f, id);
            f.store.recoverExpired(32, 250, 2);
            assertEquals("RECOVERY_REQUIRED", f.store.run(id).status());
            assertEquals(0, f.store.recoverExpired(32, 250, 2));
            assertEquals(
                    2,
                    f.store.events(binding.sessionId(), 0, 100).stream()
                            .filter(e -> e.getType().equals("run.requeued"))
                            .count());
        }
    }

    @Test
    void anyToolHistoryBlocksAutomaticRestartAndPreservesUnknown() {
        for (boolean writes : new boolean[] {false, true})
            try (var f = new DurableStoreTest.Fixture("h2")) {
                var binding = DurableStoreTest.bind(f.store);
                String id = f.store.accept(binding, DurableStoreTest.command(1, "tool")).runId();
                var run = f.store.claim(id, "old", 10000);
                new ToolLedger(f.db, f.store).start(run, 1, "call", "tool", "{}", "schema", writes);
                expire(f, id);
                f.store.recoverExpired(32, 250, 2);
                assertEquals("RECOVERY_REQUIRED", f.store.run(id).status());
                assertEquals(
                        "UNKNOWN",
                        f.db.queryForObject(
                                "SELECT status FROM agent_tool_call WHERE run_id=?",
                                String.class,
                                id));
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                                Integer.class,
                                id));
            }
    }

    @Test
    void committedOutputBlocksRestartAndRemainsReplayable() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "partial")).runId();
            var run = f.store.claim(id, "old", 10000);
            assertTrue(
                    f.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("partial answer")
                                    .build()));
            expire(f, id);
            f.store.recoverExpired(32, 250, 2);
            assertEquals("RECOVERY_REQUIRED", f.store.run(id).status());
            assertTrue(
                    f.store.events(binding.sessionId(), 0, 100).stream()
                            .anyMatch(e -> e.getText().equals("partial answer")));
        }
    }

    @Test
    void competingScansRequeueOnceAndOnlyOneOwnerCanClaim() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "race")).runId();
            f.store.claim(id, "old", 10000);
            expire(f, id);
            var second =
                    new org.streamagent.infrastructure.persistence.DurableStore(
                            f.db,
                            new org.springframework.transaction.support.TransactionTemplate(
                                    new org.springframework.jdbc.datasource
                                            .DataSourceTransactionManager(f.db.getDataSource())),
                            new com.fasterxml.jackson.databind.ObjectMapper());
            var a = pool.submit(() -> f.store.recoverExpired(32, 250, 2));
            var b = pool.submit(() -> second.recoverExpired(32, 250, 2));
            assertEquals(
                    1,
                    a.get(5, java.util.concurrent.TimeUnit.SECONDS)
                            + b.get(5, java.util.concurrent.TimeUnit.SECONDS));
            var ca = pool.submit(() -> f.store.claim(id, "a", 10000));
            var cb = pool.submit(() -> second.claim(id, "b", 10000));
            assertNotEquals(
                    ca.get(5, java.util.concurrent.TimeUnit.SECONDS) == null,
                    cb.get(5, java.util.concurrent.TimeUnit.SECONDS) == null);
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    private static void expire(DurableStoreTest.Fixture f, String id) {
        f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
    }
}
