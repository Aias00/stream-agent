package org.streamagent.domain.review;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Scope-local hysteresis and a durable fairness cursor, under the existing tenant/client locks. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewAdmission {
    private final ReviewStore store;

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean importedHeld;

    @Value("${agent.local-execution.admit-after:0}")
    private long activationFloor;

    @Value("${agent.api.review-max-inflight:4}")
    private int high = 4;

    @Value("${agent.api.review-dispatch-low:2}")
    private int low = 2;

    @Value("${agent.api.review-retry-inflight:1}")
    private int retryLimit = 1;

    @Value("${agent.api.review-backlog-high:64}")
    private int backlogHigh = 64;

    @Value("${agent.api.review-backlog-low:32}")
    private int backlogLow = 32;

    public ReviewAdmission(ReviewStore store) {
        this.store = store;
    }

    @jakarta.annotation.PostConstruct
    void validate() {
        if (high < 1
                || high > 64
                || low < 0
                || low >= high
                || retryLimit < 1
                || retryLimit > Math.max(1, high - 1)
                || backlogHigh < 1
                || backlogHigh > 4096
                || backlogLow < 0
                || backlogLow >= backlogHigh)
            throw new IllegalArgumentException("Invalid review admission thresholds");
    }

    private Map<String, Object> locked(ApiAccess.Principal p) {
        var rows =
                store.rows(
                        "SELECT * FROM agent_review_pressure WHERE scope_key=? FOR UPDATE",
                        ReviewStore.scope(p));
        if (rows.isEmpty()) {
            store.db.update(
                    "INSERT INTO agent_review_pressure(scope_key,updated_at) VALUES(?,?)",
                    ReviewStore.scope(p),
                    store.now());
            return store.rows(
                            "SELECT * FROM agent_review_pressure WHERE scope_key=? FOR UPDATE",
                            ReviewStore.scope(p))
                    .getFirst();
        }
        return rows.getFirst();
    }

    private Map<String, Object> pressure(ApiAccess.Principal p) {
        var saved = locked(p);
        String scope = ReviewStore.scope(p);
        // Accepted tasks remain occupied according to generic durable state, even if business
        // projection has drifted. A failed/unknown imported cohort is held until reconciled.
        var accepted =
                store.rows(
                        "SELECT DISTINCT t.task_id FROM agent_api_task t JOIN agent_run r ON"
                                + " r.run_id=t.run_id WHERE r.status IN ('CREATED','RUNNING') AND"
                                + (importedHeld ? " r.created_at>" + activationFloor + " AND " : "")
                                + " (EXISTS (SELECT 1 FROM agent_review_event e WHERE e.scope_key=?"
                                + " AND e.task_id=t.task_id) OR EXISTS (SELECT 1 FROM"
                                + " agent_review_execution x JOIN agent_review_event e ON"
                                + " e.event_id=x.event_id WHERE e.scope_key=? AND"
                                + " x.task_id=t.task_id))",
                        scope,
                        scope);
        int unknown =
                store.db.queryForObject(
                        "SELECT COUNT(*) FROM agent_review_event e WHERE e.scope_key=? AND"
                                + (importedHeld ? " e.import_id IS NULL AND " : "")
                                + " (e.state='UNKNOWN' AND e.task_id IS NULL OR e.import_id IS NOT"
                                + " NULL AND e.state IN"
                                + " ('DISPATCHING','RUNNING','RECOVERING','UNKNOWN','RECOVERY_BLOCKED')"
                                + " AND NOT EXISTS (SELECT 1 FROM agent_review_history_settlement h"
                                + " WHERE h.event_id=e.event_id))",
                        Integer.class,
                        scope);
        // One unresolved historical cohort may hide many child admissions. Reserve the whole
        // business lane until its accepted lineage is reconciled; elapsed time never frees it.
        int occupied = accepted.size() + unknown * high;
        int retries =
                store.db.queryForObject(
                        "SELECT COUNT(DISTINCT t.task_id) FROM agent_review_execution x JOIN"
                            + " agent_review_event e ON e.event_id=x.event_id JOIN agent_api_task t"
                            + " ON t.task_id=x.task_id JOIN agent_run r ON r.run_id=t.run_id WHERE"
                            + " e.scope_key=? AND x.attempt_no>1 AND r.status IN"
                            + " ('CREATED','RUNNING')",
                        Integer.class,
                        scope);
        int backlog =
                store.db.queryForObject(
                        "SELECT COUNT(*) FROM agent_review_event WHERE scope_key=? "
                                + (importedHeld ? "AND import_id IS NULL " : "")
                                + "AND state IN"
                                + " ('PENDING','DISPATCHING','RUNNING','RECOVERING','UNKNOWN','RECOVERY_BLOCKED')",
                        Integer.class,
                        scope);
        boolean paused =
                Boolean.TRUE.equals(saved.get("dispatch_paused"))
                        ? occupied > low
                        : occupied >= high;
        boolean intake =
                Boolean.TRUE.equals(saved.get("intake_paused"))
                        ? backlog > backlogLow
                        : backlog >= backlogHigh;
        long cooldown = ((Number) saved.get("cooldown_until")).longValue();
        store.db.update(
                "UPDATE agent_review_pressure SET dispatch_paused=?,intake_paused=?,updated_at=?"
                        + " WHERE scope_key=?",
                paused,
                intake,
                store.now(),
                scope);
        return Map.of(
                "occupied",
                occupied,
                "unknown_reservations",
                unknown,
                "retries",
                retries,
                "backlog",
                backlog,
                "dispatch_paused",
                paused,
                "intake_paused",
                intake,
                "cooldown_until",
                cooldown,
                "max_inflight",
                high);
    }

    public Map<String, Object> status(ApiAccess.Principal p, String repo) {
        return store.authorized(
                p,
                "reviews:read",
                () -> {
                    store.config(p, repo);
                    return pressure(p);
                });
    }

    boolean intake(ApiAccess.Principal p, String repo) {
        return store.authorized(
                p,
                "reviews:write",
                () -> {
                    store.requireJava(p, ReviewStore.repository(repo));
                    return !Boolean.TRUE.equals(pressure(p).get("intake_paused"));
                });
    }

    /** Called inside the dispatch transaction; accepted-task settlement never uses this gate. */
    boolean allow(ApiAccess.Principal p, Map<String, Object> e) {
        var pressure = pressure(p);
        boolean retry =
                store.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_review_execution WHERE event_id=?",
                                Integer.class,
                                e.get("event_id"))
                        > 0;
        return !Boolean.TRUE.equals(pressure.get("dispatch_paused"))
                && ((Number) pressure.get("cooldown_until")).longValue() <= store.now()
                && (!retry || ((Number) pressure.get("retries")).intValue() < retryLimit);
    }

    void accepted(ApiAccess.Principal p, Map<String, Object> e) {
        locked(p);
        store.db.update(
                "UPDATE agent_review_pressure SET cursor_at=?,cursor_id=?,failures=0,updated_at=?"
                        + " WHERE scope_key=?",
                e.get("created_at"),
                e.get("event_id"),
                store.now(),
                ReviewStore.scope(p));
    }

    /** Outside a failed dispatch transaction: known capacity rejection is never an unknown POST. */
    void rejected(ApiAccess.Principal p, String id, ApiProblem error) {
        if (error.status != 429 && error.status != 503) return;
        if (!Set.of(
                        "QUEUE_LIMITED",
                        "EXECUTION_QUEUE_LIMITED",
                        "MODEL_RATE_LIMITED",
                        "MODEL_UPSTREAM_UNAVAILABLE",
                        "RATE_LIMITED",
                        "REQUEST_LIMITED")
                .contains(error.code)) return;
        store.authorized(
                p,
                "reviews:write",
                () -> {
                    var e = store.owned(p, id);
                    store.requireJava(p, (String) e.get("repository"));
                    var state = locked(p);
                    int failures = Math.min(5, ((Number) state.get("failures")).intValue() + 1);
                    long until = store.now() + Math.min(300000, 30000L * (1L << (failures - 1)));
                    store.db.update(
                            "UPDATE agent_review_pressure SET"
                                    + " failures=?,cooldown_until=?,updated_at=? WHERE scope_key=?",
                            failures,
                            until,
                            store.now(),
                            ReviewStore.scope(p));
                    store.audit(
                            p,
                            "ADMISSION_CAPACITY_WAIT",
                            id,
                            Map.of("code", error.code, "retry_at", until));
                    return null;
                });
    }

    /** Poll old accepted tasks first, then rotate a separate bounded dispatch batch. */
    List<Map<String, Object>> candidates(ApiAccess.Principal p, String repo) {
        return store.authorized(
                p,
                "reviews:read",
                () -> {
                    store.requireJava(p, ReviewStore.repository(repo));
                    var state = locked(p);
                    var result =
                            new ArrayList<>(
                                    store.rows(
                                            "SELECT event_id FROM agent_review_event WHERE"
                                                + " scope_key=? AND repository=? AND import_id IS"
                                                + " NULL AND task_id IS NOT NULL AND state IN"
                                                + " ('RUNNING','UNKNOWN') ORDER BY"
                                                + " updated_at,event_id LIMIT 8",
                                            ReviewStore.scope(p),
                                            repo));
                    result.addAll(
                            store.rows(
                                    "SELECT event_id FROM agent_review_event WHERE scope_key=? AND"
                                        + " repository=? AND import_id IS NULL AND NOT EXISTS"
                                        + " (SELECT 1 FROM agent_review_preparation_failure f WHERE"
                                        + " f.event_id=agent_review_event.event_id AND"
                                        + " (f.status='HELD' OR f.due_at>"
                                            + store.now()
                                            + ")) AND state IN"
                                            + " ('PENDING','DISPATCHING','RECOVERING') AND (task_id"
                                            + " IS NOT NULL OR NOT EXISTS (SELECT 1 FROM"
                                            + " agent_review_event newer WHERE"
                                            + " newer.scope_key=agent_review_event.scope_key AND"
                                            + " newer.repository=agent_review_event.repository AND"
                                            + " newer.item_number=agent_review_event.item_number"
                                            + " AND newer.created_at>agent_review_event.created_at))"
                                            + " ORDER BY CASE WHEN created_at>? OR (created_at=?"
                                            + " AND event_id>?) THEN 0 ELSE 1"
                                            + " END,created_at,event_id LIMIT 8",
                                    ReviewStore.scope(p),
                                    repo,
                                    state.get("cursor_at"),
                                    state.get("cursor_at"),
                                    state.get("cursor_id")));
                    return result;
                });
    }

    void considered(ApiAccess.Principal p, Map<String, Object> e) {
        locked(p);
        // Deferred candidates advance fairness too: an old blocked item cannot monopolize ticks.
        store.db.update(
                "UPDATE agent_review_pressure SET cursor_at=?,cursor_id=?,updated_at=? WHERE"
                        + " scope_key=?",
                e.get("created_at"),
                e.get("event_id"),
                store.now(),
                ReviewStore.scope(p));
    }
}
