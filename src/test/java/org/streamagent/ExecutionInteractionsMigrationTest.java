package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.*;
import java.util.stream.Stream;

class ExecutionInteractionsMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v52PreservesOldDeadlinesAndDoesNotInventWaitingOrAnswers(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("51")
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
                        + " VALUES('key','app','hash','[]',9999999999999,1)");
            String id = UUID.randomUUID().toString();
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,revision,result_node,max_parallel,max_tokens,allocated_tokens,deadline,created_at,updated_at)"
                        + " VALUES(?,'app','key','hash','hash','{}','{}','RUNNING',3,'result',1,64000,64000,123456789,1,2)",
                    id);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens,status)"
                        + " VALUES(?,'result',0,'{}','{}',64000,'WAITING')",
                    id);
            var before =
                    f.db.queryForMap("SELECT * FROM agent_api_workflow WHERE workflow_id=?", id);
            var beforeNode =
                    f.db.queryForMap(
                            "SELECT * FROM agent_api_workflow_node WHERE workflow_id=?", id);
            var upgraded = Flyway.configure().dataSource(f.db.getDataSource()).target("52").load();
            assertEquals(1, upgraded.migrate().migrationsExecuted);
            upgraded.validate();
            assertEquals(0, upgraded.migrate().migrationsExecuted);
            var after =
                    f.db.queryForMap("SELECT * FROM agent_api_workflow WHERE workflow_id=?", id);
            var afterNode =
                    f.db.queryForMap(
                            "SELECT * FROM agent_api_workflow_node WHERE workflow_id=?", id);
            before.forEach((key, value) -> assertEquals(value, after.get(key)));
            beforeNode.forEach((key, value) -> assertEquals(value, afterNode.get(key)));
            assertEquals(0, ((Number) after.get("execution_deadline")).longValue());
            assertEquals(0, ((Number) after.get("waiting_since")).longValue());
            assertNull(afterNode.get("interaction_id"));
            assertNull(afterNode.get("interaction_expires_at"));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_interaction", Integer.class));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_interaction_command",
                            Integer.class));
        }
    }
}
