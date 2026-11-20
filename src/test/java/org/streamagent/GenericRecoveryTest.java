package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.execution.RecoveryDecisions.*;
import org.streamagent.domain.model.ModelFailure;
import org.streamagent.infrastructure.persistence.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

/** Actual migrated H2 transactions and store methods. No external services or model calls. */
class GenericRecoveryTest {
    record Case(Throwable error, String code, Category category) {}

    static Stream<Case> failures() {
        return Stream.of(
                new Case(
                        ModelFailure.http(503),
                        "MODEL_UPSTREAM_UNAVAILABLE",
                        Category.TRANSIENT_INFRASTRUCTURE),
                new Case(
                        ModelFailure.http(429),
                        "MODEL_RATE_LIMITED",
                        Category.TRANSIENT_INFRASTRUCTURE),
                new Case(
                        ModelFailure.http(401), "MODEL_AUTH_REJECTED", Category.PERMISSION_REVOKED),
                new Case(
                        ModelFailure.http(400),
                        "MODEL_REQUEST_REJECTED",
                        Category.INVALID_INPUT_RESULT),
                new Case(
                        new EngineEvent.Failure(EngineEvent.Code.PROTOCOL),
                        "EXECUTION_ENGINE_PROTOCOL",
                        Category.INVALID_INPUT_RESULT),
                new Case(
                        new EngineEvent.Failure(EngineEvent.Code.EXTENSION),
                        "EXECUTION_ENGINE_EXTENSION",
                        Category.PERMANENT_EXECUTION),
                new Case(
                        new EngineEvent.Failure(EngineEvent.Code.STOP_FAILED),
                        "EXECUTION_ENGINE_STOP_FAILED",
                        Category.OPERATOR_ATTENTION),
                new Case(
                        new EngineEvent.Failure(EngineEvent.Code.DEADLINE),
                        "EXECUTION_ENGINE_DEADLINE",
                        Category.CANCELLED_DEADLINE),
                new Case(
                        new ApiProblem(403, "FIXTURE_AUTH_REVOKED"),
                        "FIXTURE_AUTH_REVOKED",
                        Category.PERMISSION_REVOKED),
                new Case(
                        new ApiProblem(422, "FIXTURE_INPUT_INVALID"),
                        "FIXTURE_INPUT_INVALID",
                        Category.INVALID_INPUT_RESULT),
                new Case(
                        new ApiProblem(429, "FIXTURE_CAPACITY"),
                        "FIXTURE_CAPACITY",
                        Category.CAPACITY_DEFERRED),
                new Case(
                        new ToolLedger.UncertainOutcome(),
                        "EXTERNAL_EFFECT_UNKNOWN",
                        Category.UNKNOWN_EXTERNAL_EFFECT),
                new Case(
                        new CancellationException("PRIVATE_CONTEXT_SHOULD_NOT_APPEAR"),
                        "EXECUTION_CANCELLED",
                        Category.CANCELLED_DEADLINE),
                new Case(
                        new IllegalStateException("PRIVATE_CONTEXT_SHOULD_NOT_APPEAR"),
                        "EXECUTION_FAILED",
                        Category.OPERATOR_ATTENTION));
    }

    static ApiAccess.Principal caller(ApiPlatformTest.Fixture f) {
        f.client("alpha");
        return f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
    }

    static String submit(ApiPlatformTest.Fixture f, ApiAccess.Principal p) {
        return (String) f.tasks.submit(p, UUID.randomUUID().toString(), f.request()).get("id");
    }

    static String run(ApiPlatformTest.Fixture f, String task) {
        return f.base.db.queryForObject(
                "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
    }

    static List<Map<String, Object>> decisions(DurableStoreTest.Fixture f, String run) {
        return RunRecoveryDecisions.read(f.db, run, 100);
    }

    static Map<String, Object> boundary(DurableStoreTest.Fixture f, String run, String stage) {
        return decisions(f, run).stream()
                .filter(d -> stage.equals(d.get("stage")))
                .findFirst()
                .orElseThrow();
    }

    static DurableStore.Run start(DurableStoreTest.Fixture f) {
        var binding = DurableStoreTest.bind(f.store);
        var id = f.store.accept(binding, DurableStoreTest.command(1, "offline fixture")).runId();
        return Objects.requireNonNull(f.store.claim(id, "worker", 60000));
    }

    @ParameterizedTest
    @MethodSource("failures")
    void terminalUsesCentralTaxonomyWithExactRootCodeAndNoPrivateExceptionText(Case c)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            var wrapped =
                    new IllegalStateException("token=PRIVATE_CONTEXT_SHOULD_NOT_APPEAR", c.error());
            f.base.store.fail(owner, wrapped);
            var d = boundary(f.base, id, "TERMINAL");
            assertEquals(c.code(), d.get("original_code"));
            assertEquals(c.category().name(), d.get("category"));
            assertEquals(owner.epoch(), ((Number) d.get("execution_epoch")).longValue());
            assertEquals(c.error().getClass().getName(), d.get("cause_class"));
            assertEquals(true, d.get("terminal"));
            assertEquals(false, d.get("retry_eligible"));
            assertFalse(d.toString().contains("PRIVATE_CONTEXT"));
            assertEquals(c.code(), f.tasks.view(p, task).get("error"));
            f.base.store.fail(owner, new ApiProblem(500, "REPLACEMENT_CODE"));
            assertEquals(1, decisions(f.base, id).size());
            assertEquals(c.code(), f.tasks.view(p, task).get("error"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.failed'",
                            Integer.class,
                            task));
        }
    }

    @Test
    void unknownBusinessCodeIsPreservedAndRequiresAttention() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            f.base.store.fail(
                    owner, "FIXTURE_ORIGINAL_BUSINESS_CODE", "PRIVATE_CONTEXT_SHOULD_NOT_APPEAR");
            var d = boundary(f.base, id, "TERMINAL");
            assertEquals("FIXTURE_ORIGINAL_BUSINESS_CODE", d.get("original_code"));
            assertEquals("ATTENTION", d.get("action"));
            assertFalse(d.toString().contains("PRIVATE_CONTEXT"));
        }
    }

    @Test
    void crashBeforeTerminalCommitRollsBackCodeDecisionAndEventsThenRestartCommitsOnce()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.sessionTransaction(
                                    owner.sessionId(),
                                    () -> {
                                        f.base.store.fail(owner, ModelFailure.http(503));
                                        assertEquals(1, decisions(f.base, id).size());
                                        throw new IllegalStateException(
                                                "simulated process loss before commit");
                                    }));
            assertEquals("RUNNING", f.base.store.run(id).status());
            assertNull(f.tasks.view(p, task).get("error"));
            assertTrue(decisions(f.base, id).isEmpty());
            var restarted = reopen(f.base);
            restarted.fail(owner, ModelFailure.http(503));
            restarted.fail(owner, ModelFailure.http(401));
            assertEquals("FAILED", restarted.run(id).status());
            assertEquals(1, decisions(f.base, id).size());
            assertEquals("MODEL_UPSTREAM_UNAVAILABLE", f.tasks.view(p, task).get("error"));
        }
    }

    static DurableStore reopen(DurableStoreTest.Fixture f) {
        var store =
                new DurableStore(
                        f.db,
                        new org.springframework.transaction.support.TransactionTemplate(
                                new org.springframework.jdbc.datasource
                                        .DataSourceTransactionManager(f.db.getDataSource())),
                        ApiPlatformTest.JSON);
        for (String field :
                List.of(
                        "apiTasks",
                        "apiEvents",
                        "security",
                        "governance",
                        "agents",
                        "businessAdmissions",
                        "localExecutionGuard"))
            ReflectionTestUtils.setField(
                    store, field, ReflectionTestUtils.getField(f.store, field));
        return store;
    }

    @Test
    void invalidResultSettlementRollsBackTogetherAndDuplicateLateResultCannotRepairIt()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.base.store.sessionTransaction(
                                    owner.sessionId(),
                                    () -> {
                                        f.base.store.complete(
                                                owner, "PRIVATE_CONTEXT_SHOULD_NOT_APPEAR");
                                        assertEquals(
                                                "INVALID_INPUT_RESULT",
                                                boundary(f.base, id, "RESULT_SETTLEMENT")
                                                        .get("category"));
                                        throw new IllegalStateException(
                                                "crash before settlement commit");
                                    }));
            assertEquals("RUNNING", f.base.store.run(id).status());
            assertEquals("PENDING", f.tasks.view(p, task).get("result_status"));
            assertTrue(decisions(f.base, id).isEmpty());
            reopen(f.base).complete(owner, "PRIVATE_CONTEXT_SHOULD_NOT_APPEAR");
            f.base.store.complete(owner, "{\"answer\":\"late valid output\"}");
            assertEquals("RESULT_SCHEMA_INVALID", f.tasks.view(p, task).get("error"));
            assertEquals("FAILED", f.tasks.view(p, task).get("status"));
            assertEquals(1, decisions(f.base, id).size());
            assertFalse(decisions(f.base, id).toString().contains("PRIVATE_CONTEXT"));
        }
    }

    @Test
    void cancelledRunRejectsLateResultsAndPreservesTerminalDecision() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            f.base.store.cancelApiTask(owner.sessionId(), id);
            f.base.store.complete(owner, "{\"answer\":\"late\"}");
            f.base.store.fail(owner, ModelFailure.http(503));
            assertEquals("CANCELLED", f.tasks.view(p, task).get("status"));
            assertEquals("CANCELLED_DEADLINE", boundary(f.base, id, "TERMINAL").get("category"));
            assertEquals("", f.base.store.run(id).output());
            assertEquals(1, decisions(f.base, id).size());
        }
    }

    @Test
    void expiredTaskRecordsOriginalDeadlineCodeBeforeAnyLeaseRestart() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", task);
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            f.base.store.recoverExpired(32, 250, 2);
            assertEquals("EXPIRED", f.tasks.view(p, task).get("status"));
            assertEquals(
                    "TASK_DEADLINE_EXCEEDED",
                    boundary(f.base, id, "TERMINAL").get("original_code"));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    @Test
    void boundedLeaseRecoveryKeepsAttemptsAndRejectsReplacedOwnerReports() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var first = start(f);
            var owner = first;
            for (int i = 0; i < 3; i++) {
                f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", first.id());
                assertEquals(1, reopen(f).recoverExpired(32, 250, 2));
                var d = boundary(f, first.id(), "LEASE_RECOVERY");
                if (i < 2) {
                    assertEquals("RETRY_SAME_RUN", d.get("action"));
                    owner = f.store.claim(first.id(), "replacement-" + i, 60000);
                    assertNotNull(owner);
                } else assertEquals("ATTENTION", d.get("action"));
                f.store.fail(first, new ApiProblem(400, "STALE_OWNER"));
                f.store.complete(first, "late");
            }
            assertEquals("RECOVERY_REQUIRED", f.store.run(first.id()).status());
            assertEquals(3, decisions(f, first.id()).size());
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            first.id()));
            assertEquals(
                    3,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_attempt WHERE run_id=?",
                            Integer.class,
                            first.id()));
            assertEquals("", f.store.run(first.id()).output());
        }
    }

    @Test
    void capacityWaitSurvivesStoreRestartAndUnblocksWithoutTerminalFailure() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var owner = start(f);
            long now = f.store.now();
            assertEquals(
                    DurableStore.CapacityWaitResult.DEFERRED,
                    f.store.deferModelCapacity(owner, now + 1000, now + 20000));
            var d = boundary(f, owner.id(), "CAPACITY");
            assertEquals("WAIT", d.get("action"));
            assertEquals(false, d.get("terminal"));
            assertEquals(true, d.get("retry_eligible"));
            var restarted = reopen(f);
            assertNull(restarted.claim(owner.id(), "too-early", 60000));
            Thread.sleep(1100);
            var next = restarted.claim(owner.id(), "new", 60000);
            assertNotNull(next);
            assertTrue(next.epoch() > owner.epoch());
            f.store.fail(owner, ModelFailure.http(503));
            restarted.complete(next, "offline final");
            assertEquals("COMPLETED", restarted.run(owner.id()).status());
            assertEquals(1, decisions(f, owner.id()).size());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            owner.id()));
        }
    }

    @Test
    void unknownOrCompletedExternalEffectNeverReceivesSuccessorEligibility() throws Exception {
        for (String effect : List.of("UNKNOWN", "COMPLETED"))
            try (var f = new WorkItemsTest.Fixture("h2")) {
                String work = f.create("offline effect safety"),
                        input = f.append(work),
                        task = f.task(f.dispatch(work, input)),
                        id = run(f, task);
                var owner = f.base.store.claim(id, "worker", 60000);
                var ledger = new ToolLedger(f.base.db, f.base.store);
                var call =
                        ledger.start(
                                owner,
                                1,
                                "fixed-call",
                                "fixture_write",
                                "{}",
                                "fixture-schema",
                                true);
                if (effect.equals("COMPLETED"))
                    ledger.finish(owner, call.id(), "COMPLETED", "{}", "");
                f.base.store.fail(owner, ModelFailure.http(503));
                assertEquals("RECONCILE", boundary(f.base, id, "TERMINAL").get("action"));
                var d =
                        f.tasks.recoveryDecision(
                                f.caller, task, true, 0, 4, f.base.store.now() + 30000);
                assertEquals(Action.RECONCILE, d.action());
                assertFalse(d.retryEligible());
                assertEquals(
                        "WORK_RETRY_OUTCOME_UNKNOWN",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.work.retry(
                                                        f.caller,
                                                        work,
                                                        input,
                                                        "no-repeat",
                                                        f.revision(work)))
                                .code);
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_task", Integer.class));
                assertEquals(
                        "MODEL_UPSTREAM_UNAVAILABLE",
                        boundary(f.base, id, "TERMINAL").get("original_code"));
            }
    }

    @Test
    void duplicateConcurrentFailureReportsCommitOneTerminalAndOneOriginalDecision()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            try (var pool = Executors.newFixedThreadPool(2)) {
                var start = new CountDownLatch(1);
                var jobs = new ArrayList<Future<?>>();
                for (int status : List.of(503, 401))
                    jobs.add(
                            pool.submit(
                                    () -> {
                                        start.await();
                                        f.base.store.fail(owner, ModelFailure.http(status));
                                        return null;
                                    }));
                start.countDown();
                for (var job : jobs) job.get(10, TimeUnit.SECONDS);
            }
            assertEquals(1, decisions(f.base, id).size());
            assertEquals(
                    boundary(f.base, id, "TERMINAL").get("original_code"),
                    f.tasks.view(p, task).get("error"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.failed'",
                            Integer.class,
                            task));
        }
    }

    @Test
    void scopedClaimDenialRetainsOriginalAdapterCodeWithoutLeaseOrEpochConsumption()
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String task = f.dispatchReview(f.event(88)), id = f.run(task);
            long epoch = f.base.store.run(id).epoch();
            f.damage("disabled");
            assertNull(f.base.store.claim(id, "denied", 60000));
            var d = boundary(f.base, id, "CLAIM");
            assertEquals("REVIEW_REPOSITORY_DISABLED", d.get("original_code"));
            assertEquals("PERMISSION_REVOKED", d.get("category"));
            assertEquals("ATTENTION", d.get("action"));
            assertEquals(false, d.get("terminal"));
            assertEquals(epoch, f.base.store.run(id).epoch());
            assertEquals(0, f.base.store.run(id).lease());
            assertNotNull(f.base.store.claim(f.genericRun(), "unrelated", 60000));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_attempt WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    @Test
    void commonDispatchCapacityWaitIsDurableAndDoesNotCreateAnAttemptUntilUnblocked()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            var active = new ArrayList<DurableStore.Run>();
            for (int i = 0; i < 4; i++)
                active.add(
                        Objects.requireNonNull(
                                f.base.store.claim(run(f, submit(f, p)), "active-" + i, 60000)));
            String task = submit(f, p), id = run(f, task);
            long epoch = f.base.store.run(id).epoch();
            assertNull(f.base.store.claim(id, "capacity-held", 60000));
            assertEquals("WAIT", boundary(f.base, id, "CLAIM").get("action"));
            assertEquals(
                    "TENANT_EXECUTION_CAPACITY",
                    boundary(f.base, id, "CLAIM").get("original_code"));
            assertEquals("QUEUED", f.tasks.view(p, task).get("status"));
            assertEquals(epoch, f.base.store.run(id).epoch());
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_attempt WHERE run_id=?",
                            Integer.class,
                            id));
            f.base.store.complete(active.getFirst(), "{\"answer\":\"release\"}");
            assertNull(reopen(f.base).claim(id, "before-durable-eligibility", 60000));
            Thread.sleep(1100);
            assertNotNull(reopen(f.base).claim(id, "unblocked", 60000));
            assertEquals(
                    5,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.failed'",
                            Integer.class,
                            task));
        }
    }

    @Test
    void sharedInfrastructureClaimRefusalKeepsRootCodeAndCanResumeWithoutReset() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            ReflectionTestUtils.setField(
                    f.base.store,
                    "localExecutionGuard",
                    new org.streamagent.bootstrap.deployment.LocalExecutionGuard(
                            f.base.db, ApiPlatformTest.JSON, "", 1));
            f.base.db.execute(
                    "ALTER TABLE agent_run_admission RENAME TO fixture_unavailable_admission");
            assertEquals(
                    "LOCAL_EXECUTION_GUARD_UNAVAILABLE",
                    assertThrows(ApiProblem.class, () -> f.base.store.claim(id, "held", 60000))
                            .code);
            assertEquals(
                    "LOCAL_EXECUTION_GUARD_UNAVAILABLE",
                    boundary(f.base, id, "CLAIM").get("original_code"));
            assertEquals("TRANSIENT_INFRASTRUCTURE", boundary(f.base, id, "CLAIM").get("category"));
            assertEquals("CREATED", f.base.store.run(id).status());
            assertEquals(0, f.base.store.run(id).epoch());
            f.base.db.execute(
                    "ALTER TABLE fixture_unavailable_admission RENAME TO agent_run_admission");
            Thread.sleep(1100);
            assertNotNull(f.base.store.claim(id, "resumed", 60000));
        }
    }

    @Test
    void newRecoveryMetadataCodeMustMatchLatestOwnedFailedTaskAndCannotBecomeArbitraryText()
            throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            String work = f.create("generic recovery"),
                    input = f.append(work),
                    task = f.task(f.dispatch(work, input)),
                    id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            f.base.store.fail(owner, "FIXTURE_BUSINESS_ROOT", "offline failure");
            assertEquals(
                    "INVALID_WORK_RECOVERY",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.recovery(
                                                    f.caller,
                                                    work,
                                                    "invalid",
                                                    f.revision(work),
                                                    "BLOCKED",
                                                    "FAKE_UNRELATED_CODE",
                                                    0,
                                                    0))
                            .code);
            var result =
                    f.work.recovery(
                            f.caller,
                            work,
                            "exact-root",
                            f.revision(work),
                            "BLOCKED",
                            "FIXTURE_BUSINESS_ROOT",
                            0,
                            0);
            assertEquals("FIXTURE_BUSINESS_ROOT", result.get("error_code"));
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        }
    }

    @Test
    void durableUnknownEffectDecisionAlsoBlocksExplicitWorkRetryWithoutAToolRow() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            String work = f.create("offline unknown effect"),
                    input = f.append(work),
                    task = f.task(f.dispatch(work, input)),
                    id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            f.base.store.fail(owner, new ToolLedger.UncertainOutcome());
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call", Integer.class));
            assertEquals(
                    "WORK_RETRY_OUTCOME_UNKNOWN",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.work.retry(
                                                    f.caller,
                                                    work,
                                                    input,
                                                    "no-resubmit",
                                                    f.revision(work)))
                            .code);
            assertEquals(
                    "RECONCILE_BUSINESS_EFFECTS_BEFORE_RETRY",
                    f.base.store.recoveryAssessment(owner.sessionId(), id).action());
            assertEquals(
                    1,
                    f.base.db.queryForObject("SELECT COUNT(*) FROM agent_api_task", Integer.class));
        }
    }

    @Test
    void explicitInteractiveRetryCannotResubmitAnUnknownExternalEffectOrConsumeItsSequence() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id =
                    f.store.accept(binding, DurableStoreTest.command(1, "offline effect")).runId();
            var owner = f.store.claim(id, "worker", 60000);
            f.store.fail(owner, new ToolLedger.UncertainOutcome());
            var retry =
                    new DurableStore.Command(
                            UUID.randomUUID().toString(), 2, "run.retry", "", id, null);
            var denied =
                    assertThrows(
                            DurableStore.ProtocolException.class,
                            () -> f.store.accept(binding, retry));
            assertEquals("run_reconciliation_required", denied.getMessage());
            assertEquals(1, f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            // A different harmless input can still use the unconsumed sequence.
            assertNotNull(
                    f.store
                            .accept(binding, DurableStoreTest.command(2, "new offline input"))
                            .runId());
        }
    }

    @Test
    void executionReportExposesBoundedSanitizedDecisionWithRunEpochAndExistingPiProjection()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f);
            String task = submit(f, p), id = run(f, task);
            var owner = f.base.store.claim(id, "worker", 60000);
            f.base.store.fail(
                    owner,
                    new IllegalStateException("PRIVATE_CONTEXT_TOKEN", ModelFailure.http(503)));
            var report = f.tasks.execution(p, task, 1);
            assertTrue(report.containsKey("pi_observations"));
            var rows = (List<Map<String, Object>>) report.get("recovery_decisions");
            assertEquals(1, rows.size());
            assertEquals(id, rows.getFirst().get("run_id"));
            assertEquals(
                    owner.epoch(), ((Number) rows.getFirst().get("execution_epoch")).longValue());
            assertEquals("MODEL_UPSTREAM_UNAVAILABLE", rows.getFirst().get("original_code"));
            assertFalse(rows.toString().contains("PRIVATE_CONTEXT_TOKEN"));
            assertEquals(false, report.get("recovery_decisions_truncated"));
            f.client("bravo");
            var foreign = f.access.authenticate(f.key("bravo").apiKey(), "tasks:read");
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.tasks.execution(foreign, task, 1))
                            .status);
            assertEquals(1, decisions(f.base, id).size());
        }
    }

    @Test
    void staleClaimSnapshotCannotReplaceACommittedOwnerOrCreateAnotherAttempt() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            String id =
                    f.store
                            .accept(binding, DurableStoreTest.command(1, "offline claim race"))
                            .runId();
            var queuedSnapshot = f.store.run(id);
            var owner = f.store.claim(id, "committed-owner", 60000);
            assertNotNull(owner);
            var staleReader =
                    new DurableStore(
                            f.db,
                            new org.springframework.transaction.support.TransactionTemplate(
                                    new org.springframework.jdbc.datasource
                                            .DataSourceTransactionManager(f.db.getDataSource())),
                            ApiPlatformTest.JSON) {
                        int reads;

                        @Override
                        public Run run(String runId) {
                            // Emulate a pre-lock repeatable-read snapshot. The production claim
                            // update
                            // still executes against the actual committed ledger in a real
                            // transaction.
                            if (id.equals(runId) && reads++ < 2) return queuedSnapshot;
                            return super.run(runId);
                        }
                    };
            assertNull(staleReader.claim(id, "stale-reader", 60000));
            assertEquals(owner.owner(), f.store.run(id).owner());
            assertEquals(owner.epoch(), f.store.run(id).epoch());
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_attempt WHERE run_id=?",
                            Integer.class,
                            id));
            assertTrue(f.store.active(owner));
            f.store.complete(owner, "original owner committed");
            assertEquals("COMPLETED", f.store.run(id).status());
        }
    }
}
