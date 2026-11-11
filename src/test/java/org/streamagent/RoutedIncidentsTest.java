package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.routing.RuleRouter.*;

import java.util.*;

class RoutedIncidentsTest {
    static RoutedIncidents service(TaskRoutingTest.Fixture f) {
        return new RoutedIncidents(
                f.base.db,
                new TransactionTemplate(
                        new DataSourceTransactionManager(f.base.db.getDataSource())),
                f.access,
                f.routing,
                f.executions,
                TaskRoutingTest.JSON);
    }

    static RoutedIncidents.Report report(String key) {
        return new RoutedIncidents.Report(
                key,
                "ci.failure",
                "CI_FAILED",
                null,
                "https://github.com/example/project/actions/runs/1");
    }

    static void route(TaskRoutingTest.Fixture f) {
        f.activate(
                new Policy(
                        "incidents",
                        "1",
                        List.of(
                                new Rule(
                                        "ci",
                                        100,
                                        List.of(
                                                new Condition(
                                                        "/task_type",
                                                        Operator.EQUALS,
                                                        TaskRoutingTest.JSON.valueToTree(
                                                                "ci.failure"))),
                                        f.target("1"))),
                        null),
                TaskRouting.Mode.ACTIVE);
    }

    @Test
    void repeatedProblemDispatchesOneHandlerAndKeepsLineage() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            route(f);
            var s = service(f);
            String id = (String) s.report(f.caller, report("run.1.attempt.1")).get("incident_id");
            assertEquals(id, s.report(f.caller, report("run.1.attempt.1")).get("incident_id"));
            s.advance(id);
            s.advance(id);
            assertEquals("DISPATCHED", s.view(f.caller, id).get("status"));
            assertEquals(1, f.count("agent_api_workflow"));
            assertEquals(1, f.count("agent_route_decision"));
            var conflict =
                    assertThrows(
                            ApiProblem.class,
                            () ->
                                    s.report(
                                            f.caller,
                                            new RoutedIncidents.Report(
                                                    "run.1.attempt.1",
                                                    "ci.failure",
                                                    "DIFFERENT",
                                                    null,
                                                    "")));
            assertEquals(409, conflict.status);
        }
    }

    @Test
    void unmatchedProblemIsDurablyBlockedAndNotSentToDefaultChat() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            var s = service(f);
            String id = (String) s.report(f.caller, report("unmatched")).get("incident_id");
            s.advance(id);
            s.advance(id);
            assertEquals("BLOCKED", s.view(f.caller, id).get("status"));
            assertTrue(
                    Set.of("NO_AUTHORIZED_HANDLER", "NO_EXPLICIT_HANDLER_RULE")
                            .contains(s.view(f.caller, id).get("reason")));
            assertEquals(0, f.count("agent_api_workflow"));
        }
    }

    @Test
    void unmatchedDiagnosticBuildsOneUnpublishedCandidateWithoutIncidentText() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            var s = service(f);
            String id =
                    (String)
                            s.report(
                                            f.caller,
                                            new RoutedIncidents.Report(
                                                    "draft",
                                                    "service.failure",
                                                    "TEST_FAILED",
                                                    null,
                                                    "",
                                                    "private incident evidence"))
                                    .get("incident_id");
            s.advance(id);
            s.transition(f.caller, id, "RETRY");
            s.advance(id);
            var drafts = (List<?>) s.adminView("alpha", id).get("agent_drafts");
            assertEquals(1, drafts.size());
            var manifest = TaskRoutingTest.JSON.valueToTree(drafts.getFirst()).path("manifest");
            assertFalse(manifest.toString().contains("private incident evidence"));
            assertTrue(manifest.path("agent").path("tools").isEmpty());
            var config =
                    TaskRoutingTest.JSON.treeToValue(
                            manifest.path("agent"),
                            org.streamagent.domain.admin.AgentConfiguration.Configuration.class);
            var cap =
                    TaskRoutingTest.JSON.treeToValue(
                            manifest.path("capability"), ApiAccess.Capability.class);
            f.agents.create(config, "fixture");
            f.access.register(cap, "fixture");
            assertNotNull(
                    f.definitions.register(f.definitions.request(manifest.path("execution"))));
            assertEquals(0, f.count("agent_api_workflow"));
            assertFalse(s.view(f.caller, id).containsKey("agent_drafts"));
        }
    }

    @Test
    void enabledApplicationPublishesDispatchesAndReusesReadOnlyFallback() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            var s = service(f);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    s,
                    "derivedAgents",
                    new IncidentDerivedAgents(
                            f.base.db,
                            TaskRoutingTest.JSON,
                            f.agents,
                            f.access,
                            f.definitions,
                            "alpha"));
            String first = (String) s.report(f.caller, report("auto-first")).get("incident_id");
            s.advance(first);
            var dispatched = s.view(f.caller, first);
            assertEquals("DISPATCHED", dispatched.get("status"), dispatched.toString());
            String workflow = (String) dispatched.get("task_id");
            f.flows.scan();
            f.complete(
                    workflow,
                    "result",
                    "{\"status\":\"DIAGNOSED\",\"summary\":\"Observed failure\"}");
            f.flows.scan();
            s.advance(first);
            assertEquals("AWAITING_VERIFICATION", s.view(f.caller, first).get("status"));
            String second =
                    (String)
                            s.report(
                                            f.caller,
                                            new RoutedIncidents.Report(
                                                    "auto-second",
                                                    "service.failure",
                                                    "SERVICE_FAILED",
                                                    null,
                                                    ""))
                                    .get("incident_id");
            s.advance(second);
            assertEquals("DISPATCHED", s.view(f.caller, second).get("status"));
            String third =
                    (String)
                            s.report(
                                            f.caller,
                                            new RoutedIncidents.Report(
                                                    "auto-third",
                                                    "execution.failure",
                                                    "EXECUTION_FAILED",
                                                    null,
                                                    ""))
                                    .get("incident_id");
            s.advance(third);
            assertEquals("DISPATCHED", s.view(f.caller, third).get("status"));
            assertEquals(1, f.count("agent_incident_derived_agent"));
            assertEquals(3, f.count("agent_api_workflow"));
            var grants = f.definitions.grants("alpha");
            var retained = new HashSet<>(grants.grants());
            retained.removeIf(g -> g.startsWith("incident-auto-"));
            f.definitions.saveGrants("alpha", grants.revision(), retained);
            String revoked = (String) s.report(f.caller, report("auto-revoked")).get("incident_id");
            s.advance(revoked);
            assertEquals("BLOCKED", s.view(f.caller, revoked).get("status"));
            assertEquals(3, f.count("agent_api_workflow"));
            assertEquals(retained, f.definitions.grants("alpha").grants());
        }
    }

    @Test
    void missingRouteConfigurationBlocksWithoutDroppingProblem() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var s = service(f);
            String id = (String) s.report(f.caller, report("missing")).get("incident_id");
            s.advance(id);
            assertEquals("BLOCKED", s.view(f.caller, id).get("status"));
            assertEquals("ROUTE_BINDING_NOT_FOUND", s.view(f.caller, id).get("reason"));
        }
    }

    @Test
    void diagnosisCompletionDoesNotFalselyResolveOriginalFailure() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            route(f);
            var s = service(f);
            String id = (String) s.report(f.caller, report("complete")).get("incident_id");
            s.advance(id);
            String task = (String) s.view(f.caller, id).get("task_id");
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='COMPLETED',result_json='{}' WHERE"
                            + " workflow_id=?",
                    task);
            s.advance(id);
            assertEquals("AWAITING_VERIFICATION", s.view(f.caller, id).get("status"));
            assertEquals(1, f.count("agent_routed_incident"));
        }
    }

    @Test
    void handlerFailureDoesNotCreateRecursiveIncident() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            route(f);
            var s = service(f);
            String id = (String) s.report(f.caller, report("failure")).get("incident_id");
            s.advance(id);
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='FAILED' WHERE workflow_id=?",
                    s.view(f.caller, id).get("task_id"));
            s.advance(id);
            s.collectFailures();
            assertEquals("HANDLER_FAILED", s.view(f.caller, id).get("reason"));
            assertEquals(1, f.count("agent_routed_incident"));
        }
    }

    @Test
    void terminalApplicationFailureIsCapturedOnceAndExplicitRetryIsBounded() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var s = service(f);
            var task = f.tasks.submit(f.caller, "failure-source", f.request());
            String id = (String) task.get("id");
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id);
            var owned = f.base.store.claim(run, "test", 60000);
            f.base.store.fail(owned, "MODEL_UPSTREAM_ERROR", "Safe public failure");
            s.collectFailures();
            s.collectFailures();
            assertEquals(1, f.count("agent_routed_incident"));
            String incident =
                    f.base.db.queryForObject(
                            "SELECT incident_id FROM agent_routed_incident", String.class);
            s.advance(incident);
            assertEquals("BLOCKED", s.view(f.caller, incident).get("status"));
            s.transition(f.caller, incident, "RETRY");
            assertEquals("PENDING", s.view(f.caller, incident).get("status"));
        }
    }

    @Test
    void recoveryRequiresMatchingSourceEvidenceAndNeverModelCompletionAlone() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var s = service(f);
            String id = (String) s.report(f.caller, report("observed")).get("incident_id");
            assertThrows(
                    ApiProblem.class, () -> s.recovered(f.caller, id, "https://other.invalid"));
            s.recovered(f.caller, id, report("observed").evidenceRef());
            assertEquals("RESOLVED", s.view(f.caller, id).get("status"));
            assertEquals("RECOVERY_OBSERVED_BY_SOURCE", s.view(f.caller, id).get("reason"));
        }
    }

    @Test
    void failedHandlerWithUnknownWriteCannotBeReexecuted() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            route(f);
            var s = service(f);
            String id = (String) s.report(f.caller, report("unknown-write")).get("incident_id");
            s.advance(id);
            String task = (String) s.view(f.caller, id).get("task_id");
            f.flows.scan();
            String child =
                    f.base.db.queryForObject(
                            "SELECT task_id FROM agent_api_workflow_node WHERE workflow_id=?",
                            String.class,
                            task);
            var run =
                    f.base.db.queryForMap(
                            "SELECT run_id,session_id FROM agent_api_task WHERE task_id=?", child);
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at)"
                        + " VALUES(?,?,?,1,1,'fixture','fixture','hash','hash',1,'UNKNOWN','{}',?)",
                    UUID.randomUUID().toString(),
                    run.get("run_id"),
                    run.get("session_id"),
                    System.currentTimeMillis());
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='FAILED' WHERE workflow_id=?", task);
            s.advance(id);
            assertEquals(
                    "INCIDENT_EFFECTS_REQUIRE_RECONCILIATION",
                    assertThrows(ApiProblem.class, () -> s.transition(f.caller, id, "RETRY")).code);
        }
    }

    @Test
    void bundledDiagnosticChannelPublishesThroughExistingContracts() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var root = java.nio.file.Path.of("examples/incident-router");
            var agent =
                    TaskRoutingTest.JSON.readValue(
                            java.nio.file.Files.readString(root.resolve("agent.json")),
                            org.streamagent.domain.admin.AgentConfiguration.Configuration.class);
            f.agents.create(agent, "fixture");
            var capability =
                    TaskRoutingTest.JSON.readValue(
                            java.nio.file.Files.readString(root.resolve("capability.json")),
                            ApiAccess.Capability.class);
            f.access.register(capability, "fixture");
            var definition =
                    f.definitions.request(
                            TaskRoutingTest.JSON.readTree(
                                    java.nio.file.Files.readString(
                                            root.resolve("execution.json"))));
            assertNotNull(f.definitions.register(definition));
            assertEquals("ops.diagnose", definition.id());
        }
    }

    @Test
    void manualClaimAndVerificationAreVersionedAndAudited() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var s = service(f);
            String id = (String) s.report(f.caller, report("manual")).get("incident_id");
            s.advance(id);
            s.adminAction(
                    "alpha",
                    id,
                    new RoutedIncidents.ManualAction(0, "CLAIM", "Investigating", ""),
                    "admin-a");
            assertEquals(
                    409,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            s.adminAction(
                                                    "alpha",
                                                    id,
                                                    new RoutedIncidents.ManualAction(
                                                            0, "NOTE", "stale", ""),
                                                    "admin-b"))
                            .status);
            assertEquals(
                    "INCIDENT_VERIFICATION_REQUIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            s.adminAction(
                                                    "alpha",
                                                    id,
                                                    new RoutedIncidents.ManualAction(
                                                            1, "RESOLVE", "fixed", ""),
                                                    "admin-a"))
                            .code);
            var result =
                    s.adminAction(
                            "alpha",
                            id,
                            new RoutedIncidents.ManualAction(
                                    1,
                                    "RESOLVE",
                                    "CI now passes",
                                    "https://github.com/example/project/actions/runs/2"),
                            "admin-a");
            assertEquals("RESOLVED", result.get("status"));
            assertEquals("MANUAL_VERIFICATION", result.get("reason"));
            assertEquals(2, f.count("agent_incident_action"));
            assertThrows(ApiProblem.class, () -> s.adminView("other", id));
        }
    }

    @Test
    void dismissIsDistinctFromRecoveryAndActiveHandlerCannotBeClosed() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            route(f);
            var s = service(f);
            String id = (String) s.report(f.caller, report("active-manual")).get("incident_id");
            s.advance(id);
            assertEquals(
                    "INCIDENT_HANDLER_ACTIVE",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            s.adminAction(
                                                    "alpha",
                                                    id,
                                                    new RoutedIncidents.ManualAction(
                                                            0, "DISMISS", "not now", ""),
                                                    "admin"))
                            .code);
            s.adminAction(
                    "alpha",
                    id,
                    new RoutedIncidents.ManualAction(0, "NOTE", "Awaiting evidence", ""),
                    "admin");
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='FAILED' WHERE workflow_id=?",
                    s.view(f.caller, id).get("task_id"));
            s.advance(id);
            assertEquals(
                    "DISMISSED",
                    s.adminAction(
                                    "alpha",
                                    id,
                                    new RoutedIncidents.ManualAction(
                                            1,
                                            "DISMISS",
                                            "Handled outside this system",
                                            "external ticket 42"),
                                    "admin")
                            .get("status"));
        }
    }

    @Test
    void needsEvidenceTriesAuthorizedCollectionBeforeHumanFallback() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var input =
                    TaskRoutingTest.JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":16000}},\"required\":[\"text\"],\"additionalProperties\":false}");
            var leaf = f.access.definition("generate.text", "1", true).capability();
            f.access.register(
                    new ApiAccess.Capability(
                            "diagnose.text", "1", leaf.agentId(), input, leaf.resultSchema(), 120),
                    "fixture");
            var client = f.access.client("alpha");
            var grants = new HashSet<>(client.grants());
            grants.add("diagnose.text@1");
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
                            "diagnose",
                            "1",
                            ExecutionDefinitions.Mode.SINGLE_AGENT,
                            input,
                            leaf.resultSchema(),
                            new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                            new ExecutionDefinitions.Single(
                                    new ExecutionDefinitions.CapabilityRef("diagnose.text", "1")),
                            null,
                            null));
            f.activate(
                    new Policy(
                            "supplement",
                            "1",
                            List.of(
                                    new Rule(
                                            "ci",
                                            100,
                                            List.of(
                                                    new Condition(
                                                            "/task_type",
                                                            Operator.EQUALS,
                                                            TaskRoutingTest.JSON.valueToTree(
                                                                    "ci.failure"))),
                                            new Target("diagnose", "1"))),
                            null),
                    TaskRouting.Mode.ACTIVE);
            var s = service(f);
            String id = (String) s.report(f.caller, report("evidence-request")).get("incident_id");
            s.advance(id);
            String first = (String) s.view(f.caller, id).get("task_id");
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='COMPLETED',result_json=? WHERE"
                            + " workflow_id=?",
                    "{\"status\":\"NEEDS_EVIDENCE\"}",
                    first);
            s.advance(id);
            assertEquals("PENDING", s.view(f.caller, id).get("status"));
            s.advance(id);
            assertEquals("BLOCKED", s.view(f.caller, id).get("status"));
            s.advance(id);
            assertEquals(1, f.count("agent_incident_handler_attempt"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT hops FROM agent_incident_autonomy WHERE incident_id=?",
                            Integer.class,
                            id));
            f.activate(
                    new Policy(
                            "supplement",
                            "2",
                            List.of(
                                    new Rule(
                                            "ci",
                                            100,
                                            List.of(
                                                    new Condition(
                                                            "/task_type",
                                                            Operator.EQUALS,
                                                            TaskRoutingTest.JSON.valueToTree(
                                                                    "ci.failure"))),
                                            new Target("diagnose", "1")),
                                    new Rule(
                                            "evidence",
                                            100,
                                            List.of(
                                                    new Condition(
                                                            "/task_type",
                                                            Operator.EQUALS,
                                                            TaskRoutingTest.JSON.valueToTree(
                                                                    "evidence.collect"))),
                                            new Target("diagnose", "1"))),
                            null),
                    TaskRouting.Mode.ACTIVE);
            s.transition(f.caller, id, "RETRY");
            s.advance(id);
            String collector = (String) s.view(f.caller, id).get("task_id");
            assertNotNull(collector);
            assertNotEquals(first, collector);
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='COMPLETED',result_json=? WHERE"
                            + " workflow_id=?",
                    "{\"status\":\"EVIDENCE_COLLECTED\",\"evidence\":\"verified-log-reference\"}",
                    collector);
            s.advance(id);
            assertEquals("PENDING", s.view(f.caller, id).get("status"));
            s.advance(id);
            s.advance(id);
            String resumed = (String) s.view(f.caller, id).get("task_id");
            assertNotEquals(collector, resumed);
            assertTrue(
                    f.base.db
                            .queryForObject(
                                    "SELECT execution_input_json FROM agent_api_workflow WHERE"
                                            + " workflow_id=?",
                                    String.class,
                                    resumed)
                            .contains("verified-log-reference"));
            assertEquals(3, f.count("agent_incident_handler_attempt"));
        }
    }

    @Test
    void historicalMissingEvidenceRequestsCollectionOnce() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            route(f);
            var s = service(f);
            String id = (String) s.report(f.caller, report("legacy-waiting")).get("incident_id");
            s.advance(id);
            String task = (String) s.view(f.caller, id).get("task_id");
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='COMPLETED',result_json=? WHERE"
                            + " workflow_id=?",
                    "{\"status\":\"NEEDS_EVIDENCE\"}",
                    task);
            f.base.db.update(
                    "UPDATE agent_routed_incident SET"
                        + " status='AWAITING_VERIFICATION',next_attempt_at=0 WHERE incident_id=?",
                    id);
            s.scan();
            assertEquals("PENDING", s.view(f.caller, id).get("status"));
            s.advance(id);
            s.advance(id);
            assertEquals("BLOCKED", s.view(f.caller, id).get("status"));
            assertEquals(1, f.count("agent_api_workflow"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT hops FROM agent_incident_autonomy WHERE incident_id=?",
                            Integer.class,
                            id));
        }
    }

    @Test
    void wrongClientCannotReadOrAttachForeignTask() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            var s = service(f);
            String id = (String) s.report(f.caller, report("private")).get("incident_id");
            var wrong = new ApiAccess.Principal("other", f.caller.keyId(), Set.of("tasks:read"));
            assertThrows(ApiProblem.class, () -> s.view(wrong, id));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            s.report(
                                    f.caller,
                                    new RoutedIncidents.Report(
                                            "foreign",
                                            "ci.failure",
                                            "CI_FAILED",
                                            UUID.randomUUID().toString(),
                                            "")));
        }
    }

    @Test
    void agentCanWaitWithoutRequestingHumanAndHumanRequestsNeedConcreteReason() throws Exception {
        for (var test :
                List.of(
                        new String[] {
                            "WAIT_EXTERNAL", "NONE", "WAITING_EXTERNAL", "AGENT_WAITING_EXTERNAL"
                        },
                        new String[] {"REQUEST_HUMAN", "NONE", "BLOCKED", "AGENT_ACTION_INVALID"},
                        new String[] {
                            "REQUEST_HUMAN",
                            "AUTHORIZATION_REQUIRED",
                            "BLOCKED",
                            "AGENT_REQUIRES_HUMAN"
                        })) {
            try (var f = new TaskRoutingTest.Fixture()) {
                route(f);
                var s = service(f);
                String id = (String) s.report(f.caller, report("decision")).get("incident_id");
                s.advance(id);
                var result = TaskRoutingTest.JSON.createObjectNode();
                result.putObject("next_action").put("type", test[0]).put("human_reason", test[1]);
                f.base.db.update(
                        "UPDATE agent_api_workflow SET status='COMPLETED',result_json=? WHERE"
                                + " workflow_id=?",
                        result.toString(),
                        s.view(f.caller, id).get("task_id"));
                s.advance(id);
                s.advance(id);
                assertEquals(test[2], s.view(f.caller, id).get("status"));
                assertEquals(test[3], s.view(f.caller, id).get("reason"));
                assertEquals(1, f.count("agent_api_workflow"));
            }
        }
    }

    @Test
    void autonomousContinuationStopsAtProgressBound() throws Exception {
        try (var f = new TaskRoutingTest.Fixture()) {
            route(f);
            var s = service(f);
            String id = (String) s.report(f.caller, report("bounded")).get("incident_id");
            s.advance(id);
            String task = (String) s.view(f.caller, id).get("task_id");
            f.base.db.update(
                    "INSERT INTO agent_incident_autonomy VALUES(?,?,?,?,?,?,?)",
                    id,
                    "ci.failure",
                    "ci.failure",
                    "prior step",
                    4,
                    UUID.randomUUID().toString(),
                    0);
            f.base.db.update(
                    "UPDATE agent_api_workflow SET status='COMPLETED',result_json=? WHERE"
                            + " workflow_id=?",
                    "{\"status\":\"NEEDS_EVIDENCE\"}",
                    task);
            s.advance(id);
            assertEquals("AUTONOMOUS_PROGRESS_LIMIT", s.view(f.caller, id).get("reason"));
            assertEquals(1, f.count("agent_api_workflow"));
        }
    }
}
