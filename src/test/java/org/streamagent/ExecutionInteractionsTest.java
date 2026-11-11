package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.output.ApiEventNotifications;

import java.util.*;
import java.util.concurrent.*;

class ExecutionInteractionsTest {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static class Fixture extends ConditionalWorkflowExecutionTest.Fixture {
        final ExecutionInteractions interactions;
        final ExecutionEventJournal journal;

        Fixture() throws Exception {
            interactions = service(flows);
            journal =
                    new ExecutionEventJournal(
                            base.db, access, base.store, mock(ApiEventNotifications.class));
            ReflectionTestUtils.setField(flows, "eventJournal", journal);
        }

        ExecutionInteractions service(ApiWorkflows coordinator) {
            return new ExecutionInteractions(
                    base.db,
                    access,
                    coordinator,
                    definitions,
                    base.store,
                    (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"));
        }

        ExecutionDefinitions.Publication publication(boolean finalHuman, boolean parallel) {
            var capability = access.definition("generate.text", "1", true).capability();
            var human =
                    new WorkflowPlan.HumanInput(
                            "Review candidate",
                            finalHuman ? capability.resultSchema() : capability.inputSchema(),
                            3600);
            var nodes = new ArrayList<WorkflowPlan.Node>();
            if (finalHuman) {
                nodes.add(
                        new WorkflowPlan.Node(
                                "first",
                                "generate.text",
                                "1",
                                JSON.valueToTree(Map.of("text", "draft")),
                                List.of(),
                                List.of()));
                nodes.add(
                        new WorkflowPlan.Node(
                                "review",
                                null,
                                null,
                                JSON.valueToTree(Map.of("question", "PRIVATE_REQUEST")),
                                List.of(),
                                List.of(new WorkflowPlan.Binding("candidate", "first", "/answer")),
                                null,
                                null,
                                null,
                                human));
            } else {
                nodes.add(
                        new WorkflowPlan.Node(
                                "review",
                                null,
                                null,
                                JSON.valueToTree(Map.of("question", "PRIVATE_REQUEST")),
                                List.of(),
                                List.of(),
                                null,
                                null,
                                null,
                                human));
                if (parallel)
                    nodes.add(
                            new WorkflowPlan.Node(
                                    "first",
                                    "generate.text",
                                    "1",
                                    JSON.valueToTree(Map.of("text", "parallel")),
                                    List.of(),
                                    List.of()));
                nodes.add(
                        new WorkflowPlan.Node(
                                "result",
                                "generate.text",
                                "1",
                                JSON.createObjectNode(),
                                parallel ? List.of("first") : List.of(),
                                List.of(new WorkflowPlan.Binding("text", "review", "/text"))));
            }
            return new ExecutionDefinitions.Publication(
                    "interactive",
                    "1",
                    ExecutionDefinitions.Mode.WORKFLOW,
                    capability.inputSchema(),
                    capability.resultSchema(),
                    new ExecutionDefinitions.Limits(
                            128000, 120, parallel ? 2 : 1, nodes.size(), 3600),
                    null,
                    new ExecutionDefinitions.Workflow(
                            new WorkflowPlan(
                                    nodes,
                                    finalHuman ? "review" : "result",
                                    parallel ? 2 : 1,
                                    128000,
                                    120,
                                    null),
                            List.of()),
                    null);
        }

        String twoHumans(boolean serial, boolean invalidBinding) {
            var leaf = access.definition("generate.text", "1", true).capability();
            var human = new WorkflowPlan.HumanInput("Review", leaf.inputSchema(), 3600);
            var first =
                    new WorkflowPlan.Node(
                            "review",
                            null,
                            null,
                            JSON.createObjectNode(),
                            List.of(),
                            List.of(),
                            null,
                            null,
                            null,
                            human);
            var second =
                    new WorkflowPlan.Node(
                            "review2",
                            null,
                            null,
                            JSON.createObjectNode(),
                            List.of(),
                            serial
                                    ? List.of(
                                            new WorkflowPlan.Binding(
                                                    "candidate",
                                                    "review",
                                                    invalidBinding ? "/missing" : "/text"))
                                    : List.of(),
                            null,
                            null,
                            null,
                            human);
            var result =
                    new WorkflowPlan.Node(
                            "result",
                            "generate.text",
                            "1",
                            JSON.createObjectNode(),
                            List.of("review2"),
                            List.of(new WorkflowPlan.Binding("text", "review", "/text")));
            var plan =
                    new WorkflowPlan(
                            List.of(first, second, result), "result", 1, 128000, 120, null);
            publish(
                    new ExecutionDefinitions.Publication(
                            "two-humans",
                            "1",
                            ExecutionDefinitions.Mode.WORKFLOW,
                            leaf.inputSchema(),
                            leaf.resultSchema(),
                            new ExecutionDefinitions.Limits(128000, 120, 1, 3, 7200),
                            null,
                            new ExecutionDefinitions.Workflow(plan, List.of()),
                            null));
            String id = start("two-humans");
            flows.scan();
            return id;
        }

        Map<String, Object> forNode(String id, String node) {
            String interaction =
                    base.db.queryForObject(
                            "SELECT interaction_id FROM agent_api_workflow_node WHERE workflow_id=?"
                                    + " AND node_id=?",
                            String.class,
                            id,
                            nodeId(id, node));
            return interactions.view(caller, id, interaction);
        }

        Map<String, Object> respond(String id, Map<String, Object> item, String text, String key) {
            return interactions.respond(
                    caller,
                    id,
                    (String) item.get("id"),
                    ((Number) item.get("revision")).longValue(),
                    (String) item.get("request_hash"),
                    JSON.valueToTree(Map.of("text", text)),
                    key);
        }

        String begin(boolean last, boolean parallel) {
            publish(publication(last, parallel));
            String id = start("interactive");
            flows.scan();
            return id;
        }

        Map<String, Object> interaction(String id) {
            @SuppressWarnings("unchecked")
            var items = (List<Map<String, Object>>) interactions.list(caller, id).get("items");
            assertEquals(1, items.size());
            return items.getFirst();
        }

        Map<String, Object> answer(String id, String text, String key) {
            var item = interaction(id);
            return interactions.respond(
                    caller,
                    id,
                    (String) item.get("id"),
                    ((Number) item.get("revision")).longValue(),
                    (String) item.get("request_hash"),
                    JSON.valueToTree(Map.of("text", text)),
                    key);
        }

        Map<String, Object> parent(String id) {
            return base.db.queryForMap("SELECT * FROM agent_api_workflow WHERE workflow_id=?", id);
        }

        List<JsonNode> events(String id) {
            return base.db.query(
                    "SELECT data_json FROM agent_execution_event WHERE task_id=? ORDER BY"
                            + " event_seq",
                    (r, n) -> access.decode(r.getString(1), JsonNode.class),
                    id);
        }

        ApiWorkflows restart() {
            var next = recovered();
            ReflectionTestUtils.setField(next, "eventJournal", journal);
            return next;
        }
    }

    @Test
    void waitingHasNoRunAndAnAnswerSurvivesCoordinatorRecreationAndFeedsOnlyOneChild()
            throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(false, false);
            var item = f.interaction(id);
            assertEquals("PENDING", item.get("state"));
            assertEquals(0, f.count("agent_run"));
            assertEquals("AWAITING_INPUT", f.node(id, "review").get("status"));
            assertTrue(((Number) f.parent(id).get("waiting_since")).longValue() > 0);
            assertNull(f.executions.view(f.caller, id).get("execution_deadline"));
            var restarted = f.restart();
            restarted.scan();
            assertEquals(item, f.service(restarted).view(f.caller, id, (String) item.get("id")));
            assertEquals(1, f.count("agent_execution_interaction"));
            var receipt = f.answer(id, "PRIVATE_REPLY", "answer");
            assertEquals(2L, receipt.get("accepted_revision"));
            assertEquals(0, f.count("agent_run"));
            restarted.scan();
            restarted.scan();
            assertEquals(1, f.count("agent_run"));
            assertEquals(
                    "PRIVATE_REPLY",
                    JSON.readTree(f.base.store.run(f.run(f.child(id, "result"))).text())
                            .path("text")
                            .asText());
            f.complete(id, "result", "{\"answer\":\"done\"}");
            restarted.scan();
            assertEquals("COMPLETED", f.taskStatus(id));
            var replay =
                    f.interactions.respond(
                            f.caller,
                            id,
                            (String) item.get("id"),
                            1,
                            (String) item.get("request_hash"),
                            JSON.valueToTree(Map.of("text", "PRIVATE_REPLY")),
                            "answer");
            assertEquals(
                    JSON.readTree(JSON.writeValueAsString(receipt)),
                    JSON.readTree(JSON.writeValueAsString(replay)));
            assertEquals(1, f.count("agent_execution_interaction_command"));
            var events = f.events(id);
            assertTrue(
                    events.stream()
                            .anyMatch(e -> e.path("type").asText().equals("node.awaiting_input")));
            for (var e : events) {
                assertFalse(e.toString().contains("PRIVATE_REQUEST"));
                assertFalse(e.toString().contains("PRIVATE_REPLY"));
            }
        }
    }

    @Test
    void humanResultCanFinishTheParentWithoutAnotherModelAndWrongSchemaDoesNotMutate()
            throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(true, false);
            assertEquals(1, f.count("agent_run"));
            f.complete(id, "first", "{\"answer\":\"candidate\"}");
            f.flows.scan();
            var item = f.interaction(id);
            assertEquals("candidate", ((JsonNode) item.get("request")).path("candidate").asText());
            assertEquals(
                    "INTERACTION_RESPONSE_INVALID",
                    assertThrows(ApiProblem.class, () -> f.answer(id, "wrong", "wrong")).code);
            assertEquals("PENDING", f.interaction(id).get("state"));
            assertEquals(0, f.count("agent_execution_interaction_command"));
            f.interactions.respond(
                    f.caller,
                    id,
                    (String) item.get("id"),
                    1,
                    (String) item.get("request_hash"),
                    JSON.valueToTree(Map.of("answer", "reviewed")),
                    "correct");
            f.restart().scan();
            assertEquals("COMPLETED", f.taskStatus(id));
            assertEquals(
                    "reviewed",
                    ((JsonNode) f.executions.result(f.caller, id).get("data"))
                            .path("answer")
                            .asText());
            assertEquals(1, f.count("agent_run"));
        }
    }

    @Test
    void requestHashAndCasAreCheckedAndHumanNodesCannotBeDispatchedAsRuns() throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(false, false);
            var item = f.interaction(id);
            String interaction = (String) item.get("id"), hash = (String) item.get("request_hash");
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    f.caller,
                                                    id,
                                                    interaction,
                                                    0,
                                                    hash,
                                                    JSON.valueToTree(Map.of("text", "yes")),
                                                    "stale"))
                            .code);
            assertEquals(
                    "INTERACTION_REQUEST_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    f.caller,
                                                    id,
                                                    interaction,
                                                    1,
                                                    "0".repeat(64),
                                                    JSON.valueToTree(Map.of("text", "yes")),
                                                    "wrong-request"))
                            .code);
            assertEquals(
                    "WORKFLOW_HUMAN_INPUT_REQUIRED",
                    assertThrows(ApiProblem.class, () -> f.dispatch(id, "review", "forged")).code);
            assertEquals(0, f.count("agent_run"));
            f.answer(id, "yes", "accepted");
            assertEquals(
                    "INTERACTION_NOT_PENDING",
                    assertThrows(ApiProblem.class, () -> f.answer(id, "changed", "different"))
                            .code);
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    f.caller,
                                                    id,
                                                    interaction,
                                                    1,
                                                    hash,
                                                    JSON.valueToTree(Map.of("text", "changed")),
                                                    "accepted"))
                            .code);
        }
    }

    @Test
    void ownershipScopeAndCredentialRotationAreIndependentFromAcceptedAnswers() throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(false, false);
            var item = f.interaction(id);
            String interaction = (String) item.get("id"), hash = (String) item.get("request_hash");
            f.client("beta");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:respond");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.interactions.view(other, id, interaction))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    other,
                                                    id,
                                                    interaction,
                                                    1,
                                                    hash,
                                                    JSON.valueToTree(Map.of("text", "yes")),
                                                    "other"))
                            .status);
            var read =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:read"), System.currentTimeMillis() + 60000),
                            "test");
            var reader = f.access.authenticate(read.apiKey(), "tasks:read");
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    reader,
                                                    id,
                                                    interaction,
                                                    1,
                                                    hash,
                                                    JSON.valueToTree(Map.of("text", "yes")),
                                                    "read-only"))
                            .status);
            f.access.revoke("alpha", f.credential.credential().id(), "test");
            assertEquals(
                    401,
                    assertThrows(ApiProblem.class, () -> f.answer(id, "yes", "old-key")).status);
            var fresh = f.access.authenticate(f.key("alpha").apiKey(), "tasks:respond");
            var receipt =
                    f.interactions.respond(
                            fresh,
                            id,
                            interaction,
                            1,
                            hash,
                            JSON.valueToTree(Map.of("text", "yes")),
                            "new-key");
            f.revokeTop();
            f.flows.scan();
            assertEquals("FAILED", f.executions.view(fresh, id).get("status"));
            assertEquals(
                    JSON.readTree(JSON.writeValueAsString(receipt)),
                    JSON.readTree(
                            JSON.writeValueAsString(
                                    f.interactions.respond(
                                            fresh,
                                            id,
                                            interaction,
                                            1,
                                            hash,
                                            JSON.valueToTree(Map.of("text", "yes")),
                                            "new-key"))));
        }
    }

    @Test
    void waitPausesOnlyExecutionBudgetAndResumeCapsChildDeadline() throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(false, false);
            var before = f.parent(id);
            long active = ((Number) before.get("execution_deadline")).longValue(),
                    since = ((Number) before.get("waiting_since")).longValue();
            // Advance the paused interval without sleeping or changing the available active budget.
            f.base.db.update(
                    "UPDATE agent_api_workflow SET execution_deadline=?,waiting_since=? WHERE"
                            + " workflow_id=?",
                    active - 180000,
                    since - 180000,
                    id);
            f.restart().scan();
            assertEquals("RUNNING", f.taskStatus(id));
            assertEquals(0, f.count("agent_run"));
            f.answer(id, "continue", "resume");
            var resumed = f.parent(id);
            assertEquals(0, ((Number) resumed.get("waiting_since")).longValue());
            assertTrue(((Number) resumed.get("execution_deadline")).longValue() >= active);
            f.flows.scan();
            long deadline =
                    f.base.db.queryForObject(
                            "SELECT deadline FROM agent_api_task WHERE task_id=?",
                            Long.class,
                            f.child(id, "result"));
            assertTrue(deadline <= ((Number) resumed.get("execution_deadline")).longValue());
            assertTrue(deadline < ((Number) resumed.get("deadline")).longValue());
        }
    }

    @Test
    void parallelWorkConsumesActiveBudgetWhileAHumanAnswerIsPending() throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(false, true);
            assertEquals(1, f.count("agent_run"));
            assertEquals(0, ((Number) f.parent(id).get("waiting_since")).longValue());
            f.base.db.update(
                    "UPDATE agent_api_workflow SET execution_deadline=1 WHERE workflow_id=?", id);
            f.flows.scan();
            assertEquals("EXPIRED", f.taskStatus(id));
            assertEquals("EXPIRED", f.interaction(id).get("state"));
            assertNull(f.child(id, "result"));
        }
    }

    @Test
    void expiredOrCancelledRequestsCannotBeAnsweredAndRevocationClosesTheWaitingRequest()
            throws Exception {
        for (String outcome : List.of("timeout", "total", "cancel", "revoke"))
            try (var f = new Fixture()) {
                String id = f.begin(false, false);
                switch (outcome) {
                    case "timeout" ->
                            f.base.db.update(
                                    "UPDATE agent_execution_interaction SET expires_at=1 WHERE"
                                            + " workflow_id=?",
                                    id);
                    case "total" ->
                            f.base.db.update(
                                    "UPDATE agent_api_workflow SET deadline=1 WHERE workflow_id=?",
                                    id);
                    case "cancel" -> f.executions.cancel(f.caller, id, f.revision(id), "cancel");
                    case "revoke" -> f.revokeTop();
                }
                if (Set.of("timeout", "total").contains(outcome))
                    assertEquals(
                            "INTERACTION_EXPIRED",
                            assertThrows(ApiProblem.class, () -> f.answer(id, "late", "late"))
                                    .code);
                f.restart().scan();
                assertEquals(
                        Set.of("timeout", "total").contains(outcome) ? "EXPIRED" : "CANCELLED",
                        f.interaction(id).get("state"));
                assertEquals(
                        "INTERACTION_NOT_PENDING",
                        assertThrows(ApiProblem.class, () -> f.answer(id, "late", "late-again"))
                                .code);
                assertEquals(0, f.count("agent_run"));
            }
    }

    @Test
    void answeringRollbackKeepsTheSamePendingRequestAndNoWakeupCommand() throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(false, false);
            var item = f.interaction(id);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.answer(id, "rolled back", "rollback");
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(item, f.interaction(id));
            assertEquals("AWAITING_INPUT", f.node(id, "review").get("status"));
            assertEquals(0, f.count("agent_execution_interaction_command"));
            assertTrue(((Number) f.parent(id).get("waiting_since")).longValue() > 0);
            f.answer(id, "committed", "retry");
            f.flows.scan();
            assertEquals(1, f.count("agent_run"));
        }
    }

    @Test
    void concurrentAnswersSerializeAndCannotReplaceTheWinningResponse() throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = f.begin(false, false);
            var item = f.interaction(id);
            var futures = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 4; i++) {
                int n = i;
                futures.add(
                        pool.submit(
                                () -> {
                                    try {
                                        f.interactions.respond(
                                                f.caller,
                                                id,
                                                (String) item.get("id"),
                                                1,
                                                (String) item.get("request_hash"),
                                                JSON.valueToTree(Map.of("text", "reply-" + n)),
                                                "reply-" + n);
                                        return true;
                                    } catch (ApiProblem rejected) {
                                        assertEquals("INTERACTION_NOT_PENDING", rejected.code);
                                        return false;
                                    }
                                }));
            }
            int accepted = 0;
            for (var future : futures) if (future.get(10, TimeUnit.SECONDS)) accepted++;
            assertEquals(1, accepted);
            assertEquals(1, f.count("agent_execution_interaction_command"));
            f.flows.scan();
            assertEquals(1, f.count("agent_run"));
        }
    }

    @Test
    void lateChildCompletionCannotUseTheLongHumanWaitTtlToClaimSuccess() throws Exception {
        try (var f = new Fixture()) {
            String id = f.begin(false, false);
            f.answer(id, "go", "go");
            f.flows.scan();
            String child = f.child(id, "result");
            f.complete(id, "result", "{\"answer\":\"late\"}");
            long deadline =
                    f.base.db.queryForObject(
                            "SELECT deadline FROM agent_api_task WHERE task_id=?",
                            Long.class,
                            child);
            f.base.db.update(
                    "UPDATE agent_run SET finished_at=? WHERE run_id=?",
                    deadline + 1,
                    f.run(child));
            f.flows.scan();
            assertEquals("FAILED", f.taskStatus(id));
        }
    }

    @Test
    void eachAnswerImmediatelyPreservesPauseWhenAnotherHumanStillBlocksAllExecution()
            throws Exception {
        for (boolean serial : List.of(false, true))
            try (var f = new Fixture()) {
                String id = f.twoHumans(serial, false);
                var first = f.forNode(id, "review");
                assertEquals(serial ? 1 : 2, f.count("agent_execution_interaction"));
                f.respond(id, first, "first reply", "first");
                // No coordinator scan: the answer transaction creates the next request and pauses.
                assertEquals(2, f.count("agent_execution_interaction"));
                assertTrue(((Number) f.parent(id).get("waiting_since")).longValue() > 0);
                assertEquals(0, f.count("agent_run"));
                var second = f.forNode(id, "review2");
                assertEquals("PENDING", second.get("state"));
                if (serial)
                    assertEquals(
                            "first reply",
                            ((JsonNode) second.get("request")).path("candidate").asText());
                var state = f.parent(id);
                f.base.db.update(
                        "UPDATE agent_api_workflow SET execution_deadline=?,waiting_since=? WHERE"
                                + " workflow_id=?",
                        ((Number) state.get("execution_deadline")).longValue() - 180000,
                        ((Number) state.get("waiting_since")).longValue() - 180000,
                        id);
                f.restart().scan();
                assertEquals("RUNNING", f.taskStatus(id));
                f.respond(id, second, "second reply", "second");
                assertEquals(0, ((Number) f.parent(id).get("waiting_since")).longValue());
                f.flows.scan();
                assertEquals(1, f.count("agent_run"));
                assertEquals(
                        "first reply",
                        JSON.readTree(f.base.store.run(f.run(f.child(id, "result"))).text())
                                .path("text")
                                .asText());
            }
    }

    @Test
    void invalidNextRequestFailsTheParentWithoutLosingTheAcceptedAnswer() throws Exception {
        try (var f = new Fixture()) {
            String id = f.twoHumans(true, true);
            var first = f.forNode(id, "review");
            var receipt = f.respond(id, first, "valid response", "first");
            assertEquals("ANSWERED", f.forNode(id, "review").get("state"));
            assertEquals("FAILED", f.taskStatus(id));
            assertEquals(1, f.count("agent_execution_interaction_command"));
            assertEquals(0, f.count("agent_run"));
            assertEquals(
                    JSON.readTree(JSON.writeValueAsString(receipt)),
                    JSON.readTree(
                            JSON.writeValueAsString(
                                    f.respond(id, first, "valid response", "first"))));
        }
    }

    @Test
    void cancellationAndAnswerHaveOneSerializedOutcomeWithoutDispatchingLateWork()
            throws Exception {
        for (boolean cancelFirst : List.of(false, true))
            try (var f = new Fixture();
                    var pool = Executors.newVirtualThreadPerTaskExecutor()) {
                String id = f.begin(false, false);
                var item = f.interaction(id);
                var future = new java.util.concurrent.atomic.AtomicReference<Future<?>>();
                var entered = new CountDownLatch(1);
                f.base.store.transaction(
                        () -> {
                            if (cancelFirst)
                                f.executions.cancel(f.caller, id, f.revision(id), "cancel-first");
                            else f.respond(id, item, "accepted", "answer-first");
                            future.set(
                                    pool.submit(
                                            () -> {
                                                entered.countDown();
                                                if (cancelFirst)
                                                    assertEquals(
                                                            "INTERACTION_NOT_PENDING",
                                                            assertThrows(
                                                                            ApiProblem.class,
                                                                            () ->
                                                                                    f.respond(
                                                                                            id,
                                                                                            item,
                                                                                            "late",
                                                                                            "late"))
                                                                    .code);
                                                else
                                                    f.executions.cancel(
                                                            f.caller,
                                                            id,
                                                            f.revision(id),
                                                            "cancel-after");
                                            }));
                            try {
                                assertTrue(entered.await(5, TimeUnit.SECONDS));
                            } catch (InterruptedException interrupted) {
                                throw new AssertionError(interrupted);
                            }
                            return true;
                        });
                future.get().get(10, TimeUnit.SECONDS);
                assertEquals("CANCELLED", f.taskStatus(id));
                assertEquals(
                        cancelFirst ? "CANCELLED" : "ANSWERED", f.interaction(id).get("state"));
                f.flows.scan();
                assertEquals(0, f.count("agent_run"));
            }
    }

    @Test
    void sameAnswerCommandIsIdempotentUnderConcurrencyAndReadScopeIsRequiredForItsReceipt()
            throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            String id = f.begin(false, false);
            var item = f.interaction(id);
            var writeOnly =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:respond"), System.currentTimeMillis() + 60000),
                            "test");
            var principal = f.access.authenticate(writeOnly.apiKey(), "tasks:respond");
            assertEquals(
                    403,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    principal,
                                                    id,
                                                    (String) item.get("id"),
                                                    1,
                                                    (String) item.get("request_hash"),
                                                    JSON.valueToTree(Map.of("text", "yes")),
                                                    "write-only"))
                            .status);
            var futures = new ArrayList<Future<Map<String, Object>>>();
            for (int i = 0; i < 4; i++)
                futures.add(pool.submit(() -> f.respond(id, item, "same", "same")));
            var ids = new HashSet<Object>();
            for (var future : futures) ids.add(future.get(10, TimeUnit.SECONDS).get("command_id"));
            assertEquals(1, ids.size());
            assertEquals(1, f.count("agent_execution_interaction_command"));
        }
    }

    @Test
    void downtimeAfterAParallelChildFinishedReconstructsHumanWaitBeforeApplyingActiveExpiry()
            throws Exception {
        for (boolean answerBeforeScan : List.of(false, true))
            try (var f = new Fixture()) {
                String id = f.begin(false, true);
                var item = f.interaction(id);
                f.complete(id, "first", "{\"answer\":\"finished before downtime\"}");
                String child = f.child(id, "first");
                long now = f.base.store.now();
                // Preserve the order request-created < child-finished < execution-deadline <
                // recovery.
                f.base.db.update(
                        "UPDATE agent_api_workflow SET"
                                + " created_at=?,execution_deadline=?,waiting_since=0 WHERE"
                                + " workflow_id=?",
                        now - 240000,
                        now - 60000,
                        id);
                f.base.db.update(
                        "UPDATE agent_execution_interaction SET created_at=? WHERE workflow_id=?",
                        now - 230000,
                        id);
                f.base.db.update(
                        "UPDATE agent_run SET finished_at=? WHERE run_id=?",
                        now - 180000,
                        f.run(child));
                if (!answerBeforeScan) {
                    f.restart().scan();
                    assertEquals("RUNNING", f.taskStatus(id));
                    assertEquals(
                            now - 180000, ((Number) f.parent(id).get("waiting_since")).longValue());
                }
                f.respond(id, item, "continue", "recovered");
                assertTrue(
                        ((Number) f.parent(id).get("execution_deadline")).longValue()
                                > f.base.store.now());
                f.restart().scan();
                assertEquals(2, f.count("agent_run"));
                assertNotNull(f.child(id, "result"));
            }
    }
}
