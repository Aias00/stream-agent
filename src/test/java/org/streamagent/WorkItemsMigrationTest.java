package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.List;
import java.util.stream.Stream;

class WorkItemsMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void upgradePreservesAcceptedWorkAndDoesNotInventOwnership(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("62")
                            .load();
            old.clean();
            old.migrate();
            var binding = DurableStoreTest.bind(f.store);
            String run = DurableStoreTest.legacyRun(f, binding, "existing task");
            var before = f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run);
            var events =
                    f.db.queryForList(
                            "SELECT event_id,server_seq FROM agent_event ORDER BY server_seq");
            var upgraded = Flyway.configure().dataSource(f.db.getDataSource()).target("63").load();
            assertEquals(1, upgraded.migrate().migrationsExecuted);
            upgraded.validate();
            assertEquals(0, upgraded.migrate().migrationsExecuted);
            assertEquals(before, f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run));
            assertEquals(
                    events,
                    f.db.queryForList(
                            "SELECT event_id,server_seq FROM agent_event ORDER BY server_seq"));
            for (String table :
                    List.of(
                            "agent_work_item",
                            "agent_work_input",
                            "agent_work_attempt",
                            "agent_work_command",
                            "agent_work_report",
                            "agent_work_attention",
                            "agent_work_history"))
                assertEquals(
                        0, f.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
    }
}
