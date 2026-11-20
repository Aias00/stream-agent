package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.LocalExecutionGuard;
import org.streamagent.domain.access.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class GenericContextMigrationTest {
    @Test
    void
            additiveV126PreservesHistoricalBodiesBindingsAndRunsWithoutBackfillReplayOrChecksumEdits() {
        var source =
                new DriverManagerDataSource(
                        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        Flyway.configure().dataSource(source).target("125").load().migrate();
        var db = new JdbcTemplate(source);
        var tx = new TransactionTemplate(new DataSourceTransactionManager(source));
        var store = new DurableStore(db, tx, ApiPlatformTest.JSON);
        try {
            var binding = DurableStoreTest.bind(store);
            var id =
                    store.accept(binding, DurableStoreTest.command(1, "historical fixture"))
                            .runId();
            var run = store.claim(id, "fixture", 60000);
            store.complete(run, "historical result");
            db.update("UPDATE agent_run SET created_at=1 WHERE run_id=?", id);
            db.update(
                    "INSERT INTO"
                        + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                        + " VALUES('fixture','Fixture','test',TRUE,1,'[]','[]',16,4,1000,1000000,120,1,1)");
            String resource = UUID.randomUUID().toString();
            db.update(
                    "INSERT INTO"
                        + " agent_api_context_resource(resource_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,revision,sha256,resource_name,media_type,body,character_count,byte_count,created_key_id,created_at,idempotency_hash,request_hash)"
                        + " VALUES(?,'fixture','','',?,?,1,?,'fixture.txt','text/plain','body',4,4,?,1,?,?)",
                    resource,
                    ApiAccess.hash(""),
                    ApiAccess.hash(""),
                    ApiAccess.hash("body"),
                    UUID.randomUUID().toString(),
                    ApiAccess.hash("legacy"),
                    ApiAccess.hash("request"));
            var before = db.queryForList("SELECT * FROM agent_api_context_resource");
            var runs = db.queryForList("SELECT * FROM agent_run");
            var attempts = db.queryForList("SELECT * FROM agent_run_attempt");
            var checksums =
                    db.queryForList(
                            "SELECT \"version\",\"checksum\" FROM \"flyway_schema_history\" WHERE"
                                    + " \"version\" IS NOT NULL ORDER BY \"installed_rank\"");
            var upgrade = Flyway.configure().dataSource(source).load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertEquals(before, db.queryForList("SELECT * FROM agent_api_context_resource"));
            assertEquals(runs, db.queryForList("SELECT * FROM agent_run"));
            assertEquals(attempts, db.queryForList("SELECT * FROM agent_run_attempt"));
            assertEquals(
                    checksums,
                    db.queryForList(
                            "SELECT \"version\",\"checksum\" FROM \"flyway_schema_history\" WHERE"
                                    + " \"version\"<>'126' ORDER BY \"installed_rank\""));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_reference", Integer.class));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_context_retirement", Integer.class));
            ReflectionTestUtils.setField(
                    store,
                    "localExecutionGuard",
                    new LocalExecutionGuard(db, ApiPlatformTest.JSON, "", 1));
            assertNull(store.claim(id, "no-replay", 60000));
            var cleanup = new ContextResourceRetention(db, tx, store, 1000, 1000, false, 32, 1000);
            ReflectionTestUtils.setField(cleanup, "localExecution", true);
            assertFalse(cleanup.enabled());
            assertEquals(0, cleanup.cleanup().scanned());
            assertEquals(before, db.queryForList("SELECT * FROM agent_api_context_resource"));
        } finally {
            db.execute("DROP ALL OBJECTS");
        }
    }
}
