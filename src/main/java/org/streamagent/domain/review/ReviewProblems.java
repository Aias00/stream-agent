package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.beans.factory.annotation.*;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** Bounded local outbox to existing RoutedIncidents. Never starts or grants a repair handler. */
@Component
@ConditionalOnProperty(
        name = {
            "agent.api.enabled",
            "agent.api.work-items-enabled",
            "agent.api.review-business-enabled"
        },
        havingValue = "true")
public class ReviewProblems {
    private final ReviewStore store;

    @Autowired(required = false)
    private RoutedIncidents incidents;

    @Value("${agent.api.review-problem-routing-enabled:false}")
    private boolean enabled;

    public ReviewProblems(ReviewStore store) {
        this.store = store;
    }

    void observe(ApiAccess.Principal p, String id, JsonNode snapshot) {
        if (!enabled || !"PR".equals(snapshot.path("kind").asText())) return;
        store.authorized(
                p,
                "reviews:write",
                () -> {
                    var e = store.owned(p, id);
                    store.requireJava(p, (String) e.get("repository"));
                    String repo = (String) e.get("repository"),
                            head = snapshot.path("head_sha").asText();
                    if (e.get("import_id") != null) return null;
                    var ci = snapshot.path("ci");
                    for (var failed : ci.path("failed_checks")) {
                        long run = failed.path("run_id").asLong(),
                                attempt = failed.path("run_attempt").asLong();
                        if (run < 1
                                || attempt < 1
                                || !head.equals(failed.path("head_sha").asText())) continue;
                        String key = "ci." + ApiAccess.hash(repo + ":" + run + ":" + attempt);
                        if (!store.rows(
                                        "SELECT event_key FROM agent_review_problem WHERE"
                                                + " scope_key=? AND event_key=?",
                                        ReviewStore.scope(p),
                                        key)
                                .isEmpty()) continue;
                        if (store.db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_review_problem WHERE"
                                                + " scope_key=?",
                                        Integer.class,
                                        ReviewStore.scope(p))
                                >= 10000) break;
                        String reference =
                                "https://github.com/"
                                        + repo
                                        + "/actions/runs/"
                                        + run
                                        + "/attempts/"
                                        + attempt;
                        var report =
                                new RoutedIncidents.Report(
                                        key,
                                        "ci.failure",
                                        "CI_FAILED",
                                        null,
                                        reference,
                                        store.encode(
                                                Map.of(
                                                        "repository",
                                                        repo,
                                                        "run_id",
                                                        run,
                                                        "run_attempt",
                                                        attempt,
                                                        "head_sha",
                                                        head,
                                                        "source",
                                                        "GITHUB_CHECK_METADATA",
                                                        "logs_collected",
                                                        false)));
                        store.db.update(
                                "INSERT INTO"
                                    + " agent_review_problem(scope_key,event_key,event_id,repository,item_number,head_sha,report_json,state,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,'PENDING',?)",
                                ReviewStore.scope(p),
                                key,
                                id,
                                repo,
                                e.get("item_number"),
                                head,
                                store.encode(report),
                                store.now());
                    }
                    if (ci.path("complete").asBoolean() && ci.path("passed").asBoolean())
                        for (var prior :
                                store.rows(
                                        "SELECT event_key,report_json FROM agent_review_problem"
                                            + " WHERE scope_key=? AND repository=? AND"
                                            + " item_number=? AND head_sha=? AND state='DELIVERED'",
                                        ReviewStore.scope(p),
                                        repo,
                                        e.get("item_number"),
                                        head)) {
                            var report =
                                    store.access.decode(
                                            (String) prior.get("report_json"),
                                            RoutedIncidents.Report.class);
                            if ("ci.failure".equals(report.taskType()))
                                store.db.update(
                                        "UPDATE agent_review_problem SET"
                                            + " state='VERIFY_PENDING',attempts=0,retry_at=0,updated_at=?"
                                            + " WHERE scope_key=? AND event_key=? AND"
                                            + " state='DELIVERED'",
                                        store.now(),
                                        ReviewStore.scope(p),
                                        prior.get("event_key"));
                        }
                    return null;
                });
    }

    /**
     * Code-only adapter/execution evidence. Transient capacity and control outcomes are not
     * incidents.
     */
    void observeError(ApiAccess.Principal p, String id, String code) {
        if (!enabled
                || code == null
                || !code.matches("[A-Z][A-Z0-9_]{0,63}")
                || Set.of(
                                "WAITING_CAPACITY",
                                "INTAKE_BACKPRESSURE",
                                "QUEUE_LIMITED",
                                "RATE_LIMITED",
                                "REQUEST_LIMITED",
                                "EXECUTION_QUEUE_LIMITED",
                                "REVIEW_CONSUMER_FENCED",
                                "REVIEW_LEASE_LOST",
                                "REVIEW_DELIVERY_RECONCILIATION_REQUIRED",
                                "REVIEW_UNKNOWN_ACCEPTANCE_REQUIRES_RECONCILIATION")
                        .contains(code)) return;
        store.authorized(
                p,
                "reviews:write",
                () -> {
                    var e = store.owned(p, id);
                    store.requireJava(p, (String) e.get("repository"));
                    if (e.get("import_id") != null) return null;
                    String key = "adapter." + ApiAccess.hash(e.get("event_key") + "\n" + code);
                    if (!store.rows(
                                    "SELECT event_key FROM agent_review_problem WHERE scope_key=?"
                                            + " AND event_key=?",
                                    ReviewStore.scope(p),
                                    key)
                            .isEmpty()) return null;
                    if (store.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_review_problem WHERE scope_key=?",
                                    Integer.class,
                                    ReviewStore.scope(p))
                            >= 10000) return null;
                    String task = (String) e.get("task_id");
                    var evidence = new LinkedHashMap<String, Object>();
                    evidence.put("event_id", id);
                    evidence.put("repository", e.get("repository"));
                    evidence.put("number", e.get("item_number"));
                    evidence.put("head_sha", e.get("head_sha"));
                    evidence.put("code", code);
                    evidence.put("source", "ADAPTER_DIAGNOSTIC_CODE");
                    evidence.put("logs_collected", false);
                    var report =
                            new RoutedIncidents.Report(
                                    key,
                                    "service.failure",
                                    code,
                                    task,
                                    "/api/v1/reviews/" + id,
                                    store.encode(evidence));
                    store.db.update(
                            "INSERT INTO"
                                + " agent_review_problem(scope_key,event_key,event_id,repository,item_number,head_sha,report_json,state,updated_at)"
                                + " VALUES(?,?,?,?,?,?,?,'PENDING',?)",
                            ReviewStore.scope(p),
                            key,
                            id,
                            e.get("repository"),
                            e.get("item_number"),
                            e.get("head_sha"),
                            store.encode(report),
                            store.now());
                    store.audit(p, "PROBLEM_OBSERVED", id, Map.of("event_key", key, "code", code));
                    return null;
                });
    }

    public List<Map<String, Object>> flush(ApiAccess.Principal p, String repo, Runnable lease) {
        if (!enabled) return List.of();
        var candidates =
                store.authorized(
                        p,
                        "reviews:control",
                        () -> {
                            store.requireJava(p, ReviewStore.repository(repo));
                            return store.rows(
                                    "SELECT event_key FROM agent_review_problem WHERE scope_key=?"
                                        + " AND repository=? AND state IN"
                                        + " ('PENDING','VERIFY_PENDING') AND retry_at<=? ORDER BY"
                                        + " retry_at,event_key LIMIT 4",
                                    ReviewStore.scope(p),
                                    repo,
                                    store.now());
                        });
        var result = new ArrayList<Map<String, Object>>();
        for (var candidate : candidates) {
            lease.run();
            String key = (String) candidate.get("event_key");
            try {
                result.add(
                        store.authorized(
                                p,
                                "reviews:control",
                                () -> {
                                    lease.run();
                                    store.requireJava(p, ReviewStore.repository(repo));
                                    if (incidents == null)
                                        throw new ApiProblem(
                                                409, "REVIEW_INCIDENT_SERVICE_UNAVAILABLE");
                                    var row =
                                            store.rows(
                                                            "SELECT * FROM agent_review_problem"
                                                                    + " WHERE scope_key=? AND"
                                                                    + " event_key=? FOR UPDATE",
                                                            ReviewStore.scope(p),
                                                            key)
                                                    .getFirst();
                                    if (!Set.of("PENDING", "VERIFY_PENDING")
                                            .contains(row.get("state")))
                                        return Map.of("event_key", key, "state", row.get("state"));
                                    var report =
                                            store.access.decode(
                                                    (String) row.get("report_json"),
                                                    RoutedIncidents.Report.class);
                                    Map<String, Object> receipt =
                                            "VERIFY_PENDING".equals(row.get("state"))
                                                    ? incidents.recovered(
                                                            p,
                                                            (String) row.get("incident_id"),
                                                            report.evidenceRef())
                                                    : incidents.report(p, report);
                                    String state =
                                            "VERIFY_PENDING".equals(row.get("state"))
                                                    ? "RESOLVED"
                                                    : "DELIVERED";
                                    store.db.update(
                                            "UPDATE agent_review_problem SET"
                                                + " state=?,incident_id=?,error_code=NULL,updated_at=?"
                                                + " WHERE scope_key=? AND event_key=?",
                                            state,
                                            receipt.get("incident_id"),
                                            store.now(),
                                            ReviewStore.scope(p),
                                            key);
                                    store.audit(
                                            p,
                                            "PROBLEM_" + state,
                                            (String) row.get("event_id"),
                                            Map.of(
                                                    "event_key",
                                                    key,
                                                    "incident_id",
                                                    receipt.get("incident_id")));
                                    return Map.of(
                                            "event_key",
                                            key,
                                            "state",
                                            state,
                                            "incident_id",
                                            receipt.get("incident_id"));
                                }));
            } catch (ApiProblem failure) {
                if (failure.status == 401
                        || failure.status == 403
                        || "REVIEW_CONSUMER_FENCED".equals(failure.code)) throw failure;
                result.add(
                        store.authorized(
                                p,
                                "reviews:control",
                                () -> {
                                    var row =
                                            store.rows(
                                                            "SELECT attempts,state FROM"
                                                                + " agent_review_problem WHERE"
                                                                + " scope_key=? AND event_key=? FOR"
                                                                + " UPDATE",
                                                            ReviewStore.scope(p),
                                                            key)
                                                    .getFirst();
                                    int attempts = ((Number) row.get("attempts")).intValue() + 1;
                                    String state =
                                            attempts >= 5
                                                            || Set.of(400, 404, 422)
                                                                    .contains(failure.status)
                                                    ? "BLOCKED"
                                                    : (String) row.get("state");
                                    store.db.update(
                                            "UPDATE agent_review_problem SET"
                                                + " state=?,attempts=?,retry_at=?,error_code=?,updated_at=?"
                                                + " WHERE scope_key=? AND event_key=?",
                                            state,
                                            attempts,
                                            store.now()
                                                    + Math.min(
                                                            1800000,
                                                            30000L * (1L << Math.min(attempts, 6))),
                                            failure.code,
                                            store.now(),
                                            ReviewStore.scope(p),
                                            key);
                                    return Map.of(
                                            "event_key",
                                            key,
                                            "state",
                                            state,
                                            "error_code",
                                            failure.code);
                                }));
            }
        }
        return result;
    }
}
