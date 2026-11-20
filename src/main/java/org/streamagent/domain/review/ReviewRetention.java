package org.streamagent.domain.review;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Finite business evidence retention, using generic release/forget and their lease pins. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewRetention {
    private final ReviewStore store;
    private final ContextResources resources;
    private final WorkItems work;

    @Value("${agent.api.review-retention-enabled:false}")
    private boolean enabled;

    @Value("${agent.api.review-evidence-retention-days:30}")
    private int days = 30;

    public ReviewRetention(ReviewStore store, ContextResources resources, WorkItems work) {
        this.store = store;
        this.resources = resources;
        this.work = work;
    }

    @jakarta.annotation.PostConstruct
    void validate() {
        if (days < 1 || days > 365)
            throw new IllegalArgumentException("Invalid review evidence retention");
    }

    public Map<String, Object> expire(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:control",
                () -> {
                    var e = store.owned(p, id);
                    String repo = (String) e.get("repository");
                    long number = ((Number) e.get("item_number")).longValue();
                    store.requireJava(p, repo);
                    store.noUncertain(repo, number);
                    if (e.get("import_id") != null)
                        throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                    var prior =
                            store.rows(
                                    "SELECT expired_at,manifest_json FROM agent_review_expiry WHERE"
                                            + " event_id=?",
                                    id);
                    if (!prior.isEmpty())
                        return Map.of(
                                "event_id",
                                id,
                                "history_expired",
                                true,
                                "expired_at",
                                prior.getFirst().get("expired_at"));
                    var source =
                            store.rows(
                                    "SELECT state FROM agent_review_lifecycle WHERE scope_key=? AND"
                                            + " repository=? AND item_number=?",
                                    ReviewStore.scope(p),
                                    repo,
                                    number);
                    if (source.isEmpty()
                            || !Set.of("CLOSED", "MERGED").contains(source.getFirst().get("state")))
                        throw new ApiProblem(409, "REVIEW_SOURCE_NOT_VERIFIED_CLOSED");
                    for (var cohort :
                            store.rows(
                                    "SELECT * FROM agent_review_event WHERE scope_key=? AND"
                                            + " repository=? AND item_number=?",
                                    ReviewStore.scope(p),
                                    repo,
                                    number)) {
                        if (cohort.get("import_id") != null
                                || !Set.of(
                                                "DONE",
                                                "FAILED",
                                                "ANSWERED",
                                                "SUPERSEDED",
                                                "MERGED",
                                                "STOPPED")
                                        .contains(cohort.get("state"))
                                || ((Number) cohort.get("lease_until")).longValue() > store.now())
                            throw new ApiProblem(409, "REVIEW_RETENTION_PROTECTED");
                        if (cohort.get("work_id") != null
                                && "OPEN"
                                        .equals(
                                                work.view(p, (String) cohort.get("work_id"))
                                                        .get("status")))
                            throw new ApiProblem(409, "REVIEW_WORK_STILL_OPEN");
                    }
                    var evidence =
                            store.rows(
                                    "SELECT refs_json FROM agent_review_evidence WHERE event_id=?",
                                    id);
                    if (evidence.size() != 1)
                        throw new ApiProblem(409, "REVIEW_RETENTION_EVIDENCE_MISSING");
                    var manifests = new ArrayList<Map<String, Object>>();
                    for (var ref : store.parse((String) evidence.getFirst().get("refs_json"))) {
                        String resource = ref.path("resource_id").asText();
                        var archives =
                                store.rows(
                                        "SELECT * FROM agent_review_resource_archive WHERE"
                                                + " event_id=? AND resource_id=?",
                                        id,
                                        resource);
                        if (archives.size() != 1)
                            throw new ApiProblem(409, "REVIEW_RETENTION_ARCHIVE_REQUIRED");
                        var archive = archives.getFirst();
                        long released = ((Number) archive.get("released_at")).longValue();
                        if (released <= 0 || released > store.now() - days * 86400000L)
                            throw new ApiProblem(409, "REVIEW_RETENTION_NOT_DUE");
                        if (!ref.path("sha256").asText().equals(archive.get("sha256"))
                                || !ref.path("sha256")
                                        .asText()
                                        .equals(ApiAccess.hash((String) archive.get("body"))))
                            throw new ApiProblem(409, "REVIEW_ARCHIVE_HASH_MISMATCH");
                        // Shared resources require a future atomic cohort policy. Never erase a
                        // sibling's history.
                        for (var other :
                                store.rows(
                                        "SELECT event_id,refs_json FROM agent_review_evidence WHERE"
                                                + " event_id<>?",
                                        id))
                            for (var shared : store.parse((String) other.get("refs_json")))
                                if (resource.equals(shared.path("resource_id").asText()))
                                    throw new ApiProblem(409, "REVIEW_RETENTION_SHARED_RESOURCE");
                        manifests.add(
                                Map.of(
                                        "resource_id",
                                        resource,
                                        "sha256",
                                        ref.path("sha256").asText(),
                                        "revision",
                                        ref.path("revision").asLong()));
                        resources.forget(p, resource);
                    }
                    if (manifests.isEmpty())
                        throw new ApiProblem(409, "REVIEW_RETENTION_EVIDENCE_MISSING");
                    long at = store.now();
                    store.db.update(
                            "INSERT INTO agent_review_expiry VALUES(?,?,?)",
                            id,
                            at,
                            store.encode(
                                    Map.of(
                                            "resources",
                                            manifests,
                                            "snapshot_sha256",
                                            ApiAccess.hash((String) e.get("snapshot_json")))));
                    var tombstone =
                            store.json
                                    .createObjectNode()
                                    .put("history_expired", true)
                                    .put("repository", repo)
                                    .put("number", number)
                                    .put("kind", (String) e.get("kind"))
                                    .put("head_sha", (String) e.get("head_sha"))
                                    .put("base_sha", (String) e.get("base_sha"));
                    store.db.update(
                            "UPDATE agent_review_event SET snapshot_json=?,updated_at=? WHERE"
                                    + " event_id=?",
                            store.encode(tombstone),
                            at,
                            id);
                    store.db.update(
                            "UPDATE agent_review_followup SET snapshot_json=NULL WHERE event_id=?",
                            id);
                    store.db.update(
                            "DELETE FROM agent_review_resource_archive WHERE event_id=?", id);
                    store.db.update("DELETE FROM agent_review_evidence WHERE event_id=?", id);
                    store.audit(
                            p,
                            "EVIDENCE_EXPIRED",
                            id,
                            Map.of(
                                    "resources",
                                    manifests.size(),
                                    "results_and_usage_retained",
                                    true));
                    return Map.of("event_id", id, "history_expired", true, "expired_at", at);
                });
    }

    public List<Map<String, Object>> maintain(ApiAccess.Principal p, String repo, Runnable lease) {
        if (!enabled) return List.of();
        var candidates =
                store.authorized(
                        p,
                        "reviews:control",
                        () -> {
                            store.requireJava(p, ReviewStore.repository(repo));
                            return store.rows(
                                    "SELECT e.event_id FROM agent_review_event e JOIN"
                                        + " agent_review_lifecycle l ON l.scope_key=e.scope_key AND"
                                        + " l.repository=e.repository AND"
                                        + " l.item_number=e.item_number WHERE e.scope_key=? AND"
                                        + " e.repository=? AND e.import_id IS NULL AND l.state IN"
                                        + " ('CLOSED','MERGED') AND NOT EXISTS(SELECT 1 FROM"
                                        + " agent_review_expiry x WHERE x.event_id=e.event_id) AND"
                                        + " EXISTS(SELECT 1 FROM agent_review_resource_archive a"
                                        + " WHERE a.event_id=e.event_id AND a.released_at>0 AND"
                                        + " a.released_at<=?) ORDER BY e.updated_at,e.event_id"
                                        + " LIMIT 4",
                                    ReviewStore.scope(p),
                                    repo,
                                    store.now() - days * 86400000L);
                        });
        var outcomes = new ArrayList<Map<String, Object>>();
        for (var candidate : candidates) {
            lease.run();
            String id = (String) candidate.get("event_id");
            try {
                outcomes.add(expire(p, id));
            } catch (ApiProblem blocked) {
                if (blocked.status == 401
                        || blocked.status == 403
                        || "REVIEW_CONSUMER_FENCED".equals(blocked.code)) throw blocked;
                outcomes.add(
                        Map.of(
                                "event_id",
                                id,
                                "state",
                                "RETENTION_HELD",
                                "error_code",
                                blocked.code));
            }
        }
        return outcomes;
    }
}
