package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.access.ContextResources;
import org.streamagent.domain.review.*;

import java.util.*;

class ReviewSupersessionTest {
    private String newer(GenericAdmissionTest.Fixture f, String old, String head) throws Exception {
        var snapshot =
                (ObjectNode)
                        ApiPlatformTest.JSON.readTree(
                                f.base.db.queryForObject(
                                        "SELECT snapshot_json FROM agent_review_event WHERE"
                                                + " event_id=?",
                                        String.class,
                                        old));
        snapshot.put("head_sha", head);
        return (String) f.reviews.admit(f.caller, snapshot, null, null).get("event_id");
    }

    private String state(GenericAdmissionTest.Fixture f, String id) {
        return f.base.db.queryForObject(
                "SELECT state FROM agent_review_event WHERE event_id=?", String.class, id);
    }

    private List<Map<String, Object>> sweep(GenericAdmissionTest.Fixture f) {
        return new ReviewSupersession(f.reviews)
                .maintain(f.caller, GenericAdmissionTest.REPO, () -> {});
    }

    @Test
    void advanceRetiresOldHeadWithoutPreparingOrDispatchingAndIsIdempotent() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(8409), current = newer(f, old, "d".repeat(40));
            f.base.db.update(
                    "UPDATE agent_review_event SET state='DONE',result_json=? WHERE event_id=?",
                    "{\"review_verdict\":\"PASS\"}",
                    current);
            var before =
                    f.base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", old);
            var latest =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_event WHERE event_id=?", current);
            assertEquals("SUPERSEDED", f.business.advance(f.caller, old).get("state"));
            assertEquals("SUPERSEDED", f.business.advance(f.caller, old).get("state"));
            var after =
                    f.base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", old);
            for (String key : before.keySet()) {
                if (!Set.of("state", "diagnostic", "updated_at")
                        .contains(key.toLowerCase(Locale.ROOT)))
                    assertEquals(before.get(key), after.get(key), key);
            }
            assertEquals("NEWER_EVIDENCE", after.get("diagnostic"));
            assertEquals(
                    latest,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_event WHERE event_id=?", current));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_review_audit WHERE"
                                    + " action='SUPERSEDE_UNSTARTED'",
                            Integer.class));
            assertEquals(0, f.count("agent_api_task"));
            verifyNoInteractions(f.evidence, f.collector);
        }
    }

    @Test
    void newHeadAdmittedAfterClaimIsRecheckedBeforePreparation() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(1);
            int[] calls = {0};
            var result =
                    f.business.advance(
                            f.caller,
                            old,
                            () -> {
                                if (++calls[0] == 3) {
                                    try {
                                        newer(f, old, "d".repeat(40));
                                    } catch (Exception ex) {
                                        throw new RuntimeException(ex);
                                    }
                                }
                            });
            assertEquals("SUPERSEDED", result.get("state"));
            assertEquals(0, f.count("agent_api_task"));
            verifyNoInteractions(f.evidence, f.collector);
            assertNull(
                    f.base.db.queryForObject(
                            "SELECT lease_hash FROM agent_review_event WHERE event_id=?",
                            String.class,
                            old));
        }
    }

    @Test
    void scheduledLifecycleRepairsPreparationHeldRowsEvenWhenImportedHistoryBlocksRefresh()
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String imported = f.event(8409);
            f.base.db.update(
                    "UPDATE agent_review_event SET import_id='legacy' WHERE event_id=?", imported);
            String old = newer(f, imported, "c".repeat(40));
            newer(f, old, "d".repeat(40));
            f.base.db.update(
                    "UPDATE agent_review_event SET state='PREPARATION_HELD' WHERE event_id=?", old);
            f.base.db.update(
                    "INSERT INTO agent_review_preparation_failure"
                        + " VALUES(?,?,'HELD',4,0,'REVIEW_PINNED_RESOURCE_REQUIRED','fixture',?,'lease',?)",
                    old,
                    ReviewStore.scope(f.caller),
                    "a".repeat(64),
                    f.base.store.now());
            var failure =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_preparation_failure WHERE event_id=?", old);
            var github = mock(ReviewGitHub.class);
            when(github.get(anyString()))
                    .thenReturn(
                            ApiPlatformTest.JSON.readTree(
                                    "{\"number\":8409,\"state\":\"open\",\"merged\":false}"));
            var lifecycle =
                    new ReviewLifecycle(
                            f.reviews, f.work, github, mock(ContextResources.class), f.tasks);
            lifecycle.maintain(f.caller, GenericAdmissionTest.REPO, () -> {});
            assertEquals("SUPERSEDED", state(f, old));
            assertEquals("PENDING", state(f, imported));
            assertEquals(
                    failure,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_preparation_failure WHERE event_id=?",
                            old));
            assertTrue(sweep(f).isEmpty());
            assertEquals(0, f.count("agent_api_task"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"RUNNING", "UNKNOWN", "RECOVERING", "DISPATCHING", "DONE", "FAILED"})
    void doesNotRewriteExecutionOrTerminalStates(String state) throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(1);
            newer(f, old, "d".repeat(40));
            f.base.db.update("UPDATE agent_review_event SET state=? WHERE event_id=?", state, old);
            assertTrue(sweep(f).isEmpty());
            assertEquals(state, state(f, old));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"OPERATOR", "HUMAN", "SUPPLEMENT"})
    void preservesExplicitRequests(String source) throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(1);
            newer(f, old, "d".repeat(40));
            f.base.db.update(
                    "UPDATE agent_review_event SET source=? WHERE event_id=?", source, old);
            assertTrue(sweep(f).isEmpty());
            assertEquals("PENDING", state(f, old));
        }
    }

    @Test
    void preservesLeasedAndAcceptedEvents() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String leased = f.event(1);
            newer(f, leased, "d".repeat(40));
            f.base.db.update(
                    "UPDATE agent_review_event SET lease_hash=?,lease_until=? WHERE event_id=?",
                    "a".repeat(64),
                    f.base.store.now() + 60000,
                    leased);
            String accepted = f.event(2);
            f.dispatchReview(accepted);
            newer(f, accepted, "d".repeat(40));
            var before =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_event WHERE event_id=?", accepted);
            assertTrue(sweep(f).isEmpty());
            assertEquals("PENDING", state(f, leased));
            assertEquals(
                    before,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_event WHERE event_id=?", accepted));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"scope", "repository", "import", "manual", "issue"})
    void otherIdentityOrImportedEvidenceCannotSupersede(String boundary) throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(1), next = newer(f, old, "d".repeat(40));
            String change =
                    switch (boundary) {
                        case "scope" -> "scope_key='other'";
                        case "repository" -> "repository='other/repo'";
                        case "import" -> "import_id='legacy'";
                        case "manual" -> "source='OPERATOR'";
                        default -> "kind='ISSUE'";
                    };
            f.base.db.update("UPDATE agent_review_event SET " + change + " WHERE event_id=?", next);
            assertTrue(sweep(f).isEmpty());
            assertEquals("PENDING", state(f, old));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"SUBMITTING", "UNKNOWN", "HOLD"})
    void uncertainPublicationOrHoldBlocksRetirement(String status) throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(1);
            newer(f, old, "d".repeat(40));
            String delivery = UUID.randomUUID().toString();
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,updated_at)"
                        + " VALUES(?,?,?,?,?,?,'COMMENT','fixture',1,?,?)",
                    delivery,
                    ReviewStore.scope(f.caller),
                    GenericAdmissionTest.REPO,
                    1,
                    old,
                    "b".repeat(40),
                    status.equals("HOLD") ? "PUBLISHED" : status,
                    f.base.store.now());
            if (status.equals("HOLD"))
                f.base.db.update(
                        "INSERT INTO agent_review_delivery_hold VALUES(?,?,?,?,?,?,?)",
                        delivery,
                        ReviewStore.scope(f.caller),
                        "a".repeat(64),
                        "b".repeat(64),
                        "c".repeat(64),
                        "fixture",
                        f.base.store.now());
            var before =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_delivery WHERE delivery_id=?", delivery);
            assertTrue(sweep(f).isEmpty());
            assertEquals("PENDING", state(f, old));
            assertEquals(
                    before,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_review_delivery WHERE delivery_id=?", delivery));
        }
    }

    @Test
    void returningToAnOlderHeadDoesNotRetireThatHead() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String old = f.event(1), middle = newer(f, old, "d".repeat(40));
            f.base.db.update(
                    "UPDATE agent_review_event SET head_sha=? WHERE event_id=?",
                    "b".repeat(40),
                    middle);
            assertTrue(sweep(f).isEmpty());
            assertEquals("PENDING", state(f, old));
        }
    }

    @Test
    void maintenanceIsBoundedAndContinuesOnTheNextSweep() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            for (int i = 1; i <= 33; i++) {
                String old = f.event(i);
                newer(f, old, "d".repeat(40));
            }
            assertEquals(32, sweep(f).size());
            assertEquals(1, sweep(f).size());
            assertTrue(sweep(f).isEmpty());
            assertEquals(0, f.count("agent_api_task"));
        }
    }
}
