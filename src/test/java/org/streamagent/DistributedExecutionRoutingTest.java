package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.execution.ExecutionCapabilities;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.stream.Stream;

/** Shared durable state, with independent local capability views and no Docker/model calls. */
class DistributedExecutionRoutingTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiAgentTaskAccessTest.JSON;
    static final ExecutionCapabilities NO_SANDBOX =
            definition ->
                    definition.agentTaskPolicy() == null
                            || definition.agentTaskPolicy().tools().stream()
                                    .noneMatch(tool -> tool.sandboxPolicy() != null);

    @ParameterizedTest
    @MethodSource("databases")
    void incompatibleWorkerSkipsClaimWithoutMutatingAuthorityOrRecovery(String backend)
            throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            SandboxApplicationPolicyTest.configure(f);
            SandboxApplicationPolicyTest.publish(f);
            var task = f.submit(f.caller(), "execute.python", "1", 2);
            String session = f.session(task);
            String id =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE session_id=?",
                            String.class,
                            session);
            ReflectionTestUtils.setField(f.tasks, "executionCapabilities", NO_SANDBOX);
            assertFalse(f.base.store.candidates().contains(id));
            assertNull(f.base.store.claim(id, "incompatible", 60000));
            assertEquals("CREATED", f.base.store.run(id).status());
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT error_code FROM agent_api_task WHERE session_id=?",
                            String.class,
                            session));
            ReflectionTestUtils.setField(
                    f.tasks, "executionCapabilities", (ExecutionCapabilities) definition -> true);
            var run = f.base.store.claim(id, "compatible", 60000);
            assertNotNull(run);
            ReflectionTestUtils.setField(f.tasks, "executionCapabilities", NO_SANDBOX);
            ReflectionTestUtils.setField(
                    f.access, "sandboxPolicies", SandboxApplicationPolicyTest.catalog(true, false));
            ReflectionTestUtils.setField(
                    f.access, "toolSettings", SandboxApplicationPolicyTest.settings(false));
            assertTrue(f.base.store.active(run));
            assertTrue(f.base.store.renew(run, 60000));
            f.base.db.update(
                    "UPDATE agent_run SET lease_until=? WHERE run_id=?",
                    f.base.store.now() - 1,
                    id);
            assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("RUNNING", f.base.store.run(id).status());
            ReflectionTestUtils.setField(
                    f.tasks, "executionCapabilities", (ExecutionCapabilities) definition -> true);
            assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("CREATED", f.base.store.run(id).status());
            f.grants(Set.of("generate.text@1", "read.public@2"));
            assertNull(f.base.store.claim(id, "compatible", 60000));
            assertEquals("CANCELLED", f.base.store.run(id).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void incompatiblePrefixCannotHideLaterWorkInTheSameTenant(String backend) throws Exception {
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            SandboxApplicationPolicyTest.configure(f);
            SandboxApplicationPolicyTest.publish(f);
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
                            128,
                            4,
                            1000,
                            1000000,
                            120),
                    "test");
            var caller = f.caller();
            var incompatible = new ArrayList<String>();
            for (int index = 0; index < 70; index++) {
                String task = (String) f.submit(caller, "execute.python", "1", 2).get("id");
                String run =
                        f.base.db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                task);
                incompatible.add(run);
                f.base.db.update(
                        "UPDATE agent_run SET created_at=? WHERE run_id=?", index + 1, run);
            }
            String task = (String) f.submit(caller, "generate.text", "1", 1).get("id");
            String compatible =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            ReflectionTestUtils.setField(f.tasks, "executionCapabilities", NO_SANDBOX);
            assertEquals(
                    List.of(compatible),
                    f.base.store.candidates(),
                    "filter before per-tenant choice, including the second page");
            ReflectionTestUtils.setField(f.base.store, "governance", null);
            assertEquals(
                    List.of(compatible),
                    f.base.store.candidates(),
                    "ungoverned selection must also pass the incompatible prefix");
            assertNotNull(f.base.store.claim(compatible, "compatible", 60000));
            for (String id : incompatible) assertEquals("CREATED", f.base.store.run(id).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void everyCoordinatorModePreservesRemoteChildrenAcrossLocalConfigurationChanges(String backend)
            throws Exception {
        for (String mode : List.of("v2", "single", "workflow", "multi", "trial"))
            try (var f = new RoutingFixture(backend, mode)) {
                String parent = f.start(mode);
                f.flows.scan();
                if (mode.equals("multi")) {
                    var planner = f.claimChild(parent, "p1");
                    assertNotNull(planner);
                    f.complete(
                            planner,
                            DynamicWorkflowEngineTest.delegate(
                                    "python", Map.of("text", "compute")));
                    f.flows.scan();
                }
                String node = mode.equals("multi") ? "d1_1" : "result";
                var run = f.claimChild(parent, node);
                assertNotNull(run, mode);
                ReflectionTestUtils.setField(f.f.tasks, "executionCapabilities", NO_SANDBOX);
                ReflectionTestUtils.setField(
                        f.f.access,
                        "sandboxPolicies",
                        SandboxApplicationPolicyTest.catalog(true, false));
                ReflectionTestUtils.setField(
                        f.f.access, "toolSettings", SandboxApplicationPolicyTest.settings(false));
                ReflectionTestUtils.setField(f.f.access, "agentTasksEnabled", false);
                f.flows.scan();
                assertEquals("RUNNING", f.status(parent), mode);
                assertEquals("RUNNING", f.f.base.store.run(run.id()).status(), mode);
                assertTrue(f.f.base.store.active(run), mode);
                assertDoesNotThrow(() -> f.f.security.identity(run.sessionId()));
                var grants = new HashSet<>(f.f.access.client("alpha").grants());
                grants.remove("execute.python@1");
                f.f.grants(grants);
                f.flows.scan();
                assertEquals("FAILED", f.status(parent), mode);
                assertEquals("CANCELLED", f.f.base.store.run(run.id()).status(), mode);
            }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledDispatchDefersParentsWhileCancelAndExpiryRemainEffective(String backend)
            throws Exception {
        try (var f = new RoutingFixture(backend, "single")) {
            String parent = f.start("single");
            ReflectionTestUtils.setField(f.f.access, "agentTasksEnabled", false);
            f.flows.scan();
            assertEquals("QUEUED", f.status(parent));
            assertEquals(
                    0, f.f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            ReflectionTestUtils.setField(f.f.access, "agentTasksEnabled", true);
            f.flows.scan();
            var run = f.claimChild(parent, "result");
            assertNotNull(run);
            ReflectionTestUtils.setField(f.f.access, "agentTasksEnabled", false);
            long revision =
                    f.f.base.db.queryForObject(
                            "SELECT revision FROM agent_api_workflow WHERE workflow_id=?",
                            Long.class,
                            parent);
            f.executions.cancel(f.caller, parent, revision, "cancel");
            assertEquals("CANCELLED", f.f.base.store.run(run.id()).status());
            ReflectionTestUtils.setField(f.f.access, "agentTasksEnabled", true);
            String expired = f.start("single");
            ReflectionTestUtils.setField(f.f.access, "agentTasksEnabled", false);
            f.f.base.db.update(
                    "UPDATE agent_api_workflow SET deadline=? WHERE workflow_id=?",
                    f.f.base.store.now() - 1,
                    expired);
            f.flows.scan();
            assertEquals("EXPIRED", f.status(expired));
        }
    }

    static final class RoutingFixture implements AutoCloseable {
        final ApiAgentTaskAccessTest.Fixture f;
        final ApiWorkflows flows;
        final ExecutionTasks executions;
        final ExecutionDefinitions definitions;
        final AdminExecutionTrials trials;
        final ApiAccess.Principal caller;
        final ApiAccess.Issued key;

        RoutingFixture(String backend, String mode) throws Exception {
            f = new ApiAgentTaskAccessTest.Fixture(backend);
            SandboxApplicationPolicyTest.configure(f);
            SandboxApplicationPolicyTest.publish(f);
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var audit = new AdminAudit(f.base.db, JSON);
            flows = new ApiWorkflows(f.base.db, f.access, f.tasks, f.base.store, governance, JSON);
            definitions = new ExecutionDefinitions(f.base.db, f.access, governance, JSON, audit);
            var dynamic =
                    new DynamicWorkflowEngine(f.base.db, f.access, f.tasks, f.base.store, JSON);
            ReflectionTestUtils.setField(dynamic, "enabled", true);
            ReflectionTestUtils.setField(definitions, "multiAgentEnabled", true);
            ReflectionTestUtils.setField(flows, "executions", definitions);
            ReflectionTestUtils.setField(flows, "dynamic", dynamic);
            var beans = new StaticListableBeanFactory();
            beans.addBean("definitions", definitions);
            ReflectionTestUtils.setField(
                    f.access,
                    "executionDefinitions",
                    beans.getBeanProvider(ExecutionDefinitions.class));
            executions =
                    new ExecutionTasks(
                            f.base.db,
                            f.access,
                            definitions,
                            flows,
                            dynamic,
                            f.base.store,
                            governance,
                            JSON);
            ReflectionTestUtils.setField(executions, "multiAgentEnabled", true);
            trials =
                    new AdminExecutionTrials(
                            f.base.db, f.access, definitions, executions, governance, audit);
            var python = new ExecutionDefinitions.CapabilityRef("execute.python", "1");
            if (mode.equals("multi")) {
                f.agents.create(ApiAgentTaskAccessTest.agent("planner", List.of(), 0), "test");
                f.access.register(
                        new ApiAccess.Capability(
                                "plan",
                                "1",
                                "planner",
                                DynamicProtocol.inputSchema(),
                                DynamicProtocol.decisionSchema(),
                                120),
                        "test");
                f.grants(Set.of("generate.text@1", "read.public@2", "execute.python@1", "plan@1"));
                definitions.register(
                        new ExecutionDefinitions.Publication(
                                "execute",
                                "1",
                                ExecutionDefinitions.Mode.MULTI_AGENT,
                                ApiAgentTaskAccessTest.INPUT,
                                ApiAgentTaskAccessTest.OUTPUT,
                                new ExecutionDefinitions.Limits(192000, 120, 1, 3),
                                null,
                                null,
                                new ExecutionDefinitions.MultiAgent(
                                        new ExecutionDefinitions.CapabilityRef("plan", "1"),
                                        List.of(
                                                new ExecutionDefinitions.Member(
                                                        "python", "Compute", python, "/answer")),
                                        2)));
            } else if (mode.equals("workflow")) {
                var template = plan(JSON.createObjectNode());
                definitions.register(
                        new ExecutionDefinitions.Publication(
                                "execute",
                                "1",
                                ExecutionDefinitions.Mode.WORKFLOW,
                                ApiAgentTaskAccessTest.INPUT,
                                ApiAgentTaskAccessTest.OUTPUT,
                                new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                                null,
                                new ExecutionDefinitions.Workflow(
                                        template,
                                        List.of(
                                                new ExecutionDefinitions.InputBinding(
                                                        "result", "text", "/text"))),
                                null));
            } else
                definitions.register(
                        new ExecutionDefinitions.Publication(
                                "execute",
                                "1",
                                ExecutionDefinitions.Mode.SINGLE_AGENT,
                                ApiAgentTaskAccessTest.INPUT,
                                ApiAgentTaskAccessTest.OUTPUT,
                                new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                                new ExecutionDefinitions.Single(python),
                                null,
                                null));
            definitions.saveGrants("alpha", 0, Set.of("execute@1"));
            key = f.key();
            caller = f.access.authenticate(key.apiKey(), "tasks:create");
        }

        WorkflowPlan plan(com.fasterxml.jackson.databind.JsonNode input) {
            return new WorkflowPlan(
                    List.of(
                            new WorkflowPlan.Node(
                                    "result", "execute.python", "1", input, List.of(), List.of())),
                    "result",
                    1,
                    64000,
                    120,
                    JSON.createObjectNode());
        }

        String start(String mode) {
            var input = JSON.valueToTree(Map.of("text", "compute"));
            var request = new ExecutionTasks.Request("execute", "1", input, null);
            return (String)
                    (mode.equals("v2")
                                    ? flows.submit(
                                            caller, UUID.randomUUID().toString(), plan(input), "")
                                    : mode.equals("trial")
                                            ? trials.submit(
                                                    "alpha",
                                                    key.credential().id(),
                                                    UUID.randomUUID().toString(),
                                                    request,
                                                    "",
                                                    "admin:test")
                                            : executions.submit(
                                                    caller,
                                                    UUID.randomUUID().toString(),
                                                    request,
                                                    ""))
                            .get("id");
        }

        String status(String parent) {
            return f.base.db.queryForObject(
                    "SELECT status FROM agent_api_workflow WHERE workflow_id=?",
                    String.class,
                    parent);
        }

        DurableStore.Run claimChild(String parent, String node) {
            String run =
                    f.base.db.queryForObject(
                            "SELECT t.run_id FROM agent_api_task t JOIN agent_api_workflow_node n"
                                + " ON n.task_id=t.task_id WHERE n.workflow_id=? AND n.node_id=?",
                            String.class,
                            parent,
                            node);
            return f.base.store.claim(run, "compatible", 60000);
        }

        void complete(DurableStore.Run run, String output) {
            assertTrue(
                    f.base.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText(output)
                                    .build()));
            f.base.store.complete(run, output);
            assertEquals("COMPLETED", f.base.store.run(run.id()).status());
        }

        @Override
        public void close() {
            f.close();
        }
    }
}
