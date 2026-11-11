package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.access.*;

import java.util.*;

class IncidentEvidenceTest {
    static String start(TaskRoutingTest.Fixture f, RoutedIncidents s, String source, String body)
            throws Exception {
        var input =
                TaskRoutingTest.JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":16000}},\"required\":[\"text\"],\"additionalProperties\":false}");
        var leaf = f.access.definition("generate.text", "1", true).capability();
        f.access.register(
                new ApiAccess.Capability(
                        "evidence.text", "1", leaf.agentId(), input, leaf.resultSchema(), 120),
                "fixture");
        var client = f.access.client("alpha");
        var grants = new HashSet<>(client.grants());
        grants.add("evidence.text@1");
        f.access.save(
                new ApiAccess.Client(
                        client.id(),
                        client.name(),
                        client.environment(),
                        client.enabled(),
                        client.revision(),
                        grants,
                        client.scopes(),
                        client.maxPending(),
                        client.maxRunning(),
                        client.requestsPerMinute(),
                        client.dailyTokens(),
                        client.maxTaskSeconds()),
                "fixture");
        f.publish(
                new ExecutionDefinitions.Publication(
                        "evidence",
                        "1",
                        ExecutionDefinitions.Mode.SINGLE_AGENT,
                        input,
                        leaf.resultSchema(),
                        new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                        new ExecutionDefinitions.Single(
                                new ExecutionDefinitions.CapabilityRef("evidence.text", "1")),
                        null,
                        null));
        f.activate(
                new org.streamagent.domain.routing.RuleRouter.Policy(
                        "evidence",
                        "1",
                        List.of(
                                new org.streamagent.domain.routing.RuleRouter.Rule(
                                        "ci",
                                        100,
                                        List.of(
                                                new org.streamagent.domain.routing.RuleRouter
                                                        .Condition(
                                                        "/task_type",
                                                        org.streamagent.domain.routing.RuleRouter
                                                                .Operator.EQUALS,
                                                        TaskRoutingTest.JSON.valueToTree(
                                                                "ci.failure"))),
                                        new org.streamagent.domain.routing.RuleRouter.Target(
                                                "evidence", "1"))),
                        null),
                TaskRouting.Mode.ACTIVE);
        String id =
                (String)
                        s.report(
                                        f.caller,
                                        new RoutedIncidents.Report(
                                                "read-evidence",
                                                "ci.failure",
                                                "MODEL_UPSTREAM_ERROR",
                                                source,
                                                "/evidence",
                                                body))
                                .get("incident_id");
        s.advance(id);
        assertEquals(
                "DISPATCHED", s.view(f.caller, id).get("status"), s.view(f.caller, id).toString());
        f.flows.scan();
        f.base.db.update(
                "INSERT INTO agent_incident_autonomy VALUES(?,?,?,?,?,?,?)",
                id,
                "ci.failure",
                "evidence.collect",
                "Collect durable evidence",
                1,
                null,
                0);
        return id;
    }

    static org.streamagent.infrastructure.persistence.DurableStore.Run run(
            TaskRoutingTest.Fixture f, String id) {
        return f.base.store.run(
                f.base.db.queryForObject(
                        "SELECT t.run_id FROM agent_api_task t JOIN agent_api_workflow_node n ON"
                                + " n.task_id=t.task_id JOIN agent_routed_incident i ON"
                                + " i.task_id=n.workflow_id WHERE i.incident_id=?",
                        String.class,
                        id));
    }

    @Test
    void pagesOnlyAttachedEvidenceAndReadsFiniteSourceExecutionWithoutPrompts() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var source = f.tasks.submit(f.caller, "source", f.request());
            String sourceRun =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            source.get("id"));
            f.base.store.fail(
                    f.base.store.claim(sourceRun, "fixture", 60000),
                    "MODEL_UPSTREAM_ERROR",
                    "public failure");
            var s = RoutedIncidentsTest.service(f);
            var resources = ContextResourcesTest.resources(f);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    s, "contextResources", resources);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    f.executions, "contextResources", resources);
            String body = "x".repeat(4500);
            String id = start(f, s, (String) source.get("id"), body);
            var evidence = new IncidentEvidence(f.base.db, f.access, TaskRoutingTest.JSON);
            var r = run(f, id);
            var one = evidence.read(r, "source", 0, () -> {});
            assertEquals(body.substring(0, 2000), one.get("evidence"));
            assertEquals(true, one.get("has_more"));
            assertEquals(
                    body.substring(4000),
                    evidence.read(r, "source", 4000, () -> {}).get("evidence"));
            assertEquals(false, evidence.read(r, "source", 4000, () -> {}).get("has_more"));
            var execution = evidence.read(r, "execution", 0, () -> {});
            assertEquals(true, execution.get("available"));
            assertEquals(source.get("id"), execution.get("task_id"));
            assertFalse(execution.toString().contains("systemPrompt"));
            assertThrows(ApiProblem.class, () -> evidence.read(r, "source", 4501, () -> {}));
            assertThrows(ApiProblem.class, () -> evidence.read(r, "execution", 1, () -> {}));
        }
    }

    @Test
    void missingSourceIsExplicitAndOldOrUnrelatedHandlerCannotRead() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var s = RoutedIncidentsTest.service(f);
            String id = start(f, s, null, "reported metadata");
            var r = run(f, id);
            var evidence = new IncidentEvidence(f.base.db, f.access, TaskRoutingTest.JSON);
            assertEquals(false, evidence.read(r, "execution", 0, () -> {}).get("available"));
            f.base.db.update(
                    "UPDATE agent_routed_incident SET status='RESOLVED' WHERE incident_id=?", id);
            assertThrows(ApiProblem.class, () -> evidence.read(r, "source", 0, () -> {}));
            var other = f.tasks.submit(f.caller, "unrelated", f.request());
            String rid =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            other.get("id"));
            assertThrows(
                    ApiProblem.class,
                    () -> evidence.read(f.base.store.run(rid), "source", 0, () -> {}));
        }
    }

    @Test
    void changedBusinessOwnershipAndCancellationAreRejected() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var s = RoutedIncidentsTest.service(f);
            String id = start(f, s, null, "metadata");
            var r = run(f, id);
            var evidence = new IncidentEvidence(f.base.db, f.access, TaskRoutingTest.JSON);
            assertThrows(
                    java.util.concurrent.CancellationException.class,
                    () ->
                            evidence.read(
                                    r,
                                    "source",
                                    0,
                                    () -> {
                                        throw new java.util.concurrent.CancellationException();
                                    }));
            f.base.db.update(
                    "UPDATE agent_routed_incident SET business_subject='different-user' WHERE"
                            + " incident_id=?",
                    id);
            assertThrows(ApiProblem.class, () -> evidence.read(r, "source", 0, () -> {}));
        }
    }
}
