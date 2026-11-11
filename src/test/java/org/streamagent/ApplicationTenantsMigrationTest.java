package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.stream.Stream;

class ApplicationTenantsMigrationTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v54PreservesLegacyTasksWorkflowsAndDelegationsWithoutClaimingTheirBusinessOwnership(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("53")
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
            String session = UUID.randomUUID().toString(),
                    run = UUID.randomUUID().toString(),
                    task = UUID.randomUUID().toString(),
                    workflow = UUID.randomUUID().toString(),
                    delegation = UUID.randomUUID().toString();
            String reference =
                    "{\"household_id\":\"FamilyA\",\"user_id\":\"Alice\",\"tenant_id\":\"claimed-by-business-data\"}";
            String identity =
                    "{\"tenant\":\"api:app\",\"user\":\"service\",\"permissions\":[\"runs:read\"],\"profile\":{\"api_client_id\":\"app\"},\"expiresAt\":9999999999999}";
            String result = "{\"answer\":\"existing validated result\"}";
            String grant =
                    "{\"id\":\""
                            + delegation
                            + "\",\"clientId\":\"app\",\"subject\":\"user:Alice\",\"resources\":[\"household:FamilyA\"]}";
            String receipt = "{\"id\":\"" + delegation + "\",\"delegation\":" + grant + "}";
            f.db.update(
                    "INSERT INTO"
                        + " agent_session(session_id,token_hash,client_stream_id,created_at,tenant_id,user_id,identity_json,identity_expires_at,execution_kind)"
                        + " VALUES(?,'session-hash','legacy-stream',1,'api:app','service',?,9999999999999,'API')",
                    session,
                    identity);
            f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,created_at,updated_at,finished_at)"
                        + " VALUES(?,?,'legacy-command','COMPLETED','legacy input',?,1,3,3)",
                    run,
                    session,
                    result);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_task(task_id,client_id,key_id,idempotency_hash,request_hash,capability_id,capability_version,session_id,run_id,definition_json,business_reference_json,result_status,result_json,deadline,created_at)"
                        + " VALUES(?,'app','key','task-idempotency','task-fingerprint','legacy-capability','1',?,?,'{}',?,'VALIDATED',?,123456789,1)",
                    task,
                    session,
                    run,
                    reference,
                    result);
            f.db.update(
                    "INSERT INTO"
                        + " agent_application_delegation(delegation_id,client_id,key_id,idempotency_hash,request_hash,definition_json,receipt_json,policy_revision,expires_at,created_at,updated_at)"
                        + " VALUES(?,'app','key','delegation-idempotency','delegation-fingerprint',?,?,1,9999999999999,1,2)",
                    delegation,
                    grant,
                    receipt);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,revision,result_node,max_parallel,max_tokens,allocated_tokens,deadline,result_json,created_at,updated_at,finished_at,delegation_id,delegation_json)"
                        + " VALUES(?,'app','key','workflow-idempotency','workflow-fingerprint','{}',?,'COMPLETED',3,'result',1,64000,64000,123456789,?,1,3,3,?,?)",
                    workflow,
                    reference,
                    result,
                    delegation,
                    grant);
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens,status,task_id,result_json,finished_at)"
                        + " VALUES(?,'result',0,'{}','{}',64000,'COMPLETED',?,?,3)",
                    workflow,
                    task,
                    result);
            var beforeSession =
                    f.db.queryForMap("SELECT * FROM agent_session WHERE session_id=?", session);
            var beforeRun = f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run);
            var beforeTask = f.db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", task);
            var beforeWorkflow =
                    f.db.queryForMap(
                            "SELECT * FROM agent_api_workflow WHERE workflow_id=?", workflow);
            var beforeNode =
                    f.db.queryForMap(
                            "SELECT * FROM agent_api_workflow_node WHERE workflow_id=?", workflow);
            var beforeDelegation =
                    f.db.queryForMap(
                            "SELECT * FROM agent_application_delegation WHERE delegation_id=?",
                            delegation);

            var upgraded = Flyway.configure().dataSource(f.db.getDataSource()).target("54").load();
            assertEquals(1, upgraded.migrate().migrationsExecuted);
            upgraded.validate();
            assertEquals(0, upgraded.migrate().migrationsExecuted);
            assertEquals(
                    beforeSession,
                    f.db.queryForMap("SELECT * FROM agent_session WHERE session_id=?", session));
            assertEquals(
                    beforeRun, f.db.queryForMap("SELECT * FROM agent_run WHERE run_id=?", run));
            assertEquals(
                    beforeTask,
                    f.db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", task));
            assertEquals(
                    beforeNode,
                    f.db.queryForMap(
                            "SELECT * FROM agent_api_workflow_node WHERE workflow_id=?", workflow));
            var afterWorkflow =
                    f.db.queryForMap(
                            "SELECT * FROM agent_api_workflow WHERE workflow_id=?", workflow);
            var afterDelegation =
                    f.db.queryForMap(
                            "SELECT * FROM agent_application_delegation WHERE delegation_id=?",
                            delegation);
            beforeWorkflow.forEach(
                    (key, value) ->
                            assertEquals(value, afterWorkflow.get(key), "workflow field " + key));
            beforeDelegation.forEach(
                    (key, value) ->
                            assertEquals(
                                    value, afterDelegation.get(key), "delegation field " + key));
            for (var row : List.of(afterWorkflow, afterDelegation)) {
                assertEquals("", row.get("business_tenant"));
                assertEquals("", row.get("business_subject"));
            }

            var governance =
                    new TenantGovernance(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            true,
                            16,
                            1000000,
                            31000000);
            var tenants =
                    new ApplicationTenants(
                            f.db, governance, new AdminAudit(f.db, ApiPlatformTest.JSON));
            assertFalse(tenants.get("app").enabled());
            assertFalse(tenants.get("app").required());
            assertEquals(0, tenants.get("app").revision());
            assertNull(tenants.sessionPrincipal(session));
            assertDoesNotThrow(
                    () ->
                            tenants.requireOwned(
                                    new ApiAccess.Principal("app", "key", Set.of()),
                                    "",
                                    "",
                                    "TASK_NOT_FOUND"));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            tenants.requireOwned(
                                                    new ApiAccess.Principal(
                                                            "app",
                                                            "key",
                                                            Set.of(),
                                                            "household:FamilyA",
                                                            "user:Alice"),
                                                    "",
                                                    "",
                                                    "TASK_NOT_FOUND"))
                            .status);
            for (String table :
                    List.of(
                            "agent_api_tenant_policy",
                            "agent_api_business_tenant",
                            "agent_api_business_subject",
                            "agent_api_session_scope",
                            "agent_api_business_usage"))
                assertEquals(
                        0,
                        f.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class),
                        "migration must not infer ownership into " + table);
        }
    }
}
