package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.sql.Connection;
import java.sql.DatabaseMetaData;
import java.util.*;
import java.util.stream.Stream;

class FeatureMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void featureForeignKeysExistWithExpectedCascadeRules(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var db = f.db.getDataSource().getConnection()) {
            foreignKey(db, "agent_account_work", "work_id", "agent_work_item", "work_id", false);
            foreignKey(
                    db, "agent_account_work", "session_id", "agent_session", "session_id", false);
            foreignKey(db, "agent_account_work_run", "run_id", "agent_run", "run_id", false);
            foreignKey(
                    db, "agent_account_work_run", "work_id", "agent_work_item", "work_id", false);
            foreignKey(
                    db,
                    "agent_application_onboarding",
                    "client_id",
                    "agent_api_client",
                    "client_id",
                    true);
            foreignKey(
                    db,
                    "agent_chat_routing_session",
                    "session_id",
                    "agent_session",
                    "session_id",
                    true);
            foreignKey(db, "agent_chat_preflight", "run_id", "agent_run", "run_id", true);
            foreignKey(
                    db, "agent_model_route_call", "call_id", "agent_model_usage", "call_id", true);
        }
    }

    private static void foreignKey(
            Connection db,
            String table,
            String column,
            String target,
            String targetColumn,
            boolean cascade)
            throws Exception {
        var metadata = db.getMetaData();
        String lookup =
                metadata.storesUpperCaseIdentifiers() ? table.toUpperCase(Locale.ROOT) : table;
        try (var keys = metadata.getImportedKeys(db.getCatalog(), db.getSchema(), lookup)) {
            while (keys.next())
                if (column.equalsIgnoreCase(keys.getString("FKCOLUMN_NAME"))
                        && target.equalsIgnoreCase(keys.getString("PKTABLE_NAME"))
                        && targetColumn.equalsIgnoreCase(keys.getString("PKCOLUMN_NAME"))) {
                    assertEquals(
                            cascade,
                            keys.getShort("DELETE_RULE") == DatabaseMetaData.importedKeyCascade,
                            table + "." + column + " cascade");
                    return;
                }
        }
        fail("Missing foreign key: " + table + "." + column + " -> " + target + "." + targetColumn);
    }

    @Test
    void replacingAppliedRepeatablesPreservesReceiptsAndBackfillsOnlyMissingAttempts()
            throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var incidents = RoutedIncidentsTest.service(f);
            String existing =
                    (String)
                            incidents
                                    .report(
                                            f.caller,
                                            RoutedIncidentsTest.report("existing-receipt"))
                                    .get("incident_id");
            String missing =
                    (String)
                            incidents
                                    .report(f.caller, RoutedIncidentsTest.report("missing-receipt"))
                                    .get("incident_id");
            String pending =
                    (String)
                            incidents
                                    .report(f.caller, RoutedIncidentsTest.report("no-decision"))
                                    .get("incident_id");
            f.base.db.update(
                    "UPDATE agent_routed_incident SET"
                        + " attempt_no=2,decision_id='source-decision',task_id='source-task',updated_at=123"
                        + " WHERE incident_id IN (?,?)",
                    existing,
                    missing);
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_incident_handler_attempt(incident_id,attempt_no,decision_id,task_id,created_at)"
                        + " VALUES(?,2,'retained-decision','retained-task',100)",
                    existing);
            var receipt =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_incident_handler_attempt WHERE incident_id=?",
                            existing);
            // Reconstruct the former repeatable history while retaining the installed tables,
            // indexes and data.
            assertEquals(
                    15,
                    f.base.db.update(
                            "UPDATE \"flyway_schema_history\" SET"
                                + " \"version\"=NULL,\"script\"=CONCAT('R__',SUBSTRING(\"script\",6))"
                                + " WHERE CAST(\"version\" AS INT) BETWEEN 83 AND 97"));
            // This regression reconstructs the pre-V98 history. Later fixture migrations must
            // neither make V83-V98 out of order nor be replayed against their installed schema.
            assertTrue(
                    f.base.db.update(
                                    "DELETE FROM \"flyway_schema_history\" WHERE"
                                            + " CAST(\"version\" AS INT) >= 98")
                            >= 1);
            var properties = new Properties();
            try (var input = getClass().getResourceAsStream("/application.properties")) {
                properties.load(input);
            }
            assertEquals(
                    "*:future,repeatable:missing",
                    properties.getProperty("spring.flyway.ignore-migration-patterns"));
            var upgrade =
                    Flyway.configure()
                            .dataSource(f.base.db.getDataSource())
                            .target("98")
                            .ignoreMigrationPatterns(
                                    properties
                                            .getProperty("spring.flyway.ignore-migration-patterns")
                                            .split(","))
                            .load();
            assertEquals(16, upgrade.migrate().migrationsExecuted);
            assertEquals("98", upgrade.info().current().getVersion().toString());
            upgrade.validate();
            assertEquals(
                    receipt,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_incident_handler_attempt WHERE incident_id=?",
                            existing));
            assertEquals(
                    "source-decision",
                    f.base.db.queryForObject(
                            "SELECT decision_id FROM agent_incident_handler_attempt WHERE"
                                    + " incident_id=?",
                            String.class,
                            missing));
            assertEquals(
                    "source-task",
                    f.base.db.queryForObject(
                            "SELECT task_id FROM agent_incident_handler_attempt WHERE"
                                    + " incident_id=?",
                            String.class,
                            missing));
            assertEquals(
                    123L,
                    f.base.db.queryForObject(
                            "SELECT created_at FROM agent_incident_handler_attempt WHERE"
                                    + " incident_id=?",
                            Long.class,
                            missing));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_incident_handler_attempt WHERE"
                                    + " incident_id=?",
                            Integer.class,
                            pending));
            assertEquals(0, upgrade.migrate().migrationsExecuted);
        }
    }
}
