package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.access.DeliveryReconciler;

import java.util.*;

/**
 * Read-only GitHub PR review delivery reconciler. Queries GitHub GET endpoints only, verifies exact
 * receipt match via {@link ReviewPublisher#matches}, and never re-issues POST requests.
 */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public final class ReviewDeliveryReconciler implements DeliveryReconciler {
    public static final String TOOL_KEY = "github_review_submit@1";
    private final ReviewStore store;
    private final ReviewGitHub github;

    public ReviewDeliveryReconciler(ReviewStore store, ReviewGitHub github) {
        this.store = Objects.requireNonNull(store);
        this.github = Objects.requireNonNull(github);
    }

    @Override
    public String toolKey() {
        return TOOL_KEY;
    }

    @Override
    public Outcome reconcile(Context ctx) {
        var deliveries =
                store.rows(
                        "SELECT * FROM agent_review_delivery WHERE operation_id=?",
                        ctx.operationId());
        if (deliveries.isEmpty()) return new Outcome.Hold("REVIEW_DELIVERY_NOT_FOUND");
        if (deliveries.size() > 1) return new Outcome.Hold("REVIEW_DELIVERY_AMBIGUOUS");
        var intent = deliveries.getFirst();
        if (intent.get("import_id") != null)
            return new Outcome.Hold("IMPORTED_REVIEW_IS_READ_ONLY");
        String repo = (String) intent.get("repository");
        long number = ((Number) intent.get("item_number")).longValue();
        String deliveryId = (String) intent.get("delivery_id");
        if (isHeld(repo, number, deliveryId)) return new Outcome.Hold("REVIEW_INTENT_QUARANTINED");
        var consumers =
                store.rows("SELECT owner FROM agent_review_consumer WHERE repository=?", repo);
        if (consumers.isEmpty() || !"JAVA".equals(consumers.getFirst().get("owner")))
            return new Outcome.Hold("REVIEW_CONSUMER_NOT_JAVA");
        if (repo == null || !repo.equals(ctx.resource()))
            return new Outcome.Hold("REVIEW_RESOURCE_MISMATCH");
        String state = (String) intent.get("state");
        if ("PUBLISHED".equals(state)) {
            if (intent.get("review_id") instanceof Number reviewId
                    && reviewId.longValue() > 0
                    && intent.get("url") instanceof String url
                    && !url.isBlank())
                return new Outcome.Matched(receiptNode(reviewId.longValue(), url));
            return new Outcome.Hold("REVIEW_PUBLISHED_RECEIPT_MISSING");
        }
        if (!Set.of("SUBMITTING", "UNKNOWN").contains(state))
            return new Outcome.Hold("REVIEW_DELIVERY_STATE_UNEXPECTED");
        try {
            long actor = github.get("/user").path("id").asLong();
            if (actor <= 0) return new Outcome.RetryLater("REVIEW_INVALID_ACTOR");
            if (((Number) intent.get("author_id")).longValue() != actor)
                return new Outcome.Hold("REVIEW_RECONCILIATION_ACTOR_MISMATCH");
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
                if (values == null || !values.isArray())
                    return new Outcome.RetryLater("REVIEW_INVALID_RECONCILIATION_RESPONSE");
                values.forEach(receipts::add);
                if (values.size() < 100) {
                    complete = true;
                    break;
                }
            }
            if (!complete) return new Outcome.Hold("REVIEW_RECONCILIATION_INCOMPLETE");
            var found = receipts.stream().filter(r -> ReviewPublisher.matches(intent, r)).toList();
            if (found.size() > 1) return new Outcome.Hold("REVIEW_MULTIPLE_MATCHING_RECEIPTS");
            if (found.isEmpty()) return new Outcome.NotFound("REVIEW_REMOTE_NOT_FOUND");
            JsonNode matched = found.getFirst();
            return new Outcome.Matched(
                    receiptNode(matched.path("id").asLong(), matched.path("html_url").asText()));
        } catch (ApiProblem problem) {
            if (problem.status == 429 || problem.status >= 500)
                return new Outcome.RetryLater(problem.code);
            return new Outcome.Hold(problem.code);
        }
    }

    @Override
    public String onMatched(Context ctx, JsonNode receiptJson) {
        long reviewId;
        try {
            reviewId = Long.parseLong(receiptJson.path("external_id").asText(""));
        } catch (NumberFormatException invalid) {
            return "INVALID_DELIVERY_RECEIPT";
        }
        String url = receiptJson.path("url").asText("");
        if (reviewId <= 0 || url.isBlank()) return "INVALID_DELIVERY_RECEIPT";
        var consumers =
                store.rows(
                        "SELECT owner FROM agent_review_consumer WHERE repository=?"
                                + " FOR UPDATE SKIP LOCKED",
                        ctx.resource());
        if (consumers.isEmpty()) {
            Integer present =
                    store.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_review_consumer WHERE repository=?",
                            Integer.class,
                            ctx.resource());
            if (present == null || present == 0) return "REVIEW_CONSUMER_NOT_PREPARED";
            throw new IllegalStateException("REVIEW_CONSUMER_BUSY");
        }
        if (!"JAVA".equals(consumers.getFirst().get("owner"))) return "REVIEW_CONSUMER_NOT_JAVA";
        var deliveries =
                store.rows(
                        "SELECT * FROM agent_review_delivery WHERE operation_id=? FOR UPDATE",
                        ctx.operationId());
        if (deliveries.isEmpty()) return "REVIEW_DELIVERY_NOT_FOUND";
        if (deliveries.size() > 1) return "REVIEW_DELIVERY_AMBIGUOUS";
        var intent = deliveries.getFirst();
        if (intent.get("import_id") != null) return "IMPORTED_REVIEW_IS_READ_ONLY";
        String repo = (String) intent.get("repository");
        long number = ((Number) intent.get("item_number")).longValue();
        String deliveryId = (String) intent.get("delivery_id");
        if (!Objects.equals(repo, ctx.resource())) return "REVIEW_RESOURCE_MISMATCH";
        if (isHeld(repo, number, deliveryId)) return "REVIEW_INTENT_QUARANTINED";
        String state = (String) intent.get("state");
        if ("PUBLISHED".equals(state)) {
            if (intent.get("review_id") instanceof Number existing
                    && existing.longValue() == reviewId
                    && Objects.equals(intent.get("url"), url)) return null;
            return "REVIEW_RECEIPT_CONFLICT";
        }
        if (!Set.of("SUBMITTING", "UNKNOWN").contains(state))
            return "REVIEW_DELIVERY_STATE_UNEXPECTED";
        int updated =
                store.db.update(
                        "UPDATE agent_review_delivery SET"
                                + " state='PUBLISHED',review_id=?,url=?,updated_at=?"
                                + " WHERE delivery_id=? AND state IN ('SUBMITTING','UNKNOWN')",
                        reviewId,
                        url,
                        store.now(),
                        deliveryId);
        if (updated != 1) return "REVIEW_DELIVERY_STATE_CHANGED";
        store.auditSystem(
                (String) intent.get("scope_key"),
                "delivery-reconciler",
                "PUBLICATION_RECEIPT",
                deliveryId,
                Map.of(
                        "review_id",
                        reviewId,
                        "body_hash",
                        ApiAccess.hash((String) intent.get("body")),
                        "operation_id",
                        ctx.operationId(),
                        "reconciled",
                        true));
        return null;
    }

    private boolean isHeld(String repo, long number, String deliveryId) {
        return !store.rows(
                        "SELECT h.delivery_id FROM agent_review_delivery_hold h LEFT JOIN"
                            + " agent_review_delivery d ON d.delivery_id=h.delivery_id WHERE"
                            + " h.delivery_id=? OR (d.repository=? AND d.item_number=?) LIMIT 1",
                        deliveryId,
                        repo,
                        number)
                .isEmpty();
    }

    private JsonNode receiptNode(long reviewId, String url) {
        return store.json.valueToTree(Map.of("external_id", Long.toString(reviewId), "url", url));
    }
}
