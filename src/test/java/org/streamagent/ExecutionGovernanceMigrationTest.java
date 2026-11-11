package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.stream.Stream;

class ExecutionGovernanceMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v50PreservesExistingPublicationsAndGrantsAndAddsOnlyEmptyGovernanceTables(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("49")
                            .load();
            old.clean();
            old.migrate();
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                        + " VALUES('app','App','test',TRUE,1,'[]','[]',16,4,100,10000,120,1,1)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_execution_definition(definition_id,version,mode,definition_json,definition_hash,enabled,created_at)"
                        + " VALUES('legacy','1','SINGLE_AGENT','{\"original\":true}',?,TRUE,1)",
                    "a".repeat(64));
            f.db.update(
                    "INSERT INTO agent_execution_grant_revision(client_id,revision,updated_at)"
                            + " VALUES('app',7,1)");
            f.db.update(
                    "INSERT INTO agent_execution_grant(client_id,definition_id,definition_version)"
                            + " VALUES('app','legacy','1')");
            var definitions = f.db.queryForList("SELECT * FROM agent_execution_definition");
            var grants = f.db.queryForList("SELECT * FROM agent_execution_grant");
            var revisions = f.db.queryForList("SELECT * FROM agent_execution_grant_revision");
            var migration = Flyway.configure().dataSource(f.db.getDataSource()).target("50").load();
            assertEquals(1, migration.migrate().migrationsExecuted);
            migration.validate();
            assertEquals(0, migration.migrate().migrationsExecuted);
            assertEquals(
                    definitions, f.db.queryForList("SELECT * FROM agent_execution_definition"));
            assertEquals(grants, f.db.queryForList("SELECT * FROM agent_execution_grant"));
            assertEquals(
                    revisions, f.db.queryForList("SELECT * FROM agent_execution_grant_revision"));
            for (String table :
                    new String[] {
                        "agent_execution_definition_draft",
                        "agent_execution_binding",
                        "agent_execution_binding_history"
                    })
                assertEquals(
                        0, f.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
            f.db.update(
                    "INSERT INTO"
                        + " agent_execution_binding(client_id,binding_name,revision,definition_id,definition_version,enabled,created_at,updated_at)"
                        + " VALUES('app','stable',1,'legacy','1',TRUE,2,2)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_execution_binding_history(client_id,binding_name,revision,definition_id,definition_version,enabled,created_at)"
                        + " VALUES('app','stable',1,'legacy','1',TRUE,2)");
            assertThrows(
                    DataIntegrityViolationException.class,
                    () ->
                            f.db.update(
                                    "INSERT INTO"
                                        + " agent_execution_binding(client_id,binding_name,revision,definition_id,definition_version,enabled,created_at,updated_at)"
                                        + " VALUES('app','missing',1,'legacy','missing',TRUE,2,2)"));
            assertThrows(
                    DataIntegrityViolationException.class,
                    () ->
                            f.db.update(
                                    "INSERT INTO"
                                        + " agent_execution_binding_history(client_id,binding_name,revision,definition_id,definition_version,enabled,created_at)"
                                        + " VALUES('app','unknown',1,'legacy','1',TRUE,2)"));
        }
    }
}
