package org.streamagent.domain.review;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;
import java.util.function.Supplier;

/** Durable business commands; WorkItems owns attention, cancellation and lifecycle rules. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewControls {
    private final ReviewStore store;
    private final WorkItems work;
    private final ReviewCollector collector;

    public ReviewControls(ReviewStore store, WorkItems work, ReviewCollector collector) {
        this.store = store;
        this.work = work;
        this.collector = collector;
    }

    static void validate(String key, String text) {
        if (key == null
                || !key.matches("[A-Za-z0-9_.:-]{1,80}")
                || text == null
                || text.isBlank()
                || text.length() > 500) throw new ApiProblem(400, "INVALID_REVIEW_CONTROL");
    }

    private Map<String, Object> replay(ApiAccess.Principal p, String command, String fingerprint) {
        return replay(store, p, command, fingerprint);
    }

    static Map<String, Object> replay(
            ReviewStore store, ApiAccess.Principal p, String command, String fingerprint) {
        var rows =
                store.rows(
                        "SELECT request_hash,receipt_json FROM agent_review_command WHERE"
                                + " scope_key=? AND key_hash=?",
                        ReviewStore.scope(p),
                        command);
        if (rows.isEmpty()) return null;
        if (!fingerprint.equals(rows.getFirst().get("request_hash")))
            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
        return store.access.decode((String) rows.getFirst().get("receipt_json"), Map.class);
    }

    static void record(
            ReviewStore store,
            ApiAccess.Principal p,
            String id,
            String action,
            String reason,
            String command,
            String fingerprint,
            Map<String, Object> receipt) {
        store.db.update(
                "INSERT INTO agent_review_command VALUES(?,?,?,?,?)",
                ReviewStore.scope(p),
                command,
                fingerprint,
                id,
                store.encode(receipt));
        store.audit(p, "CONTROL_" + action, id, Map.of("reason", reason, "receipt", receipt));
    }

    private Map<String, Object> editable(ApiAccess.Principal p, String id) {
        var e = store.owned(p, id);
        store.requireJava(p, (String) e.get("repository"));
        e = store.owned(p, id);
        if (e.get("import_id") != null) throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
        store.noUncertain(
                (String) e.get("repository"), ((Number) e.get("item_number")).longValue());
        if (!store.latest(p, e)) throw new ApiProblem(409, "REVIEW_SUPERSEDED");
        return e;
    }

    private Map<String, Object> command(
            ApiAccess.Principal p,
            String id,
            String action,
            String key,
            String text,
            Supplier<Map<String, Object>> mutation) {
        validate(key, text);
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    // Ownership must be rechecked even on replay; possession of a command key is no
                    // grant.
                    store.owned(p, id);
                    store.requireJava(p, (String) store.owned(p, id).get("repository"));
                    String command = ApiAccess.hash("review-control:" + action + ":" + key);
                    String fingerprint = ApiAccess.hash(store.encode(List.of(id, action, text)));
                    var old = replay(p, command, fingerprint);
                    if (old != null) return old;
                    var receipt = mutation.get();
                    record(store, p, id, action, text, command, fingerprint, receipt);
                    return store.access.decode(store.encode(receipt), Map.class);
                });
    }

    /**
     * A supplement is fresh collected evidence with explicit focus, never an answer to attention.
     */
    public Map<String, Object> supplement(
            ApiAccess.Principal p, String id, String key, String text) {
        validate(key, text);
        var prior =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            var e = store.owned(p, id);
                            store.requireJava(p, (String) e.get("repository"));
                            var old =
                                    replay(
                                            p,
                                            ApiAccess.hash("review-control:SUPPLEMENT:" + key),
                                            ApiAccess.hash(
                                                    store.encode(List.of(id, "SUPPLEMENT", text))));
                            return old;
                        });
        if (prior != null) return prior;
        var parent =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            var e = editable(p, id);
                            checkSupplement(p, e);
                            return e;
                        });
        // Network GETs precede the transaction; all gates are rechecked after collection.
        var snapshot =
                collector.snapshot(
                        (String) parent.get("repository"),
                        ((Number) parent.get("item_number")).longValue(),
                        (String) parent.get("kind"));
        if (!"open".equals(snapshot.path("state").asText()) || snapshot.path("merged").asBoolean())
            throw new ApiProblem(409, "REVIEW_SOURCE_CLOSED");
        return command(
                p,
                id,
                "SUPPLEMENT",
                key,
                text,
                () -> {
                    var e = editable(p, id);
                    checkSupplement(p, e);
                    var child =
                            store.admit(
                                    p,
                                    store.normalize(p, snapshot),
                                    "supplement:" + ApiAccess.hash(id + ":" + key),
                                    text);
                    store.db.update(
                            "UPDATE agent_review_event SET"
                                    + " source='SUPPLEMENT',diagnostic='SUPPLEMENT_QUEUED' WHERE"
                                    + " event_id=?",
                            child.get("event_id"));
                    return Map.of(
                            "event_id",
                            id,
                            "successor_event_id",
                            child.get("event_id"),
                            "state",
                            "ACCEPTED",
                            "dispatched",
                            false);
                });
    }

    private void checkSupplement(ApiAccess.Principal p, Map<String, Object> e) {
        if (Set.of("WAITING", "MERGED", "STOPPED", "SUPERSEDED").contains(e.get("state")))
            throw new ApiProblem(409, "REVIEW_SUPPLEMENT_NOT_ALLOWED");
        if (e.get("work_id") != null) {
            var view = work.view(p, (String) e.get("work_id"));
            if (!"OPEN".equals(view.get("status"))) throw new ApiProblem(409, "WORK_NOT_OPEN");
            var attention = store.json.valueToTree(view.get("attention"));
            for (var a : attention)
                if ("OPEN".equals(a.path("state").asText()))
                    throw new ApiProblem(409, "WORK_AWAITING_INPUT");
        }
    }

    /** Stop the owning work only when this exact current attention is still open. */
    public Map<String, Object> stopAttention(
            ApiAccess.Principal p, String id, String attention, String key, String reason) {
        if (attention == null || attention.isBlank())
            throw new ApiProblem(400, "INVALID_REVIEW_ATTENTION");
        return command(
                p,
                id,
                "ATTENTION_STOP:" + attention,
                key,
                reason,
                () -> {
                    var e = editable(p, id);
                    if (!"WAITING".equals(e.get("state"))
                            || !attention.equals(e.get("attention_id")))
                        throw new ApiProblem(409, "REVIEW_ATTENTION_MISMATCH");
                    String workId = (String) e.get("work_id");
                    var view = work.view(p, workId);
                    boolean open = false;
                    for (var a : store.json.valueToTree(view.get("attention")))
                        if (attention.equals(a.path("attention_id").asText())
                                && "OPEN".equals(a.path("state").asText())) open = true;
                    if (!open) throw new ApiProblem(409, "WORK_ATTENTION_RESOLVED");
                    work.transition(
                            p,
                            workId,
                            "review-attention-stop:" + ApiAccess.hash(id + ":" + key),
                            ((Number) view.get("revision")).longValue(),
                            "STOP",
                            reason);
                    store.db.update(
                            "UPDATE agent_review_event SET"
                                + " state='STOPPED',diagnostic='ATTENTION_STOPPED',lease_hash=NULL,lease_until=0,updated_at=?"
                                + " WHERE scope_key=? AND work_id=? AND import_id IS NULL AND state"
                                + " IN ('WAITING','PENDING','DISPATCHING','RUNNING','UNKNOWN','RECOVERING','RECOVERY_BLOCKED')",
                            store.now(),
                            ReviewStore.scope(p),
                            workId);
                    return Map.of(
                            "event_id",
                            id,
                            "work_id",
                            workId,
                            "attention_id",
                            attention,
                            "state",
                            "STOPPED",
                            "external_effects_reverted",
                            false);
                });
    }

    /** END/RESUME do not manufacture a new input or bypass WorkItems' unfinished-work checks. */
    public Map<String, Object> transition(
            ApiAccess.Principal p, String id, String action, String key, String reason) {
        if (!Set.of("END", "RESUME").contains(action))
            throw new ApiProblem(400, "INVALID_REVIEW_TRANSITION");
        return command(
                p,
                id,
                action,
                key,
                reason,
                () -> {
                    var e = editable(p, id);
                    if (action.equals("RESUME") && "PREPARATION_HELD".equals(e.get("state")))
                        return new ReviewPreparationFailures(store).resume(p, e);
                    if (e.get("work_id") == null)
                        throw new ApiProblem(409, "REVIEW_WORK_NOT_ACCEPTED");
                    String workId = (String) e.get("work_id");
                    var view = work.view(p, workId);
                    var receipt =
                            work.transition(
                                    p,
                                    workId,
                                    "review-control:"
                                            + ApiAccess.hash(action + ":" + id + ":" + key),
                                    ((Number) view.get("revision")).longValue(),
                                    action,
                                    reason);
                    return Map.of(
                            "event_id",
                            id,
                            "work_id",
                            workId,
                            "status",
                            receipt.get("status"),
                            "new_tasks",
                            0);
                });
    }
}
