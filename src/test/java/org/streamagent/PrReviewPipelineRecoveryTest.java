package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.dao.DataAccessResourceFailureException;
import org.springframework.transaction.TransactionSystemException;
import org.streamagent.domain.access.*;
import org.streamagent.domain.review.*;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Real admission/event/lease/preparation transactions; no external publication or model calls. */
class PrReviewPipelineRecoveryTest {
    static class Pipeline {
        final ApplicationSchedules schedules = mock(ApplicationSchedules.class);
        final ReviewPublisher publisher = mock(ReviewPublisher.class);
        final ReviewFollowups followups = mock(ReviewFollowups.class);
        final ReviewLifecycle lifecycle = mock(ReviewLifecycle.class);
        final ReviewRetention retention = mock(ReviewRetention.class);
        final ReviewProblems problems = mock(ReviewProblems.class);
        final ReviewScheduleBridge bridge;

        Pipeline(GenericAdmissionTest.Fixture f) {
            f.base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_EXTRACT FOR"
                            + " 'org.streamagent.UnifiedReviewJsonFunctions.extract'");
            f.base.db.execute(
                    "CREATE ALIAS IF NOT EXISTS JSON_UNQUOTE FOR"
                            + " 'org.streamagent.UnifiedReviewJsonFunctions.unquote'");
            when(schedules.claim(any(), anyList(), anyString()))
                    .thenReturn(
                            Map.of(
                                    "run_id",
                                    UUID.randomUUID().toString(),
                                    "lease_token",
                                    UUID.randomUUID().toString()));
            bridge =
                    new ReviewScheduleBridge(
                            schedules,
                            f.reviews,
                            f.collector,
                            f.business,
                            publisher,
                            followups,
                            lifecycle,
                            new ReviewAdmission(f.reviews),
                            retention,
                            problems);
        }

        Map<String, Object> tick(GenericAdmissionTest.Fixture f) {
            return bridge.tick(
                    f.caller, GenericAdmissionTest.REPO, UUID.randomUUID().toString(), true);
        }
    }

    static Map<String, Object> row(GenericAdmissionTest.Fixture f, String id) {
        return f.base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", id);
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(
            strings = {
                "REVIEW_SOURCE_PATH_UNSAFE",
                "REVIEW_SOURCE_NOT_BARE",
                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED"
            })
    void stale8314AndUnsafeLatestCannotStarveDonePublicationCiOrRetentionOrCreateStorms(
            String sourceCode) throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            var pipeline = new Pipeline(f);
            String old = f.event(8314);
            var snapshot =
                    (ObjectNode)
                            ApiPlatformTest.JSON.readTree(
                                    (String) row(f, old).get("snapshot_json"));
            snapshot.put("head_sha", "d".repeat(40));
            snapshot.set("reviews", ApiPlatformTest.JSON.createArrayNode());
            when(f.collector.collect(GenericAdmissionTest.REPO)).thenReturn(List.of(snapshot));
            String latest =
                    (String) f.reviews.admit(f.caller, snapshot, null, null).get("event_id");
            assertNotEquals(old, latest);
            var before = row(f, old);
            String done = f.event(8539);
            f.base.db.update(
                    "UPDATE agent_review_event SET state='DONE',result_json=? WHERE event_id=?",
                    "{\"verdict\":\"PASS\"}",
                    done);
            when(f.evidence.prepare(any(), anyString(), any()))
                    .thenThrow(new ApiProblem(409, sourceCode));
            when(pipeline.publisher.publish(eq(f.caller), eq(done), any()))
                    .thenReturn(Map.of("event_id", done, "state", "PUBLICATION_REACHED"));
            assertEquals("SUPERSEDED", f.business.advance(f.caller, old).get("state"));
            var retired = row(f, old);
            assertEquals("NEWER_EVIDENCE", retired.get("diagnostic"));
            for (String key : before.keySet())
                if (!Set.of("state", "diagnostic", "updated_at")
                        .contains(key.toLowerCase(Locale.ROOT)))
                    assertEquals(before.get(key), retired.get(key), key);
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_review_audit WHERE entity_id=? AND"
                                    + " action='SUPERSEDE_UNSTARTED'",
                            Integer.class,
                            old));
            for (int scan = 0; scan < 3; scan++)
                assertEquals("COMPLETED", pipeline.tick(f).get("state"));
            assertEquals(
                    retired,
                    row(f, old),
                    "retired immutable snapshot/history must remain untouched after main"
                            + " supersession");
            assertEquals("PREPARATION_HELD", row(f, latest).get("state"));
            assertEquals(
                    sourceCode,
                    f.base.db.queryForObject(
                            "SELECT error_code FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            String.class,
                            latest));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT attempts FROM agent_review_preparation_failure WHERE"
                                    + " event_id=?",
                            Integer.class,
                            latest));
            assertEquals(3, f.count("agent_review_event"));
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_work_attempt"));
            assertEquals(1, f.count("agent_review_preparation_failure"));
            verify(f.evidence, never()).prepare(any(), eq(old), any());
            verify(f.evidence, times(1)).prepare(any(), eq(latest), any());
            verify(pipeline.publisher, times(3)).publish(eq(f.caller), eq(done), any());
            verify(pipeline.followups, times(3))
                    .maintain(eq(f.caller), eq(GenericAdmissionTest.REPO), any());
            verify(pipeline.retention, times(3))
                    .maintain(eq(f.caller), eq(GenericAdmissionTest.REPO), any());
            verify(pipeline.schedules)
                    .updateRun(
                            any(),
                            anyString(),
                            anyString(),
                            eq(false),
                            eq(true),
                            eq("COMPLETED_WITH_PREPARATION_ERRORS"));
        }
    }

    static Stream<RuntimeException> realFailures() {
        return Stream.of(
                new DataAccessResourceFailureException("private database fault"),
                new TransactionSystemException("transaction failed"),
                new CancellationException("cancelled"),
                new SecurityException("security policy"),
                new IllegalStateException("resource read unavailable", new SecurityException()),
                new IllegalStateException(
                        "resource read unavailable", new ApiProblem(409, "REVIEW_LEASE_LOST")),
                new IllegalStateException("resource read unavailable", new NullPointerException()),
                new ApiProblem(403, "REVIEW_SOURCE_SCOPE_DENIED"),
                new ApiProblem(409, "REVIEW_LEASE_LOST"),
                new IllegalStateException("unexpected implementation failure"),
                new IllegalStateException(
                        "resource read unavailable",
                        new DataAccessResourceFailureException("wrapped database")),
                new IllegalStateException("resource read unavailable", new CancellationException()),
                new IllegalStateException("resource read unavailable", new InterruptedException()));
    }

    @Test
    void fourOldPublishedReviewsCannotPermanentlyStarveNewDoneResults() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            var pipeline = new Pipeline(f);
            when(f.collector.collect(GenericAdmissionTest.REPO)).thenReturn(List.of());
            var events = new ArrayList<String>();
            for (int i = 0; i < 6; i++) {
                String id = f.event(10001 + i);
                events.add(id);
                f.base.db.update(
                        "UPDATE agent_review_event SET state='DONE',result_json='{}',updated_at=?"
                                + " WHERE event_id=?",
                        1000 + i,
                        id);
                if (i < 4)
                    f.base.db.update(
                            "INSERT INTO agent_review_delivery"
                                + "(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                                + " VALUES(?,?,?,?,?,?,'COMMENT','offline"
                                + " receipt',1,'PUBLISHED',?)",
                            UUID.randomUUID().toString(),
                            ReviewStore.scope(f.caller),
                            GenericAdmissionTest.REPO,
                            10001 + i,
                            id,
                            row(f, id).get("head_sha"),
                            1000 + i);
            }
            var originalEvents =
                    f.base.db.queryForList("SELECT * FROM agent_review_event ORDER BY event_id");
            var originalReceipts =
                    f.base.db.queryForList(
                            "SELECT * FROM agent_review_delivery ORDER BY delivery_id");
            var visited = new LinkedHashSet<String>();
            when(pipeline.publisher.publish(eq(f.caller), anyString(), any()))
                    .thenAnswer(
                            invocation -> {
                                String id = invocation.getArgument(1);
                                visited.add(id);
                                return Map.of("event_id", id, "state", "PUBLICATION_CHECKED");
                            });
            assertEquals("COMPLETED", pipeline.tick(f).get("state"));
            assertEquals(new HashSet<>(events.subList(0, 4)), visited);
            assertEquals("COMPLETED", pipeline.tick(f).get("state"));
            assertEquals(
                    new HashSet<>(events),
                    visited,
                    "new results must reach the existing publisher");
            verify(pipeline.publisher, times(8)).publish(eq(f.caller), anyString(), any());
            assertEquals(
                    8,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_review_audit WHERE"
                                    + " action='PUBLICATION_CHECK'",
                            Integer.class));
            assertEquals(
                    originalEvents,
                    f.base.db.queryForList("SELECT * FROM agent_review_event ORDER BY event_id"));
            assertEquals(
                    originalReceipts,
                    f.base.db.queryForList(
                            "SELECT * FROM agent_review_delivery ORDER BY delivery_id"));
            assertEquals(0, f.count("agent_api_task"));
        }
    }

    @ParameterizedTest
    @MethodSource("realFailures")
    void databaseSecurityCancellationLeaseAndUnexpectedFailuresStillFailTick(RuntimeException error)
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            var pipeline = new Pipeline(f);
            f.event(8314);
            when(f.evidence.prepare(any(), anyString(), any())).thenThrow(error);
            assertSame(error, assertThrows(RuntimeException.class, () -> pipeline.tick(f)));
            assertEquals(0, f.count("agent_review_preparation_failure"));
            assertEquals(0, f.count("agent_api_task"));
            verifyNoInteractions(pipeline.publisher, pipeline.followups, pipeline.retention);
            verify(pipeline.schedules)
                    .updateRun(
                            any(),
                            anyString(),
                            anyString(),
                            eq(false),
                            eq(false),
                            eq("REVIEW_TICK_FAILED"));
        }
    }

    @Test
    void frozenTasklessExecutionIsContainedWithoutChangingOriginalHistoryOrRetrying()
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(8453), task = f.dispatchReview(event);
            var history =
                    f.base.db.queryForList(
                            "SELECT * FROM agent_review_execution WHERE event_id=?", event);
            var original =
                    f.base.db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", task);
            f.base.db.update(
                    "UPDATE agent_review_event SET state='PENDING',task_id=NULL WHERE event_id=?",
                    event);
            when(f.evidence.prepare(any(), eq(event), any()))
                    .thenThrow(new ApiProblem(409, "REVIEW_SOURCE_CONFIG_UNSAFE"));
            for (int i = 0; i < 3; i++)
                assertEquals(
                        "PREPARATION_BLOCKED", f.business.advance(f.caller, event).get("state"));
            assertEquals(
                    history,
                    f.base.db.queryForList(
                            "SELECT * FROM agent_review_execution WHERE event_id=?", event));
            assertEquals(
                    original,
                    f.base.db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", task));
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_review_preparation_failure"));
            assertEquals(0, f.count("agent_review_recovery"));
        }
    }

    @Test
    void supersededUnknownAcceptanceStillRequiresReconciliation() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(8409);
            var snapshot =
                    (ObjectNode)
                            ApiPlatformTest.JSON.readTree(
                                    (String) row(f, old).get("snapshot_json"));
            snapshot.put("head_sha", "d".repeat(40));
            f.reviews.admit(f.caller, snapshot, null, null);
            f.base.db.update("UPDATE agent_review_event SET state='UNKNOWN' WHERE event_id=?", old);
            var before = row(f, old);
            assertEquals(
                    "REVIEW_UNKNOWN_ACCEPTANCE_REQUIRES_RECONCILIATION",
                    assertThrows(ApiProblem.class, () -> f.business.advance(f.caller, old)).code);
            var after = row(f, old);
            for (String key : List.of("snapshot_json", "state", "task_id", "diagnostic"))
                assertEquals(before.get(key), after.get(key));
            assertEquals(0, f.count("agent_api_task"));
            verifyNoInteractions(f.evidence);
        }
    }

    @ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"UNKNOWN", "SUBMITTING", "PUBLISHED"})
    void realPublisherPreservesUncertainOrHeldIntentWithoutAnyOutboundReplay(String state)
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(630), delivery = UUID.randomUUID().toString();
            f.base.db.update(
                    "UPDATE agent_review_event SET state='DONE',result_json='{}' WHERE event_id=?",
                    event);
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                        + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    delivery,
                    ReviewStore.scope(f.caller),
                    GenericAdmissionTest.REPO,
                    630,
                    event,
                    "d".repeat(40),
                    "COMMENT",
                    "offline fixture",
                    7,
                    state,
                    f.base.store.now());
            if (state.equals("PUBLISHED"))
                f.base.db.update(
                        "INSERT INTO agent_review_delivery_hold VALUES(?,?,?,?,?,?,?)",
                        delivery,
                        ReviewStore.scope(f.caller),
                        "a".repeat(64),
                        "b".repeat(64),
                        "c".repeat(64),
                        "fixture preserved hold",
                        f.base.store.now());
            var original =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_delivery WHERE delivery_id=?", delivery);
            var github = mock(ReviewGitHub.class);
            var tools = mock(TaskDeliveryTools.class);
            var followups = mock(ReviewFollowups.class);
            var publisher =
                    new ReviewPublisher(
                            f.reviews, github, f.collector, tools, followups, f.evidence, f.tasks);
            for (int attempt = 0; attempt < 3; attempt++)
                assertEquals(
                        "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                        assertThrows(ApiProblem.class, () -> publisher.publish(f.caller, event))
                                .code);
            assertEquals(
                    original,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_delivery WHERE delivery_id=?", delivery));
            assertEquals(1, f.count("agent_review_delivery"));
            assertEquals(0, f.count("agent_api_task"));
            verifyNoInteractions(github, tools, followups, f.collector, f.evidence);
        }
    }

    @Test
    void temporaryEvidenceFaultUsesExistingBoundedDelaysAndPermanentHold() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(8493);
            when(f.evidence.prepare(any(), eq(event), any()))
                    .thenThrow(new ApiProblem(503, "REVIEW_SOURCE_CACHE_BUSY"));
            for (int attempt = 1; attempt <= 4; attempt++) {
                f.business.advance(f.caller, event);
                var failure =
                        f.base.db.queryForMap(
                                "SELECT * FROM agent_review_preparation_failure WHERE event_id=?",
                                event);
                assertEquals(attempt, ((Number) failure.get("attempts")).intValue());
                assertEquals(attempt < 4 ? "RETRY" : "HELD", failure.get("status"));
                f.business.advance(f.caller, event);
                assertEquals(
                        attempt,
                        f.base.db.queryForObject(
                                "SELECT attempts FROM agent_review_preparation_failure WHERE"
                                        + " event_id=?",
                                Integer.class,
                                event));
                if (attempt < 4)
                    f.base.db.update(
                            "UPDATE agent_review_preparation_failure SET due_at=0 WHERE event_id=?",
                            event);
            }
            assertEquals("PREPARATION_HELD", row(f, event).get("state"));
            assertEquals(0, f.count("agent_api_task"));
        }
    }

    @Test
    void lostSchedulerLeaseAndThreadInterruptionNeverBecomePreparationHolds() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(1);
            AtomicInteger calls = new AtomicInteger();
            var lost = new ApiProblem(409, "APPLICATION_SCHEDULE_LEASE_LOST");
            assertSame(
                    lost,
                    assertThrows(
                            ApiProblem.class,
                            () ->
                                    f.business.advance(
                                            f.caller,
                                            event,
                                            () -> {
                                                if (calls.incrementAndGet() == 2) throw lost;
                                            })));
            when(f.evidence.prepare(any(), anyString(), any()))
                    .thenAnswer(
                            invocation -> {
                                Thread.currentThread().interrupt();
                                throw new ApiProblem(409, "REVIEW_SOURCE_PATH_UNSAFE");
                            });
            try {
                assertThrows(ApiProblem.class, () -> f.business.advance(f.caller, event));
            } finally {
                Thread.interrupted();
            }
            assertEquals(0, f.count("agent_review_preparation_failure"));
        }
    }
}
