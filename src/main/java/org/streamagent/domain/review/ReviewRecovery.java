package org.streamagent.domain.review;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Bounded technical recovery reuses WorkItems.retry and the exact accepted task request. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewRecovery {
    private static final long[] DELAYS = {30000, 120000, 600000, 1800000};
    private static final Set<String> PERMANENT =
            Set.of(
                    "MODEL_AUTH_REJECTED",
                    "MODEL_REQUEST_REJECTED",
                    "MODEL_CONTENT_FILTERED",
                    "CONTEXT_RESOURCE_DELETED");
    private final ReviewStore store;
    private final WorkItems work;
    private final ApiTasks tasks;

    public ReviewRecovery(ReviewStore store, WorkItems work, ApiTasks tasks) {
        this.store = store;
        this.work = work;
        this.tasks = tasks;
    }

    private long revision(ApiAccess.Principal p, String workId) {
        return ((Number) work.view(p, workId).get("revision")).longValue();
    }

    private static boolean contextFailure(Map<String, Object> task) {
        if ("CONTEXT_BUDGET_EXCEEDED".equals(task.get("error"))) return true;
        // Older workers persisted EXECUTION_FAILED but retained the exact structural root.
        // Inspect that evidence without rewriting the original failure or granting retry.
        if (task.get("recovery_decisions") instanceof Iterable<?> decisions)
            for (Object value : decisions)
                if (value instanceof Map<?, ?> decision
                        && "org.streamagent.domain.context.ContextBudget$Exceeded"
                                .equals(decision.get("cause_class"))) return true;
        return false;
    }

    ApiTasks.Request frozen(String id, ApiTasks.Request proposed) {
        var rows =
                store.rows(
                        "SELECT request_json FROM agent_review_execution WHERE event_id=? ORDER BY"
                                + " attempt_no LIMIT 1",
                        id);
        return rows.isEmpty()
                ? proposed
                : store.access.decode(
                        (String) rows.getFirst().get("request_json"), ApiTasks.Request.class);
    }

    void accepted(String id, String input, ApiTasks.Request request, Map<String, Object> dispatch) {
        int attempt =
                store.db.queryForObject(
                        "SELECT COALESCE(MAX(attempt_no),0)+1 FROM agent_review_execution WHERE"
                                + " event_id=?",
                        Integer.class,
                        id);
        String task = (String) ((Map<?, ?>) dispatch.get("task")).get("id");
        store.db.update(
                "INSERT INTO agent_review_execution VALUES(?,?,?,?,?,?,?)",
                id,
                attempt,
                input,
                dispatch.get("attempt_id"),
                task,
                store.encode(request),
                store.now());
    }

    void failed(ApiAccess.Principal p, Map<String, Object> e, Map<String, Object> task) {
        String state = (String) task.get("status");
        if (!("FAILED".equals(state)
                || "EXPIRED".equals(state) && "TASK_DEADLINE_EXCEEDED".equals(task.get("error"))))
            return;
        String id = (String) e.get("event_id"), workId = (String) e.get("work_id");
        if (!store.latest(p, e)) {
            store.db.update(
                    "UPDATE agent_review_event SET"
                            + " state='SUPERSEDED',diagnostic='NEWER_EVIDENCE',updated_at=? WHERE"
                            + " event_id=?",
                    store.now(),
                    id);
            return;
        }
        String code = Objects.toString(task.get("error"), "EXECUTION_FAILED");
        int retries =
                store.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_review_execution WHERE event_id=?",
                                Integer.class,
                                id)
                        - 1;
        var failure = org.streamagent.domain.execution.RecoveryDecisions.forCode(code);
        int ceiling =
                org.streamagent.domain.execution.RecoveryDecisions.recommendedSuccessorCeiling(
                        failure, DELAYS.length);
        boolean blocked =
                retries >= ceiling
                        || PERMANENT.contains(code)
                        || !org.streamagent.domain.execution.RecoveryDecisions
                                .platformAllowsSuccessor(failure);
        long due =
                blocked
                        ? 0
                        : store.now()
                                + DELAYS[retries]
                                + Integer.parseInt(
                                                ApiAccess.hash(id + ":" + retries).substring(0, 4),
                                                16)
                                        % 31000;
        if (!blocked && due >= ((Number) work.view(p, workId).get("deadline")).longValue())
            blocked = true;
        if (blocked) due = 0;
        var effects = org.streamagent.domain.execution.RecoveryDecisions.Effects.NONE;
        try {
            store.noUncertain(
                    (String) e.get("repository"), ((Number) e.get("item_number")).longValue());
        } catch (ApiProblem uncertain) {
            if (!"REVIEW_DELIVERY_RECONCILIATION_REQUIRED".equals(uncertain.code)) throw uncertain;
            effects = org.streamagent.domain.execution.RecoveryDecisions.Effects.UNKNOWN;
        }
        var decision =
                tasks.recoveryDecision(
                        p, (String) task.get("id"), !blocked, retries, ceiling, due, effects);
        blocked = !decision.retryEligible();
        due = decision.nextRetryAt();
        String status = blocked ? "BLOCKED" : "RECOVERING";
        work.recovery(
                p,
                workId,
                "review-recovery:" + e.get("task_id"),
                revision(p, workId),
                status,
                code,
                due,
                retries);
        store.db.update("DELETE FROM agent_review_recovery WHERE event_id=?", id);
        store.db.update(
                "INSERT INTO agent_review_recovery VALUES(?,?,?,?,?,?)",
                id,
                status,
                code,
                due,
                retries,
                e.get("task_id"));
        store.db.update(
                "UPDATE agent_review_event SET state=?,diagnostic=?,updated_at=? WHERE event_id=?",
                blocked ? "RECOVERY_BLOCKED" : "RECOVERING",
                code,
                store.now(),
                id);
        store.audit(
                p,
                "TECHNICAL_RECOVERY",
                id,
                Map.of(
                        "task_id",
                        e.get("task_id"),
                        "error_code",
                        code,
                        "status",
                        status,
                        "retry_at",
                        due,
                        "attempt_count",
                        retries));
    }

    /** False means leave the backoff/blocked state intact; never redispatch the old input. */
    boolean prepareDue(ApiAccess.Principal p, String id) {
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    var e = store.owned(p, id);
                    store.requireJava(p, (String) e.get("repository"));
                    e = store.owned(p, id);
                    if (!Set.of("RECOVERING", "RECOVERY_BLOCKED").contains(e.get("state")))
                        return true;
                    if (e.get("import_id") != null)
                        throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                    var row =
                            store.rows("SELECT * FROM agent_review_recovery WHERE event_id=?", id);
                    if (row.isEmpty()) throw new ApiProblem(409, "REVIEW_RECOVERY_MISSING");
                    if (!store.latest(p, e)) {
                        String workId = (String) e.get("work_id");
                        var executions =
                                store.json.valueToTree(work.view(p, workId).get("executions"));
                        if (!executions.isEmpty()
                                && e.get("task_id")
                                        .equals(
                                                executions
                                                        .get(executions.size() - 1)
                                                        .path("task_id")
                                                        .asText()))
                            work.recovery(
                                    p,
                                    workId,
                                    "review-recovery-superseded:" + id,
                                    revision(p, workId),
                                    "RESOLVED",
                                    "NONE",
                                    0,
                                    0);
                        store.db.update(
                                "UPDATE agent_review_recovery SET status='RESOLVED',retry_at=0"
                                        + " WHERE event_id=?",
                                id);
                        store.db.update(
                                "UPDATE agent_review_event SET"
                                    + " state='SUPERSEDED',diagnostic='NEWER_EVIDENCE',updated_at=?"
                                    + " WHERE event_id=?",
                                store.now(),
                                id);
                        return false;
                    }
                    if (!"RECOVERING".equals(row.getFirst().get("status"))
                            || ((Number) row.getFirst().get("retry_at")).longValue() > store.now())
                        return false;
                    successor(p, e, "review-auto-retry:" + e.get("task_id"));
                    return true;
                });
    }

    private Map<String, Object> successor(
            ApiAccess.Principal p, Map<String, Object> e, String key) {
        String id = (String) e.get("event_id"), workId = (String) e.get("work_id");
        store.noUncertain(
                (String) e.get("repository"), ((Number) e.get("item_number")).longValue());
        // Generic retry checks terminal failure, latest attempt, lineage, unknown writes and
        // attention.
        var task = tasks.view(p, (String) e.get("task_id"), 2);
        if (!("FAILED".equals(task.get("status"))
                || "EXPIRED".equals(task.get("status"))
                        && "TASK_DEADLINE_EXCEEDED".equals(task.get("error"))))
            throw new ApiProblem(409, "REVIEW_NOT_TECHNICALLY_RETRYABLE");
        if (contextFailure(task)) throw new ApiProblem(409, "REVIEW_CONTEXT_REQUIRES_NEW_EVIDENCE");
        var next = work.retry(p, workId, (String) e.get("input_id"), key, revision(p, workId));
        work.recovery(p, workId, "resolve:" + key, revision(p, workId), "RESOLVED", "NONE", 0, 0);
        store.db.update(
                "UPDATE agent_review_event SET"
                    + " input_id=?,task_id=NULL,attempt_id=NULL,state='DISPATCHING',diagnostic='TECHNICAL_SUCCESSOR_QUEUED',updated_at=?"
                    + " WHERE event_id=?",
                next.get("input_id"),
                store.now(),
                id);
        store.db.update(
                "UPDATE agent_review_recovery SET status='RESOLVED',retry_at=0 WHERE event_id=?",
                id);
        store.audit(
                p,
                "TECHNICAL_SUCCESSOR",
                id,
                Map.of("input_id", next.get("input_id"), "previous_task", e.get("task_id")));
        return Map.of(
                "event_id",
                id,
                "input_id",
                next.get("input_id"),
                "parent_input_id",
                e.get("input_id"));
    }

    public Map<String, Object> retry(ApiAccess.Principal p, String id, String key, String reason) {
        if (key == null
                || !key.matches("[A-Za-z0-9_.:-]{1,128}")
                || reason == null
                || reason.isBlank()
                || reason.length() > 2000) throw new ApiProblem(400, "INVALID_REVIEW_RETRY");
        return store.authorized(
                p,
                "reviews:control",
                () -> {
                    var e = store.owned(p, id);
                    store.requireJava(p, (String) e.get("repository"));
                    e = store.owned(p, id);
                    if (e.get("import_id") != null)
                        throw new ApiProblem(409, "IMPORTED_REVIEW_IS_READ_ONLY");
                    String command = ApiAccess.hash("technical-retry:" + key),
                            fingerprint = ApiAccess.hash(store.encode(List.of(id, reason)));
                    var old =
                            store.rows(
                                    "SELECT * FROM agent_review_command WHERE scope_key=? AND"
                                            + " key_hash=?",
                                    ReviewStore.scope(p),
                                    command);
                    if (!old.isEmpty()) {
                        if (!fingerprint.equals(old.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return store.access.decode(
                                (String) old.getFirst().get("receipt_json"), Map.class);
                    }
                    if (!Set.of("FAILED", "RECOVERING", "RECOVERY_BLOCKED")
                            .contains(e.get("state")))
                        throw new ApiProblem(409, "REVIEW_NOT_TECHNICALLY_RETRYABLE");
                    if (!store.latest(p, e)) throw new ApiProblem(409, "REVIEW_SUPERSEDED");
                    var receipt = successor(p, e, "review-retry:" + command);
                    store.db.update(
                            "INSERT INTO agent_review_command VALUES(?,?,?,?,?)",
                            ReviewStore.scope(p),
                            command,
                            fingerprint,
                            id,
                            store.encode(receipt));
                    store.audit(
                            p,
                            "OPERATOR_TECHNICAL_RETRY",
                            id,
                            Map.of("reason", reason, "input_id", receipt.get("input_id")));
                    return receipt;
                });
    }
}
