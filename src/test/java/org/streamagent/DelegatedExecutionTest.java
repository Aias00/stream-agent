package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.mock.env.MockEnvironment;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.security.*;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real durable executions prove that an accepted reference never becomes permanent authority. */
class DelegatedExecutionTest {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;
    private static final String SUBJECT = "PRIVATE_SUBJECT", RESOURCE = "household:PRIVATE_FAMILY";
    private static final Set<String> SCOPES = Set.of("tasks:create", "tasks:respond");

    private static class Authority {
        final ExecutionTasksTest.Fixture fixture;
        final ApplicationDelegations delegations;
        final ManagedConnections connections;

        Authority(ExecutionTasksTest.Fixture fixture) {
            this.fixture = fixture;
            var governance =
                    (TenantGovernance) ReflectionTestUtils.getField(fixture.tasks, "governance");
            var audit = new AdminAudit(fixture.base.db, JSON);
            var catalog =
                    new ConnectionCatalog(
                            List.of(
                                    new ConnectionCatalog.Connector(
                                            "food",
                                            "https://food.invalid/api",
                                            Map.of("food-secret", "TEST_FOOD_TOKEN"),
                                            Set.of("menu:read"))),
                            new MockEnvironment().withProperty("TEST_FOOD_TOKEN", "PRIVATE_TOKEN"));
            connections =
                    new ManagedConnections(
                            fixture.base.db, fixture.access, governance, audit, catalog);
            delegations =
                    new ApplicationDelegations(
                            fixture.base.db, fixture.access, governance, audit, connections);
            var beans = new StaticListableBeanFactory();
            beans.addBean("delegations", delegations);
            beans.addBean("store", fixture.base.store);
            var fencing =
                    new ApplicationDelegationFencing(
                            fixture.base.db,
                            beans.getBeanProvider(
                                    org.streamagent.infrastructure.persistence.DurableStore.class),
                            JSON);
            ReflectionTestUtils.setField(delegations, "fencing", fencing);
            ReflectionTestUtils.setField(connections, "fencing", fencing);
            ReflectionTestUtils.setField(
                    fixture.access,
                    "applicationDelegations",
                    beans.getBeanProvider(ApplicationDelegations.class));
            ReflectionTestUtils.setField(fixture.executions, "delegations", delegations);
        }

        void policy(String capability, Set<String> scopes, boolean connection) {
            if (connection)
                connections.save(
                        new ManagedConnections.Connection(
                                "alpha",
                                "food",
                                "Food",
                                true,
                                0,
                                "food",
                                "food-secret",
                                Set.of("menu:read"),
                                Set.of(RESOURCE)),
                        "admin");
            delegations.savePolicy(
                    new ApplicationDelegations.Policy(
                            "alpha",
                            true,
                            0,
                            7200,
                            Set.of(capability + "@1"),
                            scopes,
                            connection ? Set.of("food") : Set.of(),
                            Set.of(RESOURCE)),
                    "admin");
        }

        String issue(String capability, Set<String> scopes, boolean connection) {
            return (String)
                    delegations
                            .issue(
                                    fixture.caller,
                                    UUID.randomUUID().toString(),
                                    new ApplicationDelegations.IssueRequest(
                                            SUBJECT,
                                            Set.of(capability + "@1"),
                                            scopes,
                                            Set.of(RESOURCE),
                                            connection ? Set.of("food") : Set.of(),
                                            fixture.base.store.now() + 3600000))
                            .get("id");
        }

        String grant(String capability) {
            policy(capability, SCOPES, false);
            return issue(capability, SCOPES, false);
        }

        void disablePolicy() {
            var p = delegations.policy("alpha");
            delegations.savePolicy(
                    new ApplicationDelegations.Policy(
                            p.clientId(),
                            false,
                            p.revision(),
                            p.maxTtlSeconds(),
                            p.capabilities(),
                            p.scopes(),
                            p.connectionIds(),
                            p.resources()),
                    "admin");
        }

        void disableConnection() {
            var c = connections.get("alpha", "food");
            connections.save(
                    new ManagedConnections.Connection(
                            c.clientId(),
                            c.id(),
                            c.name(),
                            false,
                            c.revision(),
                            c.connectorRef(),
                            c.credentialRef(),
                            c.operations(),
                            c.resources()),
                    "admin");
        }
    }

    private static ExecutionTasks.Request request(String capability, String delegation) {
        return new ExecutionTasks.Request(
                capability, "1", JSON.valueToTree(Map.of("text", "hello")), null, null, delegation);
    }

    private static String start(
            ExecutionTasksTest.Fixture f, String capability, String delegation) {
        return (String)
                f.executions
                        .submit(
                                f.caller,
                                UUID.randomUUID().toString(),
                                request(capability, delegation),
                                "")
                        .get("id");
    }

    private static String status(ExecutionTasksTest.Fixture f, String task) {
        return (String) f.executions.view(f.caller, task).get("status");
    }

    private static JsonNode wire(Object value) throws Exception {
        return JSON.readTree(JSON.writeValueAsString(value));
    }

    @Test
    void acceptedSnapshotStaysOutsideModelContextAndEventPayloads() throws Exception {
        try (var f = new ExecutionInteractionsTest.Fixture()) {
            f.publish(f.single("1"));
            var a = new Authority(f);
            a.policy("answer", SCOPES, true);
            String delegation = a.issue("answer", SCOPES, true),
                    id = start(f, "answer", delegation);
            assertEquals(delegation, f.executions.view(f.caller, id).get("delegation_id"));
            String frozen =
                    f.base.db.queryForObject(
                            "SELECT delegation_json FROM agent_api_workflow WHERE workflow_id=?",
                            String.class,
                            id);
            assertEquals(SUBJECT, JSON.readTree(frozen).path("subject").asText());
            assertTrue(frozen.contains(RESOURCE));
            assertFalse(frozen.contains("PRIVATE_TOKEN"));
            f.flows.scan();
            var run = f.base.store.claim(f.run(f.child(id, "result")), "worker", 60000);
            assertNotNull(run);
            var security = (SessionSecurity) ReflectionTestUtils.getField(f.base.store, "security");
            var identity = security.identity(run.sessionId());
            assertEquals("service", identity.user());
            assertEquals("api:alpha", identity.tenant());
            String context = security.context(run.sessionId()), input = run.text();
            for (String privateValue :
                    List.of(SUBJECT, RESOURCE, "PRIVATE_TOKEN", "food-secret", delegation)) {
                assertFalse(context.contains(privateValue));
                assertFalse(input.contains(privateValue));
                for (var event : f.events(id))
                    assertFalse(
                            event.toString().contains(privateValue),
                            "event leaked delegated context");
            }
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            f.flows.scan();
            assertEquals("COMPLETED", status(f, id));
        }
    }

    @Test
    void revokedQueuedGrantStopsDispatchButAnAcceptedCommandStillReplays() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            f.publish(f.single("1"));
            var a = new Authority(f);
            String delegation = a.grant("answer");
            var request = request("answer", delegation);
            String id = (String) f.executions.submit(f.caller, "accepted", request, "").get("id");
            a.delegations.revoke(f.caller, delegation);
            assertEquals(id, f.executions.submit(f.caller, "accepted", request, "").get("id"));
            assertThrows(ApiProblem.class, () -> f.executions.submit(f.caller, "new", request, ""));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.executions.submit(
                                                    f.caller,
                                                    "accepted",
                                                    request("answer", null),
                                                    ""))
                            .code);
            f.flows.scan();
            assertEquals("FAILED", status(f, id));
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void revokedDispatchedGrantCannotBeClaimedAndRevokedRunningGrantCannotCommitOutput()
            throws Exception {
        for (boolean running : List.of(false, true))
            try (var f = new ExecutionTasksTest.Fixture()) {
                f.publish(f.single("1"));
                var a = new Authority(f);
                String delegation = a.grant("answer"), id = start(f, "answer", delegation);
                f.flows.scan();
                String runId = f.run(f.child(id, "result"));
                var run = running ? f.base.store.claim(runId, "worker", 60000) : null;
                if (running) assertNotNull(run);
                a.delegations.revoke(f.caller, delegation);
                if (running) {
                    assertFalse(f.base.store.active(run));
                    assertFalse(f.base.store.renew(run, 60000));
                    assertFalse(
                            f.base.store.output(
                                    run,
                                    ServerEvent.newBuilder()
                                            .setType("text.delta")
                                            .setGenerationId(runId)
                                            .setText("must not commit")
                                            .build()));
                    f.base.store.complete(run, "{\"answer\":\"must not finish\"}");
                    assertNotEquals("COMPLETED", f.base.store.run(runId).status());
                } else assertNull(f.base.store.claim(runId, "late-worker", 60000));
                f.flows.scan();
                assertEquals("FAILED", status(f, id));
                assertEquals("CANCELLED", f.base.store.run(runId).status());
            }
    }

    @Test
    void policyChangeAndConnectionDisableStopWorkflowContinuationAcrossCoordinatorRestart()
            throws Exception {
        for (boolean connection : List.of(false, true))
            try (var f = new ConditionalWorkflowExecutionTest.Fixture()) {
                f.publish(f.workflow());
                var a = new Authority(f);
                a.policy("chain", SCOPES, connection);
                String delegation = a.issue("chain", SCOPES, connection),
                        id = start(f, "chain", delegation);
                f.flows.scan();
                f.complete(id, "first", "{\"answer\":\"next\"}");
                if (connection) a.disableConnection();
                else a.disablePolicy();
                assertThrows(ApiProblem.class, () -> f.dispatch(id, "result", "next"));
                assertNull(f.child(id, "result"));
                f.recovered().scan();
                assertEquals("FAILED", status(f, id));
                assertEquals(1, f.count("agent_run"));
                assertNull(f.child(id, "result"));
            }
    }

    @Test
    void delegatedHumanReplyRequiresOriginalReferenceAndReplyScopeAndPersistsResponder()
            throws Exception {
        try (var f = new ExecutionInteractionsTest.Fixture()) {
            f.publish(f.publication(false, false));
            var a = new Authority(f);
            String delegation = a.grant("interactive"),
                    other = a.issue("interactive", SCOPES, false),
                    id = start(f, "interactive", delegation);
            f.flows.scan();
            var item = f.interaction(id);
            String interaction = (String) item.get("id"), hash = (String) item.get("request_hash");
            var response = JSON.valueToTree(Map.of("text", "reviewed"));
            assertEquals(
                    "DELEGATION_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    f.caller,
                                                    id,
                                                    interaction,
                                                    1,
                                                    hash,
                                                    response,
                                                    "missing"))
                            .code);
            assertEquals(
                    "DELEGATION_MISMATCH",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    f.caller,
                                                    id,
                                                    interaction,
                                                    1,
                                                    hash,
                                                    response,
                                                    "other",
                                                    other))
                            .code);
            var receipt =
                    f.interactions.respond(
                            f.caller, id, interaction, 1, hash, response, "answered", delegation);
            assertEquals(
                    delegation,
                    f.base.db.queryForObject(
                            "SELECT answer_delegation_id FROM agent_execution_interaction WHERE"
                                    + " interaction_id=?",
                            String.class,
                            interaction));
            a.delegations.revoke(f.caller, delegation);
            assertEquals(
                    wire(receipt),
                    wire(
                            f.interactions.respond(
                                    f.caller,
                                    id,
                                    interaction,
                                    1,
                                    hash,
                                    response,
                                    "answered",
                                    delegation)));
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
                                                    "answered",
                                                    delegation))
                            .code);
            f.flows.scan();
            assertEquals("FAILED", status(f, id));
            assertEquals(0, f.count("agent_run"));
        }
        try (var f = new ExecutionInteractionsTest.Fixture()) {
            f.publish(f.publication(false, false));
            var a = new Authority(f);
            a.policy("interactive", SCOPES, false);
            String delegation = a.issue("interactive", Set.of("tasks:create"), false),
                    id = start(f, "interactive", delegation);
            f.flows.scan();
            var item = f.interaction(id);
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.interactions.respond(
                                    f.caller,
                                    id,
                                    (String) item.get("id"),
                                    1,
                                    (String) item.get("request_hash"),
                                    JSON.valueToTree(Map.of("text", "denied")),
                                    "no-scope",
                                    delegation));
            assertEquals("PENDING", f.interaction(id).get("state"));
            assertEquals(0, f.count("agent_execution_interaction_command"));
        }
    }

    @Test
    void aWaitingGrantRevocationClosesInteractionWithoutAllocatingAWorker() throws Exception {
        try (var f = new ExecutionInteractionsTest.Fixture()) {
            f.publish(f.publication(false, false));
            var a = new Authority(f);
            String delegation = a.grant("interactive"), id = start(f, "interactive", delegation);
            f.flows.scan();
            var item = f.interaction(id);
            a.delegations.revoke(f.caller, delegation);
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.interactions.respond(
                                    f.caller,
                                    id,
                                    (String) item.get("id"),
                                    1,
                                    (String) item.get("request_hash"),
                                    JSON.valueToTree(Map.of("text", "late")),
                                    "late",
                                    delegation));
            f.restart().scan();
            assertEquals("FAILED", status(f, id));
            assertEquals("CANCELLED", f.interaction(id).get("state"));
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void expiredPersistedGrantCannotResumeAnAwaitingHumanNode() throws Exception {
        try (var f = new ExecutionInteractionsTest.Fixture()) {
            f.publish(f.publication(false, false));
            var a = new Authority(f);
            String delegation = a.grant("interactive"), id = start(f, "interactive", delegation);
            f.flows.scan();
            var item = f.interaction(id);
            // Advance only this authorization's persisted deadline; no JVM sleeps or global clock
            // changes.
            var original = a.delegations.view(f.caller, delegation);
            var expired =
                    new ApplicationDelegations.Snapshot(
                            original.id(),
                            original.clientId(),
                            original.subject(),
                            original.capabilities(),
                            original.scopes(),
                            original.resources(),
                            original.connections(),
                            original.policyRevision(),
                            1,
                            false,
                            original.createdAt());
            f.base.db.update(
                    "UPDATE agent_application_delegation SET expires_at=1,definition_json=? WHERE"
                            + " delegation_id=?",
                    f.access.encode(expired),
                    delegation);
            f.base.db.update(
                    "UPDATE agent_api_workflow SET delegation_json=? WHERE workflow_id=?",
                    f.access.encode(expired),
                    id);
            assertEquals(
                    "DELEGATION_REVOKED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.interactions.respond(
                                                    f.caller,
                                                    id,
                                                    (String) item.get("id"),
                                                    1,
                                                    (String) item.get("request_hash"),
                                                    JSON.valueToTree(Map.of("text", "expired")),
                                                    "expired",
                                                    delegation))
                            .code);
            f.restart().scan();
            assertEquals("FAILED", status(f, id));
            assertEquals("CANCELLED", f.interaction(id).get("state"));
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void keyRotationDoesNotRevokeAcceptedDelegationOrContinuation() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            f.publish(f.workflow());
            var a = new Authority(f);
            String delegation = a.grant("chain"), id = start(f, "chain", delegation);
            f.flows.scan();
            f.access.revoke("alpha", f.credential.credential().id(), "admin");
            f.complete(id, "first", "{\"answer\":\"next\"}");
            f.flows.scan();
            assertNotNull(f.child(id, "result"));
            f.complete(id, "result", "{\"answer\":\"done\"}");
            f.flows.scan();
            var fresh = f.access.authenticate(f.key("alpha").apiKey(), "tasks:read");
            assertEquals("COMPLETED", f.executions.view(fresh, id).get("status"));
            assertThrows(ApiProblem.class, () -> f.executions.view(f.caller, id));
        }
    }

    @Test
    void foreignApplicationCannotAttachAnotherApplicationsReference() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            f.publish(f.single("1"));
            var a = new Authority(f);
            String delegation = a.grant("answer");
            f.client("beta");
            f.definitions.saveGrants("beta", 0, Set.of("answer@1"));
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:create");
            assertThrows(
                    ApiProblem.class,
                    () -> f.executions.submit(other, "foreign", request("answer", delegation), ""));
            assertEquals(0, f.count("agent_api_workflow"));
            assertThrows(ApiProblem.class, () -> a.delegations.view(other, delegation));
            assertThrows(ApiProblem.class, () -> a.delegations.revoke(other, delegation));
            assertEquals(
                    "alpha",
                    a.delegations
                            .requireActive("alpha", delegation, "answer", "1", "tasks:create")
                            .clientId());
        }
    }

    @Test
    void legacyFingerprintStaysIdenticalAndExplicitMalformedDelegationCannotDowngrade()
            throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            f.publish(f.single("1"));
            var legacy = f.request("answer", "1", "hello");
            assertFalse(wire(legacy).has("delegationId"));
            String id = (String) f.executions.submit(f.caller, "legacy", legacy, "").get("id");
            var previous =
                    JSON.readTree(
                            "{\"businessReference\":{},\"capabilityId\":\"answer\",\"capabilityVersion\":\"1\",\"input\":{\"text\":\"hello\"}}");
            assertEquals(
                    ApiAccess.hash(previous.toString()),
                    f.base.db.queryForObject(
                            "SELECT request_hash FROM agent_api_workflow WHERE workflow_id=?",
                            String.class,
                            id));
            for (JsonNode value :
                    List.of(
                            JSON.nullNode(),
                            JSON.getNodeFactory().numberNode(1),
                            JSON.getNodeFactory().textNode(""))) {
                var body =
                        JSON.createObjectNode()
                                .put("capability_id", "answer")
                                .put("capability_version", "1");
                body.set("input", JSON.valueToTree(Map.of("text", "hello")));
                body.set("delegation_id", value);
                assertThrows(ApiProblem.class, () -> f.executions.request(body));
            }
            f.flows.scan();
            f.complete(id, "result", "{\"answer\":\"legacy works\"}");
            f.flows.scan();
            assertEquals("COMPLETED", status(f, id));
        }
    }

    @Test
    void revokedDynamicTeamCannotTurnPlannerDecisionIntoAnotherRun() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            f.agents.create(
                    new AgentConfiguration.Configuration(
                            "planner",
                            0,
                            "Planner",
                            "Choose a declared member.",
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
                    "admin");
            f.access.register(
                    new ApiAccess.Capability(
                            "plan",
                            "1",
                            "planner",
                            DynamicProtocol.inputSchema(),
                            DynamicProtocol.decisionSchema(),
                            120),
                    "admin");
            var client = f.access.client("alpha");
            var grants = new HashSet<>(client.grants());
            grants.add("plan@1");
            f.access.save(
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
                    "admin");
            var leaf = f.access.definition("generate.text", "1", true).capability();
            f.publish(
                    new ExecutionDefinitions.Publication(
                            "team",
                            "1",
                            ExecutionDefinitions.Mode.MULTI_AGENT,
                            leaf.inputSchema(),
                            leaf.resultSchema(),
                            new ExecutionDefinitions.Limits(256000, 120, 1, 4),
                            null,
                            null,
                            new ExecutionDefinitions.MultiAgent(
                                    new ExecutionDefinitions.CapabilityRef("plan", "1"),
                                    List.of(
                                            new ExecutionDefinitions.Member(
                                                    "research",
                                                    "Read requested information",
                                                    new ExecutionDefinitions.CapabilityRef(
                                                            "generate.text", "1"),
                                                    "/answer")),
                                    2)));
            var a = new Authority(f);
            String delegation = a.grant("team"), id = start(f, "team", delegation);
            f.flows.scan();
            f.complete(
                    id,
                    "p1",
                    DynamicWorkflowEngineTest.delegate("research", Map.of("text", "next")));
            a.delegations.revoke(f.caller, delegation);
            f.flows.scan();
            assertEquals("FAILED", status(f, id));
            assertEquals(1, f.count("agent_run"));
            assertEquals(1, f.count("agent_api_workflow_node"));
        }
    }

    @Test
    void explicitRevocationSerializesWithOutputCommitAndCancelsOnlyAffectedDelegatedSessions()
            throws Exception {
        for (String change : List.of("delegation", "policy", "connection"))
            try (var f = new ExecutionTasksTest.Fixture();
                    var workers = Executors.newVirtualThreadPerTaskExecutor()) {
                f.publish(f.single("1"));
                var a = new Authority(f);
                a.policy("answer", SCOPES, true);
                String affectedGrant = a.issue("answer", SCOPES, true),
                        otherGrant = a.issue("answer", SCOPES, false);
                String affectedTask = start(f, "answer", affectedGrant),
                        otherTask = start(f, "answer", otherGrant),
                        legacyTask = start(f, "answer", null);
                f.flows.scan();
                var affected =
                        f.base.store.claim(
                                f.run(f.child(affectedTask, "result")), "affected", 60000);
                var unrelated =
                        f.base.store.claim(f.run(f.child(otherTask, "result")), "unrelated", 60000);
                var legacy =
                        f.base.store.claim(f.run(f.child(legacyTask, "result")), "legacy", 60000);
                assertNotNull(affected);
                assertNotNull(unrelated);
                assertNotNull(legacy);
                var entered = new CountDownLatch(1);
                var release = new CountDownLatch(1);
                var mutationStarted = new CountDownLatch(1);
                var writes = new AtomicInteger();
                var output =
                        workers.submit(
                                () ->
                                        f.base.store.fenced(
                                                affected,
                                                () -> {
                                                    entered.countDown();
                                                    try {
                                                        if (!release.await(10, TimeUnit.SECONDS))
                                                            throw new IllegalStateException(
                                                                    "output test release timed"
                                                                            + " out");
                                                    } catch (InterruptedException interrupted) {
                                                        Thread.currentThread().interrupt();
                                                        throw new IllegalStateException(
                                                                interrupted);
                                                    }
                                                    f.base.db.update(
                                                            "UPDATE agent_run SET output_text=?"
                                                                    + " WHERE run_id=?",
                                                            "committed-before-revocation",
                                                            affected.id());
                                                    writes.incrementAndGet();
                                                }));
                assertTrue(entered.await(5, TimeUnit.SECONDS));
                var mutation =
                        workers.submit(
                                () -> {
                                    mutationStarted.countDown();
                                    switch (change) {
                                        case "delegation" ->
                                                a.delegations.revoke(f.caller, affectedGrant);
                                        case "policy" -> a.disablePolicy();
                                        case "connection" -> a.disableConnection();
                                        default -> throw new AssertionError(change);
                                    }
                                });
                try {
                    assertTrue(mutationStarted.await(5, TimeUnit.SECONDS));
                    assertThrows(
                            TimeoutException.class,
                            () -> mutation.get(200, TimeUnit.MILLISECONDS),
                            "revocation returned while an authorized output held the session: "
                                    + change);
                } finally {
                    release.countDown();
                }
                assertTrue(output.get(10, TimeUnit.SECONDS));
                mutation.get(10, TimeUnit.SECONDS);
                assertEquals(1, writes.get());
                assertEquals(
                        "committed-before-revocation",
                        f.base.db.queryForObject(
                                "SELECT output_text FROM agent_run WHERE run_id=?",
                                String.class,
                                affected.id()));
                assertEquals("CANCELLED", f.base.store.run(affected.id()).status());
                assertFalse(f.base.store.active(affected));
                assertFalse(f.base.store.fenced(affected, writes::incrementAndGet));
                assertEquals(1, writes.get());
                assertEquals(
                        change.equals("policy") ? "CANCELLED" : "RUNNING",
                        f.base.store.run(unrelated.id()).status());
                assertEquals(!change.equals("policy"), f.base.store.active(unrelated));
                assertEquals("RUNNING", f.base.store.run(legacy.id()).status());
                assertTrue(f.base.store.active(legacy));
                assertTrue(f.base.store.fenced(legacy, writes::incrementAndGet));
                assertEquals(2, writes.get());
            }
    }
}
