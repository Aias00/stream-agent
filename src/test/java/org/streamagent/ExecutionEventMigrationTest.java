package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataIntegrityViolationException;

import java.util.*;
import java.util.stream.Stream;

/** Upgrade historical SQL, never run today's event writer against the pre-V49 schema. */
class ExecutionEventMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v49PreservesExistingParentsAndNodesWithoutFabricatingHistoryOrExpiry(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("48")
                            .load();
            old.clean();
            old.migrate();
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                        + " VALUES('app','App','test',TRUE,1,'[]','[]',16,4,100,10000,120,1,1)");
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_key(key_id,client_id,secret_hash,scopes_json,expires_at,created_at)"
                        + " VALUES('key','app','test-hash','[]',9999999999999,1)");
            String active = UUID.randomUUID().toString(),
                    terminal = UUID.randomUUID().toString(),
                    legacy = UUID.randomUUID().toString();
            for (String id : List.of(active, terminal, legacy)) {
                boolean complete = id.equals(terminal), published = !id.equals(legacy);
                f.db.update(
                        "INSERT INTO"
                            + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,revision,result_node,max_parallel,max_tokens,allocated_tokens,deadline,result_json,created_at,updated_at,finished_at,execution_mode,execution_definition_json,execution_input_json,runtime_state_json)"
                            + " VALUES(?,'app','key',?,?,'{\"nodes\":[]}','{\"reference\":\"original\"}',?,7,'result',1,64000,64000,9999999999999,?,1,2,?,'SINGLE_AGENT',?,'{\"text\":\"original"
                            + " input\"}',NULL)",
                        id,
                        "idem-" + id,
                        "request-" + id,
                        complete ? "COMPLETED" : "QUEUED",
                        complete ? "{\"answer\":\"original result\"}" : null,
                        complete ? 2 : 0,
                        published ? "{\"frozen\":\"original definition\"}" : null);
                if (!published)
                    f.db.update(
                            "UPDATE agent_api_workflow SET execution_mode='WORKFLOW' WHERE"
                                    + " workflow_id=?",
                            id);
                f.db.update(
                        "INSERT INTO"
                            + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens,status,node_kind,round_no)"
                            + " VALUES(?,'result',0,'{\"input\":\"original node"
                            + " input\"}','{\"frozen\":\"original leaf\"}',64000,?,'TASK',0)",
                        id,
                        complete ? "COMPLETED" : "WAITING");
            }
            var beforeParents =
                    f.db.queryForList("SELECT * FROM agent_api_workflow ORDER BY workflow_id");
            var beforeNodes =
                    f.db.queryForList(
                            "SELECT * FROM agent_api_workflow_node ORDER BY workflow_id,node_id");

            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("49").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            for (var previous : beforeParents) {
                var current =
                        f.db.queryForMap(
                                "SELECT * FROM agent_api_workflow WHERE workflow_id=?",
                                previous.get("workflow_id"));
                previous.forEach(
                        (column, value) ->
                                assertEquals(
                                        value,
                                        current.get(column),
                                        "historical parent column " + column));
                assertEquals(0, ((Number) current.get("event_seq")).longValue());
                assertEquals(0, ((Number) current.get("event_floor")).longValue());
                assertEquals(0, ((Number) current.get("events_pruned")).intValue());
                assertNull(current.get("events_expires_at"));
                assertNull(current.get("event_projection_json"));
            }
            assertEquals(
                    beforeNodes,
                    f.db.queryForList(
                            "SELECT * FROM agent_api_workflow_node ORDER BY workflow_id,node_id"));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_event", Integer.class));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_event_consumer", Integer.class));

            // These IDs are parent IDs, never leaf task IDs: both foreign keys must target the
            // parent table.
            f.db.update(
                    "INSERT INTO"
                        + " agent_execution_event(task_id,event_seq,event_type,data_json,created_at)"
                        + " VALUES(?,1,'task.snapshot','{}',3)",
                    active);
            f.db.update(
                    "INSERT INTO"
                        + " agent_execution_event_consumer(task_id,consumer_id,preview,last_ack_seq,delivered_seq,created_at,updated_at)"
                        + " VALUES(?,'reader',FALSE,0,1,3,3)",
                    active);
            assertThrows(
                    DataIntegrityViolationException.class,
                    () ->
                            f.db.update(
                                    "INSERT INTO"
                                        + " agent_execution_event(task_id,event_seq,event_type,data_json,created_at)"
                                        + " VALUES(?,1,'task.snapshot','{}',3)",
                                    active));
            assertThrows(
                    DataIntegrityViolationException.class,
                    () ->
                            f.db.update(
                                    "INSERT INTO"
                                        + " agent_execution_event(task_id,event_seq,event_type,data_json,created_at)"
                                        + " VALUES(?,1,'task.snapshot','{}',3)",
                                    UUID.randomUUID().toString()));
            assertThrows(
                    DataIntegrityViolationException.class,
                    () ->
                            f.db.update(
                                    "INSERT INTO"
                                        + " agent_execution_event_consumer(task_id,consumer_id,preview,created_at,updated_at)"
                                        + " VALUES(?,'orphan',FALSE,3,3)",
                                    UUID.randomUUID().toString()));
            // MySQL reports CHECK failures as HY000/3819, outside Spring's integrity translation.
            try (var connection = f.db.getDataSource().getConnection();
                    var update =
                            connection.prepareStatement(
                                    "UPDATE agent_execution_event_consumer SET last_ack_seq=2 WHERE"
                                            + " task_id=? AND consumer_id='reader'")) {
                update.setString(1, active);
                var violation = assertThrows(java.sql.SQLException.class, update::executeUpdate);
                assertEquals(backend.equals("h2") ? 23513 : 3819, violation.getErrorCode());
            } catch (java.sql.SQLException failure) {
                throw new AssertionError(failure);
            }
            assertEquals(
                    0,
                    f.db.queryForObject(
                                    "SELECT last_ack_seq FROM agent_execution_event_consumer WHERE"
                                            + " task_id=? AND consumer_id='reader'",
                                    Long.class,
                                    active)
                            .longValue());
        }
    }
}
