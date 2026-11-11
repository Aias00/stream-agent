package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;

class ApiWorkflowsTest {
    static final ObjectMapper JSON = ApiPlatformTest.JSON;
    static final String PARENT = "00-" + "1".repeat(32) + "-" + "2".repeat(16) + "-01";

    static class Fixture extends ApiPlatformTest.Fixture {
        final ApiAccess.Principal caller;
        final ApiAccess.Issued credential;
        final ApiWorkflows flows;

        Fixture() throws Exception {
            this("h2");
        }

        Fixture(String backend) throws Exception {
            super(backend);
            access.register(
                    new ApiAccess.Capability(
                            "combine.text",
                            "1",
                            "generate",
                            JSON.readTree(
                                    "{\"type\":\"object\",\"required\":[\"left\",\"right\"],\"properties\":{\"left\":{\"type\":\"string\"},\"right\":{\"type\":\"string\"}},\"additionalProperties\":false}"),
                            access.definition("generate.text", "1", true)
                                    .capability()
                                    .resultSchema(),
                            120),
                    "test");
            var client = client("alpha");
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            Set.of("generate.text@1", "combine.text@1"),
                            client.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "test");
            credential = key("alpha");
            caller = access.authenticate(credential.apiKey(), "tasks:create");
            flows = coordinator();
        }

        ApiWorkflows coordinator() {
            return new ApiWorkflows(
                    base.db,
                    access,
                    tasks,
                    base.store,
                    (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                    JSON);
        }

        String submit(WorkflowPlan plan) {
            return (String)
                    flows.submit(caller, UUID.randomUUID().toString(), plan, PARENT).get("id");
        }

        String child(String workflow, String node) {
            return base.db.queryForObject(
                    "SELECT task_id FROM agent_api_workflow_node WHERE workflow_id=? AND node_id=?",
                    String.class,
                    workflow,
                    node);
        }

        String run(String task) {
            return base.db.queryForObject(
                    "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
        }

        void complete(String workflow, String node, String answer) {
            var run = base.store.claim(run(child(workflow, node)), "test", 60000);
            assertNotNull(run);
            base.store.complete(run, answer);
        }

        String status(String workflow) {
            return (String) flows.view(caller, workflow).get("status");
        }

        int count(String table) {
            return base.db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
        }
    }

    static Map<String, Object> node(String id) {
        return Map.of(
                "id",
                id,
                "capability_id",
                "generate.text",
                "capability_version",
                "1",
                "input",
                Map.of("text", id));
    }

    static Map<String, Object> binding(String key, String node) {
        return Map.of("input_key", key, "from_node", node, "result_pointer", "/answer");
    }

    static WorkflowPlan parallel() {
        return WorkflowPlan.parse(
                JSON.valueToTree(
                        Map.of(
                                "nodes",
                                List.of(
                                        node("a"),
                                        node("b"),
                                        Map.of(
                                                "id",
                                                "merge",
                                                "capability_id",
                                                "combine.text",
                                                "capability_version",
                                                "1",
                                                "input",
                                                Map.of(),
                                                "bindings",
                                                List.of(
                                                        binding("left", "a"),
                                                        binding("right", "b")))),
                                "result_node",
                                "merge",
                                "max_parallel",
                                2,
                                "max_tokens",
                                192000,
                                "deadline_seconds",
                                120)));
    }

    static WorkflowPlan chain() {
        return WorkflowPlan.parse(
                JSON.valueToTree(
                        Map.of(
                                "nodes",
                                List.of(
                                        node("a"),
                                        Map.of(
                                                "id",
                                                "b",
                                                "capability_id",
                                                "generate.text",
                                                "capability_version",
                                                "1",
                                                "input",
                                                Map.of(),
                                                "bindings",
                                                List.of(binding("text", "a")))),
                                "result_node",
                                "b",
                                "max_tokens",
                                128000)));
    }

    @Test
    void parallelBranchesResumeFromDatabaseAndOnlyValidatedResultsReachJoin() throws Exception {
        try (var f = new Fixture()) {
            String id = f.submit(parallel());
            assertEquals("QUEUED", f.status(id));
            assertEquals(0, f.count("agent_run"));
            f.flows.scan();
            assertNotNull(f.child(id, "a"));
            assertNotNull(f.child(id, "b"));
            assertNull(f.child(id, "merge"));
            assertEquals(2, f.count("agent_run"));
            f.complete(id, "a", "{\"answer\":\"left\"}");
            f.coordinator().scan();
            assertNull(f.child(id, "merge"));
            f.complete(id, "b", "{\"answer\":\"right\"}");
            f.coordinator().scan();
            String merged = f.child(id, "merge");
            assertNotNull(merged);
            assertEquals(
                    JSON.readTree("{\"left\":\"left\",\"right\":\"right\"}"),
                    JSON.readTree(f.base.store.run(f.run(merged)).text()));
            f.complete(id, "merge", "{\"answer\":\"combined\"}");
            f.coordinator().scan();
            assertEquals("COMPLETED", f.status(id));
            assertEquals(
                    "combined",
                    ((JsonNode) f.flows.result(f.caller, id).get("data")).path("answer").asText());
            assertEquals(3, f.count("agent_run"));
            var link =
                    new TaskTelemetry(f.base.db, mock(ExecutionTelemetry.class))
                            .loadRun(f.run(merged));
            assertEquals(id, link.attributes().get("workflow.id"));
            assertEquals("merge", link.attributes().get("workflow.node_id"));
            assertEquals(PARENT, link.parent());
            String snapshot = JSON.writeValueAsString(f.flows.view(f.caller, id));
            assertFalse(snapshot.contains("systemPrompt"));
            assertFalse(snapshot.contains(f.credential.apiKey()));
        }
    }

    @Test
    void concurrentSubmissionsAndCoordinatorsNeverCreateDuplicateChildren() throws Exception {
        try (var f = new Fixture();
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var submissions = new ArrayList<Future<String>>();
            for (int i = 0; i < 8; i++)
                submissions.add(
                        threads.submit(
                                () ->
                                        (String)
                                                f.flows
                                                        .submit(
                                                                f.caller,
                                                                "one-plan",
                                                                parallel(),
                                                                PARENT)
                                                        .get("id")));
            var ids = new HashSet<String>();
            for (var result : submissions) ids.add(result.get(10, TimeUnit.SECONDS));
            assertEquals(1, ids.size());
            var scans = new ArrayList<Future<?>>();
            for (int i = 0; i < 8; i++) scans.add(threads.submit(() -> f.coordinator().scan()));
            for (var scan : scans) scan.get(10, TimeUnit.SECONDS);
            assertEquals(1, f.count("agent_api_workflow"));
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(2, f.count("agent_run"));
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(DISTINCT task_id) FROM agent_api_workflow_node",
                            Integer.class));
        }
    }

    @Test
    void keyRotationDoesNotRevokeAcceptedContinuationButCurrentGrantRemovalDoes() throws Exception {
        try (var f = new Fixture()) {
            String id = f.submit(chain());
            f.flows.scan();
            f.access.revoke("alpha", f.credential.credential().id(), "test");
            f.complete(id, "a", "{\"answer\":\"continue\"}");
            f.flows.scan();
            assertNotNull(f.child(id, "b"));
            var next = f.key("alpha");
            var reader = f.access.authenticate(next.apiKey(), "tasks:read");
            assertEquals(id, f.flows.view(reader, id).get("id"));
            f.access.enableCapability("generate.text", "1", false, "test");
            f.flows.scan();
            assertEquals("FAILED", f.flows.view(reader, id).get("status"));
            assertEquals("CANCELLED", f.base.store.run(f.run(f.child(id, "b"))).status());
        }
    }

    @Test
    void terminalSchemaFailureCancelsSiblingAndSkipsJoin() throws Exception {
        try (var f = new Fixture()) {
            String id = f.submit(parallel());
            f.flows.scan();
            f.complete(id, "a", "not JSON");
            f.flows.scan();
            assertEquals("FAILED", f.status(id));
            assertEquals("CANCELLED", f.base.store.run(f.run(f.child(id, "b"))).status());
            assertNull(f.child(id, "merge"));
            assertEquals(
                    "SKIPPED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                    + " node_id='merge'",
                            String.class,
                            id));
            assertEquals(
                    "WORKFLOW_HAS_NO_RESULT",
                    assertThrows(ApiProblem.class, () -> f.flows.result(f.caller, id)).code);
        }
    }

    @Test
    void recoveryRequiredIsTerminalAndCannotStrandTheGroup() throws Exception {
        try (var f = new Fixture()) {
            String id = f.submit(parallel());
            f.flows.scan();
            String runId = f.run(f.child(id, "a"));
            var run = f.base.store.claim(runId, "lost", 60000);
            assertNotNull(run);
            assertTrue(
                    f.base.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setGenerationId(runId)
                                    .setText("committed")
                                    .build()));
            f.base.db.update("UPDATE agent_run SET lease_until=1 WHERE run_id=?", runId);
            f.base.store.recoverExpired();
            assertEquals("RECOVERY_REQUIRED", f.base.store.run(runId).status());
            f.flows.scan();
            assertEquals("FAILED", f.status(id));
            assertEquals(
                    "FAILED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                    + " node_id='a'",
                            String.class,
                            id));
            assertEquals("CANCELLED", f.base.store.run(f.run(f.child(id, "b"))).status());
        }
    }

    @Test
    void cancellationIsCasAndIdempotentAndPreventsLateChildren() throws Exception {
        try (var f = new Fixture()) {
            String id = f.submit(chain());
            f.flows.scan();
            long revision = ((Number) f.flows.view(f.caller, id).get("revision")).longValue();
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.flows.cancel(f.caller, id, revision - 1, "old"))
                            .code);
            var receipt = f.flows.cancel(f.caller, id, revision, "cancel");
            assertEquals(
                    JSON.readTree(JSON.writeValueAsString(receipt)),
                    JSON.readTree(
                            JSON.writeValueAsString(
                                    f.flows.cancel(f.caller, id, revision, "cancel"))));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.flows.cancel(f.caller, id, revision + 1, "cancel"))
                            .code);
            for (int i = 0; i < 3; i++) f.coordinator().scan();
            assertEquals("CANCELLED", f.status(id));
            assertNull(f.child(id, "b"));
            assertEquals(1, f.count("agent_run"));
            assertNull(f.base.store.claim(f.run(f.child(id, "a")), "late", 60000));
        }
    }

    @Test
    void deadlineExpiresQueuedChildrenAndNeverDispatchesDependents() throws Exception {
        try (var f = new Fixture()) {
            String id = f.submit(chain());
            f.flows.scan();
            f.base.db.update("UPDATE agent_api_workflow SET deadline=1 WHERE workflow_id=?", id);
            f.base.db.update(
                    "UPDATE agent_api_task SET deadline=1 WHERE task_id=?", f.child(id, "a"));
            f.flows.scan();
            assertEquals("EXPIRED", f.status(id));
            assertEquals("EXPIRED", f.tasks.view(f.caller, f.child(id, "a")).get("status"));
            assertNull(f.child(id, "b"));
        }
    }

    @Test
    void aggregateBudgetIncludesTheJoinAndRejectedAdmissionsLeaveNoRecords() throws Exception {
        try (var f = new Fixture()) {
            var plan = parallel();
            var tooSmall =
                    new WorkflowPlan(
                            plan.nodes(),
                            plan.resultNode(),
                            plan.maxParallel(),
                            191999,
                            120,
                            plan.businessReference());
            assertEquals(
                    "WORKFLOW_TOKEN_BUDGET_TOO_SMALL",
                    assertThrows(ApiProblem.class, () -> f.submit(tooSmall)).code);
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_run"));
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            tx.execute(
                                    status -> {
                                        f.submit(plan);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(0, f.count("agent_api_workflow_node"));
            assertEquals(0, f.count("agent_api_workflow"));
        }
    }

    @Test
    void schedulerRecoveryOrLateCancelPreservesChildrenCompletedBeforeDeadline() throws Exception {
        for (boolean cancel : List.of(false, true))
            try (var f = new Fixture()) {
                String id = f.submit(chain());
                f.flows.scan();
                f.complete(id, "a", "{\"answer\":\"continue\"}");
                f.flows.scan();
                f.complete(id, "b", "{\"answer\":\"finished\"}");
                long finished =
                        f.base.db.queryForObject(
                                "SELECT finished_at FROM agent_run WHERE run_id=?",
                                Long.class,
                                f.run(f.child(id, "b")));
                f.base.db.update(
                        "UPDATE agent_api_workflow SET deadline=? WHERE workflow_id=?",
                        finished,
                        id);
                if (cancel)
                    f.flows.cancel(
                            f.caller,
                            id,
                            ((Number) f.flows.view(f.caller, id).get("revision")).longValue(),
                            "late");
                else f.coordinator().scan();
                assertEquals("COMPLETED", f.status(id));
                assertEquals(
                        "finished",
                        ((JsonNode) f.flows.result(f.caller, id).get("data"))
                                .path("answer")
                                .asText());
                assertEquals(
                        finished,
                        ((Number) f.flows.view(f.caller, id).get("finished_at")).longValue());
            }
    }

    @Test
    void fullTaskQueueDefersWorkflowWithoutFailingAndLaterFillsCapacity() throws Exception {
        try (var f = new Fixture()) {
            var c = f.access.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            c.grants(),
                            c.scopes(),
                            1,
                            1,
                            1000,
                            1000000,
                            120),
                    "test");
            String existing = (String) f.tasks.submit(f.caller, "occupy", f.request()).get("id"),
                    id = f.submit(chain());
            f.flows.scan();
            assertNull(f.child(id, "a"));
            assertEquals("RUNNING", f.status(id));
            f.tasks.cancel(f.caller, existing);
            f.flows.scan();
            assertNotNull(f.child(id, "a"));
            assertNull(f.child(id, "b"));
        }
    }

    @Test
    void bindingErrorsFailDurablyInsteadOfRollingBackTheFailureMarkForever() throws Exception {
        try (var f = new Fixture()) {
            var body =
                    JSON.valueToTree(
                            Map.of(
                                    "nodes",
                                    List.of(
                                            node("a"),
                                            Map.of(
                                                    "id",
                                                    "b",
                                                    "capability_id",
                                                    "generate.text",
                                                    "capability_version",
                                                    "1",
                                                    "input",
                                                    Map.of(),
                                                    "bindings",
                                                    List.of(
                                                            Map.of(
                                                                    "input_key",
                                                                    "text",
                                                                    "from_node",
                                                                    "a",
                                                                    "result_pointer",
                                                                    "/missing")))),
                                    "result_node",
                                    "b",
                                    "max_tokens",
                                    128000));
            String id = f.submit(WorkflowPlan.parse(body));
            f.flows.scan();
            f.complete(id, "a", "{\"answer\":\"ok\"}");
            f.flows.scan();
            assertEquals("FAILED", f.status(id));
            assertEquals("WORKFLOW_BINDING_NOT_FOUND", f.flows.view(f.caller, id).get("error"));
            assertEquals(1, f.count("agent_run"));
        }
    }

    @Test
    void workflowReadsResultsAndCancellationCannotCrossApplicationBoundary() throws Exception {
        try (var f = new Fixture()) {
            String id = f.submit(chain());
            f.client("beta");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            assertEquals(404, assertThrows(ApiProblem.class, () -> f.flows.view(other, id)).status);
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.flows.result(other, id)).status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.flows.cancel(other, id, 1, "deny"))
                            .status);
            assertEquals(0, f.count("agent_run"));
            assertEquals("QUEUED", f.status(id));
        }
    }

    @Test
    void observationModeTracksAllocationWithoutRejectingSmallTokenBudget() throws Exception {
        try (var f = new Fixture()) {
            var policy =
                    new org.streamagent.domain.security.TokenBudgetPolicy(
                            f.base.db, "", "", "observe-only");
            org.springframework.test.util.ReflectionTestUtils.setField(
                    f.flows, "tokenBudgetPolicy", policy);
            var plan = parallel();
            var small =
                    new WorkflowPlan(
                            plan.nodes(),
                            plan.resultNode(),
                            plan.maxParallel(),
                            1,
                            120,
                            plan.businessReference());
            String id = f.submit(small);
            f.flows.scan();
            assertEquals(2, f.count("agent_run"));
            assertTrue(
                    f.base.db.queryForObject(
                                    "SELECT allocated_tokens FROM agent_api_workflow WHERE"
                                            + " workflow_id=?",
                                    Long.class,
                                    id)
                            > 1);
        }
    }
}
