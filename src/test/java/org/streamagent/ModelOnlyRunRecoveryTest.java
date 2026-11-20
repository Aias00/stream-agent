package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.stream.Stream;

class ModelOnlyRunRecoveryTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void explicitlyProvenModelAttemptCanRestartWithoutLosingEarlierUsage(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            String id = f.store.accept(binding, DurableStoreTest.command(1, "input")).runId();
            var old = f.store.claim(id, "old", 10000);
            assertTrue(f.store.beginExecution(old));
            assertTrue(f.store.allowModelOnlyReplay(old));
            usage(f, old);
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            assertEquals(1, f.store.recoverExpired(32, 250, 2));
            assertEquals("CREATED", f.store.run(id).status());
            var next = f.store.claim(id, "new", 10000);
            assertTrue(next.epoch() > old.epoch());
            f.store.complete(old, "stale");
            assertEquals("", f.store.run(id).output());
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            id));
            assertFalse(f.store.allowModelOnlyReplay(old));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void toolOutputAndLimitGatesStillRejectModelOnlyRetry(String backend) {
        for (String gate : List.of("read_tool", "write_tool", "output", "limit", "unproven"))
            try (var f = new DurableStoreTest.Fixture(backend)) {
                var binding = DurableStoreTest.bind(f.store);
                String id = f.store.accept(binding, DurableStoreTest.command(1, "input")).runId();
                var run = f.store.claim(id, "old", 10000);
                assertTrue(f.store.beginExecution(run));
                if (!gate.equals("unproven")) assertTrue(f.store.allowModelOnlyReplay(run));
                usage(f, run);
                if (gate.endsWith("tool"))
                    new ToolLedger(f.db, f.store)
                            .start(
                                    run,
                                    1,
                                    "call",
                                    "resource",
                                    "{}",
                                    "schema",
                                    gate.equals("write_tool"));
                if (gate.equals("output"))
                    assertTrue(
                            f.store.output(
                                    run,
                                    ServerEvent.newBuilder()
                                            .setType("text.delta")
                                            .setText("visible")
                                            .build()));
                f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
                f.store.recoverExpired(32, 250, gate.equals("limit") ? 0 : 2);
                assertEquals("RECOVERY_REQUIRED", f.store.run(id).status(), gate);
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                                Integer.class,
                                id));
            }
    }

    void usage(
            DurableStoreTest.Fixture f,
            org.streamagent.infrastructure.persistence.DurableStore.Run run) {
        f.db.update(
                "INSERT INTO"
                    + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at)"
                    + " VALUES(?,?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),
                run.id(),
                run.sessionId(),
                run.epoch(),
                "PROXY_CHAT",
                0,
                0,
                f.store.now());
    }
}
