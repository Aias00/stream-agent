package org.streamagent.domain.access;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/** Bounded durable execution evidence. No model calls, repair, refresh or task mutations. */
final class TaskExecutionReport {
    private static final int LIMIT = 100;

    private TaskExecutionReport() {}

    private static long n(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number v ? v.longValue() : 0;
    }

    private static Long interval(long from, long to) {
        return from > 0 && to >= from ? to - from : null;
    }

    private static List<Map<String, Object>> page(List<Map<String, Object>> rows) {
        return List.copyOf(rows.subList(0, Math.min(LIMIT, rows.size())));
    }

    static Map<String, Object> read(
            JdbcTemplate db, Map<String, Object> task, Map<String, Object> view, long now) {
        String runId = (String) task.get("run_id");
        var run =
                db.queryForMap(
                        "SELECT"
                            + " status,execution_epoch,recovery_attempts,created_at,started_at,first_output_at,finished_at,retry_of_run"
                            + " FROM agent_run WHERE run_id=?",
                        runId);
        long created = n(run, "created_at"),
                started = n(run, "started_at"),
                first = n(run, "first_output_at"),
                finished = n(run, "finished_at"),
                epoch = n(run, "execution_epoch");
        boolean terminal = Set.of("COMPLETED", "FAILED", "CANCELLED").contains(run.get("status"));
        Long queued =
                started > 0
                        ? db.queryForObject(
                                "SELECT MAX(occurred_at) FROM agent_run_transition WHERE run_id=?"
                                    + " AND kind='RUN' AND to_status='CREATED' AND occurred_at<=?",
                                Long.class,
                                runId,
                                started)
                        : null;
        var timing = new LinkedHashMap<String, Object>();
        timing.put("unit", "milliseconds");
        timing.put("created_at", created);
        timing.put("latest_started_at", started > 0 ? started : null);
        timing.put("first_output_at", first > 0 ? first : null);
        timing.put("finished_at", finished > 0 ? finished : null);
        timing.put("latest_claim_queue_ms", queued == null ? null : interval(queued, started));
        timing.put("first_output_persisted_from_accept_ms", interval(created, first));
        timing.put("server_total_ms", interval(created, finished));
        timing.put(
                "server_elapsed_ms",
                interval(created, finished > 0 ? finished : terminal ? 0 : now));
        timing.put("client_ttft_ms", null);
        timing.put("business_delivery_ms", null);

        var attempts =
                db.queryForList(
                        "SELECT execution_epoch,status,reason_code,started_at,finished_at FROM"
                                + " agent_run_attempt WHERE run_id=? ORDER BY execution_epoch DESC"
                                + " LIMIT 101",
                        runId);
        for (var a : attempts) {
            long from = n(a, "started_at"), to = n(a, "finished_at");
            a.put("duration_ms", interval(from, to));
            boolean active =
                    "RUNNING".equals(run.get("status"))
                            && "RUNNING".equals(a.get("status"))
                            && n(a, "execution_epoch") == epoch;
            a.put("elapsed_ms", interval(from, to > 0 ? to : active ? now : 0));
        }
        var steps =
                db.queryForList(
                        "SELECT step_key,status,started_at,finished_at FROM agent_step WHERE"
                                + " run_id=? ORDER BY started_at,step_key LIMIT 101",
                        runId);
        for (var s : steps) s.put("duration_ms", interval(n(s, "started_at"), n(s, "finished_at")));
        var calls =
                db.queryForList(
                        "SELECT"
                            + " call_id,execution_epoch,kind,created_at,actual_input_tokens,actual_output_tokens"
                            + " FROM agent_model_usage WHERE run_id=? ORDER BY created_at"
                            + " DESC,call_id DESC LIMIT 101",
                        runId);
        for (var c : calls) {
            c.put(
                    "usage_source",
                    String.valueOf(c.get("kind")).startsWith("PROXY_")
                            ? "proxy_observed"
                            : String.valueOf(c.get("kind")).startsWith("ENGINE_")
                                    ? "engine_reported"
                                    : "provider_reported");
            c.put(
                    "usage_complete",
                    c.get("actual_input_tokens") != null && c.get("actual_output_tokens") != null);
        }
        var totals =
                db.queryForMap(
                        "SELECT COUNT(*) AS model_calls,COALESCE(SUM(actual_input_tokens),0) AS"
                            + " known_input_tokens,COALESCE(SUM(actual_output_tokens),0) AS"
                            + " known_output_tokens,COALESCE(SUM(CASE WHEN actual_input_tokens IS"
                            + " NULL OR actual_output_tokens IS NULL THEN 1 ELSE 0 END),0) AS"
                            + " missing_usage_calls FROM agent_model_usage WHERE run_id=?",
                        runId);
        boolean complete = terminal && n(totals, "missing_usage_calls") == 0;
        long tokens =
                Math.addExact(n(totals, "known_input_tokens"), n(totals, "known_output_tokens"));
        totals.put("known_total_tokens", tokens);
        totals.put("complete", complete);
        totals.put("total_tokens", complete ? tokens : null);
        totals.put("billing", false);
        var result = new LinkedHashMap<String, Object>();
        result.put("task_id", view.get("id"));
        result.put("status", view.get("status"));
        result.put("run_status", run.get("status"));
        result.put("capability_id", view.get("capability_id"));
        result.put("capability_version", view.get("capability_version"));
        result.put("result_status", view.get("result_status"));
        result.put("error", view.get("error"));
        result.put("observed_at", now);
        result.put("source", "durable_database");
        result.put("execution_epoch", epoch);
        result.put("recovery_attempts", n(run, "recovery_attempts"));
        result.put("retry_of_run", run.get("retry_of_run"));
        result.put("timing", timing);
        result.put("detail_limit", LIMIT);
        result.put(
                "attempt_count",
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run_attempt WHERE run_id=?",
                        Long.class,
                        runId));
        result.put("attempts", page(attempts));
        result.put("attempts_truncated", attempts.size() > LIMIT);
        result.put("steps", page(steps));
        result.put("steps_truncated", steps.size() > LIMIT);
        result.put("model_calls", page(calls));
        result.put("model_calls_truncated", calls.size() > LIMIT);
        result.put("usage", totals);
        result.put(
                "pi_observations",
                org.streamagent.infrastructure.persistence.PiObservationQueries.readOwned(
                        db, runId, (String) task.get("session_id"), epoch, now));
        result.put("resource_diff_coverage", ResourceDiffCoverage.read(db, runId));
        var decisions =
                org.streamagent.infrastructure.persistence.RunRecoveryDecisions.read(
                        db, runId, LIMIT + 1);
        result.put("recovery_decisions", page(decisions));
        result.put("recovery_decisions_truncated", decisions.size() > LIMIT);
        result.put(
                "limitations",
                List.of(
                        "Server timing does not measure model first text, client TTFT or business"
                                + " delivery.",
                        "Steps are latest projections per key, may span retries, and are not"
                                + " additive.",
                        "Call timing and provider identity require Trace evidence; missing usage is"
                                + " not zero.",
                        "Attempts and calls show at most 100 entries; usage totals cover all"
                                + " recorded calls for this run.",
                        "Successor Tasks created by a business retry are separate tasks, not this"
                                + " run's execution epochs."));
        return result;
    }
}
