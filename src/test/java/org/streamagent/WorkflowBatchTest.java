package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;

import java.util.*;

class WorkflowBatchTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static WorkflowPlan plan(int items, int attempts) {
        var inputs = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < items; i++) inputs.add(Map.of("input", Map.of("text", "item " + i)));
        return WorkflowBatch.compile(
                JSON.valueToTree(
                        Map.of(
                                "items",
                                inputs,
                                "map",
                                Map.of("capability_id", "generate.text", "capability_version", "1"),
                                "reduce",
                                Map.of(
                                        "capability_id",
                                        "generate.text",
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "combine supplied results")),
                                "max_tokens",
                                100000000,
                                "deadline_seconds",
                                3600,
                                "retry",
                                Map.of("max_attempts", attempts, "backoff_seconds", 1))));
    }

    static void enable(ApiWorkflows flows) {
        ReflectionTestUtils.setField(flows, "batchesEnabled", true);
    }

    @Test
    void compilerCoversEveryItemAndRetainsLegacyLimits() throws Exception {
        var p = plan(256, 3);
        assertEquals(341, p.nodes().size());
        assertEquals(256, p.batch().contexts().size());
        assertEquals(p.fingerprint(JSON), plan(256, 3).fingerprint(JSON));
        assertEquals(p, JSON.readValue(JSON.writeValueAsString(p), WorkflowPlan.class));
        assertThrows(
                ApiProblem.class,
                () ->
                        new WorkflowPlan(
                                p.nodes(),
                                p.resultNode(),
                                2,
                                p.maxTokens(),
                                120,
                                p.businessReference()));
        assertThrows(ApiProblem.class, () -> plan(257, 3));
    }

    @Test
    void boundedDispatchResumesAndReducersReceiveOnlyValidatedResults() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            enable(f.flows);
            String id = f.submit(plan(10, 1));
            f.flows.scan();
            assertEquals(2, f.count("agent_run"));
            var fresh = f.coordinator();
            enable(fresh);
            for (int round = 0; round < 20 && !"COMPLETED".equals(f.status(id)); round++) {
                var running =
                        f.base.db.queryForList(
                                "SELECT node_id FROM agent_api_workflow_node WHERE workflow_id=?"
                                        + " AND status='DISPATCHED'",
                                String.class,
                                id);
                assertTrue(running.size() <= 2);
                for (String node : running)
                    f.complete(id, node, "{\"answer\":\"validated " + node + "\"}");
                fresh.scan();
            }
            assertEquals("COMPLETED", f.status(id));
            assertEquals(14, f.count("agent_run"));
            assertEquals(14, f.count("agent_api_workflow_node_attempt"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_context c JOIN"
                                    + " agent_api_workflow_node n ON n.task_id=c.task_id WHERE"
                                    + " n.workflow_id=? AND n.node_id LIKE 'item-%'",
                            Integer.class, id));
            assertTrue(
                    f.base.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_api_task_context c JOIN"
                                        + " agent_api_workflow_node n ON n.task_id=c.task_id WHERE"
                                        + " n.workflow_id=? AND n.node_id LIKE 'reduce-%'",
                                    Integer.class, id)
                            > 0);
        }
    }

    @Test
    void generationDeadlineRetriesAsTechnicalFailure() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            ContextResourcesTest.resources(f);
            enable(f.flows);
            String id = f.submit(plan(1, 2));
            f.flows.scan();
            String first = f.child(id, "item-0");
            f.base.db.update("UPDATE agent_run SET status='FAILED' WHERE run_id=?", f.run(first));
            f.base.db.update(
                    "UPDATE agent_api_task SET error_code='MODEL_GENERATION_TIMEOUT' WHERE"
                            + " task_id=?",
                    first);
            f.flows.scan();
            assertEquals("RUNNING", f.status(id));
            assertNull(f.child(id, "item-0"));
            f.base.db.update(
                    "UPDATE agent_api_workflow_node SET next_attempt_at=0 WHERE workflow_id=?", id);
            f.flows.scan();
            assertNotEquals(first, f.child(id, "item-0"));
            assertNotNull(f.child(id, "item-0"));
        }
    }

    @Test
    void reducersReceiveFrozenSharedEvidenceAlongsideValidatedResults() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            enable(f.flows);
            var manifest =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller,
                                    "manifest",
                                    ContextResourcesTest.text("immutable file manifest")));
            var body =
                    JSON.valueToTree(
                            Map.of(
                                    "items",
                                    List.of(Map.of("input", Map.of("text", "review"))),
                                    "map",
                                    Map.of(
                                            "capability_id",
                                            "generate.text",
                                            "capability_version",
                                            "1"),
                                    "reduce",
                                    Map.of(
                                            "capability_id",
                                            "generate.text",
                                            "capability_version",
                                            "1",
                                            "input",
                                            Map.of("text", "combine"),
                                            "context_refs",
                                            List.of(manifest)),
                                    "max_tokens",
                                    100000000));
            var compiled = WorkflowBatch.compile(body);
            assertEquals(List.of(manifest), compiled.batch().contexts().get("reduce-0-0"));
            String id = f.submit(compiled);
            f.flows.scan();
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_context WHERE task_id=?",
                            Integer.class,
                            f.child(id, "item-0")));
            f.complete(id, "item-0", "{\"answer\":\"validated\"}");
            f.flows.scan();
            var refs =
                    f.base.db.queryForList(
                            "SELECT resource_id FROM agent_api_task_context WHERE task_id=?",
                            String.class,
                            f.child(id, "reduce-0-0"));
            assertEquals(2, refs.size());
            assertTrue(refs.contains(manifest.resource_id()));
            ((com.fasterxml.jackson.databind.node.ObjectNode) body.path("reduce"))
                    .set(
                            "context_refs",
                            JSON.valueToTree(List.of(manifest, manifest, manifest, manifest)));
            assertThrows(ApiProblem.class, () -> WorkflowBatch.compile(body));
        }
    }

    @Test
    void schemaFailureRetriesDurablyAndCancellationStopsFutureDispatch() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            ContextResourcesTest.resources(f);
            enable(f.flows);
            String id = f.submit(plan(1, 2));
            f.flows.scan();
            String first = f.child(id, "item-0");
            f.complete(id, "item-0", "invalid JSON");
            f.flows.scan();
            assertEquals("RUNNING", f.status(id));
            assertNull(f.child(id, "item-0"));
            f.base.db.update(
                    "UPDATE agent_api_workflow_node SET next_attempt_at=0 WHERE workflow_id=?", id);
            f.flows.scan();
            String second = f.child(id, "item-0");
            assertNotNull(second);
            assertNotEquals(first, second);
            var trace =
                    new org.streamagent.infrastructure.observability.TaskTelemetry(
                                    f.base.db,
                                    org.mockito.Mockito.mock(
                                            org.streamagent.infrastructure.observability
                                                    .ExecutionTelemetry.class))
                            .loadRun(f.run(first));
            assertEquals(id, trace.attributes().get("workflow.id"));
            assertEquals("0", trace.attributes().get("workflow.attempt"));
            assertEquals(2, f.count("agent_api_workflow_node_attempt"));
            for (String task : List.of(first, second)) {
                String session =
                        f.base.db.queryForObject(
                                "SELECT session_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                task);
                f.base.db.update(
                        "INSERT INTO"
                            + " agent_model_usage(call_id,run_id,session_id,execution_epoch,kind,estimated_input_tokens,reserved_tokens,actual_input_tokens,actual_output_tokens,created_at)"
                            + " VALUES(?,?,?,1,'CHAT',10,10,10,5,1)",
                        UUID.randomUUID().toString(),
                        f.run(task),
                        session);
            }
            var usage = (Map<?, ?>) f.flows.view(f.caller, id).get("usage");
            assertEquals(20, ((Number) usage.get("known_input_tokens")).intValue());
            assertEquals(10, ((Number) usage.get("known_output_tokens")).intValue());
            long rev = ((Number) f.flows.view(f.caller, id).get("revision")).longValue();
            f.flows.cancel(f.caller, id, rev, "stop");
            f.flows.scan();
            assertEquals("CANCELLED", f.status(id));
            assertEquals(2, f.count("agent_run"));
            assertNull(f.child(id, "reduce-0-0"));
        }
    }

    @Test
    void batchParentEventsReplayWithAckAndStayProtocolScoped() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            ContextResourcesTest.resources(f);
            enable(f.flows);
            var notifications = new org.streamagent.infrastructure.output.ApiEventNotifications();
            var journal =
                    new ExecutionEventJournal(f.base.db, f.access, f.base.store, notifications);
            ReflectionTestUtils.setField(f.flows, "eventJournal", journal);
            var tx =
                    new org.springframework.transaction.support.TransactionTemplate(
                            new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                    f.base.db.getDataSource()));
            var source =
                    new ExecutionTaskEvents(
                            f.access,
                            f.base.db,
                            f.base.store,
                            tx,
                            (org.streamagent.domain.security.TenantGovernance)
                                    ReflectionTestUtils.getField(f.tasks, "governance"),
                            notifications);
            String id = f.submit(plan(10, 1));
            f.flows.scan();
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> source.open(f.caller, id, null, false, 3, null))
                            .status);
            var sub = source.open(f.caller, id, null, false, 2, "test-consumer");
            var page = source.read(sub, 0);
            assertFalse(page.events().isEmpty());
            assertTrue(
                    page.events().stream()
                            .allMatch(e -> "2".equals(e.data().get("protocol_version"))));
            source.ack(f.caller, id, "test-consumer", id + ":" + page.cursor(), 2);
            source.close(sub);
            var again = source.open(f.caller, id, null, false, 2, "test-consumer");
            assertEquals(page.cursor(), again.cursor());
            source.close(again);
        }
    }

    @Test
    void maximumBatchProgressFramesRemainBounded() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            ContextResourcesTest.resources(f);
            enable(f.flows);
            var journal =
                    new ExecutionEventJournal(
                            f.base.db,
                            f.access,
                            f.base.store,
                            new org.streamagent.infrastructure.output.ApiEventNotifications());
            ReflectionTestUtils.setField(f.flows, "eventJournal", journal);
            String id = f.submit(plan(256, 1));
            f.flows.scan();
            assertEquals(341, f.count("agent_api_workflow_node"));
            assertEquals(2, f.count("agent_run"));
            int max =
                    f.base.db.queryForObject(
                            "SELECT MAX(OCTET_LENGTH(data_json)) FROM agent_execution_event WHERE"
                                    + " task_id=?",
                            Integer.class,
                            id);
            assertTrue(max < 4096, "Batch events must not repeat the entire graph: " + max);
        }
    }

    @Test
    void leavesReceiveOnlyTheirOwnEvidence() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            enable(f.flows);
            var a =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller, "a", ContextResourcesTest.text("private a")));
            var b =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller, "b", ContextResourcesTest.text("private b")));
            var original = plan(2, 1);
            var policy =
                    new WorkflowBatch.Policy(
                            Map.of("item-0", List.of(a), "item-1", List.of(b)),
                            original.batch().reducers(),
                            1,
                            1);
            var p =
                    new WorkflowPlan(
                            original.nodes(),
                            original.resultNode(),
                            2,
                            original.maxTokens(),
                            3600,
                            original.businessReference(),
                            policy);
            String id = f.submit(p);
            f.flows.scan();
            for (int i = 0; i < 2; i++)
                assertEquals(
                        List.of(i == 0 ? a.resource_id() : b.resource_id()),
                        f.base.db.queryForList(
                                "SELECT resource_id FROM agent_api_task_context WHERE task_id=?",
                                String.class,
                                f.child(id, "item-" + i)));
        }
    }

    @Test
    void retriesRequireSpareBudgetAndNeverReplayUnknownWrites() throws Exception {
        for (boolean unknown : List.of(false, true))
            try (var f = new ApiWorkflowsTest.Fixture()) {
                ContextResourcesTest.resources(f);
                enable(f.flows);
                var original = plan(1, 2);
                var p =
                        unknown
                                ? original
                                : new WorkflowPlan(
                                        original.nodes(),
                                        original.resultNode(),
                                        2,
                                        128000,
                                        3600,
                                        original.businessReference(),
                                        original.batch());
                String id = f.submit(p);
                f.flows.scan();
                String task = f.child(id, "item-0"), run = f.run(task);
                if (unknown) {
                    String session =
                            f.base.db.queryForObject(
                                    "SELECT session_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    task);
                    f.base.db.update(
                            "INSERT INTO"
                                + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at)"
                                + " VALUES(?,?,?,1,0,'p','write','a','s',1,'UNKNOWN','{}',1)",
                            UUID.randomUUID().toString(),
                            run,
                            session);
                }
                f.complete(id, "item-0", "invalid JSON");
                f.flows.scan();
                assertEquals("FAILED", f.status(id));
                assertEquals(1, f.count("agent_run"));
            }
    }

    @Test
    void featureDefaultsOffAndAdmissionLeavesNoRows() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            assertEquals(
                    "BATCH_WORKFLOWS_DISABLED",
                    assertThrows(ApiProblem.class, () -> f.submit(plan(1, 1))).code);
            assertEquals(0, f.count("agent_api_workflow"));
        }
    }

    @Test
    void retryCapacityLeavesRoomForFirstAttempts() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            ContextResourcesTest.resources(f);
            enable(f.flows);
            String id = f.submit(plan(3, 2));
            f.flows.scan();
            f.complete(id, "item-0", "invalid JSON");
            f.complete(id, "item-1", "invalid JSON");
            f.flows.scan();
            f.base.db.update(
                    "UPDATE agent_api_workflow_node SET next_attempt_at=0 WHERE workflow_id=?", id);
            f.flows.scan();
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                    + " status='DISPATCHED' AND attempt_no>0",
                            Integer.class,
                            id));
            assertNotNull(f.child(id, "item-2"));
            assertNull(f.child(id, "item-1"));
            f.complete(id, "item-0", "{\"answer\":\"valid\"}");
            f.complete(id, "item-2", "{\"answer\":\"valid\"}");
            f.flows.scan();
            assertNotNull(f.child(id, "item-1"));
        }
    }

    @Test
    void observationModeAllowsRetryPastAllocatedTokenHint() throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            ContextResourcesTest.resources(f);
            enable(f.flows);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    f.flows,
                    "tokenBudgetPolicy",
                    new org.streamagent.domain.security.TokenBudgetPolicy(
                            f.base.db, "", "", "observe-only"));
            var p = plan(1, 2);
            var tiny =
                    new WorkflowPlan(
                            p.nodes(),
                            p.resultNode(),
                            p.maxParallel(),
                            1,
                            p.deadlineSeconds(),
                            p.businessReference(),
                            p.batch());
            String id = f.submit(tiny);
            f.flows.scan();
            String first = f.child(id, "item-0");
            f.base.db.update("UPDATE agent_run SET status='FAILED' WHERE run_id=?", f.run(first));
            f.base.db.update(
                    "UPDATE agent_api_task SET error_code='MODEL_GENERATION_TIMEOUT' WHERE"
                            + " task_id=?",
                    first);
            f.flows.scan();
            assertEquals("RUNNING", f.status(id));
            assertNull(f.child(id, "item-0"));
            f.base.db.update(
                    "UPDATE agent_api_workflow_node SET next_attempt_at=0 WHERE workflow_id=?", id);
            f.flows.scan();
            assertNotEquals(first, f.child(id, "item-0"));
        }
    }
}
