package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;

class ExecutionTasksTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static class Fixture extends ApiWorkflowsTest.Fixture {
        final ExecutionDefinitions definitions;
        final DynamicWorkflowEngine engine;
        final ExecutionTasks executions;

        Fixture() throws Exception {
            var governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            definitions =
                    new ExecutionDefinitions(
                            base.db, access, governance, JSON, new AdminAudit(base.db, JSON));
            engine = new DynamicWorkflowEngine(base.db, access, tasks, base.store, JSON);
            ReflectionTestUtils.setField(engine, "enabled", true);
            var beans = new StaticListableBeanFactory();
            beans.addBean("definitions", definitions);
            ReflectionTestUtils.setField(
                    access,
                    "executionDefinitions",
                    beans.getBeanProvider(ExecutionDefinitions.class));
            ReflectionTestUtils.setField(flows, "executions", definitions);
            ReflectionTestUtils.setField(flows, "dynamic", engine);
            executions =
                    new ExecutionTasks(
                            base.db,
                            access,
                            definitions,
                            flows,
                            engine,
                            base.store,
                            governance,
                            JSON);
            ReflectionTestUtils.setField(executions, "multiAgentEnabled", true);
        }

        ExecutionDefinitions.Publication single(String version) {
            var leaf = access.definition("generate.text", "1", true).capability();
            return new ExecutionDefinitions.Publication(
                    "answer",
                    version,
                    ExecutionDefinitions.Mode.SINGLE_AGENT,
                    leaf.inputSchema(),
                    leaf.resultSchema(),
                    new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                    new ExecutionDefinitions.Single(
                            new ExecutionDefinitions.CapabilityRef("generate.text", "1")),
                    null,
                    null);
        }

        ExecutionDefinitions.Publication workflow() {
            var leaf = access.definition("generate.text", "1", true).capability();
            var template =
                    new WorkflowPlan(
                            List.of(
                                    new WorkflowPlan.Node(
                                            "first",
                                            "generate.text",
                                            "1",
                                            JSON.createObjectNode(),
                                            List.of(),
                                            List.of()),
                                    new WorkflowPlan.Node(
                                            "result",
                                            "generate.text",
                                            "1",
                                            JSON.createObjectNode(),
                                            List.of(),
                                            List.of(
                                                    new WorkflowPlan.Binding(
                                                            "text", "first", "/answer")))),
                            "result",
                            1,
                            128000,
                            120,
                            null);
            return new ExecutionDefinitions.Publication(
                    "chain",
                    "1",
                    ExecutionDefinitions.Mode.WORKFLOW,
                    leaf.inputSchema(),
                    leaf.resultSchema(),
                    new ExecutionDefinitions.Limits(128000, 120, 1, 2),
                    null,
                    new ExecutionDefinitions.Workflow(
                            template,
                            List.of(
                                    new ExecutionDefinitions.InputBinding(
                                            "first", "text", "/text"))),
                    null);
        }

        void publish(ExecutionDefinitions.Publication definition) {
            definitions.register(definition);
            var grant = definitions.grants("alpha");
            var values = new HashSet<>(grant.grants());
            values.add(definition.id() + "@" + definition.version());
            definitions.saveGrants("alpha", grant.revision(), values);
        }

        ExecutionTasks.Request request(String id, String version, String text) {
            return new ExecutionTasks.Request(
                    id, version, JSON.valueToTree(Map.of("text", text)), null);
        }

        String start(String capability) {
            return (String)
                    executions
                            .submit(
                                    caller,
                                    UUID.randomUUID().toString(),
                                    request(capability, "1", "hello"),
                                    ApiWorkflowsTest.PARENT)
                            .get("id");
        }

        void revokeTop() {
            var grants = definitions.grants("alpha");
            definitions.saveGrants("alpha", grants.revision(), Set.of());
        }
    }

    @Test
    void singleUsesOneFencedRunAndSamePublicEnvelopeAsVersionedWorkflow() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.single("1"));
            String single = f.start("answer");
            assertEquals("SINGLE_AGENT", f.executions.view(f.caller, single).get("mode"));
            assertEquals(0, f.count("agent_run"));
            f.flows.scan();
            f.complete(single, "result", "{\"answer\":\"one\"}");
            f.flows.scan();
            var one = f.executions.result(f.caller, single);
            assertEquals("one", ((JsonNode) one.get("data")).path("answer").asText());
            assertEquals(1, f.count("agent_run"));
            f.publish(f.workflow());
            String workflow = f.start("chain");
            f.flows.scan();
            assertNull(f.child(workflow, "result"));
            assertEquals(
                    "hello",
                    JSON.readTree(f.base.store.run(f.run(f.child(workflow, "first"))).text())
                            .path("text")
                            .asText());
            f.complete(workflow, "first", "{\"answer\":\"derived\"}");
            f.flows.scan();
            assertEquals(
                    "derived",
                    JSON.readTree(f.base.store.run(f.run(f.child(workflow, "result"))).text())
                            .path("text")
                            .asText());
            f.complete(workflow, "result", "{\"answer\":\"two\"}");
            f.flows.scan();
            var two = f.executions.result(f.caller, workflow);
            assertEquals(one.keySet(), two.keySet());
            assertEquals("WORKFLOW", two.get("mode"));
            assertEquals("two", ((JsonNode) two.get("data")).path("answer").asText());
            assertEquals(3, f.count("agent_run"));
            assertFalse(
                    JSON.writeValueAsString(f.executions.view(f.caller, workflow))
                            .contains("systemPrompt"));
        }
    }

    @Test
    void concurrentAdmissionAndCanonicalReplayCreateOneParentAndOneRun() throws Exception {
        try (var f = new Fixture();
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            f.publish(f.single("1"));
            var futures = new ArrayList<Future<String>>();
            for (int i = 0; i < 6; i++)
                futures.add(
                        threads.submit(
                                () ->
                                        (String)
                                                f.executions
                                                        .submit(
                                                                f.caller,
                                                                "same",
                                                                f.request("answer", "1", "hello"),
                                                                "")
                                                        .get("id")));
            var ids = new HashSet<String>();
            for (var future : futures) ids.add(future.get(10, TimeUnit.SECONDS));
            assertEquals(1, ids.size());
            f.flows.scan();
            f.flows.scan();
            assertEquals(1, f.count("agent_run"));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.executions.submit(
                                                    f.caller,
                                                    "same",
                                                    f.request("answer", "1", "changed"),
                                                    ""))
                            .code);
            f.definitions.enable("answer", "1", false);
            assertEquals(
                    ids.iterator().next(),
                    f.executions
                            .submit(f.caller, "same", f.request("answer", "1", "hello"), "")
                            .get("id"));
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.executions.submit(
                                    f.caller, "new", f.request("answer", "1", "hello"), ""));
        }
    }

    @Test
    void topLevelAndLeafGrantsAreBothRequiredAndRevocationFencesAnAcceptedChild() throws Exception {
        try (var f = new Fixture()) {
            f.definitions.register(f.single("1"));
            assertThrows(ApiProblem.class, () -> f.start("answer"));
            assertEquals(0, f.count("agent_api_workflow"));
            f.definitions.saveGrants("alpha", 0, Set.of("answer@1"));
            String id = f.start("answer");
            f.flows.scan();
            String run = f.run(f.child(id, "result"));
            f.revokeTop();
            assertNull(f.base.store.claim(run, "late", 60000));
            f.flows.scan();
            assertEquals("FAILED", f.executions.view(f.caller, id).get("status"));
            f.definitions.saveGrants("alpha", 2, Set.of("answer@1"));
            var current = f.access.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            current.id(),
                            current.name(),
                            current.environment(),
                            true,
                            current.revision(),
                            Set.of("combine.text@1"),
                            current.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "test");
            assertThrows(ApiProblem.class, () -> f.start("answer"));
            assertEquals(1, f.count("agent_api_workflow"));
        }
    }

    @Test
    void keyRotationKeepsAcceptedContinuationWhileRequestsRevalidateTheKey() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.workflow());
            String id = f.start("chain");
            f.flows.scan();
            f.access.revoke("alpha", f.credential.credential().id(), "test");
            f.complete(id, "first", "{\"answer\":\"next\"}");
            f.flows.scan();
            assertNotNull(f.child(id, "result"));
            assertThrows(ApiProblem.class, () -> f.executions.view(f.caller, id));
            var fresh = f.access.authenticate(f.key("alpha").apiKey(), "tasks:read");
            assertEquals(id, f.executions.view(fresh, id).get("id"));
        }
    }

    @Test
    void unifiedIdsAreOwnedAndDoNotExposeLegacyParentsOrMutableConfiguration() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.single("1"));
            String id = f.start("answer");
            f.client("beta");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.executions.view(other, id)).status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.executions.result(other, id)).status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.executions.cancel(other, id, 1, "cancel"))
                            .status);
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.flows.view(f.caller, id)).status);
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.flows.result(f.caller, id)).status);
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.flows.cancel(f.caller, id, 1, "legacy"))
                            .status);
            String legacy = f.submit(ApiWorkflowsTest.chain());
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.executions.view(f.caller, legacy))
                            .status);
            var body =
                    JSON.valueToTree(
                            Map.of(
                                    "capability_id",
                                    "answer",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "hi"),
                                    "mode",
                                    "MULTI_AGENT"));
            assertEquals(
                    "UNKNOWN_FIELD",
                    assertThrows(ApiProblem.class, () -> f.executions.request(body)).code);
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void failedAdmissionAndOuterRollbackLeaveNoPartialParentOrMapping() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.workflow());
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            tx.execute(
                                    status -> {
                                        f.start("chain");
                                        throw new IllegalStateException("rollback");
                                    }));
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_api_workflow_node"));
            var invalid =
                    new ExecutionTasks.Request(
                            "chain", "1", JSON.valueToTree(Map.of("wrong", "input")), null);
            assertEquals(
                    "INPUT_SCHEMA_INVALID",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.executions.submit(f.caller, "bad", invalid, ""))
                            .code);
            assertEquals(0, f.count("agent_api_workflow"));
        }
    }

    @Test
    void cancellationIsSameCasContractAndReceiptCanBeReplayedWithoutNewDispatch() throws Exception {
        try (var f = new Fixture()) {
            f.publish(f.workflow());
            String id = f.start("chain");
            f.flows.scan();
            long revision = ((Number) f.executions.view(f.caller, id).get("revision")).longValue();
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.executions.cancel(f.caller, id, revision - 1, "stale"))
                            .code);
            var receipt = f.executions.cancel(f.caller, id, revision, "cancel");
            assertTrue(receipt.containsKey("task"));
            assertFalse(receipt.containsKey("workflow"));
            assertEquals(
                    JSON.readTree(JSON.writeValueAsString(receipt)),
                    JSON.readTree(
                            JSON.writeValueAsString(
                                    f.executions.cancel(f.caller, id, revision, "cancel"))));
            f.flows.scan();
            assertNull(f.child(id, "result"));
            assertEquals(
                    "TASK_HAS_NO_RESULT",
                    assertThrows(ApiProblem.class, () -> f.executions.result(f.caller, id)).code);
        }
    }
}
