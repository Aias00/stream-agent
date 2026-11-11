package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.UUID;
import java.util.stream.Stream;

class TenantResourceMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void upgradingExistingTenantSessionsAndQueuedRunsPreservesDataAndInitializesLimits(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            // This fixture owns a fresh random database; recreate only that database at the
            // preceding version.
            Flyway.configure().dataSource(f.db.getDataSource()).cleanDisabled(false).load().clean();
            Flyway.configure().dataSource(f.db.getDataSource()).target("13").load().migrate();
            f.legacyOutput(true);
            var credentials = f.store.create("before_v14");
            String run = UUID.randomUUID().toString();
            f.db.update(
                    "UPDATE agent_session SET tenant_id='existing',user_id='alice' WHERE"
                            + " session_id=?",
                    credentials.session_id());
            f.db.update(
                    "INSERT INTO"
                        + " agent_tenant_policy(tenant_id,max_active_runs,daily_tokens,monthly_tokens,updated_at)"
                        + " VALUES('existing',9,1234,5678,42)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,created_at,updated_at)"
                        + " VALUES(?,?,?,'CREATED','preserved input','',10,10)",
                    run,
                    credentials.session_id(),
                    UUID.randomUUID().toString());
            Flyway.configure().dataSource(f.db.getDataSource()).load().migrate();
            f.legacyOutput(false);
            var policy =
                    f.db.queryForMap(
                            "SELECT * FROM agent_tenant_policy WHERE tenant_id='existing'");
            assertEquals(9, ((Number) policy.get("max_active_runs")).intValue());
            assertEquals(1234, ((Number) policy.get("daily_tokens")).longValue());
            assertEquals(5678, ((Number) policy.get("monthly_tokens")).longValue());
            assertEquals(256, ((Number) policy.get("max_connections")).intValue());
            assertEquals(4, ((Number) policy.get("max_running_runs")).intValue());
            assertEquals(0, ((Number) policy.get("last_dispatch_at")).longValue());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            credentials.session_id()));
            assertEquals("CREATED", f.store.run(run).status());
            assertEquals("preserved input", f.store.run(run).text());
            f.store.authenticate(
                    credentials.session_id(),
                    credentials.resume_token(),
                    credentials.client_stream_id());
        }
    }
}
