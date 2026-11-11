package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.routing.RuleRouter.*;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;

class TaskRoutingTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static class Fixture extends ExecutionTasksTest.Fixture {
        final TaskRouting routing;

        Fixture() throws Exception {
            routing =
                    new TaskRouting(
                            base.db,
                            access,
                            definitions,
                            executions,
                            (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                            new AdminAudit(base.db, JSON),
                            JSON);
            ReflectionTestUtils.setField(routing, "multiAgentEnabled", true);
            publish(single("1"));
            publish(single("2"));
            publish(workflow());
        }

        Target target(String version) {
            return new Target("answer", version);
        }

        Policy policy(String version, String targetVersion) {
            return new Policy(
                    "main",
                    version,
                    List.of(
                            new Rule(
                                    "answer-text",
                                    100,
                                    List.of(
                                            new Condition(
                                                    "/task_type",
                                                    Operator.EQUALS,
                                                    JSON.valueToTree("answer"))),
                                    target(targetVersion))),
                    null);
        }

        void activate(Policy policy, TaskRouting.Mode mode) {
            routing.publish("alpha", policy, "fixture");
            long revision =
                    base.db.queryForObject(
                            "SELECT COALESCE(MAX(revision),0) FROM agent_route_binding WHERE"
                                    + " client_id='alpha'",
                            Long.class);
            routing.bind(
                    "alpha",
                    new TaskRouting.Binding(revision, policy.id(), policy.version(), mode),
                    "fixture");
        }

        TaskRouting.Request routeRequest() {
            return routing.request(
                    JSON.valueToTree(
                            Map.of(
                                    "task_type",
                                    "answer",
                                    "text",
                                    "hi",
                                    "input",
                                    Map.of("text", "hi"))));
        }

        Map<String, Object> dispatch(String key) {
            return routing.dispatch(caller, key, routeRequest(), "");
        }
    }

    @SuppressWarnings("unchecked")
    static Map<String, Object> decision(Map<String, Object> response) {
        return (Map<String, Object>) response.get("decision");
    }

    @Test
    void rulesDispatchThroughExistingEngineAndFreezeDecisionsAcrossPolicyUpdates()
            throws Exception {
        try (var f = new Fixture()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            var preview = f.routing.preview(f.caller, f.routeRequest());
            assertEquals(Outcome.SELECTED, ((Decision) preview.get("decision")).outcome());
            assertEquals(0, f.count("agent_api_workflow"));
            var first = f.dispatch("same");
            String id = (String) first.get("task_id");
            assertNotNull(id);
            assertEquals("RULE", decision(first).get("source"));
            assertEquals("1", f.executions.view(f.caller, id).get("capability_version"));
            assertEquals(0, f.count("agent_run"));
            f.activate(f.policy("2", "2"), TaskRouting.Mode.ACTIVE);
            assertEquals(id, f.dispatch("same").get("task_id"));
            assertEquals("1", f.dispatch("same").get("policy_version"));
            assertNotEquals(id, f.dispatch("new").get("task_id"));
            f.routing.bind(
                    "alpha",
                    new TaskRouting.Binding(2, "main", "1", TaskRouting.Mode.ACTIVE),
                    "fixture");
            assertEquals(3, f.routing.bindingHistory("alpha").size());
            assertEquals("1", f.dispatch("rollback").get("policy_version"));
            f.flows.scan();
            assertTrue(f.count("agent_run") > 0);
        }
    }

    @Test
    void policyVersionsAreImmutableAndBindingUpdatesUseCas() throws Exception {
        try (var f = new Fixture()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            assertEquals(
                    f.routing.viewPolicy("alpha", "main", "1").hash(),
                    f.routing.publish("alpha", f.policy("1", "1"), "fixture").hash());
            assertEquals(
                    "ROUTE_POLICY_VERSION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.routing.publish("alpha", f.policy("1", "2"), "fixture"))
                            .code);
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.routing.bind(
                                                    "alpha",
                                                    new TaskRouting.Binding(
                                                            0,
                                                            "main",
                                                            "1",
                                                            TaskRouting.Mode.ACTIVE),
                                                    "fixture"))
                            .code);
            assertEquals(
                    "INVALID_ROUTE_POLICY",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.routing.policyRequest(
                                                    JSON.valueToTree(
                                                            Map.of(
                                                                    "id", "main", "version", "1",
                                                                    "rules", List.of(), "unknown",
                                                                    true))))
                            .code);
        }
    }

    @Test
    void revocationExplicitSelectionShadowAndClarificationDoNotCreateWrongTasks() throws Exception {
        try (var f = new Fixture()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.SHADOW);
            var shadow = f.dispatch("shadow");
            assertEquals("SHADOW_ONLY", decision(shadow).get("outcome"));
            assertFalse(shadow.containsKey("task_id"));
            assertEquals(0, f.count("agent_api_workflow"));
            var explicit =
                    f.routing.request(
                            JSON.valueToTree(
                                    Map.of(
                                            "task_type",
                                            "answer",
                                            "target",
                                            Map.of("id", "answer", "version", "2"),
                                            "input",
                                            Map.of("text", "hi"))));
            var result = f.routing.dispatch(f.caller, "explicit", explicit, "");
            assertEquals("EXPLICIT", decision(result).get("source"));
            assertEquals(
                    "2",
                    f.executions
                            .view(f.caller, (String) result.get("task_id"))
                            .get("capability_version"));
            f.routing.bind(
                    "alpha",
                    new TaskRouting.Binding(1, "main", "1", TaskRouting.Mode.ACTIVE),
                    "fixture");
            var missing =
                    f.routing.request(
                            JSON.valueToTree(Map.of("task_type", "answer", "input", Map.of())));
            var needs = f.routing.dispatch(f.caller, "missing", missing, "");
            assertEquals("NEEDS_INPUT", decision(needs).get("outcome"));
            assertEquals(List.of("text"), decision(needs).get("missingFields"));
            assertEquals(1, f.count("agent_api_workflow"));
            f.revokeTop();
            var denied = f.dispatch("revoked");
            assertEquals("UNAVAILABLE", decision(denied).get("outcome"));
            assertEquals(1, f.count("agent_api_workflow"));
            assertEquals(
                    result.get("id"),
                    f.routing.dispatch(f.caller, "explicit", explicit, "").get("id"));
        }
    }

    @Test
    void dispatchIsAtomicConcurrentIdempotentAndScoped() throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            var futures = new ArrayList<Future<Map<String, Object>>>();
            for (int i = 0; i < 6; i++) futures.add(pool.submit(() -> f.dispatch("concurrent")));
            var ids = new HashSet<Object>();
            for (var future : futures) ids.add(future.get(15, TimeUnit.SECONDS).get("id"));
            assertEquals(1, ids.size());
            assertEquals(1, f.count("agent_route_decision"));
            assertEquals(1, f.count("agent_api_workflow"));
            var changed =
                    f.routing.request(
                            JSON.valueToTree(
                                    Map.of(
                                            "task_type",
                                            "answer",
                                            "input",
                                            Map.of("text", "different"))));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.routing.dispatch(f.caller, "concurrent", changed, ""))
                            .code);
            f.client("beta");
            var other = f.access.authenticate(f.key("beta").apiKey(), "tasks:read");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.routing.view(other, (String) ids.iterator().next()))
                            .status);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(f.base.db.getDataSource()));
            tx.executeWithoutResult(
                    status -> {
                        f.dispatch("rollback");
                        status.setRollbackOnly();
                    });
            assertEquals(1, f.count("agent_route_decision"));
            assertEquals(1, f.count("agent_api_workflow"));
            var rotated = f.access.authenticate(f.key("alpha").apiKey(), "tasks:read");
            assertEquals(
                    ids.iterator().next(),
                    f.routing.view(rotated, (String) ids.iterator().next()).get("id"));
        }
    }

    @Test
    void businessSubjectsHaveIndependentReceiptsAndCannotReadEachOthersDecisions()
            throws Exception {
        try (var f = new Fixture()) {
            var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
            var tenants =
                    new ApplicationTenants(f.base.db, governance, new AdminAudit(f.base.db, JSON));
            var beans = new org.springframework.beans.factory.support.StaticListableBeanFactory();
            beans.addBean("tenants", tenants);
            ReflectionTestUtils.setField(
                    f.access,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
            ReflectionTestUtils.setField(
                    governance,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
            var policy = tenants.get("alpha");
            tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha",
                            true,
                            false,
                            policy.revision(),
                            policy.tenant(),
                            policy.subject(),
                            100,
                            100),
                    "fixture");
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            var a = f.access.authenticate(f.credential.apiKey(), "tasks:create", "team", "alice");
            var b = f.access.authenticate(f.credential.apiKey(), "tasks:create", "team", "bob");
            var one = f.routing.dispatch(a, "same-key", f.routeRequest(), "");
            var two = f.routing.dispatch(b, "same-key", f.routeRequest(), "");
            assertNotEquals(one.get("id"), two.get("id"));
            assertNotEquals(one.get("task_id"), two.get("task_id"));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.routing.view(b, (String) one.get("id")))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.routing.view(f.caller, (String) one.get("id")))
                            .status);
        }
    }

    @Test
    void storageLimitsKeepExistingReceiptsReplayableAndRejectNewWorkAtomically() throws Exception {
        try (var f = new Fixture()) {
            ReflectionTestUtils.setField(f.routing, "maxDecisions", 1);
            f.activate(f.policy("1", "1"), TaskRouting.Mode.ACTIVE);
            var original = f.dispatch("one");
            assertEquals(original.get("id"), f.dispatch("one").get("id"));
            assertEquals(
                    "ROUTE_STORAGE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.dispatch("two")).code);
            assertEquals(1, f.count("agent_api_workflow"));
            assertEquals(1, f.count("agent_route_decision"));
            assertEquals(
                    "1",
                    ((List<Map<String, Object>>) f.routing.policies("alpha").get("items"))
                            .getFirst()
                            .get("policy_version"));
        }
    }

    @Test
    void workflowTargetsAndDisabledBindingsUseExistingContracts() throws Exception {
        try (var f = new Fixture()) {
            var policy = new Policy("flow", "1", List.of(), new Target("chain", "1"));
            f.activate(policy, TaskRouting.Mode.ACTIVE);
            var result = f.dispatch("workflow");
            assertEquals(
                    "WORKFLOW",
                    f.executions.view(f.caller, (String) result.get("task_id")).get("mode"));
            f.routing.bind(
                    "alpha",
                    new TaskRouting.Binding(1, "flow", "1", TaskRouting.Mode.DISABLED),
                    "fixture");
            assertEquals(
                    "ROUTING_DISABLED",
                    assertThrows(ApiProblem.class, () -> f.dispatch("disabled")).code);
            assertEquals(result.get("id"), f.dispatch("workflow").get("id"));
        }
    }
}
