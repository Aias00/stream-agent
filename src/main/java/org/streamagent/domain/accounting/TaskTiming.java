package org.streamagent.domain.accounting;

import org.springframework.jdbc.core.JdbcTemplate;

import java.util.*;

/**
 * Durable server boundaries, never inferred client TTFT. Latest step projections are not additive
 * spans.
 */
public final class TaskTiming {
    private TaskTiming() {}

    private static long n(Map<String, Object> row, String key) {
        return row.get(key) instanceof Number value ? value.longValue() : 0;
    }

    public static Map<String, Object> summary(JdbcTemplate db, String id) {
        var run =
                db.queryForMap(
                        "SELECT"
                            + " created_at,started_at,first_output_at,finished_at,status,execution_epoch,recovery_attempts,retry_of_run"
                            + " FROM agent_run WHERE run_id=?",
                        id);
        long created = n(run, "created_at"),
                started = n(run, "started_at"),
                first = n(run, "first_output_at"),
                finished = n(run, "finished_at");
        Long queued =
                started > 0
                        ? db.queryForObject(
                                "SELECT MAX(occurred_at) FROM agent_run_transition WHERE run_id=?"
                                    + " AND kind='RUN' AND to_status='CREATED' AND occurred_at<=?",
                                Long.class,
                                id,
                                started)
                        : null;
        var result = new LinkedHashMap<String, Object>();
        result.put("source", "durable_database");
        result.put("unit", "milliseconds");
        result.put("created_at", created);
        result.put("started_at", started > 0 ? started : null);
        result.put("finished_at", finished > 0 ? finished : null);
        result.put("latest_claim_queue_ms", queued != null ? Math.max(0, started - queued) : null);
        result.put(
                "first_output_persisted_from_accept_ms",
                first >= created && first > 0 ? first - created : null);
        result.put(
                "server_total_ms", finished >= created && finished > 0 ? finished - created : null);
        result.put("execution_epoch", n(run, "execution_epoch"));
        result.put("recovery_attempts", n(run, "recovery_attempts"));
        result.put("retry_of_run", run.get("retry_of_run"));
        result.put("client_ttft_ms", null);
        result.put("client_delivery_boundary", "not_measured_by_server_timestamps");
        var steps = new ArrayList<Map<String, Object>>();
        for (var step :
                db.queryForList(
                        "SELECT step_key,status,started_at,finished_at FROM agent_step WHERE"
                                + " run_id=? ORDER BY started_at,step_key",
                        id)) {
            var row = new LinkedHashMap<String, Object>(step);
            long from = n(step, "started_at"), to = n(step, "finished_at");
            row.put("duration_ms", from > 0 && to >= from ? to - from : null);
            steps.add(row);
        }
        result.put(
                "tools",
                db.queryForList(
                        "SELECT"
                            + " call_id,tool_name,execution_epoch,attempts,status,error_code,created_at,finished_at"
                            + " FROM agent_tool_call WHERE run_id=? ORDER BY ordinal",
                        id));
        result.put("steps", steps);
        result.put("step_scope", "latest_projection_per_key_not_additive");
        return result;
    }
}
