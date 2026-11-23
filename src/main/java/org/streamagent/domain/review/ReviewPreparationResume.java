package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Configured-work-key recovery of an unstarted, immutable native PR preparation. */
final class ReviewPreparationResume {
    private static final String ACTION = "NATIVE_PREPARATION_RESUME";
    private static final Set<String> NATIVE_SOURCES = Set.of("GITHUB", "WAKEUP");
    private final ReviewStore store;
    private final ReviewCollector collector;
    private final ReviewBusiness business;
    private final ReviewPreparationFailures preparation;

    ReviewPreparationResume(ReviewStore store, ReviewCollector collector, ReviewBusiness business) {
        this.store = store;
        this.collector = collector;
        this.business = business;
        this.preparation = new ReviewPreparationFailures(store);
    }

    private record Hold(Map<String, Object> event, Map<String, Object> failure, long epoch) {}

    private record Check(Map<String, Object> receipt, Hold hold) {}

    private record Accepted(Map<String, Object> receipt, Map<String, Object> pending, long epoch) {}

    Map<String, Object> resume(
            ApiAccess.Principal p,
            String id,
            String key,
            String reason,
            String expectedHead,
            Runnable verifyConfiguredKey) {
        ReviewControls.validate(key, reason);
        ReviewStore.sha(expectedHead);
        String command = ApiAccess.hash("review-control:" + ACTION + ":" + key);
        String fingerprint =
                ApiAccess.hash(store.encode(List.of(id, ACTION, reason, expectedHead)));
        var initial =
                store.authorized(p, "reviews:write", () -> check(p, id, command, fingerprint));
        if (initial.receipt() != null) return result(p, initial.receipt());

        var original = initial.hold().event();
        var repo = (String) original.get("repository");
        long number = ((Number) original.get("item_number")).longValue();
        boolean changed = !expectedHead.equals(original.get("head_sha"));
        collector.requireOpenHead(repo, number, expectedHead);
        // Only changed HEADs need a new snapshot. All source reads finish before the command lock.
        JsonNode fresh = changed ? collect(repo, number, expectedHead) : null;

        var accepted =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            verifyConfiguredKey.run();
                            var current = check(p, id, command, fingerprint);
                            if (current.receipt() != null)
                                return new Accepted(current.receipt(), null, 0);
                            requireEpoch(initial.hold().epoch(), current.hold().epoch());
                            if (!initial.hold().equals(current.hold()))
                                throw new ApiProblem(409, "REVIEW_PREPARATION_CHANGED");
                            String target = id;
                            if (changed) {
                                target =
                                        (String)
                                                store.admitPreparationSuccessor(p, fresh, original)
                                                        .get("event_id");
                                if (!new ReviewSupersession(store).retire(p, id, target))
                                    throw new ApiProblem(409, "REVIEW_PREPARATION_CHANGED");
                            } else {
                                // Same hold release used by the ordinary RESUME control, with its
                                // own journal key.
                                preparation.resume(p, original);
                            }
                            var receipt =
                                    Map.<String, Object>of(
                                            "original_event_id",
                                            id,
                                            "target_event_id",
                                            target,
                                            "expected_head",
                                            expectedHead,
                                            "mode",
                                            changed ? "CHANGED_HEAD" : "SAME_HEAD",
                                            "state",
                                            "PENDING");
                            ReviewControls.record(
                                    store, p, id, ACTION, reason, command, fingerprint, receipt);
                            return new Accepted(
                                    receipt, store.owned(p, target), current.hold().epoch());
                        });

        // At this point a receipt survives any subsequent preparation or response failure.
        if (accepted.pending() != null) {
            var claim =
                    store.authorized(
                            p,
                            "reviews:write",
                            () -> {
                                verifyConfiguredKey.run();
                                requireEpoch(accepted.epoch(), store.requireJava(p, repo));
                                String target = (String) accepted.receipt().get("target_event_id");
                                var event = locked(p, target);
                                if (!accepted.pending().equals(event) || !store.latest(p, event))
                                    return null;
                                requireUnstarted(event);
                                requireNoUncertainEffects(p, repo, number);
                                return store.claim(p, target, 90000);
                            });
            if (claim != null) business.advanceClaimed(p, claim, () -> {});
        }
        return result(p, accepted.receipt());
    }

    private Map<String, Object> result(ApiAccess.Principal p, Map<String, Object> receipt) {
        return Map.of(
                "resume", receipt, "event", store.view(p, (String) receipt.get("target_event_id")));
    }

    private Check check(ApiAccess.Principal p, String id, String command, String fingerprint) {
        var owned = store.owned(p, id);
        String repo = (String) owned.get("repository");
        long epoch = store.requireJava(p, repo);
        var event = locked(p, id);
        var snapshot = store.parse((String) event.get("snapshot_json"));
        var frozen = snapshot.path("review_configuration");
        store.access.requireGrant(
                store.access.lockedClient(p.clientId()),
                frozen.path("capability_id").asText(),
                frozen.path("capability_version").asText());
        var prior = ReviewControls.replay(store, p, command, fingerprint);
        if (prior != null) return new Check(prior, null);

        if (event.get("import_id") != null)
            throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
        if (!"PR".equals(event.get("kind"))
                || !NATIVE_SOURCES.contains(event.get("source"))
                || !"PREPARATION_HELD".equals(event.get("state")))
            throw new ApiProblem(409, "REVIEW_PREPARATION_RESUME_UNSAFE");
        requireUnstarted(event);
        store.requireUnpaused(p, id);
        long number = ((Number) event.get("item_number")).longValue();
        requireNoUncertainEffects(p, repo, number);
        if (!store.latest(p, event)) throw new ApiProblem(409, "REVIEW_SUPERSEDED");
        if (!repo.equals(snapshot.path("repository").asText())
                || number < 1
                || number > Integer.MAX_VALUE
                || number != snapshot.path("number").asLong()
                || !"PR".equals(snapshot.path("kind").asText())
                || !"open".equals(snapshot.path("state").asText())
                || snapshot.path("merged").asBoolean()
                || !event.get("head_sha").equals(snapshot.path("head_sha").asText())
                || !event.get("base_sha").equals(snapshot.path("base_sha").asText()))
            throw new ApiProblem(409, "REVIEW_PREPARATION_CHANGED");
        ReviewStore.sha(snapshot.path("head_sha").asText());
        ReviewStore.sha(snapshot.path("base_sha").asText());
        return new Check(null, new Hold(event, preparation.requireHeld(p, event), epoch));
    }

    private Map<String, Object> locked(ApiAccess.Principal p, String id) {
        return store.rows(
                        "SELECT * FROM agent_review_event WHERE scope_key=? AND event_id=? FOR"
                                + " UPDATE",
                        ReviewStore.scope(p),
                        id)
                .getFirst();
    }

    private void requireNoUncertainEffects(ApiAccess.Principal p, String repo, long number) {
        store.noUncertain(repo, number);
        if (!store.rows(
                        "SELECT e.event_id FROM agent_review_event e WHERE e.scope_key=? AND"
                            + " e.repository=? AND e.item_number=? AND e.kind='PR' AND"
                            + " (e.state='UNKNOWN' OR EXISTS (SELECT 1 FROM agent_review_execution"
                            + " x JOIN agent_api_task t ON t.task_id=x.task_id WHERE"
                            + " x.event_id=e.event_id AND (EXISTS (SELECT 1 FROM agent_tool_call c"
                            + " WHERE c.run_id=t.run_id AND (c.status='UNKNOWN' OR c.is_write=1 AND"
                            + " c.status IN ('STARTED','SUBMITTING'))) OR EXISTS (SELECT 1 FROM"
                            + " agent_run_recovery_decision d WHERE d.run_id=t.run_id AND"
                            + " (d.action='RECONCILE' OR d.category='UNKNOWN_EXTERNAL_EFFECT')))))"
                            + " LIMIT 1",
                        ReviewStore.scope(p),
                        repo,
                        number)
                .isEmpty()) throw new ApiProblem(409, "REVIEW_DELIVERY_RECONCILIATION_REQUIRED");
    }

    private void requireUnstarted(Map<String, Object> event) {
        Object id = event.get("event_id");
        if (event.get("task_id") != null
                || event.get("work_id") != null
                || event.get("input_id") != null
                || event.get("attempt_id") != null
                || event.get("attention_id") != null
                || event.get("result_json") != null
                || event.get("lease_hash") != null
                || ((Number) event.get("lease_until")).longValue() > store.now()
                || !store.rows("SELECT event_id FROM agent_review_execution WHERE event_id=?", id)
                        .isEmpty()
                || !store.rows("SELECT event_id FROM agent_review_recovery WHERE event_id=?", id)
                        .isEmpty()) throw new ApiProblem(409, "REVIEW_PREPARATION_RESUME_UNSAFE");
    }

    private JsonNode collect(String repo, long number, String head) {
        var fresh = collector.snapshot(repo, number, "PR");
        if (!"open".equals(fresh.path("state").asText()) || fresh.path("merged").asBoolean())
            throw new ApiProblem(409, "REVIEW_SOURCE_CLOSED");
        if (fresh.path("draft").asBoolean()) throw new ApiProblem(409, "REVIEW_SOURCE_DRAFT");
        if (!head.equals(fresh.path("head_sha").asText())
                || !fresh.path("base_sha")
                        .asText()
                        .equals(collector.requireOpenHead(repo, number, head)))
            throw new ApiProblem(409, "REVIEW_HEAD_CHANGED_DURING_COLLECTION");
        return fresh;
    }

    private static void requireEpoch(long expected, long current) {
        if (expected != current) throw new ApiProblem(409, "REVIEW_CONSUMER_CHANGED");
    }
}
