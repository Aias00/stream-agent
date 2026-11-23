package org.streamagent.domain.review;

import org.streamagent.domain.access.ApiAccess;

import java.util.*;

/** Retires obsolete automatic PR snapshots without dispatching or altering accepted work. */
public final class ReviewSupersession {
    private static final String UNSTARTED =
            "e.kind='PR' AND e.import_id IS NULL AND e.source IN ('GITHUB','WAKEUP') AND e.state IN"
                + " ('PENDING','PREPARATION_HELD') AND e.task_id IS NULL AND e.work_id IS NULL AND"
                + " e.input_id IS NULL AND e.attempt_id IS NULL AND NOT EXISTS (SELECT 1 FROM"
                + " agent_review_execution x WHERE x.event_id=e.event_id) AND NOT EXISTS (SELECT 1"
                + " FROM agent_review_delivery d WHERE d.repository=e.repository AND"
                + " d.item_number=e.item_number AND (d.state IN ('SUBMITTING','UNKNOWN') OR"
                + " d.delivery_id IN (SELECT delivery_id FROM agent_review_delivery_hold)))";
    private static final String ELIGIBLE =
            UNSTARTED + " AND e.lease_hash IS NULL AND e.lease_until<=?";
    private static final String SUCCESSOR =
            "SELECT n.event_id,n.head_sha FROM agent_review_event n WHERE n.scope_key=? AND"
                + " n.repository=? AND n.item_number=? AND n.kind='PR' AND n.import_id IS NULL AND"
                + " n.source IN ('GITHUB','WAKEUP') AND n.created_at>? ORDER BY n.created_at"
                + " DESC,n.event_id DESC LIMIT 1 FOR UPDATE";
    private final ReviewStore store;

    public ReviewSupersession(ReviewStore store) {
        this.store = store;
    }

    public boolean retire(ApiAccess.Principal p, String id) {
        return retire(p, id, null);
    }

    boolean retire(ApiAccess.Principal p, String id, String expectedSuccessor) {
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    var event = store.owned(p, id);
                    String repo = (String) event.get("repository");
                    store.requireJava(p, repo);
                    event =
                            store.rows(
                                            "SELECT * FROM agent_review_event WHERE scope_key=? AND"
                                                    + " event_id=? FOR UPDATE",
                                            ReviewStore.scope(p),
                                            id)
                                    .getFirst();
                    if ("SUPERSEDED".equals(event.get("state"))
                            && "NEWER_EVIDENCE".equals(event.get("diagnostic")))
                        return expectedSuccessor == null;
                    var eligible =
                            store.rows(
                                    "SELECT e.event_id FROM agent_review_event e WHERE"
                                        + " e.scope_key=? AND e.repository=? AND e.event_id=? AND "
                                            + ELIGIBLE,
                                    ReviewStore.scope(p),
                                    repo,
                                    id,
                                    store.now());
                    if (eligible.isEmpty()) return false;
                    return retireLatest(p, event, expectedSuccessor);
                });
    }

    // Called inside advance's transaction: recheck after the event lease has been acquired,
    // so a new HEAD admitted between the initial check and claim cannot dispatch stale work.
    boolean retireClaimed(ApiAccess.Principal p, ReviewStore.Claim claim) {
        var event = store.leased(p, claim);
        var eligible =
                store.rows(
                        "SELECT e.event_id FROM agent_review_event e WHERE e.scope_key=? AND"
                                + " e.event_id=? AND "
                                + UNSTARTED,
                        ReviewStore.scope(p),
                        claim.eventId());
        return !eligible.isEmpty() && retireLatest(p, event, null);
    }

    private boolean retireLatest(
            ApiAccess.Principal p, Map<String, Object> event, String expectedSuccessor) {
        var newer =
                store.rows(
                        SUCCESSOR,
                        ReviewStore.scope(p),
                        event.get("repository"),
                        event.get("item_number"),
                        event.get("created_at"));
        if (newer.isEmpty()
                || expectedSuccessor != null
                        && !expectedSuccessor.equals(newer.getFirst().get("event_id"))
                || Objects.equals(event.get("head_sha"), newer.getFirst().get("head_sha")))
            return false;
        String id = (String) event.get("event_id");
        store.db.update(
                "UPDATE agent_review_event SET"
                        + " state='SUPERSEDED',diagnostic='NEWER_EVIDENCE',updated_at=? WHERE"
                        + " scope_key=? AND event_id=?",
                store.now(),
                ReviewStore.scope(p),
                id);
        store.audit(
                p,
                "SUPERSEDE_UNSTARTED",
                id,
                Map.of("successor", newer.getFirst().get("event_id")));
        return true;
    }

    public List<Map<String, Object>> maintain(ApiAccess.Principal p, String repo, Runnable lease) {
        String canonical = ReviewStore.repository(repo);
        var candidates =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            store.requireJava(p, canonical);
                            return store.rows(
                                    "SELECT e.event_id FROM agent_review_event e WHERE"
                                            + " e.scope_key=? AND e.repository=? AND "
                                            + ELIGIBLE
                                            + " AND e.head_sha<>(SELECT n.head_sha FROM"
                                            + " agent_review_event n WHERE n.scope_key=e.scope_key"
                                            + " AND n.repository=e.repository AND"
                                            + " n.item_number=e.item_number AND n.kind='PR' AND"
                                            + " n.import_id IS NULL AND n.source IN"
                                            + " ('GITHUB','WAKEUP') AND n.created_at>e.created_at"
                                            + " ORDER BY n.created_at DESC,n.event_id DESC LIMIT 1)"
                                            + " ORDER BY e.created_at,e.event_id LIMIT 32",
                                    ReviewStore.scope(p),
                                    canonical,
                                    store.now());
                        });
        var outcomes = new ArrayList<Map<String, Object>>();
        for (var row : candidates) {
            lease.run();
            String id = (String) row.get("event_id");
            if (retire(p, id)) outcomes.add(Map.of("event_id", id, "state", "SUPERSEDED"));
        }
        return outcomes;
    }
}
