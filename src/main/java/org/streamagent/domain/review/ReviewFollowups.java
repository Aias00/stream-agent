package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** CI refresh is business evidence maintenance. Existing WorkWakeups alone own timer firing. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewFollowups {
    private final ReviewStore store;
    private final WorkItems work;
    private final WorkWakeups wakeups;
    private final ReviewCollector collector;
    private final long delay;
    private final ReviewProblems problems;

    public ReviewFollowups(
            ReviewStore store,
            WorkItems work,
            WorkWakeups wakeups,
            ReviewCollector collector,
            @Value("${agent.review.ci-followup-delay-seconds:3600}") long delay,
            ReviewProblems problems) {
        if (delay < 60 || delay > 86400)
            throw new IllegalArgumentException("invalid CI followup delay");
        this.store = store;
        this.work = work;
        this.wakeups = wakeups;
        this.collector = collector;
        this.delay = delay * 1000;
        this.problems = problems;
    }

    private String code(JsonNode snapshot) {
        ObjectNode code = (ObjectNode) snapshot.deepCopy();
        code.remove(List.of("ci", "updated_at", "review_configuration", "coverage"));
        return ApiAccess.hash(store.encode(code));
    }

    private Map<String, Object> latest(ApiAccess.Principal p, String repo, long number) {
        var events =
                store.rows(
                        "SELECT * FROM agent_review_event WHERE scope_key=? AND repository=? AND"
                                + " item_number=? ORDER BY created_at DESC,event_id DESC LIMIT 1",
                        ReviewStore.scope(p),
                        repo,
                        number);
        return events.isEmpty() ? Map.of() : events.getFirst();
    }

    /** Capture only a current completed review on exactly unchanged non-CI evidence and policy. */
    public boolean observe(ApiAccess.Principal p, JsonNode snapshot) {
        return observe(p, snapshot, null);
    }

    private boolean observe(ApiAccess.Principal p, JsonNode snapshot, String expected) {
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    String repo = ReviewStore.repository(snapshot.path("repository").asText());
                    store.requireJava(p, repo);
                    var e = latest(p, repo, snapshot.path("number").asLong());
                    if (e.isEmpty()
                            || expected != null && !expected.equals(e.get("event_id"))
                            || e.get("import_id") != null
                            || !"DONE".equals(e.get("state"))
                            || !"PR".equals(e.get("kind"))
                            || e.get("task_id") == null
                            || e.get("result_json") == null
                            || !"open".equals(snapshot.path("state").asText())
                            || snapshot.path("draft").asBoolean()
                            || snapshot.path("merged").asBoolean()
                            || !store.policy(store.config(p, repo)).equals(e.get("policy_hash")))
                        return false;
                    JsonNode previous = store.parse((String) e.get("snapshot_json"));
                    if (!code(previous).equals(code(snapshot))) return false;
                    JsonNode result = store.parse((String) e.get("result_json"));
                    try {
                        ReviewPolicy.validate(result);
                    } catch (ApiProblem invalid) {
                        return false;
                    }
                    if (!"RECOMMENDATION".equals(result.path("decision").asText())
                            || !snapshot.path("head_sha")
                                    .asText()
                                    .equals(result.path("reviewed_head").asText())
                            || !Set.of("PASS", "NEEDS_CHANGES", "INCONCLUSIVE")
                                    .contains(result.path("review_verdict").asText())) return false;
                    if (ReviewInconclusiveContinuation.inconclusiveResult(result)
                            ? incompleteCause(e, previous)
                                    != ReviewInconclusiveContinuation.Cause.CI_EVIDENCE_PENDING
                            : !ReviewInconclusiveContinuation.pinnedDiffDelivered(store, e))
                        return false;
                    var evidence = (ObjectNode) snapshot.deepCopy();
                    evidence.remove(List.of("updated_at", "coverage", "review_configuration"));
                    String id = (String) e.get("event_id"),
                            fingerprint = ApiAccess.hash(store.encode(evidence));
                    var old =
                            store.rows("SELECT * FROM agent_review_followup WHERE event_id=?", id);
                    if (old.isEmpty()) {
                        // No retrospective timer registration: observing history is read-only CI
                        // capture.
                        store.db.update(
                                "INSERT INTO"
                                        + " agent_review_followup(event_id,state,due_at,checked_at)"
                                        + " VALUES(?,'OBSERVED',0,?)",
                                id,
                                store.now());
                    } else if (fingerprint.equals(old.getFirst().get("fingerprint"))) return true;
                    store.db.update(
                            "UPDATE agent_review_followup SET"
                                + " snapshot_json=?,fingerprint=?,checked_at=? WHERE event_id=?",
                            store.encode(snapshot),
                            fingerprint,
                            store.now(),
                            id);
                    problems.observe(p, id, snapshot);
                    store.audit(
                            p,
                            "CI_REFRESH",
                            id,
                            Map.of(
                                    "fingerprint",
                                    fingerprint,
                                    "task_id",
                                    e.get("task_id"),
                                    "new_model_task",
                                    false));
                    return true;
                });
    }

    /** Called once when a new Java review completes, never while importing historical events. */
    void arm(ApiAccess.Principal p, String id) {
        var e = store.owned(p, id);
        if (e.get("import_id") != null
                || !"DONE".equals(e.get("state"))
                || !Set.of("GITHUB", "WAKEUP").contains(e.get("source"))
                || !"PR".equals(e.get("kind"))
                || !store.rows("SELECT event_id FROM agent_review_followup WHERE event_id=?", id)
                        .isEmpty()) return;
        JsonNode snapshot = store.parse((String) e.get("snapshot_json"));
        if (ReviewInconclusiveContinuation.inconclusive(store, e)) {
            var cause = incompleteCause(e, snapshot);
            store.audit(p, "CONTINUATION_REQUIRED", id, Map.of("cause", cause.name()));
            if (cause != ReviewInconclusiveContinuation.Cause.CI_EVIDENCE_PENDING) return;
        } else if (!ReviewInconclusiveContinuation.pinnedDiffDelivered(store, e)) return;
        var view = work.view(p, (String) e.get("work_id"));
        long due = store.now() + delay;
        boolean needed = snapshot.path("ci").path("pending").asBoolean();
        String state =
                !needed
                        ? "NOT_NEEDED"
                        : due >= ((Number) view.get("deadline")).longValue()
                                ? "DEADLINE_LIMITED"
                                : "SCHEDULED";
        String wakeup = null;
        if ("SCHEDULED".equals(state)) {
            var receipt =
                    wakeups.schedule(
                            p,
                            (String) e.get("work_id"),
                            "review-ci:" + id,
                            ((Number) view.get("revision")).longValue(),
                            "review-ci:" + id,
                            (String) e.get("input_id"),
                            due,
                            "Refresh pending GitHub CI for accepted review "
                                    + id
                                    + "; reuse analysis only on unchanged evidence.");
            wakeup = (String) receipt.get("wakeup_id");
        }
        store.db.update(
                "INSERT INTO agent_review_followup(event_id,state,wakeup_id,due_at,checked_at)"
                        + " VALUES(?,?,?,?,?)",
                id,
                state,
                wakeup,
                due,
                store.now());
    }

    private ReviewInconclusiveContinuation.Cause incompleteCause(
            Map<String, Object> event, JsonNode snapshot) {
        var task = ReviewInconclusiveContinuation.completedTask(store, event);
        return task == null
                ? ReviewInconclusiveContinuation.Cause.CODE_COVERAGE_INCOMPLETE
                : ReviewInconclusiveContinuation.cause(
                        store, event, snapshot, (String) task.get("run_id"));
    }

    private long revision(ApiAccess.Principal p, String workId) {
        return ((Number) work.view(p, workId).get("revision")).longValue();
    }

    /** Bounded maintenance under the caller's existing ApplicationSchedules lease. */
    public List<Map<String, Object>> maintain(ApiAccess.Principal p, String repo) {
        return maintain(p, repo, () -> {});
    }

    public List<Map<String, Object>> maintain(ApiAccess.Principal p, String repo, Runnable lease) {
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    String canonical = ReviewStore.repository(repo);
                    store.requireJava(p, canonical);
                    var result = new ArrayList<Map<String, Object>>();
                    for (var row :
                            store.rows(
                                    "SELECT f.*,e.work_id,e.input_id AS"
                                            + " source_input_id,e.item_number,e.kind,e.state AS"
                                            + " event_state FROM agent_review_followup f JOIN"
                                            + " agent_review_event e ON e.event_id=f.event_id WHERE"
                                            + " e.scope_key=? AND e.repository=? AND e.import_id IS"
                                            + " NULL AND f.state='SCHEDULED' ORDER BY"
                                            + " f.checked_at,f.event_id LIMIT 4",
                                    ReviewStore.scope(p),
                                    canonical)) {
                        lease.run();
                        String id = (String) row.get("event_id"),
                                workId = (String) row.get("work_id");
                        var timers =
                                store.rows(
                                        "SELECT * FROM agent_work_wakeup WHERE wakeup_id=? AND"
                                                + " work_id=?",
                                        row.get("wakeup_id"),
                                        workId);
                        if (timers.isEmpty()) throw new ApiProblem(409, "REVIEW_WAKEUP_MISSING");
                        var timer = timers.getFirst();
                        var event = store.owned(p, id);
                        boolean unfinished =
                                ReviewInconclusiveContinuation.inconclusive(store, event);
                        boolean needsAnalysis =
                                unfinished
                                        ? incompleteCause(
                                                        event,
                                                        store.parse(
                                                                (String)
                                                                        event.get("snapshot_json")))
                                                != ReviewInconclusiveContinuation.Cause
                                                        .CI_EVIDENCE_PENDING
                                        : !ReviewInconclusiveContinuation.pinnedDiffDelivered(
                                                store, event);
                        boolean obsolete =
                                !"DONE".equals(row.get("event_state"))
                                        || !id.equals(
                                                latest(
                                                                p,
                                                                canonical,
                                                                ((Number) row.get("item_number"))
                                                                        .longValue())
                                                        .get("event_id"));
                        String status = (String) timer.get("status"), state = status;
                        if ("SCHEDULED".equals(status)) {
                            if (obsolete || needsAnalysis) {
                                wakeups.cancel(
                                        p,
                                        workId,
                                        "review-ci-cancel:" + id,
                                        revision(p, workId),
                                        (String) timer.get("wakeup_key"),
                                        obsolete
                                                ? "Newer review owns followup"
                                                : "Code analysis requires separate continuation");
                                state = obsolete ? "SUPERSEDED" : "ANALYSIS_REQUIRED";
                            }
                        } else if ("FIRED".equals(status)) {
                            String input = (String) timer.get("input_id");
                            if (!obsolete) {
                                store.noUncertain(
                                        canonical, ((Number) row.get("item_number")).longValue());
                                JsonNode fresh =
                                        store.normalize(
                                                p,
                                                collector.snapshot(
                                                        canonical,
                                                        ((Number) row.get("item_number"))
                                                                .longValue(),
                                                        "PR"));
                                lease.run();
                                if (observe(p, fresh)) state = "CI_REFRESHED";
                                else if (!"open".equals(fresh.path("state").asText())
                                        || fresh.path("merged").asBoolean())
                                    state = "SOURCE_CLOSED";
                                else if (fresh.path("draft").asBoolean()) state = "SOURCE_DRAFT";
                                else if (unfinished || needsAnalysis) {
                                    state = "ANALYSIS_REQUIRED";
                                    if (!event.get("head_sha")
                                            .equals(fresh.path("head_sha").asText())) {
                                        store.admit(p, fresh, null, null);
                                        state = "NEW_HEAD_ADMITTED";
                                    }
                                } else {
                                    var child =
                                            store.admit(
                                                    p,
                                                    fresh,
                                                    "wakeup:" + row.get("wakeup_id"),
                                                    "New evidence after pending CI");
                                    if (child.get("input_id") == null)
                                        store.db.update(
                                                "UPDATE agent_review_event SET"
                                                    + " work_id=?,input_id=?,source='WAKEUP' WHERE"
                                                    + " event_id=?",
                                                workId,
                                                input,
                                                child.get("event_id"));
                                    state = "ENQUEUED";
                                }
                            } else state = "SUPERSEDED";
                            if (!"ENQUEUED".equals(state))
                                work.disposition(
                                        p,
                                        workId,
                                        input,
                                        "review-ci-dispose:" + id,
                                        revision(p, workId),
                                        "IGNORE",
                                        null,
                                        0,
                                        "CI followup: " + state + "; no model task required");
                        }
                        store.db.update(
                                "UPDATE agent_review_followup SET state=?,checked_at=? WHERE"
                                        + " event_id=?",
                                state,
                                store.now(),
                                id);
                        result.add(Map.of("event_id", id, "state", state));
                    }
                    return result;
                });
    }

    public Map<String, Object> refresh(ApiAccess.Principal p, String id) {
        var e =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            var owned = store.owned(p, id);
                            store.requireJava(p, (String) owned.get("repository"));
                            if (store.parse((String) owned.get("snapshot_json"))
                                    .path("history_expired")
                                    .asBoolean())
                                throw new ApiProblem(409, "REVIEW_EVIDENCE_EXPIRED");
                            if (owned.get("import_id") != null)
                                throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                            if (!"DONE".equals(owned.get("state"))
                                    || !"PR".equals(owned.get("kind")))
                                throw new ApiProblem(409, "REVIEW_NOT_REFRESHABLE");
                            return owned;
                        });
        JsonNode fresh =
                store.normalize(
                        p,
                        collector.snapshot(
                                (String) e.get("repository"),
                                ((Number) e.get("item_number")).longValue(),
                                "PR"));
        if (!observe(p, fresh, id)) throw new ApiProblem(409, "REVIEW_CODE_EVIDENCE_CHANGED");
        return Map.of("event_id", id, "state", "CI_REFRESHED", "new_model_task", false);
    }

    JsonNode effectiveSnapshot(String id, JsonNode original) {
        var rows =
                store.rows("SELECT snapshot_json FROM agent_review_followup WHERE event_id=?", id);
        if (rows.isEmpty() || rows.getFirst().get("snapshot_json") == null) return original;
        var refreshed = store.parse((String) rows.getFirst().get("snapshot_json"));
        if (!code(original).equals(code(refreshed))) return original;
        var effective = (ObjectNode) original.deepCopy();
        effective.set("ci", refreshed.path("ci"));
        return effective;
    }

    record Capture(JsonNode snapshot, String fingerprint) {}

    Capture capture(ApiAccess.Principal p, String id, JsonNode original) {
        return store.authorized(
                p,
                "reviews:publish",
                () -> {
                    var event = store.owned(p, id);
                    store.requireJava(p, (String) event.get("repository"));
                    var rows =
                            store.rows(
                                    "SELECT snapshot_json,fingerprint FROM agent_review_followup"
                                            + " WHERE event_id=?",
                                    id);
                    if (rows.isEmpty() || rows.getFirst().get("snapshot_json") == null)
                        return new Capture(original, "");
                    var row = rows.getFirst();
                    var refreshed = store.parse((String) row.get("snapshot_json"));
                    if (!code(original).equals(code(refreshed))) return new Capture(original, "");
                    var effective = (ObjectNode) original.deepCopy();
                    effective.set("ci", refreshed.path("ci"));
                    return new Capture(effective, (String) row.get("fingerprint"));
                });
    }

    void evaluated(ApiAccess.Principal p, String id, String fingerprint) {
        if (fingerprint.isBlank()) return;
        store.authorized(
                p,
                "reviews:publish",
                () -> {
                    store.owned(p, id);
                    store.db.update(
                            "UPDATE agent_review_followup SET evaluated_fingerprint=fingerprint"
                                    + " WHERE event_id=? AND fingerprint=?",
                            id,
                            fingerprint);
                    return null;
                });
    }
}
