package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.AgentAcl;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.worker.execution.DeliveryReconciliationMaintenance;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Offline verification of V127 generic read-only external delivery reconciliation and review SPI.
 */
class DeliveryReconciliationTest {

    static class Fixture extends GenericAdmissionTest.Fixture {
        static final String REPO = GenericAdmissionTest.REPO;
        final TaskDeliveryTools deliveryTools;
        final AgentAcl acl;
        final ReviewGitHub github = mock(ReviewGitHub.class);
        final ReviewDeliveryReconciler reviewReconciler;
        final DeliveryReconciliations reconciliations;
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final DeliveryReconciliationMaintenance maintenance;
        final TenantGovernance governance;

        Fixture() throws Exception {
            this("h2", true, 30_000L);
        }

        Fixture(boolean reconciliationEnabled, long leaseMs) throws Exception {
            this("h2", reconciliationEnabled, leaseMs);
        }

        Fixture(String backend, boolean reconciliationEnabled, long leaseMs) throws Exception {
            super(backend);
            var schema =
                    ApiPlatformTest.JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{"
                                + "\"repository\":{\"type\":\"string\"},"
                                + "\"number\":{\"type\":\"integer\"},"
                                + "\"commit_id\":{\"type\":\"string\"},"
                                + "\"event\":{\"type\":\"string\"},\"body\":{\"type\":\"string\"}"
                                + "},\"required\":[\"repository\",\"number\",\"commit_id\",\"event\",\"body\"],"
                                + "\"additionalProperties\":false}");
            var catalog =
                    new DeliveryToolCatalog(
                            ApiPlatformTest.JSON,
                            List.of(
                                    new DeliveryToolCatalog.Tool(
                                            "github_review_submit",
                                            "1",
                                            Set.of("COMMENT", "APPROVE", "REQUEST_CHANGES"),
                                            schema,
                                            new DeliveryToolCatalog.Authorization(
                                                    "repository",
                                                    "",
                                                    "event",
                                                    Map.of(
                                                            "COMMENT", "comment",
                                                            "APPROVE", "approve",
                                                            "REQUEST_CHANGES",
                                                                    "request_changes")))));
            ReflectionTestUtils.setField(tasks, "deliveryToolCatalog", catalog);
            ReflectionTestUtils.setField(agents, "adapterCatalog", catalog);
            acl =
                    new AgentAcl(
                            base.db,
                            ApiPlatformTest.JSON,
                            tx,
                            agents,
                            new AdminAudit(base.db, ApiPlatformTest.JSON));
            ReflectionTestUtils.setField(acl, "catalog", catalog);
            ReflectionTestUtils.setField(base.store, "agentAcl", acl);
            governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            deliveryTools =
                    new TaskDeliveryTools(
                            base.db,
                            access,
                            tasks,
                            agents,
                            governance,
                            base.store,
                            new AdminAudit(base.db, ApiPlatformTest.JSON),
                            ApiPlatformTest.JSON,
                            catalog);
            ReflectionTestUtils.setField(deliveryTools, "agentAcl", acl);
            reviewReconciler = new ReviewDeliveryReconciler(reviews, github);
            reconciliations =
                    new DeliveryReconciliations(
                            base.db,
                            tx,
                            base.store,
                            governance,
                            ApiPlatformTest.JSON,
                            List.of(reviewReconciler),
                            reconciliationEnabled,
                            16,
                            leaseMs);
            ReflectionTestUtils.setField(deliveryTools, "reconciliations", reconciliations);
            maintenance =
                    new DeliveryReconciliationMaintenance(reconciliations, meters, "worker-recon");

            // Grant github_review_submit@1 for fixture-review agent on REPO.
            var policy = deliveryTools.policy("fixture-review");
            deliveryTools.save(
                    "fixture-review",
                    new TaskDeliveryTools.Policy(
                            "fixture-review",
                            policy.revision(),
                            true,
                            List.of(
                                    new TaskDeliveryTools.Grant(
                                            "github_review_submit",
                                            "1",
                                            Set.of("COMMENT", "APPROVE", "REQUEST_CHANGES"),
                                            Set.of(REPO),
                                            Set.of("alpha")))),
                    "fixture");
            var oldAcl = acl.get("fixture-review", "alpha", "");
            acl.save(
                    "fixture-review",
                    new AgentAcl.Policy(
                            "fixture-review",
                            "alpha",
                            "",
                            oldAcl.revision(),
                            List.of(
                                    new AgentAcl.Permission(
                                            REPO,
                                            Set.of("comment", "approve", "request_changes")))),
                    "fixture");
        }

        record StartedDelivery(
                String eventId,
                String taskId,
                String operationId,
                String deliveryId,
                String body) {}

        StartedDelivery startUnknownReviewDelivery(long prNumber, long authorId) {
            String eventId = event(prNumber);
            String taskId = dispatchReview(eventId);
            String runId = run(taskId);
            var owner = base.store.claim(runId, "worker-exec", 60000);
            assertNotNull(owner);
            base.store.complete(owner, "{\"answer\":\"ok\"}");
            String headSha = "b".repeat(40);
            String body = "Stream Agent review body for PR #" + prNumber;
            JsonNode params =
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of(
                                    "repository", REPO,
                                    "number", prNumber,
                                    "commit_id", headSha,
                                    "event", "COMMENT",
                                    "body", body));
            var prepared =
                    deliveryTools.prepare(
                            caller,
                            taskId,
                            2,
                            "review-delivery:" + eventId + ":COMMENT",
                            new TaskDeliveryTools.Request(
                                    "github_review_submit", "1", "COMMENT", REPO, params));
            String opId = (String) prepared.get("operation_id");
            deliveryTools.start(caller, taskId, 2, opId);
            String deliveryId = UUID.randomUUID().toString();
            base.db.update(
                    "INSERT INTO"
                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,operation_id,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,'UNKNOWN',?,?)",
                    deliveryId,
                    ReviewStore.scope(caller),
                    REPO,
                    prNumber,
                    eventId,
                    headSha,
                    "COMMENT",
                    body,
                    authorId,
                    opId,
                    base.store.now());
            return new StartedDelivery(eventId, taskId, opId, deliveryId, body);
        }

        void makeDue(String operationId) {
            base.db.update(
                    "UPDATE agent_delivery_reconciliation SET next_check_at=? WHERE operation_id=?",
                    base.store.now() - 1,
                    operationId);
        }

        JsonNode reviewJson(long reviewId, long authorId, String body, String headSha) {
            return ApiPlatformTest.JSON.valueToTree(
                    Map.of(
                            "id",
                            reviewId,
                            "html_url",
                            "https://github.com/" + REPO + "/pull/1#pullrequestreview-" + reviewId,
                            "body",
                            body,
                            "commit_id",
                            headSha,
                            "state",
                            "COMMENTED",
                            "user",
                            Map.of("id", authorId)));
        }

        Map<String, Object> reconRow(String operationId) {
            return base.db.queryForMap(
                    "SELECT * FROM agent_delivery_reconciliation WHERE operation_id=?",
                    operationId);
        }

        Map<String, Object> callRow(String operationId) {
            return base.db.queryForMap(
                    "SELECT * FROM agent_delivery_tool_call WHERE operation_id=?", operationId);
        }

        Map<String, Object> deliveryRow(String deliveryId) {
            return base.db.queryForMap(
                    "SELECT * FROM agent_review_delivery WHERE delivery_id=?", deliveryId);
        }
    }

    @Test
    void uniqueGitHubMatchSelfHealsUnknownDeliveryAndUnblocksPr() throws Exception {
        try (var f = new Fixture()) {
            var started = f.startUnknownReviewDelivery(201, 42L);
            var initial = f.reconRow(started.operationId());
            assertEquals("PENDING", initial.get("state"));
            assertEquals(0, ((Number) initial.get("attempts")).intValue());
            assertEquals(3, ((Number) initial.get("max_attempts")).intValue());
            long createdAt = ((Number) initial.get("created_at")).longValue();
            assertEquals(createdAt + 120_000L, ((Number) initial.get("next_check_at")).longValue());

            // PR is currently blocked by the uncertain delivery.
            assertEquals(
                    "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            ReflectionTestUtils.invokeMethod(
                                                    f.reviews,
                                                    "noUncertain",
                                                    GenericAdmissionTest.REPO,
                                                    201L))
                            .code);

            // Before initial 2m cooldown, sweep does nothing and calls no external endpoint.
            f.maintenance.sweep();
            assertEquals(0.0, f.meters.counter("agent.delivery.reconciliation.scanned").count());
            verifyNoInteractions(f.github);

            // Once due, read-only GitHub lookup finds the unique exact review match.
            f.makeDue(started.operationId());
            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 42L)));
            when(f.github.get(
                            "/repos/"
                                    + GenericAdmissionTest.REPO
                                    + "/pulls/201/reviews?per_page=100&page=1"))
                    .thenReturn(
                            ApiPlatformTest.JSON.valueToTree(
                                    List.of(
                                            f.reviewJson(
                                                    98765L, 42L, started.body(), "b".repeat(40)))));

            f.maintenance.sweep();

            var recon = f.reconRow(started.operationId());
            assertEquals("RECONCILED", recon.get("state"));
            assertEquals(1, ((Number) recon.get("attempts")).intValue());
            assertNull(recon.get("lease_owner"));
            assertEquals(0L, ((Number) recon.get("lease_until")).longValue());

            var call = f.callRow(started.operationId());
            assertEquals("COMPLETED", call.get("status"));
            JsonNode receipt = ApiPlatformTest.JSON.readTree((String) call.get("receipt_json"));
            assertEquals("98765", receipt.path("external_id").asText());

            var delivery = f.deliveryRow(started.deliveryId());
            assertEquals("PUBLISHED", delivery.get("state"));
            assertEquals(98765L, ((Number) delivery.get("review_id")).longValue());
            assertTrue(((String) delivery.get("url")).contains("98765"));

            // Audit receipt recorded with system actor.
            Integer auditCount =
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_review_audit WHERE entity_id=? AND"
                                + " action='PUBLICATION_RECEIPT' AND actor='delivery-reconciler'",
                            Integer.class,
                            started.deliveryId());
            assertEquals(1, auditCount);

            // PR is automatically unblocked!
            assertDoesNotThrow(
                    () ->
                            ReflectionTestUtils.invokeMethod(
                                    f.reviews, "noUncertain", GenericAdmissionTest.REPO, 201L));

            // Counters updated and GitHub POST was NEVER invoked.
            assertEquals(1.0, f.meters.counter("agent.delivery.reconciliation.scanned").count());
            assertEquals(1.0, f.meters.counter("agent.delivery.reconciliation.reconciled").count());
            verify(f.github, never()).post(anyString(), any());
        }
    }

    @Test
    void notFoundBacksOff2m5m15mThenExhaustsWithoutEverReposting() throws Exception {
        try (var f = new Fixture()) {
            var started = f.startUnknownReviewDelivery(202, 42L);
            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 42L)));
            when(f.github.get(
                            "/repos/"
                                    + GenericAdmissionTest.REPO
                                    + "/pulls/202/reviews?per_page=100&page=1"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(List.of()));

            // Attempt 1 -> deferred with 5m (300_000ms) backoff.
            f.makeDue(started.operationId());
            long before1 = f.base.store.now();
            var r1 = f.reconciliations.sweep("worker-1");
            assertEquals(1, r1.deferred());
            var row1 = f.reconRow(started.operationId());
            assertEquals("PENDING", row1.get("state"));
            assertEquals(1, ((Number) row1.get("attempts")).intValue());
            assertEquals("REVIEW_REMOTE_NOT_FOUND", row1.get("last_code"));
            long next1 = ((Number) row1.get("next_check_at")).longValue();
            assertTrue(next1 >= before1 + 300_000L && next1 <= before1 + 310_000L);

            // Attempt 2 -> deferred with 15m (900_000ms) backoff.
            f.makeDue(started.operationId());
            long before2 = f.base.store.now();
            var r2 = f.reconciliations.sweep("worker-1");
            assertEquals(1, r2.deferred());
            var row2 = f.reconRow(started.operationId());
            assertEquals("PENDING", row2.get("state"));
            assertEquals(2, ((Number) row2.get("attempts")).intValue());
            long next2 = ((Number) row2.get("next_check_at")).longValue();
            assertTrue(next2 >= before2 + 900_000L && next2 <= before2 + 910_000L);

            // Attempt 3 -> transitions to EXHAUSTED for human intervention.
            f.makeDue(started.operationId());
            var r3 = f.reconciliations.sweep("worker-1");
            assertEquals(1, r3.exhausted());
            var row3 = f.reconRow(started.operationId());
            assertEquals("EXHAUSTED", row3.get("state"));
            assertEquals(3, ((Number) row3.get("attempts")).intValue());
            assertEquals("REVIEW_REMOTE_NOT_FOUND", row3.get("hold_reason"));

            // Subsequent sweeps stop touching the exhausted entry.
            var r4 = f.reconciliations.sweep("worker-1");
            assertEquals(0, r4.scanned());
            assertEquals("STARTED", f.callRow(started.operationId()).get("status"));
            assertEquals("UNKNOWN", f.deliveryRow(started.deliveryId()).get("state"));
            verify(f.github, never()).post(anyString(), any());
        }
    }

    @Test
    void quarantinedHoldAndImportedDeliveriesAreImmediatelyHeldWithoutGitHubCalls()
            throws Exception {
        try (var f = new Fixture()) {
            // Subcase A: quarantined hold on same PR (protects 630/631).
            var quarantined = f.startUnknownReviewDelivery(630, 42L);
            f.base.db.update(
                    "INSERT INTO agent_review_delivery_hold VALUES(?,?,?,?,?,?,?)",
                    quarantined.deliveryId(),
                    ReviewStore.scope(f.caller),
                    "a".repeat(64),
                    "b".repeat(64),
                    "c".repeat(64),
                    "quarantined-fixture",
                    f.base.store.now());
            f.makeDue(quarantined.operationId());
            var r1 = f.reconciliations.sweep("worker-hold");
            assertEquals(1, r1.held());
            var row1 = f.reconRow(quarantined.operationId());
            assertEquals("HELD", row1.get("state"));
            assertEquals("REVIEW_INTENT_QUARANTINED", row1.get("hold_reason"));
            verifyNoInteractions(f.github);

            // Subcase B: imported read-only delivery.
            var imported = f.startUnknownReviewDelivery(631, 42L);
            f.base.db.update(
                    "UPDATE agent_review_delivery SET import_id='legacy-631' WHERE delivery_id=?",
                    imported.deliveryId());
            f.makeDue(imported.operationId());
            var r2 = f.reconciliations.sweep("worker-hold");
            assertEquals(1, r2.held());
            var row2 = f.reconRow(imported.operationId());
            assertEquals("HELD", row2.get("state"));
            assertEquals("IMPORTED_REVIEW_IS_READ_ONLY", row2.get("hold_reason"));
            verifyNoInteractions(f.github);
        }
    }

    @Test
    void actorMismatchMultipleMatchesAndIncompletePaginationAreHeld() throws Exception {
        try (var f = new Fixture()) {
            // Actor mismatch.
            var mismatch = f.startUnknownReviewDelivery(205, 42L);
            f.makeDue(mismatch.operationId());
            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 99L)));
            assertEquals(1, f.reconciliations.sweep("worker-check").held());
            assertEquals(
                    "REVIEW_RECONCILIATION_ACTOR_MISMATCH",
                    f.reconRow(mismatch.operationId()).get("hold_reason"));

            // Multiple matching reviews.
            var multi = f.startUnknownReviewDelivery(206, 42L);
            f.makeDue(multi.operationId());
            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 42L)));
            when(f.github.get(
                            "/repos/"
                                    + GenericAdmissionTest.REPO
                                    + "/pulls/206/reviews?per_page=100&page=1"))
                    .thenReturn(
                            ApiPlatformTest.JSON.valueToTree(
                                    List.of(
                                            f.reviewJson(11L, 42L, multi.body(), "b".repeat(40)),
                                            f.reviewJson(12L, 42L, multi.body(), "b".repeat(40)))));
            assertEquals(1, f.reconciliations.sweep("worker-check").held());
            assertEquals(
                    "REVIEW_MULTIPLE_MATCHING_RECEIPTS",
                    f.reconRow(multi.operationId()).get("hold_reason"));

            // Incomplete pagination (all 10 pages full with 100 items each).
            var incomplete = f.startUnknownReviewDelivery(207, 42L);
            f.makeDue(incomplete.operationId());
            var fullPage = new ArrayList<JsonNode>();
            for (int i = 0; i < 100; i++)
                fullPage.add(f.reviewJson(1000L + i, 42L, "other-" + i, "b".repeat(40)));
            when(f.github.get(
                            startsWith(
                                    "/repos/" + GenericAdmissionTest.REPO + "/pulls/207/reviews")))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(fullPage));
            assertEquals(1, f.reconciliations.sweep("worker-check").held());
            assertEquals(
                    "REVIEW_RECONCILIATION_INCOMPLETE",
                    f.reconRow(incomplete.operationId()).get("hold_reason"));
        }
    }

    @Test
    void transientGitHubFailureDefersThenRecoversWhenUpstreamReturns() throws Exception {
        try (var f = new Fixture()) {
            var started = f.startUnknownReviewDelivery(208, 42L);
            f.makeDue(started.operationId());
            when(f.github.get("/user"))
                    .thenThrow(new ApiProblem(502, "REVIEW_GITHUB_HTTP_FAILURE"));
            var r1 = f.reconciliations.sweep("worker-retry");
            assertEquals(1, r1.deferred());
            assertEquals("PENDING", f.reconRow(started.operationId()).get("state"));
            assertEquals(
                    "REVIEW_GITHUB_HTTP_FAILURE",
                    f.reconRow(started.operationId()).get("last_code"));

            // Upstream recovers on next attempt.
            reset(f.github);
            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 42L)));
            when(f.github.get(
                            "/repos/"
                                    + GenericAdmissionTest.REPO
                                    + "/pulls/208/reviews?per_page=100&page=1"))
                    .thenReturn(
                            ApiPlatformTest.JSON.valueToTree(
                                    List.of(
                                            f.reviewJson(
                                                    55555L, 42L, started.body(), "b".repeat(40)))));
            f.makeDue(started.operationId());
            var r2 = f.reconciliations.sweep("worker-retry");
            assertEquals(1, r2.reconciled());
            assertEquals("RECONCILED", f.reconRow(started.operationId()).get("state"));
            assertEquals("PUBLISHED", f.deliveryRow(started.deliveryId()).get("state"));
        }
    }

    @Test
    void executionFloorSkipsHistoricalReconciliationsAndDisabledFlagIsNoOp() throws Exception {
        try (var disabled = new Fixture(false, 30_000L)) {
            var started = disabled.startUnknownReviewDelivery(209, 42L);
            disabled.makeDue(started.operationId());
            assertFalse(disabled.reconciliations.enabled());
            assertEquals(0, disabled.reconciliations.sweep("worker-off").scanned());
            verifyNoInteractions(disabled.github);
        }
        try (var f = new Fixture()) {
            var historical = f.startUnknownReviewDelivery(210, 42L);
            // Force created_at <= executionFloor() (FLOOR == 1 in GenericAdmissionTest.Fixture).
            f.base.db.update(
                    "UPDATE agent_delivery_reconciliation SET created_at=1, next_check_at=1 WHERE"
                            + " operation_id=?",
                    historical.operationId());
            assertEquals(0, f.reconciliations.sweep("worker-floor").scanned());
            assertEquals("PENDING", f.reconRow(historical.operationId()).get("state"));
            verifyNoInteractions(f.github);
        }
    }

    @Test
    void manualReceiptMarksReconciliationReconciledSoSweepSkips() throws Exception {
        try (var f = new Fixture()) {
            var started = f.startUnknownReviewDelivery(211, 42L);
            f.deliveryTools.receipt(
                    f.caller,
                    started.taskId(),
                    2,
                    started.operationId(),
                    ApiPlatformTest.JSON.valueToTree(
                            Map.of("external_id", "77777", "url", "https://github.com/r/1")));
            var recon = f.reconRow(started.operationId());
            assertEquals("RECONCILED", recon.get("state"));
            assertEquals("RECEIPT_RECORDED", recon.get("last_code"));
            assertEquals(0, f.reconciliations.sweep("worker-skip").scanned());
            verifyNoInteractions(f.github);
        }
    }

    @Test
    void competingWorkersRespectLeaseAndStaleLeaseCannotOverwriteSettlement() throws Exception {
        try (var f = new Fixture()) {
            var started = f.startUnknownReviewDelivery(212, 42L);
            f.makeDue(started.operationId());

            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var invocations = new AtomicInteger();

            DeliveryReconciler controlled =
                    new DeliveryReconciler() {
                        @Override
                        public String toolKey() {
                            return ReviewDeliveryReconciler.TOOL_KEY;
                        }

                        @Override
                        public Outcome reconcile(Context ctx) {
                            int n = invocations.incrementAndGet();
                            if (n == 1) {
                                entered.countDown();
                                try {
                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                } catch (InterruptedException e) {
                                    Thread.currentThread().interrupt();
                                }
                                return new Outcome.Hold("STALE_WORKER_RESULT");
                            }
                            return new Outcome.Matched(
                                    ApiPlatformTest.JSON.valueToTree(
                                            Map.of(
                                                    "external_id",
                                                    "88888",
                                                    "url",
                                                    "https://github.com/ok")));
                        }
                    };

            var worker1 =
                    new DeliveryReconciliations(
                            f.base.db,
                            f.tx,
                            f.base.store,
                            f.governance,
                            ApiPlatformTest.JSON,
                            List.of(controlled),
                            true,
                            16,
                            30_000L);
            var worker2 =
                    new DeliveryReconciliations(
                            f.base.db,
                            f.tx,
                            f.base.store,
                            f.governance,
                            ApiPlatformTest.JSON,
                            List.of(controlled),
                            true,
                            16,
                            30_000L);

            var pool = Executors.newSingleThreadExecutor();
            try {
                var future = pool.submit(() -> worker1.sweep("worker-1"));
                assertTrue(entered.await(5, TimeUnit.SECONDS));

                // While worker-1 holds an active lease, worker-2 must skip the row completely.
                assertEquals(0, worker2.sweep("worker-2").scanned());
                assertEquals(1, invocations.get());

                // Simulate worker-1 lease expiration; worker-2 legitimately takes over and settles.
                f.base.db.update(
                        "UPDATE agent_delivery_reconciliation SET lease_until=? WHERE"
                                + " operation_id=?",
                        f.base.store.now() - 1,
                        started.operationId());
                var r2 = worker2.sweep("worker-2");
                assertEquals(1, r2.reconciled());
                assertEquals("RECONCILED", f.reconRow(started.operationId()).get("state"));
                assertEquals("COMPLETED", f.callRow(started.operationId()).get("status"));

                // Worker-1 wakes up and tries to write Hold("STALE_WORKER_RESULT") — must be
                // fenced!
                release.countDown();
                var r1 = future.get(5, TimeUnit.SECONDS);
                assertEquals(0, r1.held());
                assertEquals("RECONCILED", f.reconRow(started.operationId()).get("state"));
                assertEquals("COMPLETED", f.callRow(started.operationId()).get("status"));
                assertEquals(2, invocations.get());
            } finally {
                release.countDown();
                pool.shutdownNow();
            }
        }
    }

    @Test
    void duplicateToolKeyReconcilerFailsClosedAtStartup() throws Exception {
        try (var f = new Fixture()) {
            DeliveryReconciler a =
                    new DeliveryReconciler() {
                        @Override
                        public String toolKey() {
                            return "dup_tool@1";
                        }

                        @Override
                        public Outcome reconcile(Context ctx) {
                            return new Outcome.NotFound("NONE");
                        }
                    };
            DeliveryReconciler b =
                    new DeliveryReconciler() {
                        @Override
                        public String toolKey() {
                            return "dup_tool@1";
                        }

                        @Override
                        public Outcome reconcile(Context ctx) {
                            return new Outcome.NotFound("NONE");
                        }
                    };
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new DeliveryReconciliations(
                                    f.base.db,
                                    f.tx,
                                    f.base.store,
                                    f.governance,
                                    ApiPlatformTest.JSON,
                                    List.of(a, b),
                                    true,
                                    16,
                                    30_000L));
        }
    }

    @Test
    void concurrentHoldInsertedBeforeSettleAbortsMatchedSettlementAtomically() throws Exception {
        try (var f = new Fixture()) {
            var started = f.startUnknownReviewDelivery(213, 42L);
            f.makeDue(started.operationId());

            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 42L)));
            when(f.github.get(
                            "/repos/"
                                    + GenericAdmissionTest.REPO
                                    + "/pulls/213/reviews?per_page=100&page=1"))
                    .thenAnswer(
                            inv -> {
                                // Simulate an operator quarantining the delivery while the remote
                                // GET is in flight, before settle() acquires DB locks.
                                f.base.db.update(
                                        "INSERT INTO agent_review_delivery_hold"
                                                + " VALUES(?,?,?,?,?,?,?)",
                                        started.deliveryId(),
                                        ReviewStore.scope(f.caller),
                                        "a".repeat(64),
                                        "b".repeat(64),
                                        "c".repeat(64),
                                        "concurrent-operator-hold",
                                        f.base.store.now());
                                return ApiPlatformTest.JSON.valueToTree(
                                        List.of(
                                                f.reviewJson(
                                                        66666L,
                                                        42L,
                                                        started.body(),
                                                        "b".repeat(40))));
                            });

            var result = f.reconciliations.sweep("worker-toctou");
            assertEquals(1, result.held());
            assertEquals(0, result.reconciled());
            assertEquals("HELD", f.reconRow(started.operationId()).get("state"));
            assertEquals(
                    "REVIEW_INTENT_QUARANTINED",
                    f.reconRow(started.operationId()).get("hold_reason"));
            // Neither tool call nor review delivery may be mutated when onMatched aborts.
            assertEquals("STARTED", f.callRow(started.operationId()).get("status"));
            assertEquals("UNKNOWN", f.deliveryRow(started.deliveryId()).get("state"));
        }
    }

    @Test
    void reviewPublisherUncertainPostEnqueuesAndSelfHealsEndToEnd() throws Exception {
        try (var f = new Fixture()) {
            f.reviews.configure(
                    f.caller,
                    GenericAdmissionTest.REPO,
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "comment_only", true));
            String eventId = f.event(214);
            String taskId = f.dispatchReview(eventId);
            String runId = f.run(taskId);
            var owner = f.base.store.claim(runId, "worker-pub", 60000);
            assertNotNull(owner);
            baseComplete(f, owner, eventId);

            var followups =
                    new ReviewFollowups(
                            f.reviews,
                            f.work,
                            mock(WorkWakeups.class),
                            f.collector,
                            3600,
                            mock(ReviewProblems.class));
            when(f.evidence.publicationSnapshot(any(), eq(eventId), any(), any()))
                    .thenAnswer(inv -> inv.getArgument(2));
            when(f.collector.ci(eq(GenericAdmissionTest.REPO), eq("b".repeat(40))))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("passed", true)));
            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 42L)));
            when(f.github.get("/repos/" + GenericAdmissionTest.REPO + "/pulls/214"))
                    .thenReturn(
                            ApiPlatformTest.JSON.valueToTree(
                                    Map.of(
                                            "state",
                                            "open",
                                            "merged",
                                            false,
                                            "draft",
                                            false,
                                            "head",
                                            Map.of("sha", "b".repeat(40)),
                                            "base",
                                            Map.of("sha", "c".repeat(40)),
                                            "user",
                                            Map.of("id", 100L))));
            when(f.github.post(
                            eq("/repos/" + GenericAdmissionTest.REPO + "/pulls/214/reviews"),
                            any()))
                    .thenThrow(new ApiProblem(502, "REVIEW_GITHUB_TRANSPORT_UNKNOWN"));

            var publisher =
                    new ReviewPublisher(
                            f.reviews,
                            f.github,
                            f.collector,
                            f.deliveryTools,
                            followups,
                            f.evidence,
                            f.tasks);
            ReflectionTestUtils.setField(publisher, "reconciliations", f.reconciliations);

            assertEquals(
                    "REVIEW_GITHUB_TRANSPORT_UNKNOWN",
                    assertThrows(ApiProblem.class, () -> publisher.publish(f.caller, eventId))
                            .code);

            var delivery =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_delivery WHERE event_id=?", eventId);
            assertEquals("UNKNOWN", delivery.get("state"));
            String opId = (String) delivery.get("operation_id");
            assertNotNull(opId);
            assertEquals("PENDING", f.reconRow(opId).get("state"));

            // Now remote GitHub actually has the posted review; read-only sweep self-heals it.
            f.makeDue(opId);
            when(f.github.get(
                            "/repos/"
                                    + GenericAdmissionTest.REPO
                                    + "/pulls/214/reviews?per_page=100&page=1"))
                    .thenReturn(
                            ApiPlatformTest.JSON.valueToTree(
                                    List.of(
                                            f.reviewJson(
                                                    77889L,
                                                    42L,
                                                    (String) delivery.get("body"),
                                                    "b".repeat(40)))));

            f.maintenance.sweep();

            assertEquals("RECONCILED", f.reconRow(opId).get("state"));
            assertEquals("COMPLETED", f.callRow(opId).get("status"));
            var settled = f.deliveryRow((String) delivery.get("delivery_id"));
            assertEquals("PUBLISHED", settled.get("state"));
            assertEquals(77889L, ((Number) settled.get("review_id")).longValue());
            verify(f.github, times(1))
                    .post(eq("/repos/" + GenericAdmissionTest.REPO + "/pulls/214/reviews"), any());
        }
    }

    private static void baseComplete(
            Fixture f,
            org.streamagent.infrastructure.persistence.DurableStore.Run owner,
            String eventId)
            throws Exception {
        f.base.store.complete(owner, "{\"answer\":\"ok\"}");
        var resultJson =
                ApiPlatformTest.JSON.writeValueAsString(
                        Map.of(
                                "decision", "RECOMMENDATION",
                                "summary", "Looks good",
                                "evidence", List.of("diff checked"),
                                "next_steps", List.of("merge"),
                                "reply_draft", "Reviewed.",
                                "review_verdict", "PASS",
                                "review_reason", "clean",
                                "reviewed_head", "b".repeat(40),
                                "blocking_findings", List.of()));
        f.base.db.update(
                "UPDATE agent_review_event SET state='DONE', result_json=? WHERE event_id=?",
                resultJson,
                eventId);
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
    void mysql84MigrationLockOrderAndSelfHealEndToEnd() throws Exception {
        try (var f = new Fixture(System.getenv("MYSQL_TEST_URL"), true, 30_000L)) {
            var started = f.startUnknownReviewDelivery(901, 42L);
            f.makeDue(started.operationId());
            when(f.github.get("/user"))
                    .thenReturn(ApiPlatformTest.JSON.valueToTree(Map.of("id", 42L)));
            when(f.github.get(
                            "/repos/"
                                    + GenericAdmissionTest.REPO
                                    + "/pulls/901/reviews?per_page=100&page=1"))
                    .thenReturn(
                            ApiPlatformTest.JSON.valueToTree(
                                    List.of(
                                            f.reviewJson(
                                                    99001L, 42L, started.body(), "b".repeat(40)))));

            // Idempotent re-enqueue under MySQL ON DUPLICATE KEY UPDATE must preserve row.
            f.reconciliations.enqueue(
                    started.operationId(), f.caller.clientId(), ReviewDeliveryReconciler.TOOL_KEY);
            f.maintenance.sweep();

            assertEquals("RECONCILED", f.reconRow(started.operationId()).get("state"));
            assertEquals("COMPLETED", f.callRow(started.operationId()).get("status"));
            assertEquals("PUBLISHED", f.deliveryRow(started.deliveryId()).get("state"));
            assertEquals(
                    99001L,
                    ((Number) f.deliveryRow(started.deliveryId()).get("review_id")).longValue());
            verify(f.github, never()).post(anyString(), any());
        }
    }
}
