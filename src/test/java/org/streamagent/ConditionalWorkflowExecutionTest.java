package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;

import java.util.*;
import java.util.concurrent.*;

/** Conditions are evaluated against assembled input; no Run exists for a false branch. */
class ConditionalWorkflowExecutionTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static class Fixture extends ExecutionTasksTest.Fixture {
        Fixture() throws Exception {
            super();
        }

        ExecutionDefinitions.Publication conditional(boolean downstream) {
            var leaf = access.definition("generate.text", "1", true).capability();
            var first =
                    new WorkflowPlan.Node(
                            "first",
                            "generate.text",
                            "1",
                            JSON.createObjectNode(),
                            List.of(),
                            List.of(),
                            null,
                            new WorkflowPlan.Condition(
                                    "/text",
                                    WorkflowPlan.Operator.EQ,
                                    JSON.getNodeFactory().textNode("run")),
                            JSON.valueToTree(Map.of("answer", "fallback")));
            var nodes = new ArrayList<WorkflowPlan.Node>();
            nodes.add(first);
            if (downstream)
                nodes.add(
                        new WorkflowPlan.Node(
                                "result",
                                "generate.text",
                                "1",
                                JSON.createObjectNode(),
                                List.of(),
                                List.of(new WorkflowPlan.Binding("text", "first", "/answer"))));
            var plan =
                    new WorkflowPlan(nodes, downstream ? "result" : "first", 1, 128000, 120, null);
            return new ExecutionDefinitions.Publication(
                    "conditional",
                    "1",
                    ExecutionDefinitions.Mode.WORKFLOW,
                    leaf.inputSchema(),
                    leaf.resultSchema(),
                    new ExecutionDefinitions.Limits(128000, 120, 1, nodes.size()),
                    null,
                    new ExecutionDefinitions.Workflow(
                            plan,
                            List.of(
                                    new ExecutionDefinitions.InputBinding(
                                            "first", "text", "/text"))),
                    null);
        }

        String start(boolean downstream, String text) {
            publish(conditional(downstream));
            return (String)
                    executions
                            .submit(caller, "condition", request("conditional", "1", text), "")
                            .get("id");
        }

        String nodeId(String id, String name) {
            return base.db.queryForObject(
                    "SELECT node_id FROM agent_api_workflow_node WHERE workflow_id=? AND (node_id=?"
                            + " OR source_path=?)",
                    String.class,
                    id,
                    name,
                    name);
        }

        @Override
        String child(String id, String node) {
            return super.child(id, nodeId(id, node));
        }

        Map<String, Object> node(String id, String node) {
            return base.db.queryForMap(
                    "SELECT * FROM agent_api_workflow_node WHERE workflow_id=? AND node_id=?",
                    id,
                    nodeId(id, node));
        }

        Map<String, Object> dispatch(String id, String node, String text) {
            return ReflectionTestUtils.invokeMethod(
                    tasks,
                    "submitWorkflowNode",
                    id,
                    nodeId(id, node),
                    JSON.valueToTree(Map.of("text", text)));
        }

        String taskStatus(String id) {
            return (String) executions.view(caller, id).get("status");
        }

        long revision(String id) {
            return ((Number) executions.view(caller, id).get("revision")).longValue();
        }

        ApiWorkflows recovered() {
            var value = coordinator();
            ReflectionTestUtils.setField(value, "executions", definitions);
            return value;
        }
    }

    @Test
    void skippedOutputFeedsDownstreamAndSurvivesCoordinatorRecreation() throws Exception {
        try (var f = new Fixture()) {
            String id = f.start(true, "skip");
            f.flows.scan();
            var first = f.node(id, "first");
            assertEquals("SKIPPED", first.get("status"));
            assertEquals("CONDITION_FALSE", first.get("skip_reason"));
            assertNull(first.get("task_id"));
            assertTrue(((Number) first.get("finished_at")).longValue() > 0);
            assertEquals(
                    JSON.valueToTree(Map.of("answer", "fallback")),
                    JSON.readTree((String) first.get("result_json")));
            assertEquals(1, f.count("agent_run"));
            assertEquals(
                    "fallback",
                    JSON.readTree(f.base.store.run(f.run(f.child(id, "result"))).text())
                            .path("text")
                            .asText());
            f.complete(id, "result", "{\"answer\":\"final\"}");
            f.recovered().scan();
            assertEquals("COMPLETED", f.taskStatus(id));
            assertEquals(
                    "final",
                    ((JsonNode) f.executions.result(f.caller, id).get("data"))
                            .path("answer")
                            .asText());
            assertEquals(1, f.count("agent_run"));
        }
    }

    @Test
    void allSkippedCompletesWithoutRunEvenWhenTheApplicationQueueIsFull() throws Exception {
        try (var f = new Fixture()) {
            var client = f.access.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            client.grants(),
                            client.scopes(),
                            1,
                            1,
                            1000,
                            1000000,
                            120),
                    "test");
            String id = f.start(false, "skip");
            f.tasks.submit(
                    f.caller,
                    "fills-queue",
                    new ApiTasks.Request(
                            "generate.text",
                            "1",
                            JSON.valueToTree(Map.of("text", "busy")),
                            JSON.createObjectNode()));
            f.flows.scan();
            assertEquals("COMPLETED", f.taskStatus(id));
            assertEquals(1, f.count("agent_run"));
            assertNull(f.child(id, "first"));
            assertEquals(
                    "fallback",
                    ((JsonNode) f.executions.result(f.caller, id).get("data"))
                            .path("answer")
                            .asText());
        }
    }

    @Test
    void trueConditionExecutesAndDirectDispatchCannotForgeTheAssembledInputOrBypassFalse()
            throws Exception {
        for (String input : List.of("skip", "run"))
            try (var f = new Fixture()) {
                String id = f.start(false, input);
                f.base.db.update(
                        "UPDATE agent_api_workflow SET status='RUNNING' WHERE workflow_id=?", id);
                assertEquals(
                        "WORKFLOW_INPUT_MISMATCH",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.dispatch(
                                                        id,
                                                        "first",
                                                        input.equals("run") ? "skip" : "run"))
                                .code);
                assertEquals(0, f.count("agent_run"));
                if (input.equals("skip"))
                    assertEquals(
                            "WORKFLOW_CONDITION_FALSE",
                            assertThrows(ApiProblem.class, () -> f.dispatch(id, "first", input))
                                    .code);
                else {
                    assertNotNull(f.dispatch(id, "first", input).get("id"));
                    assertEquals(1, f.count("agent_run"));
                    f.complete(id, "first", "{\"answer\":\"actual\"}");
                }
                f.flows.scan();
                assertEquals("COMPLETED", f.taskStatus(id));
                assertEquals(input.equals("run") ? 1 : 0, f.count("agent_run"));
                if (input.equals("skip"))
                    assertEquals(
                            "WORKFLOW_NOT_RUNNING",
                            assertThrows(ApiProblem.class, () -> f.dispatch(id, "first", input))
                                    .code);
            }
    }

    @Test
    void directDispatchCannotSkipUnfinishedDependenciesAndRevocationStillFencesFalseBranches()
            throws Exception {
        try (var f = new Fixture()) {
            String id = f.start(true, "skip");
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='RUNNING' WHERE workflow_id=?", id);
            assertEquals(
                    "WORKFLOW_DEPENDENCY_NOT_READY",
                    assertThrows(ApiProblem.class, () -> f.dispatch(id, "result", "forged")).code);
            assertEquals(0, f.count("agent_run"));
            f.revokeTop();
            f.flows.scan();
            assertEquals("FAILED", f.taskStatus(id));
            assertNull(f.node(id, "first").get("result_json"));
            assertNull(f.node(id, "first").get("skip_reason"));
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void cancelledSkipCannotSatisfyDependenciesAndExpiredTasksCannotManufactureFallbackSuccess()
            throws Exception {
        for (boolean expired : List.of(false, true))
            try (var f = new Fixture()) {
                String id = f.start(true, "skip");
                if (expired)
                    f.base.db.update(
                            "UPDATE agent_api_workflow SET deadline=1 WHERE workflow_id=?", id);
                else f.executions.cancel(f.caller, id, f.revision(id), "cancel");
                f.flows.scan();
                assertEquals(expired ? "EXPIRED" : "CANCELLED", f.taskStatus(id));
                assertEquals(0, f.count("agent_run"));
                for (String node : List.of("first", "result")) {
                    var row = f.node(id, node);
                    assertEquals("SKIPPED", row.get("status"));
                    assertNull(row.get("result_json"));
                    assertNull(row.get("skip_reason"));
                }
                assertEquals(
                        "TASK_HAS_NO_RESULT",
                        assertThrows(ApiProblem.class, () -> f.executions.result(f.caller, id))
                                .code);
            }
    }

    @Test
    void finalFallbackAndCancelSerializeWithoutLateChildren() throws Exception {
        for (boolean cancelFirst : List.of(false, true))
            try (var f = new Fixture();
                    var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                String id = f.start(false, "skip");
                var pending = new java.util.concurrent.atomic.AtomicReference<Future<?>>();
                var entered = new CountDownLatch(1);
                f.base.store.transaction(
                        () -> {
                            if (cancelFirst)
                                f.executions.cancel(f.caller, id, f.revision(id), "first");
                            else f.flows.scan();
                            pending.set(
                                    pool.submit(
                                            () -> {
                                                entered.countDown();
                                                if (cancelFirst) f.recovered().scan();
                                                else
                                                    f.executions.cancel(
                                                            f.caller, id, f.revision(id), "late");
                                            }));
                            try {
                                assertTrue(entered.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                throw new AssertionError(e);
                            }
                            return true;
                        });
                pending.get().get(10, TimeUnit.SECONDS);
                assertEquals(cancelFirst ? "CANCELLED" : "COMPLETED", f.taskStatus(id));
                assertEquals(0, f.count("agent_run"));
                assertEquals(
                        cancelFirst ? null : "CONDITION_FALSE",
                        f.node(id, "first").get("skip_reason"));
            }
    }

    @Test
    void rollbackUndoesSkippedFactsAndFinalCompletionTogether() throws Exception {
        try (var f = new Fixture()) {
            String id = f.start(false, "skip");
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.flows.scan();
                                        assertEquals("COMPLETED", f.taskStatus(id));
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals("QUEUED", f.taskStatus(id));
            assertEquals("WAITING", f.node(id, "first").get("status"));
            assertNull(f.node(id, "first").get("result_json"));
            f.flows.scan();
            assertEquals("COMPLETED", f.taskStatus(id));
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void legacyV2RejectsConditionsEvenThroughTheInternalTypedSubmitEntry() throws Exception {
        try (var f = new Fixture()) {
            var plan = f.conditional(false).workflow().template();
            assertEquals(
                    "WORKFLOW_EXTENSIONS_UNSUPPORTED",
                    assertThrows(ApiProblem.class, () -> f.submit(plan)).code);
            assertEquals(0, f.count("agent_api_workflow"));
        }
    }

    @Test
    void oldCompletedNodeFactsAreBackfilledFromValidatedChildrenAndKeepTheirActualFinishTime()
            throws Exception {
        try (var f = new ApiWorkflowsTest.Fixture()) {
            String id = f.submit(ApiWorkflowsTest.chain());
            f.flows.scan();
            f.complete(id, "a", "{\"answer\":\"next\"}");
            f.flows.scan();
            f.complete(id, "b", "{\"answer\":\"old result\"}");
            long finished =
                    f.base.db.queryForObject(
                            "SELECT finished_at FROM agent_run WHERE run_id=?",
                            Long.class,
                            f.run(f.child(id, "b")));
            f.base.db.update(
                    "UPDATE agent_api_workflow_node SET"
                        + " status='COMPLETED',result_json=NULL,finished_at=0 WHERE workflow_id=?",
                    id);
            f.base.db.update(
                    "UPDATE agent_api_workflow SET deadline=? WHERE workflow_id=?", finished, id);
            f.coordinator().scan();
            assertEquals("COMPLETED", f.status(id));
            assertEquals(
                    finished, ((Number) f.flows.view(f.caller, id).get("finished_at")).longValue());
            assertEquals(
                    "old result",
                    ((JsonNode) f.flows.result(f.caller, id).get("data")).path("answer").asText());
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                    + " (source_path IS NOT NULL OR skip_reason IS NOT NULL)",
                            Integer.class,
                            id));
        }
    }

    @Test
    void recoveryUsesEveryNodeFinishTimeAndDoesNotConvertLateWorkIntoSuccess() throws Exception {
        for (boolean late : List.of(false, true))
            try (var f = new Fixture()) {
                String id = f.start(true, "skip");
                f.flows.scan();
                long skipped = ((Number) f.node(id, "first").get("finished_at")).longValue();
                f.complete(id, "result", "{\"answer\":\"finished\"}");
                long completed =
                        f.base.db.queryForObject(
                                "SELECT finished_at FROM agent_run WHERE run_id=?",
                                Long.class,
                                f.run(f.child(id, "result")));
                long last = Math.max(skipped, completed);
                f.base.db.update(
                        "UPDATE agent_api_workflow SET deadline=? WHERE workflow_id=?",
                        late ? last - 1 : last,
                        id);
                f.recovered().scan();
                assertEquals(late ? "EXPIRED" : "COMPLETED", f.taskStatus(id));
                if (!late)
                    assertEquals(
                            last,
                            ((Number) f.executions.view(f.caller, id).get("finished_at"))
                                    .longValue());
                assertEquals(1, f.count("agent_run"));
                assertEquals("CONDITION_FALSE", f.node(id, "first").get("skip_reason"));
            }
    }
}
