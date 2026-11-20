package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.actuate.health.Status;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.LocalExecutionGuard;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Offline, real transactional admission tests. Generated capabilities/keys exist in H2 only. */
class GenericAdmissionTest {
    static final String REPO = "fixture/review";
    static final long FLOOR = 1;

    static class Fixture extends WorkItemsTest.Fixture {
        final TransactionTemplate tx;
        final LocalExecutionGuard guard;
        final ReviewExecutionAdmission reviewAdmission;
        ExecutionAdmissions admissions;
        final ReviewStore reviews;
        final ReviewBusiness business;
        final ReviewCollector collector = mock(ReviewCollector.class);
        final ReviewEvidence evidence = mock(ReviewEvidence.class);

        Fixture() throws Exception {
            this("h2");
        }

        Fixture(String backend) throws Exception {
            super(backend);
            tx = new TransactionTemplate(new DataSourceTransactionManager(base.db.getDataSource()));
            guard = new LocalExecutionGuard(base.db, ApiPlatformTest.JSON, "", FLOOR);
            reviewAdmission = new ReviewExecutionAdmission(base.db, ApiPlatformTest.JSON, true);
            ReflectionTestUtils.setField(reviewAdmission, "enabled", true);
            admissions = new ExecutionAdmissions(base.db, List.of(reviewAdmission));
            ReflectionTestUtils.setField(base.store, "localExecutionGuard", guard);
            ReflectionTestUtils.setField(base.store, "businessAdmissions", admissions);
            var governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            reviews = new ReviewStore(base.db, tx, access, ApiPlatformTest.JSON, governance);
            ReflectionTestUtils.setField(reviews, "executionAdmission", reviewAdmission);
            ReflectionTestUtils.setField(reviews, "executionAdmissions", admissions);
            var tools =
                    new org.streamagent.domain.tools.ToolSettings(
                            true, false, List.of("lookup_public"), 2, 3, 20000, 8000, 24000, "");
            ReflectionTestUtils.setField(access, "agentTasksEnabled", true);
            ReflectionTestUtils.setField(access, "toolSettings", tools);
            ReflectionTestUtils.setField(agents, "tools", tools);
            agents.create(
                    new org.streamagent.domain.admin.AgentConfiguration.Configuration(
                            "fixture-review",
                            0,
                            "Fixture",
                            "Return fixture JSON.",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            List.of("lookup_public"),
                            4,
                            0,
                            0),
                    "fixture");
            access.registerAgentTask(
                    new ApiAccess.Capability(
                            "fixture.review",
                            "1",
                            "fixture-review",
                            ApiPlatformTest.JSON.readTree(
                                    "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":4000}},\"required\":[\"text\"],\"additionalProperties\":false}"),
                            access.definition("generate.text", "1", true)
                                    .capability()
                                    .resultSchema(),
                            120),
                    new AgentTaskPolicy(
                            List.of(
                                    new AgentTaskPolicy.ToolContract(
                                            "lookup_public",
                                            "1",
                                            ApiPlatformTest.JSON.readTree(
                                                    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"),
                                            ApiPlatformTest.JSON.readTree(
                                                    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}")))),
                    "fixture");
            var client = access.client("alpha");
            access.save(
                    new ApiAccess.Client(
                            client.id(),
                            client.name(),
                            client.environment(),
                            true,
                            client.revision(),
                            Set.of("generate.text@1", "fixture.review@1"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
            reviews.configure(
                    caller,
                    REPO,
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "advice_only", true));
            base.db.update(
                    "UPDATE agent_review_consumer SET owner='JAVA',scope_key=?,epoch=1 WHERE"
                            + " repository=?",
                    ReviewStore.scope(caller),
                    REPO);
            when(evidence.prepare(any(), anyString(), any())).thenReturn(List.of());
            business =
                    new ReviewBusiness(
                            reviews,
                            work,
                            tasks,
                            null,
                            collector,
                            evidence,
                            mock(ReviewFollowups.class),
                            new ReviewRecovery(reviews, work, tasks),
                            new ReviewAdmission(reviews),
                            mock(ReviewProblems.class));
        }

        String event(long number) {
            return event(REPO, number);
        }

        String event(String repository, long number) {
            JsonNode snapshot =
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of(
                                    "repository",
                                    repository,
                                    "number",
                                    number,
                                    "kind",
                                    "PR",
                                    "title",
                                    "offline fixture",
                                    "head_sha",
                                    "b".repeat(40),
                                    "base_sha",
                                    "c".repeat(40),
                                    "state",
                                    "open"));
            return (String) reviews.admit(caller, snapshot, null, null).get("event_id");
        }

        String dispatchReview(String event) {
            return (String) business.advance(caller, event).get("task_id");
        }

        String run(String task) {
            return base.db.queryForObject(
                    "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
        }

        String genericRun() {
            return run(
                    (String)
                            tasks.submit(caller, UUID.randomUUID().toString(), request())
                                    .get("id"));
        }

        long count(String table) {
            return base.db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        }

        void dropReviewSchema() {
            for (String table :
                    base.db.queryForList(
                            "SELECT table_name FROM information_schema.tables WHERE"
                                    + " table_schema='PUBLIC' AND table_name LIKE 'AGENT_REVIEW_%'",
                            String.class)) base.db.execute("DROP TABLE " + table + " CASCADE");
        }

        void damage(String failure) {
            switch (failure) {
                case "disabled" ->
                        base.db.update(
                                "UPDATE agent_review_repository SET enabled=FALSE WHERE"
                                        + " repository=?",
                                REPO);
                case "missing" ->
                        base.db.update(
                                "DELETE FROM agent_review_consumer WHERE repository=?", REPO);
                case "scope" ->
                        base.db.update(
                                "UPDATE agent_review_consumer SET scope_key=? WHERE repository=?",
                                "d".repeat(64),
                                REPO);
                case "epoch-zero" ->
                        base.db.update(
                                "UPDATE agent_review_consumer SET epoch=0 WHERE repository=?",
                                REPO);
                case "epoch-two" ->
                        base.db.update(
                                "UPDATE agent_review_consumer SET epoch=2 WHERE repository=?",
                                REPO);
                default ->
                        base.db.update(
                                "UPDATE agent_review_consumer SET owner=? WHERE repository=?",
                                failure,
                                REPO);
            }
        }

        DurableStore reopened() {
            var reopened = new DurableStore(base.db, tx, ApiPlatformTest.JSON);
            for (String field :
                    List.of(
                            "localExecutionGuard",
                            "businessAdmissions",
                            "security",
                            "governance",
                            "agents",
                            "apiTasks",
                            "apiEvents"))
                ReflectionTestUtils.setField(
                        reopened, field, ReflectionTestUtils.getField(base.store, field));
            return reopened;
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void genericApiAndWorkDispatchNeedNeitherReviewSchemaNorRepositories(boolean absentSchema)
            throws Exception {
        try (var f = new Fixture()) {
            if (absentSchema) f.dropReviewSchema();
            else {
                f.base.db.update("DELETE FROM agent_review_repository");
                f.base.db.update("DELETE FROM agent_review_consumer");
            }
            assertEquals(Status.UP, f.guard.health().getStatus());
            String apiRun = f.genericRun();
            String work = f.create("synthetic contract"), input = f.append(work);
            String workRun = f.run(f.task(f.dispatch(work, input)));
            assertNotNull(f.base.store.claim(apiRun, "offline-api", 60000));
            assertNotNull(f.base.store.claim(workRun, "offline-work", 60000));
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(2, f.count("agent_run"));
            assertEquals(1, f.count("agent_work_attempt"));
            assertEquals(0, f.count("agent_run_admission"));
            assertEquals(Status.UP, f.guard.health().getStatus());
        }
    }

    @Test
    void genericGuardRequiresActualCoreSchemaAndUsableActivationFloor() throws Exception {
        try (var f = new Fixture()) {
            f.dropReviewSchema();
            f.guard.requireAdmission();
            f.base.db.execute("DROP TABLE agent_run_admission");
            assertEquals(
                    "LOCAL_EXECUTION_GUARD_UNAVAILABLE",
                    assertThrows(ApiProblem.class, f.guard::requireAdmission).code);
            assertEquals(Status.DOWN, f.guard.health().getStatus());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new LocalExecutionGuard(f.base.db, ApiPlatformTest.JSON, "", 0));
        }
        try (var f = new Fixture()) {
            var future =
                    new LocalExecutionGuard(
                            f.base.db,
                            ApiPlatformTest.JSON,
                            "",
                            System.currentTimeMillis() + 60000);
            assertEquals(Status.DOWN, future.health().getStatus());
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"disabled", "missing", "scope", "epoch-zero", "epoch-two", "PYTHON", "NONE"})
    void brokenPrEntryFailsBeforeCollectionWhileGenericRemainsAvailable(String failure)
            throws Exception {
        try (var f = new Fixture()) {
            f.damage(failure);
            assertThrows(ApiProblem.class, () -> f.business.intake(f.caller, REPO, 1, "PR"));
            verifyNoInteractions(f.collector);
            assertEquals(0, f.count("agent_run"));
            assertEquals(Status.UP, f.guard.health().getStatus());
            assertNotNull(f.base.store.claim(f.genericRun(), "generic", 60000));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {"disabled", "missing", "scope", "epoch-zero", "epoch-two", "PYTHON", "NONE"})
    void queuedPrIsDurablyFencedWithoutBlockingGenericClaim(String failure) throws Exception {
        try (var f = new Fixture()) {
            String event = f.event(1), task = f.dispatchReview(event), run = f.run(task);
            assertEquals(1, f.count("agent_run_admission"));
            assertEquals(1, f.count("agent_review_execution"));
            f.damage(failure);
            var before = f.base.store.run(run);
            assertNull(f.reopened().claim(run, "restarted-worker", 60000));
            assertEquals(before.epoch(), f.base.store.run(run).epoch());
            assertEquals("CREATED", f.base.store.run(run).status());
            assertEquals(Status.UP, f.guard.health().getStatus());
            assertNotNull(f.base.store.claim(f.genericRun(), "generic", 60000));
        }
    }

    @Test
    void healthyPrUsesSameWorkTaskRunLedgerAndUnrelatedBrokenRepoIsIsolated() throws Exception {
        try (var f = new Fixture()) {
            f.reviews.configure(
                    f.caller,
                    "fixture/broken",
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "advice_only", true));
            // Its newly provisioned PYTHON/epoch=0 consumer remains intentionally broken.
            String task = f.dispatchReview(f.event(1)), run = f.run(task);
            assertEquals(1, f.count("agent_work_attempt"));
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_run"));
            assertEquals(1, f.count("agent_run_admission"));
            var claimed = f.reopened().claim(run, "review", 60000);
            assertNotNull(claimed);
            assertTrue(f.base.store.active(claimed));
            f.damage("PYTHON");
            assertFalse(f.base.store.active(claimed));
            assertFalse(f.base.store.renew(claimed, 60000));
            f.base.store.complete(claimed, "{\"answer\":\"stale\"}");
            assertEquals("", f.base.store.run(run).output());
        }
    }

    @Test
    void concurrentClaimHasOneWinnerAndExpiredEpochCannotPublishAfterRestart() throws Exception {
        try (var f = new Fixture()) {
            String run = f.run(f.dispatchReview(f.event(1)));
            var start = new CountDownLatch(1);
            var pool = Executors.newFixedThreadPool(6);
            try {
                List<Future<DurableStore.Run>> calls = new ArrayList<>();
                for (int i = 0; i < 6; i++) {
                    String owner = "worker-" + i;
                    calls.add(
                            pool.submit(
                                    () -> {
                                        start.await();
                                        return f.reopened().claim(run, owner, 60000);
                                    }));
                }
                start.countDown();
                List<DurableStore.Run> winners = new ArrayList<>();
                for (var call : calls) {
                    var result = call.get(15, TimeUnit.SECONDS);
                    if (result != null) winners.add(result);
                }
                assertEquals(1, winners.size());
                var old = winners.getFirst();
                f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run);
                assertFalse(f.reopened().active(old));
                f.reopened().complete(old, "{\"answer\":\"stale\"}");
                assertEquals("", f.base.store.run(run).output());
                f.reopened().recoverExpired(16, 1000, 1);
                var successor = f.reopened().claim(run, "new-epoch", 60000);
                assertNotNull(successor);
                assertTrue(successor.epoch() > old.epoch());
                assertFalse(f.reopened().renew(old, 60000));
                f.reopened().complete(old, "{\"answer\":\"stale\"}");
                f.reopened().complete(successor, "{\"answer\":\"current\"}");
                assertEquals("{\"answer\":\"current\"}", f.base.store.run(run).output());
                assertEquals(1, f.count("agent_run_admission"));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void authorityEpochIsFrozenEvenWhenNonlocalConsumerAcceptsLaterEpoch() throws Exception {
        try (var f = new Fixture()) {
            String run = f.run(f.dispatchReview(f.event(1)));
            var nonlocalProvider =
                    new ReviewExecutionAdmission(f.base.db, ApiPlatformTest.JSON, false);
            ReflectionTestUtils.setField(nonlocalProvider, "enabled", true);
            var nonlocal = new ExecutionAdmissions(f.base.db, List.of(nonlocalProvider));
            f.base.db.update("UPDATE agent_review_consumer SET epoch=2 WHERE repository=?", REPO);
            assertEquals(false, f.tx.execute(s -> nonlocal.allowsClaim(run)));
            assertNotNull(f.base.store.claim(f.genericRun(), "generic", 60000));
        }
    }

    @Test
    void cancellationRevocationInvalidGrantMissingTenantAndActivationFloorRemainAuthoritative()
            throws Exception {
        try (var f = new Fixture()) {
            f.dropReviewSchema();
            String task = (String) f.tasks.submit(f.caller, "cancel", f.request()).get("id"),
                    run = f.run(task);
            f.tasks.cancel(f.caller, task);
            assertNull(f.base.store.claim(run, "cancelled", 60000));
            String historical = f.genericRun();
            f.base.db.update("UPDATE agent_run SET created_at=? WHERE run_id=?", FLOOR, historical);
            assertNull(f.reopened().claim(historical, "historical", 60000));
            assertFalse(f.base.store.candidates().contains(historical));
            String tenantless = f.genericRun();
            f.base.db.update(
                    "UPDATE agent_session SET tenant_id='' WHERE session_id=?",
                    f.base.store.run(tenantless).sessionId());
            assertThrows(
                    RuntimeException.class,
                    () -> f.base.store.claim(tenantless, "missing-tenant", 60000));
            assertEquals("CREATED", f.base.store.run(tenantless).status());
            String revoked = f.genericRun();
            f.access.revoke("alpha", f.credential.credential().id(), "fixture");
            assertThrows(
                    ApiProblem.class,
                    () -> f.tasks.submit(f.caller, "after-revocation", f.request()));
            // Credential rotation alone does not revoke an accepted immutable Task. Current
            // client/capability authority still fences queued and running service identities.
            f.access.enableCapability("generate.text", "1", false, "fixture");
            assertNull(f.base.store.claim(revoked, "revoked", 60000));
            assertEquals("CANCELLED", f.base.store.run(revoked).status());
            assertThrows(
                    ApiProblem.class,
                    () -> f.tasks.submit(f.caller, "after-revocation", f.request()));
        }
        try (var f = new Fixture()) {
            f.dropReviewSchema();
            var c = f.access.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            Set.of(),
                            c.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
            assertThrows(ApiProblem.class, f::genericRun);
            assertEquals(0, f.count("agent_run"));
        }
    }

    @Test
    void unknownProviderCannotBeClaimedAndUntrustedReferenceCannotForgeReviewBinding()
            throws Exception {
        try (var f = new Fixture()) {
            String event = f.event(1),
                    reviewRun = f.run(f.dispatchReview(event)),
                    generic = f.genericRun();
            var forged =
                    new ExecutionAdmissions.Binding(
                            generic, "review", event, ReviewStore.scope(f.caller), 1);
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.tx.execute(
                                    s -> {
                                        f.admissions.bind(forged);
                                        return null;
                                    }));
            assertEquals(1, f.count("agent_run_admission"));
            ReflectionTestUtils.setField(
                    f.base.store,
                    "businessAdmissions",
                    new ExecutionAdmissions(f.base.db, List.of()));
            assertNull(f.base.store.claim(reviewRun, "missing-adapter", 60000));
            assertNotNull(f.base.store.claim(generic, "generic", 60000));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new ExecutionAdmissions(
                                    f.base.db, List.of(f.reviewAdmission, f.reviewAdmission)));
            assertThrows(IllegalStateException.class, () -> f.admissions.bind(forged));
        }
    }

    @Test
    void dispatchAndImmutableBindingCommitTogetherAndBindingCannotBeReplaced() throws Exception {
        try (var f = new Fixture()) {
            String event = f.event(1);
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            BusinessExecutionAdmission held =
                    new BusinessExecutionAdmission() {
                        public String id() {
                            return "review";
                        }

                        public void requireClaim(ExecutionAdmissions.Binding b) {
                            f.reviewAdmission.requireClaim(b);
                            entered.countDown();
                            try {
                                assertTrue(release.await(10, TimeUnit.SECONDS));
                            } catch (InterruptedException e) {
                                throw new IllegalStateException(e);
                            }
                        }

                        public void requireActive(ExecutionAdmissions.Binding b) {
                            f.reviewAdmission.requireActive(b);
                        }
                    };
            f.admissions = new ExecutionAdmissions(f.base.db, List.of(held));
            ReflectionTestUtils.setField(f.reviews, "executionAdmissions", f.admissions);
            var pool = Executors.newSingleThreadExecutor();
            try {
                var dispatch = pool.submit(() -> f.dispatchReview(event));
                assertTrue(entered.await(10, TimeUnit.SECONDS));
                assertEquals(0, f.count("agent_api_task"));
                assertEquals(0, f.count("agent_run_admission"));
                release.countDown();
                String run = f.run(dispatch.get(10, TimeUnit.SECONDS));
                var binding =
                        new ExecutionAdmissions.Binding(
                                run, "review", event, ReviewStore.scope(f.caller), 1);
                f.tx.execute(
                        s -> {
                            f.admissions.bind(binding);
                            return null;
                        });
                assertEquals(1, f.count("agent_run_admission"));
                var changed =
                        new ExecutionAdmissions.Binding(
                                run, "review", event, ReviewStore.scope(f.caller), 2);
                assertThrows(
                        ApiProblem.class,
                        () ->
                                f.tx.execute(
                                        s -> {
                                            f.admissions.bind(changed);
                                            return null;
                                        }));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT authority_epoch FROM agent_run_admission WHERE run_id=?",
                                Long.class,
                                run));
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    @ParameterizedTest
    @ValueSource(longs = {630, 631})
    void unknownOrHeldPrIntentStillPreventsDispatch(long number) throws Exception {
        try (var f = new Fixture()) {
            String repository = "apache/shenyu";
            f.reviews.configure(
                    f.caller,
                    repository,
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "advice_only", true));
            f.base.db.update(
                    "UPDATE agent_review_consumer SET owner='JAVA',scope_key=?,epoch=1 WHERE"
                            + " repository=?",
                    ReviewStore.scope(f.caller),
                    repository);
            String event = f.event(repository, number), delivery = UUID.randomUUID().toString();
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,import_id,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,'fixture-import',?)",
                    delivery,
                    ReviewStore.scope(f.caller),
                    repository,
                    number,
                    event,
                    "b".repeat(40),
                    "COMMENT",
                    "fixture",
                    1,
                    number == 630 ? "UNKNOWN" : "PUBLISHED",
                    f.base.store.now());
            if (number == 631)
                f.base.db.update(
                        "INSERT INTO agent_review_delivery_hold VALUES(?,?,?,?,?,?,?)",
                        delivery,
                        ReviewStore.scope(f.caller),
                        "a".repeat(64),
                        "b".repeat(64),
                        "c".repeat(64),
                        "offline fixture hold",
                        f.base.store.now());
            var denied = assertThrows(ApiProblem.class, () -> f.business.advance(f.caller, event));
            assertEquals("REVIEW_DELIVERY_RECONCILIATION_REQUIRED", denied.code);
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_run_admission"));
            assertNotNull(f.base.store.claim(f.genericRun(), "generic", 60000));
        }
    }

    @Test
    void disabledStreamAgentRepositoryRemainsClosedWithoutAffectingGenericExecution()
            throws Exception {
        try (var f = new Fixture()) {
            String repository = "aias00/stream-agent";
            f.reviews.configure(
                    f.caller,
                    repository,
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "advice_only", false));
            ApiProblem denied =
                    assertThrows(
                            ApiProblem.class,
                            () -> f.business.intake(f.caller, repository, 1, "PR"));
            assertEquals("REVIEW_REPOSITORY_DISABLED", denied.code);
            verifyNoInteractions(f.collector);
            assertEquals(0, f.count("agent_run"));
            assertNotNull(f.base.store.claim(f.genericRun(), "generic", 60000));
        }
    }

    @Test
    void disabledReviewFeatureHoldsPreviouslyBoundWorkButGenericExecutionStaysAvailable()
            throws Exception {
        try (var f = new Fixture()) {
            String run = f.run(f.dispatchReview(f.event(1)));
            ReflectionTestUtils.setField(f.reviewAdmission, "enabled", false);
            assertNull(f.reopened().claim(run, "disabled-review", 60000));
            assertEquals(0, f.base.store.run(run).epoch());
            assertEquals(Status.UP, f.guard.health().getStatus());
            assertNotNull(f.base.store.claim(f.genericRun(), "generic", 60000));
        }
    }

    @Test
    void scopedReviewBindsActualTenantSubjectAndRejectsChangedIdentity() throws Exception {
        try (var f = new Fixture()) {
            var scoped =
                    f.access.authenticate(
                            f.credential.apiKey(), "reviews:write", "tenant-a", "subject-a");
            String repository = "fixture/scoped";
            f.reviews.configure(
                    scoped,
                    repository,
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "advice_only", true));
            f.base.db.update(
                    "UPDATE agent_review_consumer SET owner='JAVA',scope_key=?,epoch=1 WHERE"
                            + " repository=?",
                    ReviewStore.scope(scoped),
                    repository);
            var snapshot =
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of(
                                    "repository",
                                    repository,
                                    "number",
                                    1,
                                    "kind",
                                    "PR",
                                    "title",
                                    "scoped fixture",
                                    "head_sha",
                                    "b".repeat(40),
                                    "base_sha",
                                    "c".repeat(40),
                                    "state",
                                    "open"));
            String event = (String) f.reviews.admit(scoped, snapshot, null, null).get("event_id");
            String task = (String) f.business.advance(scoped, event).get("task_id"),
                    run = f.run(task);
            assertThrows(ApiProblem.class, () -> f.tasks.view(f.caller, task, 2));
            var claimed = f.reopened().claim(run, "scoped", 60000);
            assertNotNull(claimed);
            assertTrue(f.base.store.active(claimed));
            f.base.db.update(
                    "UPDATE agent_api_session_scope SET business_subject='other-subject' WHERE"
                            + " session_id=?",
                    claimed.sessionId());
            assertFalse(f.base.store.active(claimed));
            f.base.store.complete(claimed, "{\"answer\":\"wrong identity\"}");
            assertEquals("", f.base.store.run(run).output());
            assertNotNull(f.base.store.claim(f.genericRun(), "generic", 60000));
        }
    }

    @Test
    void nativePrRetainsExistingGrantsAndPublicationIsDisabledByDefault() throws Exception {
        try (var f = new Fixture()) {
            var root = Path.of("target/generic-agent-platform/admission/fixture-keys");
            Files.createDirectories(root);
            var key = Files.createTempFile(root, "work-", ".fixture");
            try {
                Files.writeString(key, f.credential.apiKey());
                var nativeExecution =
                        new ReviewNativeExecution(
                                f.reviews,
                                f.business,
                                null,
                                f.guard,
                                key.toString(),
                                key.toString());
                var beans =
                        new org.springframework.beans.factory.support.DefaultListableBeanFactory();
                beans.registerSingleton("native", nativeExecution);
                ReflectionTestUtils.setField(
                        f.reviews,
                        "nativeExecution",
                        beans.getBeanProvider(ReviewNativeExecution.class));
                var c = f.access.client("alpha");
                f.access.save(
                        new ApiAccess.Client(
                                c.id(),
                                c.name(),
                                c.environment(),
                                true,
                                c.revision(),
                                Set.of(),
                                c.scopes(),
                                16,
                                4,
                                1000,
                                1000000,
                                120),
                        "fixture");
                assertThrows(
                        ApiProblem.class,
                        () ->
                                nativeExecution.intake(
                                        ReviewStore.scope(f.caller), REPO, 1, "PR", "fixture"));
                verifyNoInteractions(f.collector);
                var publication =
                        new ReviewNativePublication(f.reviews, null, null, false, 0, "", "");
                assertFalse(publication.enabled());
                ApiProblem denied =
                        assertThrows(
                                ApiProblem.class,
                                () ->
                                        ReflectionTestUtils.invokeMethod(
                                                publication, "require", f.caller, REPO));
                assertEquals("REVIEW_NATIVE_PUBLICATION_DISABLED", denied.code);
            } finally {
                Files.deleteIfExists(key);
            }
        }
    }
}
