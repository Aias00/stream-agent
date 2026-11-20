package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Commit-bound delivery outbox. A lost/malformed response is never an invitation to POST again. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewPublisher {
    private final ReviewStore store;
    private final ReviewGitHub github;
    private final ReviewCollector collector;
    private final TaskDeliveryTools tools;
    private final ReviewFollowups followups;
    private final ReviewEvidence evidence;
    private final ApiTasks tasks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeliveryReconciliations reconciliations;

    public ReviewPublisher(
            ReviewStore store,
            ReviewGitHub github,
            ReviewCollector collector,
            TaskDeliveryTools tools,
            ReviewFollowups followups,
            ReviewEvidence evidence,
            ApiTasks tasks) {
        this.store = store;
        this.github = github;
        this.collector = collector;
        this.tools = tools;
        this.followups = followups;
        this.evidence = evidence;
        this.tasks = tasks;
    }

    public Map<String, Object> publish(ApiAccess.Principal p, String eventId) {
        return publish(p, eventId, () -> {});
    }

    public Map<String, Object> publish(ApiAccess.Principal p, String eventId, Runnable lease) {
        var event =
                store.authorized(
                        p,
                        "reviews:publish",
                        () -> {
                            var e = store.owned(p, eventId);
                            store.requirePublicationEvent(p,e);
                            if (store.parse((String) e.get("snapshot_json"))
                                    .path("history_expired")
                                    .asBoolean())
                                throw new ApiProblem(409, "REVIEW_EVIDENCE_EXPIRED");
                            store.requireJava(p, (String) e.get("repository"));
                            store.noUncertain(
                                    (String) e.get("repository"),
                                    ((Number) e.get("item_number")).longValue());
                            if (e.get("import_id") != null)
                                throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                            if (!store.latest(p, e)) throw new ApiProblem(409, "REVIEW_SUPERSEDED");
                            if (!"PR".equals(e.get("kind"))
                                    || !"DONE".equals(e.get("state"))
                                    || e.get("result_json") == null)
                                throw new ApiProblem(409, "REVIEW_NOT_PUBLISHABLE");
                            return e;
                        });
        lease.run();
        String repo = (String) event.get("repository"), head = (String) event.get("head_sha");
        long number = ((Number) event.get("item_number")).longValue();
        JsonNode snapshot = store.parse((String) event.get("snapshot_json")),
                result = store.parse((String) event.get("result_json"));
        var captured = followups.capture(p, eventId, snapshot);
        snapshot =
                evidence.publicationSnapshot(
                        p,
                        eventId,
                        captured.snapshot(),
                        tasks.execution(p, (String) event.get("task_id"), 2));
        String frozenMode =
                snapshot.path("review_configuration").path("publication").asText("advice_only");
        String currentMode = (String) store.config(p, repo).get("publication");
        String mode =
                "advice_only".equals(currentMode) || "advice_only".equals(frozenMode)
                        ? "advice_only"
                        : "comment_only".equals(currentMode) || "comment_only".equals(frozenMode)
                                ? "comment_only"
                                : "gated";
        if ("advice_only".equals(mode)) throw new ApiProblem(403, "REVIEW_ADVICE_ONLY");
        long actor = github.get("/user").path("id").asLong();
        if (actor <= 0) throw new ApiProblem(502, "REVIEW_INVALID_ACTOR");
        if(store.nativePublication(p) && actor!=ReviewNativePublication.ACTOR)throw new ApiProblem(403,"REVIEW_ORIGINAL_ACTOR_CHANGED");
        String path = "/repos/" + repo + "/pulls/" + number;
        JsonNode ci = collector.ci(repo, head);
        var decision = ReviewPolicy.decide(result, snapshot, github.get(path), ci, actor, mode);
        String body =
                "## Stream Agent analysis\n\n"
                        + result.path("summary").asText()
                        + "\n\nEvidence: "
                        + result.path("evidence")
                        + "\n\nNext steps: "
                        + result.path("next_steps")
                        + "\n\n"
                        + result.path("reply_draft").asText()
                        + "\n\nVerdict: "
                        + result.path("review_verdict").asText()
                        + "; publication: "
                        + decision.action()
                        + " ("
                        + decision.reason()
                        + ")"
                        + "\n\nFindings: "
                        + result.path("blocking_findings")
                        + "\n\nScope: captured GitHub evidence only; no local tests were executed."
                        + "\n\nTask: `"
                        + event.get("task_id")
                        + "` Commit: `"
                        + head
                        + "`"
                        + "\n<!-- stream-agent-review:"
                        + ApiAccess.hash(repo + ":" + number + ":" + event.get("event_key"))
                        + " -->";
        if (body.length() > 60000) throw new ApiProblem(409, "REVIEW_PUBLICATION_TOO_LARGE");
        // Recheck live eligibility just before freezing the outbound intent.
        var second =
                ReviewPolicy.decide(
                        result, snapshot, github.get(path), collector.ci(repo, head), actor, mode);
        if (!decision.action().equals(second.action()))
            throw new ApiProblem(409, "REVIEW_ELIGIBILITY_CHANGED");
        lease.run();
        var intent =
                store.authorized(
                        p,
                        "reviews:publish",
                        () -> {
                            lease.run();
                            store.requireJava(p, repo);
                            store.noUncertain(repo, number);
                            var current = store.owned(p, eventId);
                            store.requirePublicationEvent(p,current);
                            if (!"DONE".equals(current.get("state")))
                                throw new ApiProblem(409, "REVIEW_NOT_PUBLISHABLE");
                            if (!store.latest(p, current))
                                throw new ApiProblem(409, "REVIEW_SUPERSEDED");
                            String restriction = (String) store.config(p, repo).get("publication");
                            if ("advice_only".equals(restriction)
                                    || "comment_only".equals(restriction)
                                            && !"COMMENT".equals(decision.action()))
                                throw new ApiProblem(403, "REVIEW_PUBLICATION_POLICY_CHANGED");
                            var prior =
                                    store.rows(
                                            "SELECT * FROM agent_review_delivery WHERE scope_key=?"
                                                + " AND repository=? AND item_number=? AND"
                                                + " head_sha=? AND action=? AND state='PUBLISHED'",
                                            ReviewStore.scope(p),
                                            repo,
                                            number,
                                            head,
                                            decision.action());
                            if (!prior.isEmpty()) return prior.getFirst();
                            JsonNode parameters =
                                    store.json.valueToTree(
                                            Map.of(
                                                    "repository",
                                                    repo,
                                                    "number",
                                                    number,
                                                    "commit_id",
                                                    head,
                                                    "event",
                                                    decision.action(),
                                                    "body",
                                                    body));
                            String task = (String) event.get("task_id");
                            var operation =
                                    tools.prepare(
                                            p,
                                            task,
                                            2,
                                            "review-delivery:" + eventId + ":" + decision.action(),
                                            new TaskDeliveryTools.Request(
                                                    "github_review_submit",
                                                    "1",
                                                    decision.action(),
                                                    repo,
                                                    parameters));
                            String op = (String) operation.get("operation_id");
                            tools.start(p, task, 2, op);
                            String id = UUID.randomUUID().toString();
                            store.db.update(
                                    "INSERT INTO"
                                        + " agent_review_delivery(delivery_id,scope_key,repository,item_number,event_id,head_sha,action,body,author_id,state,operation_id,updated_at)"
                                        + " VALUES(?,?,?,?,?,?,?,?,?,'SUBMITTING',?,?)",
                                    id,
                                    ReviewStore.scope(p),
                                    repo,
                                    number,
                                    eventId,
                                    head,
                                    decision.action(),
                                    body,
                                    actor,
                                    op,
                                    store.now());
                            store.audit(
                                    p,
                                    "PUBLICATION_INTENT",
                                    id,
                                    Map.of(
                                            "action",
                                            decision.action(),
                                            "reason",
                                            decision.reason(),
                                            "body_hash",
                                            ApiAccess.hash(body),"authority",store.nativePublication(p)?"original_native_deployment_and_frozen_current_acl":"public_reviews_publish_scope"));
                            return store.rows(
                                            "SELECT * FROM agent_review_delivery WHERE"
                                                    + " delivery_id=?",
                                            id)
                                    .getFirst();
                        });
        if ("PUBLISHED".equals(intent.get("state"))) {
            followups.evaluated(p, eventId, captured.fingerprint());
            return publicReceipt(intent, true);
        }
        try {
            JsonNode receipt =
                    github.post(
                            path + "/reviews",
                            store.json.valueToTree(
                                    Map.of(
                                            "commit_id",
                                            head,
                                            "event",
                                            decision.action(),
                                            "body",
                                            body)));
            if (!matches(intent, receipt))
                throw new ApiProblem(502, "REVIEW_RECEIPT_REQUIRES_RECONCILIATION");
            var recorded = record(p, intent, receipt);
            followups.evaluated(p, eventId, captured.fingerprint());
            return recorded;
        } catch (RuntimeException uncertain) {
            store.tx.execute(
                    s -> {
                        store.db.update(
                                "UPDATE agent_review_delivery SET state='UNKNOWN',updated_at=?"
                                        + " WHERE delivery_id=? AND state='SUBMITTING'",
                                store.now(),
                                intent.get("delivery_id"));
                        if (reconciliations != null && intent.get("operation_id") != null)
                            reconciliations.enqueue(
                                    (String) intent.get("operation_id"),
                                    p.clientId(),
                                    ReviewDeliveryReconciler.TOOL_KEY);
                        return null;
                    });
            throw uncertain;
        }
    }

    static boolean matches(Map<String, Object> intent, JsonNode review) {
        String expected =
                switch ((String) intent.get("action")) {
                    case "APPROVE" -> "APPROVED";
                    case "REQUEST_CHANGES" -> "CHANGES_REQUESTED";
                    default -> "COMMENTED";
                };
        return review.path("id").asLong() > 0
                && review.path("html_url").isTextual()
                && !review.path("html_url").asText().isBlank()
                && Objects.equals(intent.get("body"), review.path("body").asText())
                && Objects.equals(intent.get("head_sha"), review.path("commit_id").asText())
                && ((Number) intent.get("author_id")).longValue()
                        == review.path("user").path("id").asLong()
                && expected.equals(review.path("state").asText());
    }

    /**
     * Read-only remote lookup. Absence, pagination limits and identity mismatch never clear an
     * intent.
     */
    public Map<String, Object> reconcile(ApiAccess.Principal p, String eventId) {
        var event = store.authorized(p, "reviews:publish", () -> {
            var e = store.owned(p, eventId);
            if (!store.rows("SELECT d.delivery_id FROM agent_review_delivery d JOIN agent_review_delivery_hold h ON h.delivery_id=d.delivery_id WHERE d.repository=? AND d.item_number=?", e.get("repository"), e.get("item_number")).isEmpty())
                throw new ApiProblem(409, "REVIEW_INTENT_QUARANTINED");
            return e;
        });
        String repo = (String) event.get("repository");
        long number = ((Number) event.get("item_number")).longValue();
        var pending =
                store.rows(
                        "SELECT * FROM agent_review_delivery WHERE scope_key=? AND repository=? AND"
                                + " item_number=? AND state IN ('SUBMITTING','UNKNOWN')",
                        ReviewStore.scope(p),
                        repo,
                        number);
        if (pending.isEmpty()) return Map.of("state", "NO_UNCERTAIN_DELIVERIES", "matched", 0);
        long actor = github.get("/user").path("id").asLong();
        if (pending.stream().anyMatch(i -> ((Number) i.get("author_id")).longValue() != actor))
            throw new ApiProblem(409, "REVIEW_RECONCILIATION_ACTOR_MISMATCH");
        List<JsonNode> receipts = new ArrayList<>();
        boolean complete = false;
        for (int page = 1; page <= 10; page++) {
            JsonNode values =
                    github.get(
                            "/repos/"
                                    + repo
                                    + "/pulls/"
                                    + number
                                    + "/reviews?per_page=100&page="
                                    + page);
            if (!values.isArray())
                throw new ApiProblem(502, "REVIEW_INVALID_RECONCILIATION_RESPONSE");
            values.forEach(receipts::add);
            if (values.size() < 100) {
                complete = true;
                break;
            }
        }
        // Do not partially settle an incomplete scan; the whole result remains auditably uncertain.
        if (!complete) throw new ApiProblem(409, "REVIEW_RECONCILIATION_INCOMPLETE");
        int matched = 0;
        for (var intent : pending) {
            var found = receipts.stream().filter(r -> matches(intent, r)).toList();
            if (found.size() > 1) throw new ApiProblem(409, "REVIEW_MULTIPLE_MATCHING_RECEIPTS");
            if (found.size() == 1) {
                record(p, intent, found.getFirst());
                matched++;
            }
        }
        return Map.of(
                "state",
                matched == pending.size() ? "RECONCILED" : "UNKNOWN",
                "matched",
                matched,
                "remaining",
                pending.size() - matched);
    }

    private Map<String, Object> record(
            ApiAccess.Principal p, Map<String, Object> intent, JsonNode review) {
        return store.authorized(
                p,
                "reviews:publish",
                () -> {
                    store.lockConsumer((String) intent.get("repository"));
                    store.owned(p, (String) intent.get("event_id"));
                    if (!matches(intent, review))
                        throw new ApiProblem(409, "REVIEW_RECEIPT_MISMATCH");
                    if (intent.get("operation_id") != null) {
                        var e = store.owned(p, (String) intent.get("event_id"));
                        tools.receipt(
                                p,
                                (String) e.get("task_id"),
                                2,
                                (String) intent.get("operation_id"),
                                store.json.valueToTree(
                                        Map.of(
                                                "external_id",
                                                review.path("id").asText(),
                                                "url",
                                                review.path("html_url").asText())));
                    }
                    store.db.update(
                            "UPDATE agent_review_delivery SET"
                                    + " state='PUBLISHED',review_id=?,url=?,updated_at=? WHERE"
                                    + " delivery_id=? AND scope_key=?",
                            review.path("id").asLong(),
                            review.path("html_url").asText(),
                            store.now(),
                            intent.get("delivery_id"),
                            ReviewStore.scope(p));
                    store.audit(
                            p,
                            "PUBLICATION_RECEIPT",
                            (String) intent.get("delivery_id"),
                            Map.of(
                                    "review_id",
                                    review.path("id").asLong(),
                                    "body_hash",
                                    ApiAccess.hash((String) intent.get("body"))));
                    return publicReceipt(
                            store.rows(
                                            "SELECT * FROM agent_review_delivery WHERE"
                                                    + " delivery_id=?",
                                            intent.get("delivery_id"))
                                    .getFirst(),
                            false);
                });
    }

    private Map<String, Object> publicReceipt(Map<String, Object> r, boolean replayed) {
        return Map.of(
                "state",
                r.get("state"),
                "action",
                r.get("action"),
                "review_id",
                r.get("review_id"),
                "url",
                r.get("url"),
                "replayed",
                replayed);
    }
}
