package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.*;
import java.util.stream.Stream;

class WorkflowNodeResultsMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v51KeepsHistoricalNodesAndDoesNotInventConditionalResultsOrSourcePaths(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("50")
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
            for (String status : List.of("WAITING", "COMPLETED", "SKIPPED")) {
                String id = UUID.randomUUID().toString();
                f.db.update(
                        "INSERT INTO"
                            + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,revision,result_node,max_parallel,max_tokens,allocated_tokens,deadline,result_json,created_at,updated_at,finished_at)"
                            + " VALUES(?,'app','key',?,?,'{}','{}','RUNNING',7,'result',1,64000,64000,9999999999999,NULL,1,2,0)",
                        id,
                        id,
                        id);
                f.db.update(
                        "INSERT INTO"
                            + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens,status)"
                            + " VALUES(?,'result',0,'{\"input\":\"old\"}','{\"frozen\":true}',64000,?)",
                        id,
                        status);
            }
            var parents =
                    f.db.queryForList("SELECT * FROM agent_api_workflow ORDER BY workflow_id");
            var nodes =
                    f.db.queryForList(
                            "SELECT * FROM agent_api_workflow_node ORDER BY workflow_id,node_id");
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("51").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            assertEquals(
                    parents,
                    f.db.queryForList("SELECT * FROM agent_api_workflow ORDER BY workflow_id"));
            for (var before : nodes) {
                var after =
                        f.db.queryForMap(
                                "SELECT * FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                        + " node_id=?",
                                before.get("workflow_id"),
                                before.get("node_id"));
                before.forEach((column, value) -> assertEquals(value, after.get(column), column));
                assertNull(after.get("result_json"));
                assertNull(after.get("skip_reason"));
                assertNull(after.get("source_path"));
                assertEquals(0, ((Number) after.get("finished_at")).longValue());
            }
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_execution_event", Integer.class));
        }
    }
}
