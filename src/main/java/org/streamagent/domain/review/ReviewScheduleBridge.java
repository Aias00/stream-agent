package org.streamagent.domain.review;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** One bounded tick under ApplicationSchedules. No second timer, executor, or auto-registration. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewScheduleBridge {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(ReviewScheduleBridge.class);

    private static String safeCode(RuntimeException failure) {
        if (failure instanceof ApiProblem p
                && Set.of(
                                "QUEUE_LIMITED",
                                "EXECUTION_QUEUE_LIMITED",
                                "RATE_LIMITED",
                                "REQUEST_LIMITED",
                                "REVIEW_UNKNOWN_ACCEPTANCE_REQUIRES_RECONCILIATION",
                                "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                                "REVIEW_PINNED_RESOURCE_REQUIRED",
                                "CONTEXT_STORAGE_LIMITED",
                                "WORK_EXECUTION_ACTIVE",
                                "WORK_REPORT_REQUIRED",
                                "WORK_AWAITING_INPUT",
                                "REVIEW_NOT_CLAIMABLE",
                                "REVIEW_OPERATOR_PAUSED",
                                "WORK_NOT_OPEN",
                                "WORK_STALE_ATTEMPT",
                                "REVIEW_GITHUB_FORBIDDEN",
                                "REVIEW_GITHUB_HTTP_FAILURE",
                                "REVIEW_GITHUB_RESPONSE_TOO_LARGE",
                                "REVIEW_GITHUB_INVALID_JSON",
                                "REVIEW_GITHUB_INTERRUPTED",
                                "REVIEW_GITHUB_TRANSPORT_UNKNOWN",
                                "REVIEW_FROZEN_SOURCE_NOT_PREPARABLE",
                                "REVIEW_INVALID_ACTOR",
                                "REVIEW_ORIGINAL_ACTOR_CHANGED",
                                "REVIEW_HEAD_CHANGED",
                                "REVIEW_BASE_CHANGED",
                                "REVIEW_PR_CLOSED",
                                "REVIEW_REQUIRES_INPUT",
                                "REVIEW_ADVICE_ONLY")
                        .contains(p.code)) return p.code;
        return failure instanceof ApiProblem
                ? "OTHER_API_PROBLEM"
                : failure instanceof org.springframework.dao.DataAccessException
                        ? "DATABASE_ERROR"
                        : failure instanceof NullPointerException
                                ? "NULL_POINTER"
                                : failure instanceof IllegalArgumentException
                                        ? "INVALID_ARGUMENT"
                                        : failure instanceof IllegalStateException
                                                ? "INVALID_STATE"
                                                : "NON_API_RUNTIME";
    }

    private final ApplicationSchedules schedules;
    private final ReviewStore store;
    private final ReviewCollector collector;
    private final ReviewBusiness business;
    private final ReviewPublisher publisher;
    private final ReviewFollowups followups;
    private final ReviewLifecycle lifecycle;
    private final ReviewAdmission admission;
    private final ReviewRetention retention;
    private final ReviewProblems problems;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<ClosedPrEvidenceRetention>
            closedPrRetention;

    public ReviewScheduleBridge(
            ApplicationSchedules schedules,
            ReviewStore store,
            ReviewCollector collector,
            ReviewBusiness business,
            ReviewPublisher publisher,
            ReviewFollowups followups,
            ReviewLifecycle lifecycle,
            ReviewAdmission admission,
            ReviewRetention retention,
            ReviewProblems problems) {
        this.schedules = schedules;
        this.store = store;
        this.collector = collector;
        this.business = business;
        this.publisher = publisher;
        this.followups = followups;
        this.lifecycle = lifecycle;
        this.admission = admission;
        this.retention = retention;
        this.problems = problems;
    }

    public Map<String, Object> tick(
            ApiAccess.Principal p, String repo, String claimToken, boolean publish) {
        return tick(p, p, repo, claimToken, publish);
    }

    public Map<String, Object> tick(
            ApiAccess.Principal scheduler,
            ApiAccess.Principal p,
            String repo,
            String claimToken,
            boolean publish) {
        if (!scheduler.clientId().equals(p.clientId())
                || !scheduler.businessTenant().equals(p.businessTenant())
                || !scheduler.businessSubject().equals(p.businessSubject()))
            throw new ApiProblem(403, "REVIEW_SCHEDULE_IDENTITY_DENIED");
        String canonical = ReviewStore.repository(repo);
        store.authorized(
                p,
                "reviews:write",
                () -> {
                    store.requireJava(p, canonical);
                    return null;
                });
        // The native timer uses the audited original identity adapter; public callers still
        // require reviews:publish. Do not bypass the adapter with a raw key-scope check.
        if (publish) store.authorized(p, "reviews:publish", () -> null);
        var lease = schedules.claim(scheduler, List.of("reviews:" + canonical), claimToken);
        if (!lease.containsKey("run_id")) return Map.of("state", "IDLE", "schedule", lease);
        String run = (String) lease.get("run_id"), token = (String) lease.get("lease_token");
        int admitted = 0, advanced = 0;
        List<Map<String, Object>> outcomes = new ArrayList<>();
        String stage = "INTAKE";
        String currentEvent = "NONE";
        try {
            var snapshots =
                    admission.intake(p, canonical)
                            ? (scheduler.keyId().equals(p.keyId())
                                    ? collector.collect(canonical)
                                    : collector.collectRecent(
                                            canonical,
                                            () ->
                                                    schedules.updateRun(
                                                            scheduler, run, token, true, null,
                                                            null)))
                            : List.<com.fasterxml.jackson.databind.JsonNode>of();
            stage = "ADMIT";
            for (var snapshot : snapshots) {
                schedules.updateRun(scheduler, run, token, true, null, null);
                business.admit(p, snapshot);
                admitted++;
            }
            stage = "LIFECYCLE";
            outcomes.addAll(
                    lifecycle.maintain(
                            p,
                            canonical,
                            () -> schedules.updateRun(scheduler, run, token, true, null, null)));
            stage = "CANDIDATES";
            for (var event : admission.candidates(p, canonical)) {
                schedules.updateRun(scheduler, run, token, true, null, null);
                String id = (String) event.get("event_id");
                currentEvent = id;
                stage = "ADVANCE";
                try {
                    outcomes.add(
                            business.advance(
                                    p,
                                    id,
                                    () ->
                                            schedules.updateRun(
                                                    scheduler, run, token, true, null, null)));
                    advanced++;
                } catch (ApiProblem deferred) {
                    if (!Set.of(
                                    "WORK_EXECUTION_ACTIVE",
                                    "WORK_REPORT_REQUIRED",
                                    "WORK_AWAITING_INPUT",
                                    "REVIEW_NOT_CLAIMABLE",
                                    "REVIEW_OPERATOR_PAUSED",
                                    "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                                    "WORK_NOT_OPEN",
                                    "CONTEXT_STORAGE_LIMITED",
                                    "REVIEW_PINNED_RESOURCE_REQUIRED",
                                    "WORK_STALE_ATTEMPT",
                                    "QUEUE_LIMITED",
                                    "EXECUTION_QUEUE_LIMITED",
                                    "RATE_LIMITED",
                                    "REQUEST_LIMITED")
                            .contains(deferred.code)) throw deferred;
                    try {
                        LOG.info(
                                "review_tick_deferred run={} event={} category={}",
                                run.matches("[0-9a-fA-F-]{36}") ? run : "NONE",
                                id.matches("[0-9a-fA-F-]{36}") ? id : "NONE",
                                safeCode(deferred));
                    } catch (RuntimeException unavailable) {
                        /* best effort */
                    }
                    outcomes.add(
                            Map.of(
                                    "event_id",
                                    id,
                                    "state",
                                    "DEFERRED",
                                    "error_code",
                                    deferred.code));
                }
            }
            currentEvent = "NONE";
            stage = "PUBLICATION_SELECT";
            if (publish) {
                for (var event :
                        store.authorized(
                                p,
                                "reviews:read",
                                () ->
                                        store.rows(
                                                "SELECT e.event_id FROM agent_review_event e WHERE"
                                                    + " e.scope_key=? AND e.repository=? AND"
                                                    + " e.import_id IS NULL AND e.state='DONE' AND"
                                                    + " e.kind='PR' AND (?=FALSE OR (e.created_at>?"
                                                    + " AND e.source='GITHUB' AND"
                                                    + " JSON_UNQUOTE(JSON_EXTRACT(e.snapshot_json,'$.review_configuration.publication'))='gated'"
                                                    + " AND NOT EXISTS (SELECT 1 FROM"
                                                    + " agent_review_delivery d WHERE"
                                                    + " d.repository=e.repository AND"
                                                    + " d.item_number=e.item_number AND (d.state IN"
                                                    + " ('UNKNOWN','SUBMITTING') OR d.delivery_id"
                                                    + " IN (SELECT delivery_id FROM"
                                                    + " agent_review_delivery_hold))))) AND NOT"
                                                    + " EXISTS (SELECT 1 FROM agent_review_event n"
                                                    + " WHERE n.scope_key=e.scope_key AND"
                                                    + " n.repository=e.repository AND"
                                                    + " n.item_number=e.item_number AND"
                                                    + " n.created_at>e.created_at) ORDER BY"
                                                    + " COALESCE((SELECT MAX(a.created_at) FROM"
                                                    + " agent_review_audit a WHERE"
                                                    + " a.scope_key=e.scope_key AND"
                                                    + " a.entity_id=e.event_id AND"
                                                    + " a.action='PUBLICATION_CHECK'),0),"
                                                    + " e.updated_at,e.event_id LIMIT 4",
                                                ReviewStore.scope(p),
                                                canonical,
                                                store.nativePublication(p),
                                                store.publicationAfter()))) {
                    schedules.updateRun(scheduler, run, token, true, null, null);
                    String id = (String) event.get("event_id");
                    currentEvent = id;
                    stage = "PUBLICATION";
                    // A completed/cached/held old review must not occupy the
                    // same bounded slots forever. Record selection durably;
                    // eligibility, uncertainty and idempotency stay with the
                    // existing publisher and are rechecked on every visit.
                    store.authorized(
                            p,
                            "reviews:write",
                            () -> {
                                store.owned(p, id);
                                store.audit(
                                        p, "PUBLICATION_CHECK", id, Map.of("schedule_run_id", run));
                                return null;
                            });
                    try {
                        outcomes.add(
                                publisher.publish(
                                        p,
                                        id,
                                        () ->
                                                schedules.updateRun(
                                                        scheduler, run, token, true, null, null)));
                    } catch (ApiProblem held) {
                        if (!store.nativePublication(p)) throw held;
                        try {
                            LOG.info(
                                    "review_tick_publication_held run={} event={} category={}",
                                    run.matches("[0-9a-fA-F-]{36}") ? run : "NONE",
                                    id.matches("[0-9a-fA-F-]{36}") ? id : "NONE",
                                    safeCode(held));
                        } catch (RuntimeException unavailable) {
                            /* best effort */
                        }
                        outcomes.add(
                                Map.of(
                                        "event_id",
                                        id,
                                        "state",
                                        "PUBLICATION_HELD",
                                        "error_code",
                                        held.code));
                    }
                }
            }
            currentEvent = "NONE";
            stage = "FOLLOWUPS";
            schedules.updateRun(scheduler, run, token, true, null, null);
            outcomes.addAll(
                    followups.maintain(
                            p,
                            canonical,
                            () -> schedules.updateRun(scheduler, run, token, true, null, null)));
            stage = "RETENTION";
            outcomes.addAll(
                    retention.maintain(
                            p,
                            canonical,
                            () -> schedules.updateRun(scheduler, run, token, true, null, null)));
            // Passive cleanup failure must not fail the normal review or change lifecycle state.
            if (closedPrRetention != null && closedPrRetention.getIfAvailable() != null) {
                try {
                    closedPrRetention
                            .getObject()
                            .maintain(
                                    p,
                                    canonical,
                                    () ->
                                            schedules.updateRun(
                                                    scheduler, run, token, true, null, null));
                } catch (RuntimeException unavailable) {
                    /* next bounded tick retries */
                }
            }
            stage = "PROBLEMS";
            outcomes.addAll(
                    problems.flush(
                            p,
                            canonical,
                            () -> schedules.updateRun(scheduler, run, token, true, null, null)));
            stage = "COMPLETE";
            long attention =
                    outcomes.stream()
                            .filter(
                                    o ->
                                            "PREPARATION_HELD".equals(o.get("state"))
                                                    || "PREPARATION_BLOCKED".equals(o.get("state"))
                                                    || "PREPARATION_RETRY_WAIT"
                                                            .equals(o.get("diagnostic")))
                            .count();
            schedules.updateRun(
                    scheduler,
                    run,
                    token,
                    false,
                    true,
                    attention > 0 ? "COMPLETED_WITH_PREPARATION_ERRORS" : "OK");
            return Map.of(
                    "state",
                    "COMPLETED",
                    "run_id",
                    run,
                    "admitted",
                    admitted,
                    "advanced",
                    advanced,
                    "outcomes",
                    outcomes);
        } catch (RuntimeException failure) {
            // Only fixed stages/codes and UUIDs; never exception messages, payloads or URLs.
            String safeEvent = currentEvent.matches("[0-9a-fA-F-]{36}") ? currentEvent : "NONE";
            String safeRun = run.matches("[0-9a-fA-F-]{36}") ? run : "NONE";
            try {
                LOG.warn(
                        "review_tick_failure run={} stage={} event={} category={}",
                        safeRun,
                        stage,
                        safeEvent,
                        safeCode(failure));
                LOG.warn(
                        "review_tick_failure_detail run={} stage={} event={} {}",
                        safeRun,
                        stage,
                        safeEvent,
                        ReviewFailureDetails.describe(failure));
            } catch (RuntimeException unavailable) {
                /* Diagnostics must not alter scheduler settlement. */
            }
            // Schedule UNKNOWN/lost leases remain under the existing scheduler's BLOCK policy.
            try {
                schedules.updateRun(scheduler, run, token, false, false, "REVIEW_TICK_FAILED");
            } catch (RuntimeException lostLease) {
                failure.addSuppressed(lostLease);
            }
            throw failure;
        }
    }
}
