package org.streamagent.domain.review;

import org.streamagent.domain.access.*;
import org.streamagent.infrastructure.resources.GitResourceProvider;

import java.util.*;

/** Preparation only: never handles a dispatch, model outcome or publication uncertainty. */
final class ReviewPreparationFailures {
    private final ReviewStore store;

    ReviewPreparationFailures(ReviewStore store) {
        this.store = store;
    }

    static final long[] DELAYS = {30000, 120000, 600000};

    static boolean temporary(RuntimeException e) {
        if (e instanceof IllegalStateException
                && Set.of(
                                "resource reader busy",
                                "resource read timed out",
                                "resource read unavailable")
                        .contains(Objects.toString(e.getMessage(), ""))) return true;
        return e instanceof ApiProblem p
                && Set.of(
                                "REVIEW_SOURCE_CACHE_BUSY",
                                "REVIEW_SOURCE_FETCH_TIMEOUT",
                                "REVIEW_SOURCE_FETCH_FAILED",
                                "REVIEW_GITHUB_HTTP_FAILURE",
                                "REVIEW_GITHUB_INTERRUPTED",
                                "RATE_LIMITED",
                                "REQUEST_LIMITED",
                                "CONTEXT_STORAGE_LIMITED")
                        .contains(p.code);
    }

    static boolean recognized(RuntimeException e) {
        if (Thread.currentThread().isInterrupted()) return false;
        var seen = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        Throwable cause = e;
        for (int depth = 0; cause != null; depth++, cause = cause.getCause()) {
            if (depth == 32 || !seen.add(cause)) return false;
            if (cause instanceof org.springframework.dao.DataAccessException
                    || cause instanceof org.springframework.transaction.TransactionException
                    || cause instanceof SecurityException
                    || cause instanceof org.springframework.security.core.AuthenticationException
                    || cause instanceof org.springframework.security.access.AccessDeniedException
                    || cause instanceof java.util.concurrent.CancellationException
                    || cause instanceof InterruptedException
                    || cause instanceof ApiProblem p
                            && (p.status == 401
                                    || p.status == 403
                                    || Set.of(
                                                    "REVIEW_GITHUB_INTERRUPTED",
                                                    "REVIEW_LEASE_LOST",
                                                    "SCHEDULE_LEASE_LOST")
                                            .contains(p.code))) return false;
            if (cause != e
                    && !(cause instanceof java.io.IOException
                            || cause instanceof java.util.concurrent.TimeoutException))
                return false;
        }
        if (temporary(e)) return true;
        if (e instanceof ApiProblem p)
            return Set.of(
                            "REVIEW_EVIDENCE_BUDGET_EXCEEDED",
                            "REVIEW_CONTEXT_BUDGET_EXCEEDED",
                            "REVIEW_PINNED_RESOURCE_REQUIRED",
                            "REVIEW_SOURCE_SCOPE_DENIED",
                            "REVIEW_FROZEN_SOURCE_NOT_PREPARABLE",
                            "REVIEW_ORIGINAL_RESOURCE_SOURCE_UNAVAILABLE",
                            "REVIEW_RESOURCE_TOOLS_NOT_AUTHORIZED",
                            "REVIEW_SOURCE_PATH_UNSAFE",
                            "REVIEW_SOURCE_IDENTITY_UNSAFE",
                            "REVIEW_SOURCE_CLOSED",
                            "REVIEW_SOURCE_DRAFT",
                            "REVIEW_EXPECTED_HEAD_MISMATCH",
                            "REVIEW_EXPECTED_BASE_MISMATCH",
                            "REVIEW_INVALID_SOURCE_STATUS",
                            "REVIEW_HEAD_ALREADY_PUBLISHED",
                            "REVIEW_SOURCE_NOT_BARE",
                            "REVIEW_SOURCE_CACHE_UNAVAILABLE",
                            "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                            "REVIEW_SOURCE_CONFIG_UNSAFE",
                            "REVIEW_SOURCE_OBJECTS_INCOMPLETE",
                            "REVIEW_SOURCE_COMMAND_FAILED",
                            "RESOURCE_SOURCE_NOT_FOUND",
                            "RESOURCE_SOURCE_UNAVAILABLE",
                            "RESOURCE_SOURCE_MISMATCH",
                            "RESOURCE_COMPARISON_TOO_LARGE",
                            "REVIEW_GITHUB_FORBIDDEN",
                            "REVIEW_GITHUB_RESPONSE_TOO_LARGE",
                            "REVIEW_GITHUB_INVALID_JSON")
                    .contains(p.code);
        return e instanceof GitResourceProvider.ReadFailure
                || e instanceof IllegalArgumentException
                        && Set.of(
                                        "resource cache unavailable",
                                        "resource tree budget exceeded",
                                        "resource is not UTF-8 text",
                                        "resource version is not a commit",
                                        "resource content unavailable or over budget",
                                        "full immutable resource version required",
                                        "invalid resource path")
                                .contains(Objects.toString(e.getMessage(), ""));
    }

    static Map<String, Object> skipped(String id) {
        return Map.of(
                "event_id", id, "state", "PREPARATION_SKIPPED", "diagnostic", "NEWER_EVIDENCE");
    }

    Map<String, Object> stale(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:read",
                () -> {
                    var e = store.owned(p, id);
                    store.requireJava(p, (String) e.get("repository"));
                    store.noUncertain(
                            (String) e.get("repository"),
                            ((Number) e.get("item_number")).longValue());
                    return e.get("task_id") == null
                                    && e.get("import_id") == null
                                    && !"UNKNOWN".equals(e.get("state"))
                                    && !store.latest(p, e)
                            ? skipped(id)
                            : null;
                });
    }

    /** Contain only an identified pre-dispatch evidence fault; never rewrite frozen history. */
    Map<String, Object> handle(
            ApiAccess.Principal p, ReviewStore.Claim claim, RuntimeException error) {
        if (!recognized(error)) throw error;
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    var e = store.leased(p, claim);
                    if (e.get("import_id") != null || e.get("task_id") != null) throw error;
                    store.noUncertain(
                            (String) e.get("repository"),
                            ((Number) e.get("item_number")).longValue());
                    if (!store.latest(p, e)) return skipped(claim.eventId());
                    if (!store.rows(
                                            "SELECT event_id FROM agent_review_execution WHERE"
                                                    + " event_id=?",
                                            claim.eventId())
                                    .isEmpty()
                            || !store.rows(
                                            "SELECT event_id FROM agent_review_recovery WHERE"
                                                    + " event_id=?",
                                            claim.eventId())
                                    .isEmpty())
                        return Map.of(
                                "event_id",
                                claim.eventId(),
                                "state",
                                "PREPARATION_BLOCKED",
                                "diagnostic",
                                "FROZEN_PREPARATION_REQUIRES_ATTENTION");
                    return record(p, claim, error);
                });
    }

    boolean due(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:read",
                () -> {
                    store.owned(p, id);
                    var rows =
                            store.rows(
                                    "SELECT status,due_at FROM agent_review_preparation_failure"
                                            + " WHERE event_id=? AND scope_key=?",
                                    id,
                                    ReviewStore.scope(p));
                    return rows.isEmpty()
                            || !"HELD".equals(rows.getFirst().get("status"))
                                    && ((Number) rows.getFirst().get("due_at")).longValue()
                                            <= store.now();
                });
    }

    Map<String, Object> record(
            ApiAccess.Principal p, ReviewStore.Claim claim, RuntimeException error) {
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    var e = store.leased(p, claim);
                    String id = claim.eventId();
                    if (e.get("import_id") != null
                            || e.get("task_id") != null
                            || !store.latest(p, e)
                            || !store.rows(
                                            "SELECT event_id FROM agent_review_execution WHERE"
                                                    + " event_id=?",
                                            id)
                                    .isEmpty()
                            || !store.rows(
                                            "SELECT event_id FROM agent_review_recovery WHERE"
                                                    + " event_id=?",
                                            id)
                                    .isEmpty()) throw error;
                    store.noUncertain(
                            (String) e.get("repository"),
                            ((Number) e.get("item_number")).longValue());
                    var rows =
                            store.rows(
                                    "SELECT * FROM agent_review_preparation_failure WHERE"
                                            + " event_id=? FOR UPDATE",
                                    id);
                    String lease = ApiAccess.hash(claim.token());
                    if (!rows.isEmpty() && lease.equals(rows.getFirst().get("last_lease")))
                        return store.view(p, id);
                    int attempts =
                            rows.isEmpty()
                                    ? 1
                                    : ((Number) rows.getFirst().get("attempts")).intValue() + 1;
                    boolean retry = temporary(error) && attempts <= DELAYS.length;
                    long due = retry ? store.now() + DELAYS[attempts - 1] : 0;
                    String code =
                            error instanceof ApiProblem x
                                    ? x.code
                                    : error instanceof GitResourceProvider.ReadFailure x
                                            ? (x.overBudget
                                                    ? "RESOURCE_OUTPUT_TOO_LARGE"
                                                    : "RESOURCE_COMMAND_FAILED")
                                            : error instanceof IllegalStateException
                                                    ? "RESOURCE_READ_TEMPORARILY_UNAVAILABLE"
                                                    : "RESOURCE_INVALID_ARGUMENT";
                    String reason = ReviewFailureDetails.describe(error);
                    if (reason.length() > 1800) reason = reason.substring(0, 1800);
                    String fingerprint = ApiAccess.hash((String) e.get("snapshot_json"));
                    if (rows.isEmpty())
                        store.db.update(
                                "INSERT INTO"
                                    + " agent_review_preparation_failure(event_id,scope_key,status,attempts,due_at,error_code,reason,snapshot_hash,last_lease,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                                id,
                                ReviewStore.scope(p),
                                retry ? "RETRY" : "HELD",
                                attempts,
                                due,
                                code,
                                reason,
                                fingerprint,
                                lease,
                                store.now());
                    else
                        store.db.update(
                                "UPDATE agent_review_preparation_failure SET"
                                    + " status=?,attempts=?,due_at=?,error_code=?,reason=?,last_lease=?,updated_at=?"
                                    + " WHERE event_id=?",
                                retry ? "RETRY" : "HELD",
                                attempts,
                                due,
                                code,
                                reason,
                                lease,
                                store.now(),
                                id);
                    store.db.update(
                            "UPDATE agent_review_event SET state=?,diagnostic=?,updated_at=? WHERE"
                                    + " event_id=?",
                            retry ? "PENDING" : "PREPARATION_HELD",
                            retry ? "PREPARATION_RETRY_WAIT" : "PREPARATION_NEEDS_ATTENTION",
                            store.now(),
                            id);
                    store.audit(
                            p,
                            "PREPARATION_REJECTED",
                            id,
                            Map.of(
                                    "code",
                                    code,
                                    "reason",
                                    reason,
                                    "attempts",
                                    attempts,
                                    "retry_at",
                                    due,
                                    "status",
                                    retry ? "RETRY" : "HELD"));
                    return store.view(p, id);
                });
    }

    Map<String, Object> resume(ApiAccess.Principal p, Map<String, Object> e) {
        String id = (String) e.get("event_id");
        if (e.get("task_id") != null
                || e.get("import_id") != null
                || !store.rows("SELECT event_id FROM agent_review_execution WHERE event_id=?", id)
                        .isEmpty()) throw new ApiProblem(409, "REVIEW_PREPARATION_RESUME_UNSAFE");
        requireHeld(p, e);
        store.db.update(
                "UPDATE agent_review_preparation_failure SET status='READY',due_at=0,updated_at=?"
                        + " WHERE event_id=?",
                store.now(),
                id);
        store.db.update(
                "UPDATE agent_review_event SET"
                        + " state='PENDING',diagnostic='PREPARATION_RESUMED',updated_at=? WHERE"
                        + " event_id=?",
                store.now(),
                id);
        return Map.of("event_id", id, "status", "PENDING", "new_tasks", 0);
    }

    Map<String, Object> requireHeld(ApiAccess.Principal p, Map<String, Object> e) {
        var rows =
                store.rows(
                        "SELECT * FROM agent_review_preparation_failure WHERE event_id=? AND"
                                + " scope_key=? FOR UPDATE",
                        e.get("event_id"),
                        ReviewStore.scope(p));
        if (rows.isEmpty()
                || !"HELD".equals(rows.getFirst().get("status"))
                || !ApiAccess.hash((String) e.get("snapshot_json"))
                        .equals(rows.getFirst().get("snapshot_hash")))
            throw new ApiProblem(409, "REVIEW_PREPARATION_CHANGED");
        return rows.getFirst();
    }
}
