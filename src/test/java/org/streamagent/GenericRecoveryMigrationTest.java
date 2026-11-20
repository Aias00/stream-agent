package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.LocalExecutionGuard;
import org.streamagent.infrastructure.persistence.*;

import java.util.*;

class GenericRecoveryMigrationTest {
    @Test
    void additiveMigrationPreservesExistingRunsAttemptsAndHistoricalFloorWithoutReplay() {
        var source =
                new DriverManagerDataSource(
                        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        Flyway.configure().dataSource(source).target("124").load().migrate();
        var db = new JdbcTemplate(source);
        var store =
                new DurableStore(
                        db,
                        new TransactionTemplate(new DataSourceTransactionManager(source)),
                        ApiPlatformTest.JSON);
        try {
            var binding = DurableStoreTest.bind(store);
            String historical =
                    store.accept(binding, DurableStoreTest.command(1, "historical fixture"))
                            .runId();
            var liveBinding = DurableStoreTest.bind(store);
            String live =
                    store.accept(liveBinding, DurableStoreTest.command(1, "live fixture")).runId();
            var owner = store.claim(live, "owner", 60000);
            assertNotNull(owner);
            assertTrue(store.beginExecution(owner));
            db.update("UPDATE agent_run SET created_at=1 WHERE run_id=?", historical);
            var prior =
                    db.queryForList(
                            "SELECT"
                                + " run_id,status,execution_epoch,owner_id,lease_until,recovery_mode,recovery_attempts"
                                + " FROM agent_run ORDER BY run_id");
            var attempts =
                    db.queryForList(
                            "SELECT * FROM agent_run_attempt ORDER BY run_id,execution_epoch");
            Flyway.configure().dataSource(source).load().migrate();
            assertEquals(
                    prior,
                    db.queryForList(
                            "SELECT"
                                + " run_id,status,execution_epoch,owner_id,lease_until,recovery_mode,recovery_attempts"
                                + " FROM agent_run ORDER BY run_id"));
            assertEquals(
                    attempts,
                    db.queryForList(
                            "SELECT * FROM agent_run_attempt ORDER BY run_id,execution_epoch"));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_recovery_decision", Integer.class));
            ReflectionTestUtils.setField(
                    store,
                    "localExecutionGuard",
                    new LocalExecutionGuard(db, ApiPlatformTest.JSON, "", 1));
            assertNull(store.claim(historical, "forbidden-replay", 60000));
            assertEquals("CREATED", store.run(historical).status());
            assertEquals(0, store.run(historical).epoch());
            store.fail(owner, org.streamagent.domain.model.ModelFailure.http(503));
            assertEquals(
                    "MODEL_UPSTREAM_UNAVAILABLE",
                    RunRecoveryDecisions.read(db, live, 8).getFirst().get("original_code"));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_recovery_decision WHERE run_id=?",
                            Integer.class,
                            historical));
        } finally {
            db.execute("DROP ALL OBJECTS");
        }
    }
}
