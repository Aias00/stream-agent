package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.execution.RecoveryDecisions;
import org.streamagent.domain.review.ReviewRecovery;
import org.streamagent.domain.review.ReviewStore;

import java.util.*;

/** Verifies external engine failure recovery alignment and OOM retry ceiling in ReviewRecovery. */
class ReviewEngineRecoveryTest {

    @ParameterizedTest
    @ValueSource(
            strings = {
                "EXECUTION_ENGINE_STARTUP",
                "EXECUTION_ENGINE_EXITED",
                "EXECUTION_ENGINE_BACKPRESSURE",
                "EXECUTION_ENGINE_DEADLINE",
                "EXECUTION_LEASE_EXPIRED"
            })
    void transientEngineFailuresAutoRecoverWithBoundedBackoff(String code) throws Exception {
        var failure = RecoveryDecisions.forCode(code);
        assertTrue(RecoveryDecisions.platformAllowsSuccessor(failure));
        assertEquals(4, RecoveryDecisions.recommendedSuccessorCeiling(failure, 4));
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(101), task = f.dispatchReview(event), runId = f.run(task);
            var owner = f.base.store.claim(runId, "worker-engine", 60000);
            assertNotNull(owner);
            f.base.store.fail(owner, code, "synthetic engine failure");
            f.business.advance(f.caller, event);
            var record =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_recovery WHERE event_id=?", event);
            assertEquals("RECOVERING", record.get("status"));
            assertEquals(code, record.get("error_code"));
            assertEquals(0, ((Number) record.get("attempt_count")).intValue());
            assertTrue(((Number) record.get("retry_at")).longValue() > f.base.store.now());
            var decision = GenericRecoveryTest.boundary(f.base, runId, "BUSINESS_RECOVERY");
            assertEquals(code, decision.get("original_code"));
            assertEquals(true, decision.get("retry_eligible"));
            assertEquals("RETRY_NEW_TASK", decision.get("action"));

            // Advance past backoff window and verify successor task is created.
            f.base.db.update(
                    "UPDATE agent_review_recovery SET retry_at=? WHERE event_id=?",
                    f.base.store.now() - 1,
                    event);
            var next = f.business.advance(f.caller, event);
            assertNotNull(next.get("task_id"));
            assertNotEquals(task, next.get("task_id"));
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(2, f.count("agent_review_execution"));
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void oomEngineFailureCapsAutoRetryAtOneAttempt() throws Exception {
        var oom = RecoveryDecisions.forCode("EXECUTION_ENGINE_OOM");
        assertTrue(RecoveryDecisions.platformAllowsSuccessor(oom));
        assertEquals(1, RecoveryDecisions.recommendedSuccessorCeiling(oom, 4));
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(102), firstTask = f.dispatchReview(event);
            String firstRun = f.run(firstTask);
            var owner1 = f.base.store.claim(firstRun, "worker-oom-1", 60000);
            assertNotNull(owner1);
            f.base.store.fail(owner1, "EXECUTION_ENGINE_OOM", "container OOM 1");
            f.business.advance(f.caller, event);
            var firstRecovery =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_recovery WHERE event_id=?", event);
            assertEquals("RECOVERING", firstRecovery.get("status"));
            assertEquals(0, ((Number) firstRecovery.get("attempt_count")).intValue());
            assertEquals(
                    true,
                    GenericRecoveryTest.boundary(f.base, firstRun, "BUSINESS_RECOVERY")
                            .get("retry_eligible"));

            // Trigger the single allowed OOM successor attempt.
            f.base.db.update(
                    "UPDATE agent_review_recovery SET retry_at=? WHERE event_id=?",
                    f.base.store.now() - 1,
                    event);
            String secondTask = (String) f.business.advance(f.caller, event).get("task_id");
            assertNotNull(secondTask);
            assertNotEquals(firstTask, secondTask);

            // Second OOM on the same frozen input must block rather than loop forever.
            String secondRun = f.run(secondTask);
            var owner2 = f.base.store.claim(secondRun, "worker-oom-2", 60000);
            assertNotNull(owner2);
            f.base.store.fail(owner2, "EXECUTION_ENGINE_OOM", "container OOM 2");
            f.business.advance(f.caller, event);
            var secondRecovery =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_recovery WHERE event_id=?", event);
            assertEquals("BLOCKED", secondRecovery.get("status"));
            assertEquals("EXECUTION_ENGINE_OOM", secondRecovery.get("error_code"));
            assertEquals(1, ((Number) secondRecovery.get("attempt_count")).intValue());
            var secondDecision =
                    GenericRecoveryTest.boundary(f.base, secondRun, "BUSINESS_RECOVERY");
            assertEquals(false, secondDecision.get("retry_eligible"));
            assertEquals("TERMINAL", secondDecision.get("action"));

            // Additional advance creates no third task.
            f.business.advance(f.caller, event);
            assertEquals(2, f.count("agent_api_task"));
            assertEquals(2, f.count("agent_review_execution"));
            verifyNoInteractions(f.collector);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "EXECUTION_ENGINE_PROTOCOL",
                "EXECUTION_ENGINE_EXTENSION",
                "EXECUTION_ENGINE_STOP_FAILED",
                "MODEL_CONTENT_FILTERED",
                "CONTEXT_RESOURCE_DELETED",
                "EXECUTION_CANCELLED"
            })
    void nonRetryableEngineAndPermanentFailuresRemainBlocked(String code) throws Exception {
        assertFalse(RecoveryDecisions.platformAllowsSuccessor(RecoveryDecisions.forCode(code)));
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(103), task = f.dispatchReview(event), runId = f.run(task);
            var owner = f.base.store.claim(runId, "worker-perm", 60000);
            assertNotNull(owner);
            f.base.store.fail(owner, code, "non-retryable failure");
            f.business.advance(f.caller, event);
            var record =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_recovery WHERE event_id=?", event);
            assertEquals("BLOCKED", record.get("status"));
            assertEquals(code, record.get("error_code"));
            var decision = GenericRecoveryTest.boundary(f.base, runId, "BUSINESS_RECOVERY");
            assertEquals(false, decision.get("retry_eligible"));
            assertEquals(1, f.count("agent_api_task"));
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void transientEngineFailureStillRefusesRetryWhenUncertainDeliveryExists() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(104), task = f.dispatchReview(event), runId = f.run(task);
            var owner = f.base.store.claim(runId, "worker-uncertain", 60000);
            assertNotNull(owner);
            f.base.store.fail(owner, "EXECUTION_ENGINE_EXITED", "engine exited");
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    ReviewStore.scope(f.caller),
                    GenericAdmissionTest.REPO,
                    104,
                    event,
                    "b".repeat(40),
                    "COMMENT",
                    "uncertain body",
                    7,
                    "UNKNOWN",
                    f.base.store.now());
            assertEquals(
                    "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                    assertThrows(ApiProblem.class, () -> f.business.advance(f.caller, event)).code);
            var adapter = new ReviewRecovery(f.reviews, f.work, f.tasks);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    f.reviews,
                    "authorized",
                    f.caller,
                    "reviews:write",
                    (java.util.function.Supplier<Object>)
                            () -> {
                                var raw =
                                        f.base.db.queryForMap(
                                                "SELECT * FROM agent_review_event WHERE event_id=?",
                                                event);
                                org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                                        adapter,
                                        "failed",
                                        f.caller,
                                        raw,
                                        f.tasks.view(f.caller, task, 2));
                                return null;
                            });
            assertEquals(
                    "RECONCILE",
                    GenericRecoveryTest.boundary(f.base, runId, "BUSINESS_RECOVERY").get("action"));
            assertEquals(
                    "BLOCKED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_review_recovery WHERE event_id=?",
                            String.class,
                            event));
            assertEquals(1, f.count("agent_api_task"));
        }
    }
}
