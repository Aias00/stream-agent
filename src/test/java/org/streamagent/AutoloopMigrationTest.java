package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.ApiAccess;

import java.util.UUID;

class AutoloopMigrationTest {
    @Test
    void upgradesExistingInputsWithoutReplayingWorkOrResettingRouteDepth() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("66")
                            .load();
            old.clean();
            old.migrate();
            long now = f.store.now();
            String work = UUID.randomUUID().toString(),
                    input = UUID.randomUUID().toString(),
                    hash = ApiAccess.hash("legacy");
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                        + " VALUES('legacy','Legacy','test',TRUE,1,'[]','[]',16,4,1000,1000000,120,?,?)",
                    now,
                    now);
            f.db.update(
                    "INSERT INTO"
                        + " agent_work_item(work_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,goal,created_at,deadline,idempotency_hash,request_hash)"
                        + " VALUES(?,'legacy','','',?,?,'Existing goal',?,?,?,?)",
                    work,
                    hash,
                    hash,
                    now,
                    now + 60000,
                    hash,
                    hash);
            f.db.update(
                    "INSERT INTO"
                        + " agent_work_input(input_id,origin_work_id,work_id,event_hash,request_hash,body,route_count,created_at)"
                        + " VALUES(?,?,?,?,?,'Accepted input',3,?)",
                    input,
                    work,
                    work,
                    hash,
                    hash,
                    now);
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("67").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            var row = f.db.queryForMap("SELECT * FROM agent_work_input WHERE input_id=?", input);
            assertEquals("Accepted input", row.get("body"));
            assertEquals(input, row.get("lineage_root"));
            assertNull(row.get("parent_input_id"));
            assertEquals(3, ((Number) row.get("lineage_depth")).intValue());
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_work_wakeup", Integer.class));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_result_original", Integer.class));
        }
    }
}
