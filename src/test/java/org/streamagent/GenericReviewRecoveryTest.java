package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.access.*;
import org.streamagent.infrastructure.persistence.*;

import java.util.*;

/** Original PR adapter only, with frozen local evidence and no collection or publication. */
class GenericReviewRecoveryTest {
    @ParameterizedTest
    @ValueSource(
            strings = {
                "MODEL_UPSTREAM_UNAVAILABLE",
                "EXECUTION_ENGINE_PROTOCOL",
                "FIXTURE_BUSINESS_ROOT",
                "MODEL_AUTH_REJECTED",
                "MODEL_OUTPUT_LIMIT",
                "EXECUTION_FAILED"
            })
    void originalPrConsumerUsesCentralDecisionAndRetainsOriginalReason(String code)
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(41), task = f.dispatchReview(event), id = f.run(task);
            var owner = f.base.store.claim(id, "worker", 60000);
            assertNotNull(owner);
            f.base.store.fail(owner, code, "private exception text");
            var before = f.count("agent_api_task");
            var result = f.business.advance(f.caller, event);
            var record =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_recovery WHERE event_id=?", event);
            assertEquals(code, record.get("error_code"));
            boolean allowed = code.equals("MODEL_UPSTREAM_UNAVAILABLE");
            assertEquals(allowed ? "RECOVERING" : "BLOCKED", record.get("status"));
            var decision = GenericRecoveryTest.boundary(f.base, id, "BUSINESS_RECOVERY");
            assertEquals(code, decision.get("original_code"));
            assertEquals(allowed, decision.get("retry_eligible"));
            assertEquals(
                    allowed
                            ? "RETRY_NEW_TASK"
                            : Set.of("FIXTURE_BUSINESS_ROOT", "EXECUTION_FAILED").contains(code)
                                    ? "ATTENTION"
                                    : "TERMINAL",
                    decision.get("action"));
            assertEquals(0, ((Number) record.get("attempt_count")).intValue());
            f.business.advance(f.caller, event);
            assertEquals(before, f.count("agent_api_task"));
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void submittingOrUnknownOriginalPrDeliveryRefusesSuccessorWithoutChangingAttempts()
            throws Exception {
        for (String state : List.of("SUBMITTING", "UNKNOWN"))
            try (var f = new GenericAdmissionTest.Fixture()) {
                String event = f.event(42), task = f.dispatchReview(event), id = f.run(task);
                var owner = f.base.store.claim(id, "worker", 60000);
                f.base.store.fail(owner, "MODEL_UPSTREAM_UNAVAILABLE", "offline failure");
                // Provider-owned uncertain delivery is created by the existing prepare/submit
                // ledger contract.
                f.base.db.update(
                        "INSERT INTO"
                            + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                            + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                        UUID.randomUUID().toString(),
                        org.streamagent.domain.review.ReviewStore.scope(f.caller),
                        GenericAdmissionTest.REPO,
                        42,
                        event,
                        "b".repeat(40),
                        "COMMENT",
                        "offline fixture",
                        7,
                        state,
                        f.base.store.now());
                assertEquals(
                        "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                        assertThrows(ApiProblem.class, () -> f.business.advance(f.caller, event))
                                .code);
                // Also exercise adapter settlement policy directly inside its actual authorized
                // transaction.
                var adapter =
                        new org.streamagent.domain.review.ReviewRecovery(
                                f.reviews, f.work, f.tasks);
                org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                        f.reviews,
                        "authorized",
                        f.caller,
                        "reviews:write",
                        (java.util.function.Supplier<Object>)
                                () -> {
                                    var raw =
                                            f.base.db.queryForMap(
                                                    "SELECT * FROM agent_review_event WHERE"
                                                            + " event_id=?",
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
                        GenericRecoveryTest.boundary(f.base, id, "BUSINESS_RECOVERY")
                                .get("action"));
                assertEquals(
                        "BLOCKED",
                        f.base.db.queryForObject(
                                "SELECT status FROM agent_review_recovery WHERE event_id=?",
                                String.class,
                                event));
                var recovery =
                        new org.streamagent.domain.review.ReviewRecovery(
                                f.reviews, f.work, f.tasks);
                assertThrows(
                        ApiProblem.class,
                        () -> recovery.retry(f.caller, event, "explicit-retry", "offline retry"));
                assertEquals(1, f.count("agent_api_task"));
                assertEquals(1, f.count("agent_review_execution"));
                verifyNoInteractions(f.collector);
            }
    }

    @Test
    void originalPrRetryCeilingAndFrozenAttemptHistoryRemainBoundedAndIdempotent()
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(50), task = f.dispatchReview(event);
            var seen = new HashSet<String>();
            for (int retry = 0; retry <= 4; retry++) {
                assertTrue(seen.add(task));
                String id = f.run(task);
                var owner = f.base.store.claim(id, "worker-" + retry, 60000);
                assertNotNull(owner);
                f.base.store.fail(owner, "MODEL_UPSTREAM_UNAVAILABLE", "offline failure");
                f.business.advance(f.caller, event);
                var recovery =
                        f.base.db.queryForMap(
                                "SELECT * FROM agent_review_recovery WHERE event_id=?", event);
                assertEquals(retry, ((Number) recovery.get("attempt_count")).intValue());
                assertEquals(retry < 4 ? "RECOVERING" : "BLOCKED", recovery.get("status"));
                assertEquals(
                        retry < 4,
                        GenericRecoveryTest.boundary(f.base, id, "BUSINESS_RECOVERY")
                                .get("retry_eligible"));
                long count = f.count("agent_api_task");
                f.business.advance(f.caller, event);
                assertEquals(count, f.count("agent_api_task"));
                if (retry < 4) {
                    f.base.db.update(
                            "UPDATE agent_review_recovery SET retry_at=? WHERE event_id=?",
                            f.base.store.now() - 1,
                            event);
                    task = (String) f.business.advance(f.caller, event).get("task_id");
                    assertNotNull(task);
                }
            }
            assertEquals(5, f.count("agent_api_task"));
            assertEquals(5, f.count("agent_review_execution"));
            assertEquals(
                    5,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_attempt", Integer.class));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(DISTINCT request_json) FROM agent_review_execution WHERE"
                                    + " event_id=?",
                            Integer.class,
                            event));
            verifyNoInteractions(f.collector);
        }
    }
}
