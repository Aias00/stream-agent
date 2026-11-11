package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;

import java.util.*;
import java.util.stream.Stream;

class ApplicationDelegationsMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v53PreservesAcceptedTasksAndAnswersWithoutInventingUserAuthority(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("52")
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
            String task = UUID.randomUUID().toString(), interaction = UUID.randomUUID().toString();
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,revision,result_node,max_parallel,max_tokens,allocated_tokens,deadline,created_at,updated_at)"
                        + " VALUES(?,'app','key','hash','hash','{}','{}','RUNNING',3,'review',1,64000,64000,123456789,1,2)",
                    task);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens,status,node_kind,interaction_id)"
                        + " VALUES(?,'review',0,'{}','{}',0,'COMPLETED','HUMAN_INPUT',?)",
                    task,
                    interaction);
            f.db.update(
                    "INSERT INTO"
                        + " agent_execution_interaction(interaction_id,workflow_id,node_id,state,revision,title,request_json,request_hash,response_schema_json,response_json,expires_at,created_at,updated_at,answered_at,answer_key_id)"
                        + " VALUES(?,?,'review','ANSWERED',2,'Review','{}','hash','{}','{}',12345678,1,2,2,'key')",
                    interaction,
                    task);
            var before =
                    f.db.queryForMap("SELECT * FROM agent_api_workflow WHERE workflow_id=?", task);
            var answer =
                    f.db.queryForMap(
                            "SELECT * FROM agent_execution_interaction WHERE interaction_id=?",
                            interaction);
            var upgraded = Flyway.configure().dataSource(f.db.getDataSource()).target("53").load();
            assertEquals(1, upgraded.migrate().migrationsExecuted);
            upgraded.validate();
            assertEquals(0, upgraded.migrate().migrationsExecuted);
            var after =
                    f.db.queryForMap("SELECT * FROM agent_api_workflow WHERE workflow_id=?", task);
            before.forEach((key, value) -> assertEquals(value, after.get(key)));
            var afterAnswer =
                    f.db.queryForMap(
                            "SELECT * FROM agent_execution_interaction WHERE interaction_id=?",
                            interaction);
            answer.forEach((key, value) -> assertEquals(value, afterAnswer.get(key)));
            assertNull(after.get("delegation_id"));
            assertNull(after.get("delegation_json"));
            assertNull(afterAnswer.get("answer_delegation_id"));
            for (String table :
                    List.of(
                            "agent_managed_connection",
                            "agent_application_delegation_policy",
                            "agent_application_delegation"))
                assertEquals(
                        0, f.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class));
        }
    }
}
