package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class AdminExecutionTrialsTest {
    static final String ACTOR = "admin:test";
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiPlatformTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static class Fixture extends ApiWorkflowsTest.Fixture {
        final ExecutionDefinitions definitions;
        final ExecutionTasks executions;
        final AdminExecutionTrials trials;
        final TenantGovernance governance;

        Fixture(String backend) throws Exception {
            super(backend);
            governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            var audit = new AdminAudit(base.db, JSON);
            definitions = new ExecutionDefinitions(base.db, access, governance, JSON, audit);
            var engine = new DynamicWorkflowEngine(base.db, access, tasks, base.store, JSON);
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
            trials =
                    new AdminExecutionTrials(
                            base.db, access, definitions, executions, governance, audit);
            var leaf = access.definition("generate.text", "1", true).capability();
            definitions.register(
                    new ExecutionDefinitions.Publication(
                            "answer",
                            "1",
                            ExecutionDefinitions.Mode.SINGLE_AGENT,
                            leaf.inputSchema(),
                            leaf.resultSchema(),
                            new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                            new ExecutionDefinitions.Single(
                                    new ExecutionDefinitions.CapabilityRef("generate.text", "1")),
                            null,
                            null));
            definitions.saveGrants("alpha", 0, Set.of("answer@1"));
            base.db.update(
                    "UPDATE agent_api_client SET rate_count=0,rate_window=? WHERE"
                            + " client_id='alpha'",
                    base.store.now() / 60000);
        }

        String keyId() {
            return credential.credential().id();
        }

        ExecutionTasks.Request trialRequest(String text) {
            return new ExecutionTasks.Request(
                    "answer", "1", JSON.valueToTree(Map.of("text", text)), null);
        }

        Map<String, Object> trial(String key) {
            return trials.submit(
                    "alpha",
                    keyId(),
                    key,
                    trialRequest("private-test-input"),
                    ApiWorkflowsTest.PARENT,
                    ACTOR);
        }

        int audits(String action) {
            return base.db.queryForObject(
                    "SELECT COUNT(*) FROM agent_admin_audit WHERE action_name=?",
                    Integer.class,
                    action);
        }

        long rate() {
            return base.db.queryForObject(
                    "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'", Long.class);
        }

        TransactionTemplate tx() {
            return new TransactionTemplate(
                    new DataSourceTransactionManager(base.db.getDataSource()));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentTrialsReplayOneAuditedParentAndCannotCollideWithPublicSubmission(String backend)
            throws Exception {
        try (var f = new Fixture(backend);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            String production =
                    (String)
                            f.executions
                                    .submit(
                                            f.caller,
                                            "same",
                                            f.trialRequest("private-test-input"),
                                            "")
                                    .get("id");
            var futures = new ArrayList<Future<String>>();
            var start = new CountDownLatch(1);
            for (int i = 0; i < 6; i++)
                futures.add(
                        executor.submit(
                                () -> {
                                    start.await();
                                    return (String) f.trial("same").get("id");
                                }));
            start.countDown();
            var ids = new HashSet<String>();
            for (var future : futures) ids.add(future.get(10, TimeUnit.SECONDS));
            assertEquals(1, ids.size());
            assertFalse(ids.contains(production));
            assertEquals(2, f.count("agent_api_workflow"));
            assertEquals(1, f.count("agent_admin_execution_trial"));
            assertEquals(1, f.audits("execution_trial_created"));
            f.flows.scan();
            assertEquals(2, f.count("agent_run"));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.trials.submit(
                                                    "alpha",
                                                    f.keyId(),
                                                    "same",
                                                    f.trialRequest("different"),
                                                    "",
                                                    ACTOR))
                            .code);
            assertEquals(
                    "TRIAL_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.trials.view("alpha", f.keyId(), production))
                            .code);
            assertEquals(
                    "TRIAL_NOT_FOUND",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.trials.cancel(
                                                    "alpha",
                                                    f.keyId(),
                                                    production,
                                                    1,
                                                    "deny",
                                                    ACTOR))
                            .code);
            String audit =
                    f.base.db.queryForObject(
                            "SELECT details_json FROM agent_admin_audit WHERE"
                                    + " action_name='execution_trial_created'",
                            String.class);
            for (String secret :
                    List.of("private-test-input", f.credential.apiKey(), "Return a JSON object"))
                assertFalse(audit.contains(secret));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void admissionRollbackLeavesNoTaskMappingOrAuditButRetainsItsCommittedRateCharge(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            f.tx().execute(
                            status -> {
                                f.trial("rollback");
                                status.setRollbackOnly();
                                return null;
                            });
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_api_workflow_node"));
            assertEquals(0, f.count("agent_admin_execution_trial"));
            assertEquals(0, f.audits("execution_trial_created"));
            assertEquals(1, f.rate());
            var accepted = f.trial("rollback");
            assertNotNull(accepted.get("id"));
            assertEquals(1, f.count("agent_admin_execution_trial"));
            assertEquals(1, f.audits("execution_trial_created"));
            long duration =
                    ((Number) accepted.get("deadline")).longValue()
                            - ((Number) accepted.get("created_at")).longValue();
            assertEquals(120000, duration, "trial keeps the published execution deadline");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cancelReceiptAndAuditCommitTogetherAndReplayAcrossKeyRotationOnlyOnce(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var task = f.trial("cancel");
            String id = (String) task.get("id");
            long revision = ((Number) task.get("revision")).longValue();
            f.tx().execute(
                            status -> {
                                f.trials.cancel(
                                        "alpha", f.keyId(), id, revision, "cancel-once", ACTOR);
                                status.setRollbackOnly();
                                return null;
                            });
            assertEquals(
                    "QUEUED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_api_workflow WHERE workflow_id=?",
                            String.class,
                            id));
            assertEquals(0, f.count("agent_api_workflow_command"));
            assertEquals(0, f.audits("execution_trial_cancelled"));
            var receipt = f.trials.cancel("alpha", f.keyId(), id, revision, "cancel-once", ACTOR);
            assertEquals(1, f.audits("execution_trial_cancelled"));
            var next = f.key("alpha");
            f.access.revoke("alpha", f.keyId(), "test");
            var replay =
                    f.trials.cancel(
                            "alpha",
                            next.credential().id(),
                            id,
                            revision,
                            "cancel-once",
                            "admin:rotated");
            assertEquals(receipt.get("command_id"), replay.get("command_id"));
            assertEquals(1, f.count("agent_api_workflow_command"));
            assertEquals(1, f.audits("execution_trial_cancelled"));
            var denied =
                    assertThrows(ApiProblem.class, () -> f.trials.view("alpha", f.keyId(), id));
            assertEquals(403, denied.status);
            assertEquals("TRIAL_KEY_UNAVAILABLE", denied.code);
            assertEquals(id, f.trials.view("alpha", next.credential().id(), id).get("id"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void trialScopesAreOperationSpecificAndNoCredentialIsIssuedImplicitly(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var createOnly =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create"), f.base.store.now() + 60000),
                            "test");
            assertEquals(
                    "SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.trials.submit(
                                                    "alpha",
                                                    createOnly.credential().id(),
                                                    "create-only",
                                                    f.trialRequest("hello"),
                                                    "",
                                                    ACTOR))
                            .code);
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.rate());
            var createRead =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("tasks:create", "tasks:read"),
                                    f.base.store.now() + 60000),
                            "test");
            String id =
                    (String)
                            f.trials
                                    .submit(
                                            "alpha",
                                            createRead.credential().id(),
                                            "create-read",
                                            f.trialRequest("hello"),
                                            "",
                                            ACTOR)
                                    .get("id");
            assertEquals(
                    "SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.trials.cancel(
                                                    "alpha",
                                                    createRead.credential().id(),
                                                    id,
                                                    1,
                                                    "deny",
                                                    ACTOR))
                            .code);
            assertEquals(
                    "SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.trials.capabilities(
                                                    "alpha",
                                                    createRead.credential().id(),
                                                    10,
                                                    null))
                            .code);
            var catalog =
                    f.access.issue(
                            "alpha",
                            new ApiAccess.KeyRequest(
                                    Set.of("capabilities:read"), f.base.store.now() + 60000),
                            "test");
            assertEquals(
                    1,
                    f.trials
                            .capabilities("alpha", catalog.credential().id(), 10, null)
                            .items()
                            .size());
            assertEquals(4, f.count("agent_api_key"));
            assertEquals(
                    "SCOPE_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.trials.view("alpha", catalog.credential().id(), id))
                            .code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void authorizationAndInputFailuresStillConsumeNormalRateWithoutCreatingWork(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var grants = f.definitions.grants("alpha");
            f.definitions.saveGrants("alpha", grants.revision(), Set.of());
            assertEquals(
                    "EXECUTION_DENIED",
                    assertThrows(ApiProblem.class, () -> f.trial("no-grant")).code);
            assertEquals(1, f.rate());
            assertEquals(0, f.count("agent_api_workflow"));
            grants = f.definitions.grants("alpha");
            f.definitions.saveGrants("alpha", grants.revision(), Set.of("answer@1"));
            long beforeWindow =
                    f.base.db.queryForObject(
                            "SELECT rate_window FROM agent_api_client WHERE client_id='alpha'",
                            Long.class);
            assertEquals(
                    "INPUT_SCHEMA_INVALID",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.trials.submit(
                                                    "alpha",
                                                    f.keyId(),
                                                    "bad-input",
                                                    f.trialRequest("x".repeat(101)),
                                                    "",
                                                    ACTOR))
                            .code);
            long afterWindow =
                    f.base.db.queryForObject(
                            "SELECT rate_window FROM agent_api_client WHERE client_id='alpha'",
                            Long.class);
            assertEquals(beforeWindow == afterWindow ? 2 : 1, f.rate());
            f.access.authenticate(f.credential.apiKey(), "tasks:read");
            long lastWindow =
                    f.base.db.queryForObject(
                            "SELECT rate_window FROM agent_api_client WHERE client_id='alpha'",
                            Long.class);
            assertEquals(
                    lastWindow == afterWindow ? (beforeWindow == afterWindow ? 3 : 2) : 1,
                    f.rate());
            assertEquals(0, f.count("agent_admin_execution_trial"));
            assertEquals(0, f.audits("execution_trial_created"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void revocationBetweenRateAdmissionAndTaskTransactionIsRejectedWithoutAnAdmin401(String backend)
            throws Exception {
        try (var f = new Fixture(backend);
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var locked = new CountDownLatch(1);
            var revoke = new CountDownLatch(1);
            var gate =
                    executor.submit(
                            () ->
                                    f.governance.tenant(
                                            ApiAccess.tenant("alpha"),
                                            () -> {
                                                locked.countDown();
                                                try {
                                                    assertTrue(revoke.await(8, TimeUnit.SECONDS));
                                                } catch (InterruptedException interrupted) {
                                                    throw new IllegalStateException(interrupted);
                                                }
                                                f.access.revoke("alpha", f.keyId(), "test");
                                                return null;
                                            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            var trial = executor.submit(() -> f.trial("revocation-race"));
            try {
                await().atMost(Duration.ofSeconds(5))
                        .pollInterval(Duration.ofMillis(10))
                        .until(() -> f.rate() == 1);
            } finally {
                revoke.countDown();
            }
            gate.get(10, TimeUnit.SECONDS);
            var failed =
                    assertThrows(ExecutionException.class, () -> trial.get(10, TimeUnit.SECONDS));
            var failure = assertInstanceOf(ApiProblem.class, failed.getCause());
            assertEquals(403, failure.status);
            assertEquals("TRIAL_KEY_UNAVAILABLE", failure.code);
            assertEquals(0, f.count("agent_api_workflow"));
            assertEquals(0, f.count("agent_admin_execution_trial"));
            assertEquals(1, f.rate());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void recentPagesBreakTimestampTiesAndOnlyReturnSmallTrialMetadata(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            var expected = new HashSet<String>();
            for (int i = 0; i < 3; i++) expected.add((String) f.trial("recent-" + i).get("id"));
            f.executions.submit(
                    f.caller, "production", f.trialRequest("private-production-input"), "");
            f.base.db.update("UPDATE agent_admin_execution_trial SET created_at=100");
            var actual = new HashSet<String>();
            String cursor = null;
            int pages = 0;
            do {
                var page = f.trials.recent("alpha", f.keyId(), 1, cursor);
                assertEquals(1, page.items().size());
                assertTrue(actual.add((String) page.items().getFirst().get("id")));
                cursor = page.nextCursor();
                assertTrue(++pages <= 3);
                String body = JSON.writeValueAsString(page);
                for (String forbidden :
                        List.of(
                                "private-test-input",
                                "private-production-input",
                                "inputSchema",
                                "systemPrompt",
                                "result_json",
                                "definition_json")) assertFalse(body.contains(forbidden));
            } while (cursor != null);
            assertEquals(expected, actual);
            assertEquals(3, f.audits("execution_trial_created"));
            f.client("beta");
            var beta = f.key("beta");
            assertTrue(f.trials.recent("beta", beta.credential().id(), 10, null).items().isEmpty());
            var first = f.trials.recent("alpha", f.keyId(), 1, null);
            assertEquals(
                    "INVALID_PAGE_CURSOR",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.trials.recent(
                                                    "beta",
                                                    beta.credential().id(),
                                                    1,
                                                    first.nextCursor()))
                            .code);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rotationPreservesAcceptedTrialAndCurrentTopGrantStillFencesItsRun(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
            String id = (String) f.trial("running").get("id");
            f.flows.scan();
            String child = f.child(id, "result");
            var run = f.base.store.claim(f.run(child), "trial", 60000);
            assertNotNull(run);
            f.access.revoke("alpha", f.keyId(), "test");
            var next = f.key("alpha");
            assertTrue(f.base.store.active(run));
            f.base.store.complete(run, "{\"answer\":\"private-model-result\"}");
            f.flows.scan();
            assertEquals(
                    "private-model-result",
                    ((JsonNode) f.trials.result("alpha", next.credential().id(), id).get("data"))
                            .path("answer")
                            .asText());
            String pending =
                    (String)
                            f.trials
                                    .submit(
                                            "alpha",
                                            next.credential().id(),
                                            "revoke-grant",
                                            f.trialRequest("hello"),
                                            "",
                                            ACTOR)
                                    .get("id");
            f.flows.scan();
            var grants = f.definitions.grants("alpha");
            f.definitions.saveGrants("alpha", grants.revision(), Set.of());
            assertNull(f.base.store.claim(f.run(f.child(pending, "result")), "late", 60000));
            f.flows.scan();
            assertEquals(
                    "FAILED",
                    f.trials.view("alpha", next.credential().id(), pending).get("status"));
            assertFalse(
                    f.base.db
                            .queryForList(
                                    "SELECT details_json FROM agent_admin_audit WHERE action_name"
                                            + " LIKE 'execution_trial_%'",
                                    String.class)
                            .toString()
                            .contains("private-model-result"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void trialUsesTheSameParentQueueAndTenantTokenBudgetAsNormalApplicationWork(String backend)
            throws Exception {
        try (var f = new Fixture(backend)) {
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
                            100,
                            120),
                    "test");
            var production =
                    f.executions.submit(f.caller, "occupy-queue", f.trialRequest("normal"), "");
            assertEquals(
                    "EXECUTION_QUEUE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.trial("blocked")).code);
            assertEquals(0, f.count("agent_admin_execution_trial"));
            f.executions.cancel(
                    f.caller,
                    (String) production.get("id"),
                    ((Number) production.get("revision")).longValue(),
                    "release");
            String id = (String) f.trial("budget").get("id");
            f.flows.scan();
            var run = f.base.store.claim(f.run(f.child(id, "result")), "trial-budget", 60000);
            assertNotNull(run);
            var budget =
                    new org.streamagent.worker.model.ModelBudget(
                            f.base.db,
                            f.base.store,
                            new org.streamagent.domain.model.ModelSettings());
            ReflectionTestUtils.setField(budget, "governance", f.governance);
            ReflectionTestUtils.setField(budget, "configuration", f.agents);
            try (var scope = budget.open(run)) {
                org.streamagent.worker.model.ModelBudget.reserve(50, 10, "trial");
            }
            f.base.store.complete(run, "{\"answer\":\"done\"}");
            f.flows.scan();
            String ordinary = (String) f.tasks.submit(f.caller, "ordinary", f.request()).get("id");
            var normal = f.base.store.claim(f.run(ordinary), "normal-budget", 60000);
            assertNotNull(normal);
            try (var scope = budget.open(normal)) {
                assertThrows(
                        TenantGovernance.Limited.class,
                        () -> org.streamagent.worker.model.ModelBudget.reserve(40, 10, "normal"));
            }
            assertEquals(
                    60,
                    f.base.db.queryForObject(
                            "SELECT COALESCE(SUM(reserved_tokens),0) FROM agent_model_usage",
                            Integer.class));
            assertEquals(
                    "api:alpha",
                    f.base.db.queryForObject(
                            "SELECT tenant_id FROM agent_session WHERE session_id=?",
                            String.class,
                            run.sessionId()));
            assertEquals(
                    "api:alpha",
                    f.base.db.queryForObject(
                            "SELECT tenant_id FROM agent_session WHERE session_id=?",
                            String.class,
                            normal.sessionId()));
        }
    }
}
