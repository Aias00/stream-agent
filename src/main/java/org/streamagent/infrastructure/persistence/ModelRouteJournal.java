package org.streamagent.infrastructure.persistence;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.*;

/** Immutable selected-route evidence; contains no URLs, credentials or model content. */
@Component
public class ModelRouteJournal {
    private final JdbcTemplate db;
    private final DurableStore store;

    public ModelRouteJournal(JdbcTemplate db, DurableStore store) {
        this.db = db;
        this.store = store;
    }

    public void admitted(
            String call,
            DurableStore.Run run,
            String agent,
            String route,
            String provider,
            String model,
            String protocol) {
        db.update(
                "INSERT INTO"
                    + " agent_model_route_call(call_id,run_id,session_id,execution_epoch,agent_id,route_id,provider_label,model_name,protocol,admitted_at,state)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                call,
                run.id(),
                run.sessionId(),
                run.epoch(),
                safe(agent),
                safe(route),
                safe(provider),
                safe(model),
                safe(protocol),
                store.now(),
                "DISPATCHED");
    }

    private static String safe(String value) {
        return value == null ? "" : value.substring(0, Math.min(256, value.length()));
    }

    public void finished(String call, String state, long first, long end) {
        db.update(
                "UPDATE agent_model_route_call SET state=?,first_text_at=?,finished_at=? WHERE"
                        + " call_id=? AND state='DISPATCHED'",
                state,
                first,
                end,
                call);
    }

    public Map<String, Object> read(String session, String runId) {
        var run = store.run(runId);
        if (run == null || !run.sessionId().equals(session))
            throw new DurableStore.ProtocolException("run_not_found", 0);
        var rows =
                db.queryForList(
                        "SELECT"
                            + " call_id,execution_epoch,agent_id,route_id,provider_label,model_name,protocol,admitted_at,first_text_at,finished_at,state"
                            + " FROM agent_model_route_call WHERE session_id=? AND run_id=? ORDER"
                            + " BY admitted_at DESC,call_id DESC LIMIT 100",
                        session,
                        runId);
        boolean live = run.status().equals("RUNNING") && run.lease() > store.now();
        var calls = new ArrayList<Map<String, Object>>();
        for (var raw : rows) {
            var row = new LinkedHashMap<String, Object>();
            raw.forEach((key, value) -> row.put(key.toLowerCase(Locale.ROOT), value));
            if ("DISPATCHED".equals(row.get("state"))
                    && (!live || ((Number) row.get("execution_epoch")).longValue() != run.epoch()))
                row.put("state", "UNKNOWN");
            calls.add(row);
        }
        Long total =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_model_route_call WHERE session_id=? AND"
                                + " run_id=?",
                        Long.class,
                        session,
                        runId);
        return Map.of(
                "run_id",
                runId,
                "calls",
                calls,
                "total",
                total,
                "truncated",
                total > calls.size(),
                "upstream_resolution",
                "not_reported");
    }
}
