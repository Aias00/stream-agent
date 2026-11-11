package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.execution.WorkerNotifications;

import java.util.*;
import java.util.concurrent.*;

/**
 * Internal workflow admission uses the same real SQL task/session/run transactions as public tasks.
 */
class WorkflowChildAdmissionTest {
    private static final String PARENT = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";
    private static final String NODE = "draft";

    @Test
    void bothPublishedProtocolsKeepTheirSnapshotIdentityAndAbsoluteParentDeadline()
            throws Exception {
        for (String capability : List.of("generate.text", "read.service"))
            try (var f = new Fixture()) {
                String workflow = f.workflow(capability, 1, 5000);
                long deadline = f.deadline(workflow);
                var child = f.dispatch(workflow);
                String task = (String) child.get("id");
                var row = f.task(task);
                int protocol = capability.equals("generate.text") ? 1 : 2;
                assertEquals(protocol, ((Number) row.get("protocol_version")).intValue());
                assertEquals(deadline, ((Number) row.get("deadline")).longValue());
                assertEquals(f.caller.keyId(), row.get("key_id"));
                assertEquals("service-client", row.get("client_id"));
                assertEquals(f.node(workflow).get("definition_json"), row.get("definition_json"));
                assertEquals(task, f.node(workflow).get("task_id"));
                assertEquals("DISPATCHED", f.node(workflow).get("status"));
                assertEquals(
                        deadline,
                        f.base.db.queryForObject(
                                "SELECT identity_expires_at FROM agent_session WHERE session_id=?",
                                Long.class,
                                row.get("session_id")));
                assertEquals(PARENT, f.base.store.traceParent((String) row.get("run_id")));
                assertEquals("QUEUED", child.get("status"));
                assertEquals(1, f.count());
            }
    }

    @Test
    void revokedAndExpiredAdmissionKeyDoesNotRevokeTheAcceptedPlan() throws Exception {
        try (var f = new Fixture()) {
            String workflow = f.workflow("generate.text", 1, 60000);
            f.key("service-client");
            f.access.revoke("service-client", f.caller.keyId(), "test");
            f.base.db.update(
                    "UPDATE agent_api_key SET expires_at=1 WHERE key_id=?", f.caller.keyId());
            String child = (String) f.dispatch(workflow).get("id");
            assertEquals(f.caller.keyId(), f.task(child).get("key_id"));
            assertEquals(1, f.count());
            assertEquals(
                    401,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.tasks.submit(f.caller, "external", f.request()))
                            .status,
                    "public submissions still require a currently valid key");
        }
    }

    @Test
    void currentApplicationPermissionAndPreciseCapabilityGrantStillGateNewChildren()
            throws Exception {
        for (String change : List.of("disabled", "scope", "grant", "publication"))
            try (var f = new Fixture()) {
                String workflow = f.workflow("generate.text", 1, 60000);
                var client = f.access.client("service-client");
                if (change.equals("publication"))
                    f.access.enableCapability("generate.text", "1", false, "test");
                else
                    f.saveClient(
                            !change.equals("disabled"),
                            change.equals("grant") ? Set.of("read.service@1") : client.grants(),
                            change.equals("scope") ? Set.of("tasks:read") : client.scopes(),
                            16,
                            120);
                var failure = assertThrows(ApiProblem.class, () -> f.dispatch(workflow));
                assertEquals(
                        change.equals("disabled") ? 401 : change.equals("publication") ? 404 : 403,
                        failure.status,
                        change);
                f.assertUnchanged(workflow);
            }
    }

    @Test
    void terminalParentNonWaitingNodeAndDeadlineCannotCreateNewTasks() throws Exception {
        for (String change : List.of("terminal", "queued", "node", "expired"))
            try (var f = new Fixture()) {
                String workflow = f.workflow("generate.text", 1, 60000);
                switch (change) {
                    case "terminal" ->
                            f.base.db.update(
                                    "UPDATE agent_api_workflow SET status='CANCELLED' WHERE"
                                            + " workflow_id=?",
                                    workflow);
                    case "queued" ->
                            f.base.db.update(
                                    "UPDATE agent_api_workflow SET status='QUEUED' WHERE"
                                            + " workflow_id=?",
                                    workflow);
                    case "node" ->
                            f.base.db.update(
                                    "UPDATE agent_api_workflow_node SET status='COMPLETED' WHERE"
                                            + " workflow_id=?",
                                    workflow);
                    case "expired" ->
                            f.base.db.update(
                                    "UPDATE agent_api_workflow SET deadline=1 WHERE workflow_id=?",
                                    workflow);
                }
                assertEquals(
                        409, assertThrows(ApiProblem.class, () -> f.dispatch(workflow)).status);
                assertEquals(0, f.count());
                assertNull(f.node(workflow).get("task_id"));
            }
    }

    @Test
    void replayReturnsTheOriginalChildAfterTerminationWithoutRevalidatingAnOldGrant()
            throws Exception {
        try (var f = new Fixture()) {
            String workflow = f.workflow("generate.text", 1, 60000);
            String task = (String) f.dispatch(workflow).get("id");
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='CANCELLED',deadline=1 WHERE"
                            + " workflow_id=?",
                    workflow);
            f.access.enableCapability("generate.text", "1", false, "test");
            f.access.revoke("service-client", f.caller.keyId(), "test");
            f.saveClient(true, Set.of("read.service@1"), ApiAccess.SCOPES, 16, 120);
            assertEquals(task, f.dispatch(workflow).get("id"));
            var changed = ApiPlatformTest.JSON.createObjectNode().put("text", "different");
            assertEquals(
                    409,
                    assertThrows(ApiProblem.class, () -> f.dispatch(workflow, changed)).status);
            assertEquals(1, f.count());
        }
    }

    @Test
    void invalidResolvedInputFailsBeforeAnyChildOrSessionIsCreated() throws Exception {
        try (var f = new Fixture()) {
            String workflow = f.workflow("generate.text", 1, 60000);
            var wrong = ApiPlatformTest.JSON.createObjectNode().put("unexpected", true);
            var oversized = ApiPlatformTest.JSON.createObjectNode().put("text", "x".repeat(4000));
            var deep = ApiPlatformTest.JSON.createObjectNode();
            var cursor = deep;
            for (int i = 0; i < 30; i++) cursor = cursor.putObject("nested");
            assertEquals(
                    422, assertThrows(ApiProblem.class, () -> f.dispatch(workflow, wrong)).status);
            assertEquals(
                    413,
                    assertThrows(ApiProblem.class, () -> f.dispatch(workflow, oversized)).status);
            assertEquals(
                    422, assertThrows(ApiProblem.class, () -> f.dispatch(workflow, deep)).status);
            f.assertUnchanged(workflow);
        }
    }

    @Test
    void concurrentCoordinatorsCannotCreateMoreThanOneChild() throws Exception {
        try (var f = new Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String workflow = f.workflow("read.service", 1, 60000);
            var futures = new ArrayList<Future<String>>();
            for (int i = 0; i < 8; i++)
                futures.add(executor.submit(() -> (String) f.dispatch(workflow).get("id")));
            var ids = new HashSet<String>();
            for (var future : futures) ids.add(future.get(10, TimeUnit.SECONDS));
            assertEquals(1, ids.size());
            assertEquals(1, f.count());
            assertEquals(ids.iterator().next(), f.node(workflow).get("task_id"));
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
        }
    }

    @Test
    void enclosingRollbackRemovesBothChildAndMappingAndDoesNotNotifyWorkers() throws Exception {
        try (var f = new Fixture()) {
            String workflow = f.workflow("generate.text", 1, 60000);
            var notifications = mock(WorkerNotifications.class);
            ReflectionTestUtils.setField(f.base.store, "workerNotifications", notifications);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            tx.execute(
                                    status -> {
                                        f.dispatch(workflow);
                                        assertNotNull(f.node(workflow).get("task_id"));
                                        throw new IllegalStateException("rollback");
                                    }));
            f.assertUnchanged(workflow);
            verify(notifications, never()).committed();
            assertNotNull(f.dispatch(workflow).get("id"));
            verify(notifications).committed();
        }
    }

    @Test
    void failureAfterChildCreationRollsBackInsteadOfLeavingAnUnmappedTask() throws Exception {
        try (var f = new Fixture()) {
            String workflow = f.workflow("generate.text", 1, 60000);
            JdbcTemplate broken = spy(f.base.db);
            doReturn(0)
                    .when(broken)
                    .update(
                            eq(
                                    "UPDATE agent_api_workflow_node SET"
                                        + " task_id=?,status='DISPATCHED' WHERE workflow_id=? AND"
                                        + " node_id=? AND status='WAITING' AND task_id IS NULL"),
                            any(),
                            eq(workflow),
                            eq(NODE));
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var tasks =
                    new ApiTasks(f.access, broken, ApiPlatformTest.JSON, f.base.store, governance);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            ReflectionTestUtils.invokeMethod(
                                    tasks,
                                    "submitWorkflowNode",
                                    workflow,
                                    NODE,
                                    f.request().input()));
            f.assertUnchanged(workflow);
        }
    }

    @Test
    void internalIdempotencyCannotCollideWithEitherPublicTaskNamespace() throws Exception {
        for (String capability : List.of("generate.text", "read.service"))
            try (var f = new Fixture()) {
                String workflow = f.workflow(capability, 1, 60000);
                int protocol = capability.equals("generate.text") ? 1 : 2;
                var request =
                        new ApiTasks.Request(
                                capability,
                                "1",
                                f.request().input(),
                                ApiPlatformTest.JSON.createObjectNode());
                String publicKey = "workflow.child:" + workflow + ":" + NODE;
                String external =
                        (String) f.tasks.submit(f.caller, publicKey, request, protocol).get("id");
                String child = (String) f.dispatch(workflow).get("id");
                assertNotEquals(external, child);
                assertNotEquals(
                        f.task(external).get("idempotency_hash"),
                        f.task(child).get("idempotency_hash"));
                assertEquals(2, f.count());
            }
    }

    @Test
    void frozenBudgetOrPublicationDriftCannotSilentlyChangeThePlan() throws Exception {
        for (String change : List.of("budget", "definition", "protocol_disabled"))
            try (var f = new Fixture()) {
                String capability =
                        change.equals("protocol_disabled") ? "read.service" : "generate.text";
                String workflow = f.workflow(capability, 1, 60000);
                switch (change) {
                    case "budget" ->
                            f.base.db.update(
                                    "UPDATE agent_api_workflow_node SET max_tokens=max_tokens-1"
                                            + " WHERE workflow_id=?",
                                    workflow);
                    case "definition" -> {
                        var definition =
                                ApiPlatformTest.JSON.readTree(
                                        (String) f.node(workflow).get("definition_json"));
                        ((com.fasterxml.jackson.databind.node.ObjectNode) definition.path("agent"))
                                .put("systemPrompt", "Altered frozen prompt");
                        f.base.db.update(
                                "UPDATE agent_api_workflow_node SET definition_json=? WHERE"
                                        + " workflow_id=?",
                                definition.toString(),
                                workflow);
                    }
                    case "protocol_disabled" ->
                            ReflectionTestUtils.setField(f.access, "agentTasksEnabled", false);
                }
                if (change.equals("protocol_disabled"))
                    assertThrows(
                            org.streamagent.domain.execution.ExecutionCapabilities.Unavailable
                                    .class,
                            () -> f.dispatch(workflow));
                else
                    assertEquals(
                            409, assertThrows(ApiProblem.class, () -> f.dispatch(workflow)).status);
                f.assertUnchanged(workflow);
            }
    }

    @Test
    void clientAndPublishedProfileCapsRemainStricterThanTheParentDeadline() throws Exception {
        for (boolean profile : List.of(false, true))
            try (var f = new Fixture()) {
                String capability = "generate.text";
                if (profile) {
                    var settings =
                            f.catalog.save(
                                    new ExecutionSelection.ExecutionProfile(
                                            "short", 0, "Short", true, 15, 10, 5, 8000, 128, 10000),
                                    "test");
                    var original = f.access.definition(capability, "1", true).capability();
                    capability = "generate.short";
                    f.access.register(
                            new ApiAccess.Capability(
                                    capability,
                                    "1",
                                    original.agentId(),
                                    original.inputSchema(),
                                    original.resultSchema(),
                                    120,
                                    null,
                                    settings.id()),
                            "test");
                    var client = f.access.client("service-client");
                    var grants = new HashSet<>(client.grants());
                    grants.add(capability + "@1");
                    f.saveClient(true, grants, client.scopes(), 16, 120);
                } else {
                    var client = f.access.client("service-client");
                    f.saveClient(true, client.grants(), client.scopes(), 16, 10);
                }
                String workflow = f.workflow(capability, 1, 60000);
                var row = f.task((String) f.dispatch(workflow).get("id"));
                assertEquals(
                        (profile ? 15 : 10) * 1000L,
                        ((Number) row.get("deadline")).longValue()
                                - ((Number) row.get("created_at")).longValue());
            }
    }

    @Test
    void fullChildQueueLeavesTheNodeWaitingForCapacity() throws Exception {
        try (var f = new Fixture()) {
            var client = f.access.client("service-client");
            f.saveClient(true, client.grants(), client.scopes(), 1, 120);
            String workflow = f.workflow("generate.text", 1, 60000);
            f.tasks.submit(f.caller, "existing", f.request());
            assertEquals(
                    "QUEUE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.dispatch(workflow)).code);
            assertEquals(1, f.count());
            assertNull(f.node(workflow).get("task_id"));
            assertEquals("WAITING", f.node(workflow).get("status"));
        }
    }

    private static final class Fixture extends AgentTaskCommandsTest.Fixture {
        Fixture() throws Exception {
            super("h2");
        }

        String workflow(String capability, int version, long remainingMs) {
            var definition = access.definition(capability, Integer.toString(version), true);
            String id = UUID.randomUUID().toString();
            long now = base.store.now();
            var node =
                    new WorkflowPlan.Node(
                            NODE,
                            capability,
                            Integer.toString(version),
                            request().input(),
                            List.of(),
                            List.of());
            var plan =
                    new WorkflowPlan(
                            List.of(node), NODE, 1, definition.agent().maxRunTokens(), 120, null);
            base.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,result_node,max_parallel,max_tokens,allocated_tokens,deadline,trace_parent,created_at,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,'RUNNING',?,?,?,?,?,?,?,?)",
                    id,
                    "service-client",
                    caller.keyId(),
                    ApiAccess.hash(id),
                    ApiAccess.hash(id),
                    access.encode(plan),
                    "{}",
                    NODE,
                    1,
                    definition.agent().maxRunTokens(),
                    definition.agent().maxRunTokens(),
                    now + remainingMs,
                    PARENT,
                    now,
                    now);
            base.db.update(
                    "INSERT INTO"
                        + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens)"
                        + " VALUES(?,?,0,?,?,?)",
                    id,
                    NODE,
                    access.encode(node),
                    access.encode(definition),
                    definition.agent().maxRunTokens());
            return id;
        }

        Map<String, Object> dispatch(String workflow) {
            return dispatch(workflow, request().input());
        }

        Map<String, Object> dispatch(String workflow, JsonNode input) {
            return ReflectionTestUtils.invokeMethod(
                    tasks, "submitWorkflowNode", workflow, NODE, input);
        }

        Map<String, Object> task(String id) {
            return base.db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", id);
        }

        Map<String, Object> node(String id) {
            return base.db.queryForMap(
                    "SELECT * FROM agent_api_workflow_node WHERE workflow_id=? AND node_id=?",
                    id,
                    NODE);
        }

        long deadline(String id) {
            return base.db.queryForObject(
                    "SELECT deadline FROM agent_api_workflow WHERE workflow_id=?", Long.class, id);
        }

        int count() {
            return base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class);
        }

        void assertUnchanged(String workflow) {
            assertEquals(0, count());
            assertEquals(
                    0, base.db.queryForObject("SELECT COUNT(*) FROM agent_session", Integer.class));
            assertNull(node(workflow).get("task_id"));
            assertEquals("WAITING", node(workflow).get("status"));
        }

        void saveClient(
                boolean enabled, Set<String> grants, Set<String> scopes, int pending, int seconds) {
            var c = access.client("service-client");
            access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            enabled,
                            c.revision(),
                            grants,
                            scopes,
                            pending,
                            Math.min(4, pending),
                            1000,
                            1000000,
                            seconds),
                    "test");
        }
    }
}
