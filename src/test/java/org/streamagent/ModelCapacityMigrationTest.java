package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;

class ModelCapacityMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void upgradePreservesExistingRunsAndUsageAndDoesNotInventAnOperatorPolicy(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("54")
                            .load();
            old.clean();
            old.migrate();
            var binding = DurableStoreTest.bind(f.store);
            String id = DurableStoreTest.legacyRun(f, binding, "legacy run");
            // Seed the V54 claim directly; the current dispatcher requires later wait columns.
            long at = f.store.now();
            f.db.update(
                    "UPDATE agent_run SET"
                        + " status='RUNNING',owner_id='old-worker',execution_epoch=1,lease_until=?,started_at=?,updated_at=?"
                        + " WHERE run_id=?",
                    at + 60000,
                    at,
                    at,
                    id);
            var run = f.store.run(id);
            String call = UUID.randomUUID().toString();
            f.db.update(
                    "INSERT INTO"
                        + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,created_at)"
                        + " VALUES(?,?,?,?,?,?,?,?)",
                    call,
                    run.id(),
                    run.sessionId(),
                    run.epoch(),
                    "chat",
                    50,
                    100,
                    1);
            var beforeRun = f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run.id());
            var beforeUsage =
                    f.db.queryForMap("SELECT * FROM agent_model_usage WHERE call_id=?", call);
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("55").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertEquals(
                    beforeRun,
                    f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run.id()));
            assertEquals(
                    beforeUsage,
                    f.db.queryForMap("SELECT * FROM agent_model_usage WHERE call_id=?", call));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_capacity_lock WHERE lock_id=1",
                            Integer.class));
            for (String table :
                    List.of(
                            "agent_model_capacity_policy",
                            "agent_model_capacity_window",
                            "agent_model_permit"))
                assertEquals(
                        0, f.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
    }
}
