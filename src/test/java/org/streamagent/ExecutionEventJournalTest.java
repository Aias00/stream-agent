package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.infrastructure.output.ApiEventNotifications;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

/** Real parent/child transactions; no model requests or Docker processes. */
class ExecutionEventJournalTest {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static final class Fixture extends ExecutionTasksTest.Fixture {
        final ApiEventNotifications eventNotifications = mock(ApiEventNotifications.class);
        final ExecutionEventJournal journal;

        Fixture() throws Exception {
            journal = new ExecutionEventJournal(base.db, access, base.store, eventNotifications);
            ReflectionTestUtils.setField(flows, "eventJournal", journal);
        }

        ApiWorkflows restart() {
            var next = coordinator();
            ReflectionTestUtils.setField(next, "executions", definitions);
            ReflectionTestUtils.setField(next, "dynamic", engine);
            ReflectionTestUtils.setField(next, "eventJournal", journal);
            return next;
        }

        void team() {
            agents.create(
                    new AgentConfiguration.Configuration(
                            "planner",
                            0,
                            "Planner",
                            "PRIVATE_SYSTEM_PROMPT",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of(),
                            1,
                            0,
                            0),
                    "test");
            access.register(
                    new ApiAccess.Capability(
                            "plan",
                            "1",
                            "planner",
                            DynamicProtocol.inputSchema(),
                            DynamicProtocol.decisionSchema(),
                            120),
                    "test");
            var client = access.client("alpha");
            var grants = new HashSet<>(client.grants());
            grants.add("plan@1");
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            grants,
                            client.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "test");
            var leaf = access.definition("generate.text", "1", true).capability();
            publish(
                    new ExecutionDefinitions.Publication(
                            "team",
                            "1",
                            ExecutionDefinitions.Mode.MULTI_AGENT,
                            leaf.inputSchema(),
                            leaf.resultSchema(),
                            new ExecutionDefinitions.Limits(256000, 120, 2, 4),
                            null,
                            null,
                            new ExecutionDefinitions.MultiAgent(
                                    new ExecutionDefinitions.CapabilityRef("plan", "1"),
                                    List.of(
                                            new ExecutionDefinitions.Member(
                                                    "research",
                                                    "Member",
                                                    new ExecutionDefinitions.CapabilityRef(
                                                            "generate.text", "1"),
                                                    "/answer")),
                                    2)));
        }

        List<JsonNode> events(String id) {
            return base.db.query(
                    "SELECT data_json FROM agent_execution_event WHERE task_id=? ORDER BY"
                            + " event_seq",
                    (row, n) -> access.decode(row.getString(1), JsonNode.class),
                    id);
        }

        List<String> types(String id) {
            return events(id).stream().map(event -> event.path("type").asText()).toList();
        }

        long high(String id) {
            return base.db.queryForObject(
                    "SELECT event_seq FROM agent_api_workflow WHERE workflow_id=?", Long.class, id);
        }

        void assertJournal(String id) {
            var events = events(id);
            assertEquals(high(id), events.size());
            for (int i = 0; i < events.size(); i++) {
                var event = events.get(i);
                assertEquals("3", event.path("protocol_version").asText());
                assertEquals(id, event.path("task_id").asText());
                assertEquals(Integer.toString(i + 1), event.path("sequence").asText());
                assertEquals(id + ":" + (i + 1), event.path("event_id").asText());
                assertTrue(event.path("task_revision").asLong() > 0);
                assertTrue(event.path("occurred_at").asLong() > 0);
                String encoded = event.toString();
                for (String privateValue :
                        List.of(
                                "PRIVATE_INPUT",
                                "PRIVATE_RESULT",
                                "PRIVATE_SYSTEM_PROMPT",
                                "PRIVATE_REFERENCE",
                                "business_reference",
                                "systemPrompt",
                                "runtime_state_json"))
                    assertFalse(encoded.contains(privateValue), encoded);
            }
        }

        void forgetHistory(String id) {
            base.db.update("DELETE FROM agent_execution_event WHERE task_id=?", id);
            base.db.update(
                    "UPDATE agent_api_workflow SET"
                        + " event_seq=0,event_floor=0,event_projection_json=NULL,events_expires_at=NULL"
                        + " WHERE workflow_id=?",
                    id);
        }
    }

    @Test
    void
            rolledBackCreationLeavesNeitherEventsNorNotificationAndCommittedCreationHasContinuousSequences()
                    throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.single("1"));
            var rolledBack = new AtomicReference<String>();
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        rolledBack.set(f.start("answer"));
                                        assertEquals(
                                                List.of("task.accepted", "node.waiting"),
                                                f.types(rolledBack.get()));
                                        verifyNoInteractions(f.eventNotifications);
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(0, f.count("agent_execution_event"));
            assertEquals(0, f.count("agent_api_workflow"));
            verifyNoInteractions(f.eventNotifications);
            String id = f.start("answer");
            f.assertJournal(id);
            verify(f.eventNotifications).committed(id, 2);
            var view = f.executions.view(f.caller, id);
            assertEquals("2", view.get("event_sequence"));
            assertEquals(id + ":2", view.get("last_event_id"));
            @SuppressWarnings("unchecked")
            var links = (Map<String, String>) view.get("links");
            assertEquals("/api/v3/tasks/" + id + "/events", links.get("events"));
            assertEquals(links.get("events") + "/ws", links.get("websocket_events"));
            assertThrows(IllegalStateException.class, () -> f.journal.captureLocked(id));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void staticExecutionsProjectEveryChildCompletionBeforeTheParentAndRepeatedScansAreReadOnly(
            boolean workflow) throws Exception {
        try (var f = new Fixture()) {
            f.publish(workflow ? f.workflow() : f.single("1"));
            String id = f.start(workflow ? "chain" : "answer");
            assertEquals("task.accepted", f.types(id).getFirst());
            f.flows.scan();
            long dispatched = f.high(id);
            f.restart().scan();
            f.restart().scan();
            assertEquals(dispatched, f.high(id));
            if (workflow) {
                f.complete(id, "first", "{\"answer\":\"PRIVATE_RESULT\"}");
                f.restart().scan();
            }
            f.complete(id, "result", "{\"answer\":\"PRIVATE_RESULT\"}");
            f.restart().scan();
            var types = f.types(id);
            assertEquals("task.completed", types.getLast());
            assertEquals(workflow ? 2 : 1, types.stream().filter("node.completed"::equals).count());
            assertTrue(types.contains("task.running"));
            long finished = f.high(id);
            for (int i = 0; i < 3; i++) {
                f.restart().scan();
                f.executions.view(f.caller, id);
                f.executions.result(f.caller, id);
            }
            assertEquals(finished, f.high(id));
            f.assertJournal(id);
            assertNotNull(
                    f.base.db.queryForObject(
                            "SELECT events_expires_at FROM agent_api_workflow WHERE workflow_id=?",
                            Long.class,
                            id));
        }
    }

    @Test
    void dynamicPlannerMemberAndNextPlannerProgressArePublicButTheirPayloadsRemainPrivate()
            throws Exception {
        try (var f = new Fixture()) {
            f.team();
            var request =
                    new ExecutionTasks.Request(
                            "team",
                            "1",
                            JSON.valueToTree(Map.of("text", "PRIVATE_INPUT")),
                            JSON.valueToTree(Map.of("reference", "PRIVATE_REFERENCE")));
            String id =
                    (String) f.executions.submit(f.caller, "team-events", request, "").get("id");
            f.flows.scan();
            f.complete(
                    id,
                    "p1",
                    DynamicWorkflowEngineTest.delegate(
                            "research", Map.of("text", "PRIVATE_INPUT")));
            f.restart().scan();
            f.complete(id, "d1_1", "{\"answer\":\"PRIVATE_RESULT\"}");
            f.restart().scan();
            f.complete(id, "p2", DynamicWorkflowEngineTest.finish("PRIVATE_RESULT"));
            f.restart().scan();
            var events = f.events(id);
            assertEquals("task.completed", events.getLast().path("type").asText());
            assertEquals(
                    Set.of("p1", "d1_1", "p2"),
                    new HashSet<>(
                            events.stream()
                                    .filter(
                                            event ->
                                                    event.path("type")
                                                            .asText()
                                                            .equals("node.completed"))
                                    .map(event -> event.path("data").path("id").asText())
                                    .toList()));
            f.assertJournal(id);
            long finished = f.high(id);
            f.restart().scan();
            assertEquals(finished, f.high(id));
        }
    }

    @Test
    void cancelledParentsKeepChildProgressTerminalOrderingAndCannotBeChangedByAnotherApplication()
            throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.workflow());
            String id = f.start("chain");
            f.flows.scan();
            long sequence = f.high(id);
            f.client("beta");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            long revision = ((Number) f.executions.view(f.caller, id).get("revision")).longValue();
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.executions.view(other, id)).status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.executions.cancel(other, id, revision, "not-owned"))
                            .status);
            assertEquals(sequence, f.high(id));
            f.executions.cancel(f.caller, id, revision, "cancel");
            var types = f.types(id);
            assertTrue(types.contains("node.cancelled"));
            assertTrue(types.contains("node.skipped"));
            assertEquals("task.cancelled", types.getLast());
            long cancelled = f.high(id);
            f.executions.cancel(f.caller, id, revision, "cancel");
            f.restart().scan();
            assertEquals(cancelled, f.high(id));
            f.assertJournal(id);
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void failureAndExpiryProduceOneTerminalAfterAllAffectedNodes(boolean expired) throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.single("1"));
            String id = f.start("answer");
            if (expired)
                f.base.db.update(
                        "UPDATE agent_api_workflow SET deadline=0 WHERE workflow_id=?", id);
            else {
                f.flows.scan();
                f.complete(id, "result", "not valid JSON");
            }
            f.restart().scan();
            var types = f.types(id);
            assertEquals(expired ? "task.expired" : "task.failed", types.getLast());
            assertTrue(types.contains(expired ? "node.skipped" : "node.failed"));
            long terminal = f.high(id);
            f.restart().scan();
            assertEquals(terminal, f.high(id));
            f.assertJournal(id);
        }
    }

    @Test
    void anOuterRollbackOfDispatchRestoresNodeStateSequenceAndProjection() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.single("1"));
            String id = f.start("answer");
            long accepted = f.high(id);
            clearInvocations(f.eventNotifications);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.transaction(
                                    () -> {
                                        f.flows.scan();
                                        assertNotNull(f.child(id, "result"));
                                        assertTrue(f.high(id) > accepted);
                                        verifyNoInteractions(f.eventNotifications);
                                        throw new IllegalStateException("rollback dispatch");
                                    }));
            assertNull(f.child(id, "result"));
            assertEquals(accepted, f.high(id));
            verifyNoInteractions(f.eventNotifications);
            f.restart().scan();
            assertNotNull(f.child(id, "result"));
            f.assertJournal(id);
        }
    }

    @Test
    void aLostChildExecutionProjectsRecoveryFailureWithoutCopyingItsCommittedPreview()
            throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.single("1"));
            String id = f.start("answer");
            f.flows.scan();
            String runId = f.run(f.child(id, "result"));
            var run = f.base.store.claim(runId, "lost-worker", 60000);
            assertNotNull(run);
            assertTrue(
                    f.base.store.output(
                            run,
                            org.streamagent.proto.ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setGenerationId(runId)
                                    .setText("PRIVATE_RESULT")
                                    .build()));
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", runId);
            f.base.store.recoverExpired();
            assertEquals("RECOVERY_REQUIRED", f.base.store.run(runId).status());
            f.restart().scan();
            assertEquals(
                    List.of("node.failed", "task.failed"),
                    f.types(id).subList(f.types(id).size() - 2, f.types(id).size()));
            f.assertJournal(id);
        }
    }

    @Test
    void historicalActiveParentsReceiveAnExplicitBaselineWhileHistoricalTerminalReadsWriteNothing()
            throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.single("1"));
            String active = f.start("answer");
            f.forgetHistory(active);
            var before = f.executions.view(f.caller, active);
            assertNull(before.get("last_event_id"));
            assertEquals("0", before.get("event_sequence"));
            assertEquals(0, f.high(active));
            f.restart().scan();
            assertEquals(List.of("task.snapshot"), f.types(active));
            assertTrue(f.events(active).getFirst().path("data").path("baseline").asBoolean());
            f.complete(active, "result", "{\"answer\":\"done\"}");
            f.restart().scan();
            assertEquals("task.completed", f.types(active).getLast());
            f.forgetHistory(active);
            f.executions.view(f.caller, active);
            f.executions.result(f.caller, active);
            f.restart().scan();
            assertEquals(0, f.high(active));
            assertTrue(f.events(active).isEmpty());
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT event_projection_json FROM agent_api_workflow WHERE"
                                    + " workflow_id=?",
                            String.class,
                            active));
        }
    }

    @Test
    void concurrentCoordinatorsCannotDuplicatePublicDispatchEvents() throws Exception {
        try (var f = new Fixture();
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.publish(f.single("1"));
            String id = f.start("answer");
            var scans = new ArrayList<Future<?>>();
            for (int i = 0; i < 6; i++) scans.add(threads.submit(() -> f.restart().scan()));
            for (var scan : scans) scan.get(10, TimeUnit.SECONDS);
            assertEquals(1, f.types(id).stream().filter("node.dispatched"::equals).count());
            assertEquals(1, f.types(id).stream().filter("task.running"::equals).count());
            f.assertJournal(id);
        }
    }
}
