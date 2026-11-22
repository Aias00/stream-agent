package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Verified source status controls generic work lifecycle; errors never imply source closure. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewLifecycle {
    private final ReviewStore store;
    private final WorkItems work;
    private final ReviewGitHub github;
    private final ContextResources resources;
    private final ApiTasks tasks;

    public ReviewLifecycle(
            ReviewStore store,
            WorkItems work,
            ReviewGitHub github,
            ContextResources resources,
            ApiTasks tasks) {
        this.store = store;
        this.work = work;
        this.github = github;
        this.resources = resources;
        this.tasks = tasks;
    }

    public Map<String, Object> refresh(ApiAccess.Principal p, String id) {
        return refresh(p, id, () -> {});
    }

    private Map<String, Object> refresh(ApiAccess.Principal p, String id, Runnable lease) {
        var e =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            var row = store.owned(p, id);
                            store.requireJava(p, (String) row.get("repository"));
                            if (row.get("import_id") != null)
                                throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                            return row;
                        });
        String repo = (String) e.get("repository");
        long number = ((Number) e.get("item_number")).longValue();
        JsonNode live =
                github.get(
                        "/repos/"
                                + repo
                                + ("PR".equals(e.get("kind")) ? "/pulls/" : "/issues/")
                                + number);
        lease.run();
        if (!live.path("number").isIntegralNumber()
                || live.path("number").asLong() != number
                || !Set.of("open", "closed").contains(live.path("state").asText())
                || "PR".equals(e.get("kind")) && !live.path("merged").isBoolean())
            throw new ApiProblem(502, "REVIEW_INVALID_SOURCE_STATUS");
        boolean merged = "PR".equals(e.get("kind")) && live.path("merged").asBoolean();
        if (merged
                && (!"closed".equals(live.path("state").asText())
                        || live.path("merged_at").asText().isBlank()))
            throw new ApiProblem(409, "REVIEW_MERGE_NOT_CONFIRMED");
        String state = merged ? "MERGED" : live.path("state").asText().toUpperCase(Locale.ROOT);
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    lease.run();
                    store.requireJava(p, repo);
                    store.owned(p, id);
                    store.noUncertain(repo, number);
                    var previous =
                            store.rows(
                                    "SELECT state FROM agent_review_lifecycle WHERE scope_key=? AND"
                                            + " repository=? AND item_number=?",
                                    ReviewStore.scope(p),
                                    repo,
                                    number);
                    if (!previous.isEmpty()
                            && "MERGED".equals(previous.getFirst().get("state"))
                            && !merged)
                        throw new ApiProblem(409, "REVIEW_MERGE_REVERSAL_REQUIRES_RECONCILIATION");
                    // All events of this item share work identity; imported cohorts must be
                    // explicitly mapped first.
                    var events =
                            store.rows(
                                    "SELECT * FROM agent_review_event WHERE scope_key=? AND"
                                            + " repository=? AND item_number=?",
                                    ReviewStore.scope(p),
                                    repo,
                                    number);
                    if (events.stream().anyMatch(row -> row.get("import_id") != null))
                        throw new ApiProblem(409, "REVIEW_HISTORICAL_LIFECYCLE_REQUIRES_MAPPING");
                    for (String workId :
                            events.stream()
                                    .map(row -> (String) row.get("work_id"))
                                    .filter(Objects::nonNull)
                                    .distinct()
                                    .toList()) {
                        var view = work.view(p, workId);
                        if (!"OPEN".equals(state) && "OPEN".equals(view.get("status"))) {
                            JsonNode executions = store.json.valueToTree(view.get("executions"));
                            if (!executions.isEmpty()) {
                                JsonNode last = executions.get(executions.size() - 1);
                                String input = last.path("input_id").asText(),
                                        taskId = last.path("task_id").asText();
                                if ("DISPATCHED"
                                        .equals(work.input(p, workId, input).get("state"))) {
                                    var task = tasks.view(p, taskId, 2);
                                    if (Set.of("QUEUED", "RUNNING", "CREATED")
                                            .contains(task.get("status")))
                                        tasks.cancel(
                                                p,
                                                taskId,
                                                ((Number) task.get("revision")).longValue(),
                                                "review-source-cancel:" + taskId,
                                                2);
                                    work.report(
                                            p,
                                            workId,
                                            "review-source-report:" + taskId,
                                            ((Number) work.view(p, workId).get("revision"))
                                                    .longValue(),
                                            last.path("attempt_id").asText(),
                                            "DROPPED",
                                            "GitHub source verified " + state);
                                }
                            }
                            view = work.view(p, workId);
                            work.transition(
                                    p,
                                    workId,
                                    "review-source:" + id + ":" + view.get("revision"),
                                    ((Number) view.get("revision")).longValue(),
                                    merged ? "STOP" : "ARCHIVE",
                                    "GitHub source verified "
                                            + state
                                            + "; preserve execution evidence");
                        } else if ("OPEN".equals(state)
                                && "ENDED".equals(view.get("status"))
                                && !previous.isEmpty()
                                && "CLOSED".equals(previous.getFirst().get("state")))
                            work.transition(
                                    p,
                                    workId,
                                    "review-reopen:" + id + ":" + view.get("revision"),
                                    ((Number) view.get("revision")).longValue(),
                                    "RESUME",
                                    "GitHub source verified reopened");
                    }
                    if (!"OPEN".equals(state))
                        store.db.update(
                                "UPDATE agent_review_event SET"
                                    + " state=?,diagnostic=?,lease_hash=NULL,lease_until=0,updated_at=?"
                                    + " WHERE scope_key=? AND repository=? AND item_number=? AND"
                                    + " state NOT IN"
                                    + " ('DONE','FAILED','ANSWERED','SUPERSEDED','MERGED','STOPPED')",
                                merged ? "MERGED" : "SUPERSEDED",
                                "SOURCE_" + state,
                                store.now(),
                                ReviewStore.scope(p),
                                repo,
                                number);
                    store.db.update(
                            "DELETE FROM agent_review_lifecycle WHERE scope_key=? AND repository=?"
                                    + " AND item_number=?",
                            ReviewStore.scope(p),
                            repo,
                            number);
                    store.db.update(
                            "INSERT INTO agent_review_lifecycle VALUES(?,?,?,?,?,?)",
                            ReviewStore.scope(p),
                            repo,
                            number,
                            state,
                            store.now(),
                            "SOURCE_VERIFIED");
                    store.audit(
                            p,
                            "SOURCE_STATUS",
                            id,
                            Map.of("state", state, "external_effects_reverted", false));
                    return Map.of("event_id", id, "state", state);
                });
    }

    public List<Map<String, Object>> maintain(ApiAccess.Principal p, String repo, Runnable lease) {
        lease.run();
        var outcomes =
                new ArrayList<Map<String, Object>>(
                        new ReviewSupersession(store).maintain(p, repo, lease));
        var candidates =
                store.authorized(
                        p,
                        "reviews:write",
                        () -> {
                            store.requireJava(p, ReviewStore.repository(repo));
                            return store.rows(
                                    "SELECT e.event_id FROM agent_review_event e LEFT JOIN"
                                        + " agent_review_lifecycle l ON l.scope_key=e.scope_key AND"
                                        + " l.repository=e.repository AND"
                                        + " l.item_number=e.item_number WHERE e.scope_key=? AND"
                                        + " e.repository=? AND e.import_id IS NULL AND"
                                        + " (l.checked_at IS NULL OR l.checked_at<=?) AND NOT"
                                        + " EXISTS (SELECT 1 FROM agent_review_event n WHERE"
                                        + " n.scope_key=e.scope_key AND n.repository=e.repository"
                                        + " AND n.item_number=e.item_number AND"
                                        + " n.created_at>e.created_at) ORDER BY"
                                        + " COALESCE(l.checked_at,0),e.created_at,e.event_id LIMIT"
                                        + " 4",
                                    ReviewStore.scope(p),
                                    ReviewStore.repository(repo),
                                    store.now() - 3600000);
                        });
        for (var candidate : candidates) {
            lease.run();
            String id = (String) candidate.get("event_id");
            try {
                outcomes.add(refresh(p, id, lease));
            } catch (ApiProblem unavailable) {
                if (unavailable.status == 401
                        || unavailable.status == 403
                        || unavailable.code.equals("REVIEW_CONSUMER_FENCED")) throw unavailable;
                outcomes.add(
                        Map.of(
                                "event_id",
                                id,
                                "state",
                                "UNVERIFIED",
                                "error_code",
                                unavailable.code));
            }
        }
        return outcomes;
    }

    /**
     * Explicit retirement only after verified closure, with exact body archive and generic pins.
     */
    public Map<String, Object> retireEvidence(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    var e = store.owned(p, id);
                    String repo = (String) e.get("repository");
                    long number = ((Number) e.get("item_number")).longValue();
                    store.requireJava(p, repo);
                    store.noUncertain(repo, number);
                    if (e.get("import_id") != null)
                        throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                    var verified =
                            store.rows(
                                    "SELECT state FROM agent_review_lifecycle WHERE scope_key=? AND"
                                            + " repository=? AND item_number=?",
                                    ReviewStore.scope(p),
                                    repo,
                                    number);
                    if (verified.isEmpty()
                            || !Set.of("CLOSED", "MERGED")
                                    .contains(verified.getFirst().get("state")))
                        throw new ApiProblem(409, "REVIEW_SOURCE_NOT_VERIFIED_CLOSED");
                    if (e.get("work_id") != null
                            && "OPEN".equals(work.view(p, (String) e.get("work_id")).get("status")))
                        throw new ApiProblem(409, "REVIEW_WORK_STILL_OPEN");
                    int released = 0;
                    for (var evidence :
                            store.rows(
                                    "SELECT refs_json FROM agent_review_evidence WHERE event_id=?",
                                    id)) {
                        for (var ref : store.parse((String) evidence.get("refs_json"))) {
                            String resource = ref.path("resource_id").asText();
                            var archive =
                                    store.rows(
                                            "SELECT * FROM agent_review_resource_archive WHERE"
                                                    + " event_id=? AND resource_id=?",
                                            id,
                                            resource);
                            if (!archive.isEmpty()
                                    && ((Number) archive.getFirst().get("released_at")).longValue()
                                            > 0) continue;
                            var content = resources.content(p, resource);
                            String body = (String) content.get("text");
                            if (!ApiAccess.hash(body).equals(ref.path("sha256").asText()))
                                throw new ApiProblem(409, "REVIEW_ARCHIVE_HASH_MISMATCH");
                            store.db.update(
                                    "INSERT INTO"
                                        + " agent_review_resource_archive(event_id,resource_id,revision,sha256,body,archived_at)"
                                        + " VALUES(?,?,?,?,?,?)",
                                    id,
                                    resource,
                                    ref.path("revision").asLong(),
                                    ref.path("sha256").asText(),
                                    body,
                                    store.now());
                            resources.release(p, resource);
                            store.db.update(
                                    "UPDATE agent_review_resource_archive SET released_at=? WHERE"
                                            + " event_id=? AND resource_id=?",
                                    store.now(),
                                    id,
                                    resource);
                            released++;
                        }
                    }
                    store.audit(
                            p,
                            "EVIDENCE_RETIRED",
                            id,
                            Map.of("released", released, "history_forgotten", false));
                    return Map.of("event_id", id, "released", released, "history_forgotten", false);
                });
    }
}
