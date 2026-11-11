package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.output.RedisOutputCache;
import org.streamagent.infrastructure.recovery.RecoveryState;

import java.util.UUID;
import java.util.stream.Stream;

class RecoveryGateTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void restoredSnapshotKeepsUncertainSandboxCapacityAfterQuarantiningBusinessExecution(
            String backend) throws Exception {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "sandbox recovery"))
                                    .runId(),
                            "worker",
                            300000);
            var ledger = new org.streamagent.infrastructure.persistence.ToolLedger(f.db, f.store);
            var retained = new java.util.LinkedHashMap<String, String>();
            int ordinal = 0;
            for (String state :
                    java.util.List.of(
                            "STARTING", "RUNNING", "CLEANUP_PENDING", "CLEANED", "NO_SANDBOX")) {
                String call =
                        ledger.start(
                                        run,
                                        ++ordinal,
                                        "call-" + ordinal,
                                        state.equals("NO_SANDBOX")
                                                ? "read_fixture"
                                                : "sandbox_execute",
                                        "{\"code\":\"" + state + "\"}",
                                        "schema",
                                        !state.equals("NO_SANDBOX"))
                                .id();
                String token = UUID.randomUUID().toString();
                f.db.update(
                        "INSERT INTO"
                            + " agent_tool_permit(call_id,permit_token,run_id,execution_epoch,tenant_key,tool_key,lease_until)"
                            + " VALUES(?,?,?,?,?,?,?)",
                        call,
                        token,
                        run.id(),
                        run.epoch(),
                        "t".repeat(64),
                        "k".repeat(64),
                        1);
                if (!state.equals("NO_SANDBOX")) {
                    String execution = UUID.randomUUID().toString();
                    f.db.update(
                            "INSERT INTO"
                                + " agent_sandbox_execution(execution_id,call_id,run_id,session_id,execution_epoch,owner_id,backend_id,container_name,status,deadline_at,created_at,updated_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            execution,
                            call,
                            run.id(),
                            run.sessionId(),
                            run.epoch(),
                            run.owner(),
                            "stable-daemon",
                            "stream-agent-" + execution.replace("-", ""),
                            state,
                            1,
                            1,
                            1);
                    if (!state.equals("CLEANED")) retained.put(call, token);
                }
            }
            var before =
                    f.db.queryForList(
                            "SELECT * FROM agent_sandbox_execution ORDER BY execution_id");
            try (var connection = f.db.getDataSource().getConnection()) {
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                        Class.forName("org.streamagent.infrastructure.recovery.MysqlSnapshot"),
                        "quarantine",
                        connection,
                        UUID.randomUUID().toString(),
                        UUID.randomUUID().toString());
            }
            assertEquals("RECOVERY_REQUIRED", f.store.run(run.id()).status());
            assertTrue(f.store.run(run.id()).epoch() > run.epoch());
            assertEquals(
                    5,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call WHERE status='UNKNOWN' AND"
                                    + " error_code='database_restored'",
                            Integer.class));
            assertEquals(
                    before,
                    f.db.queryForList(
                            "SELECT * FROM agent_sandbox_execution ORDER BY execution_id"),
                    "recovery must not infer physical cleanup or replay sandbox code");
            assertEquals(
                    3,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_tool_permit", Integer.class));
            for (var permit : retained.entrySet()) {
                assertEquals(
                        permit.getValue(),
                        f.db.queryForObject(
                                "SELECT permit_token FROM agent_tool_permit WHERE call_id=?",
                                String.class,
                                permit.getKey()));
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT release_requested FROM agent_tool_permit WHERE call_id=?",
                                Integer.class,
                                permit.getKey()));
            }
            new org.streamagent.infrastructure.observability.TaskMetrics(f.db, meters).collect();
            assertEquals(
                    3,
                    meters.get("agent.tools.permits").gauge().value(),
                    "expired physical attempts must remain charged");
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT quarantined FROM agent_recovery_state", Integer.class));
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void freshSchemaIsReadyAndRestoredIdentityAlwaysGetsANewCacheNamespace(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            assertDoesNotThrow(() -> RecoveryState.requireReady(f.db.getDataSource()));
            assertEquals(
                    "test:session:s",
                    new RedisOutputCache(null, false, "test", 10, 60, f.db.getDataSource())
                            .key("s"));
            String id = UUID.randomUUID().toString();
            f.db.update(
                    "UPDATE agent_recovery_state SET"
                        + " quarantined=1,backup_id=?,recovery_id=?,restored_at=1 WHERE state_id=1",
                    UUID.randomUUID().toString(),
                    id);
            assertThrows(
                    IllegalStateException.class,
                    () -> RecoveryState.requireReady(f.db.getDataSource()));
            assertThrows(
                    IllegalStateException.class,
                    () -> new RedisOutputCache(null, true, "test", 10, 60, f.db.getDataSource()));
            // Simulate a later separately approved activation; the restore ID must remain part of
            // cache keys.
            f.db.update("UPDATE agent_recovery_state SET quarantined=0 WHERE state_id=1");
            assertEquals(
                    "test:restore:" + id + ":session:s",
                    new RedisOutputCache(null, false, "test", 10, 60, f.db.getDataSource())
                            .key("s"));
            String next = UUID.randomUUID().toString();
            f.db.update("UPDATE agent_recovery_state SET recovery_id=? WHERE state_id=1", next);
            assertEquals(
                    "test:restore:" + next + ":session:s",
                    new RedisOutputCache(null, false, "test", 10, 60, f.db.getDataSource())
                            .key("s"));
            f.db.update("UPDATE agent_recovery_state SET backup_id=NULL WHERE state_id=1");
            assertThrows(
                    IllegalStateException.class,
                    () -> RecoveryState.requireReady(f.db.getDataSource()));
            f.db.update("DELETE FROM agent_recovery_state");
            assertThrows(
                    IllegalStateException.class,
                    () -> RecoveryState.requireReady(f.db.getDataSource()));
        }
    }

    public static class V999__must_not_run
            extends org.flywaydb.core.api.migration.BaseJavaMigration {
        @Override
        public void migrate(org.flywaydb.core.api.migration.Context context) throws Exception {
            try (var sql = context.getConnection().createStatement()) {
                sql.execute("CREATE TABLE forbidden_restore_migration(id INT PRIMARY KEY)");
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void quarantineBlocksFutureMigrationsBeforeAnyDdlRuns(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            f.db.update(
                    "UPDATE agent_recovery_state SET"
                            + " quarantined=1,backup_id=?,recovery_id=?,restored_at=1",
                    UUID.randomUUID().toString(),
                    UUID.randomUUID().toString());
            String version =
                    org.flywaydb.core.Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .load()
                            .info()
                            .current()
                            .getVersion()
                            .getVersion();
            var flyway =
                    org.flywaydb.core.Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .javaMigrations(new V999__must_not_run())
                            .load();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            org.springframework.test.util.ReflectionTestUtils
                                    .<org.springframework.boot.autoconfigure.flyway
                                                    .FlywayMigrationStrategy>
                                            invokeMethod(
                                                    new org.streamagent.bootstrap
                                                            .ApplicationConfiguration(),
                                                    "recoveryMigrationStrategy")
                                    .migrate(flyway));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM information_schema.tables WHERE"
                                    + " LOWER(table_name)='forbidden_restore_migration'",
                            Integer.class));
            assertEquals(version, flyway.info().current().getVersion().getVersion());
        }
    }

    @org.junit.jupiter.api.Test
    void reservedEmptyRestoreDatabaseCannotBeMistakenForAFreshDeployment() {
        var source =
                new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        "jdbc:h2:mem:agent_restore_orphan_"
                                + UUID.randomUUID()
                                + ";DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        assertThrows(
                IllegalStateException.class, () -> RecoveryState.requireMigrationAllowed(source));
        assertEquals(
                0,
                new org.springframework.jdbc.core.JdbcTemplate(source)
                        .queryForObject(
                                "SELECT COUNT(*) FROM information_schema.tables WHERE"
                                        + " table_schema='PUBLIC'",
                                Integer.class));
    }
}
