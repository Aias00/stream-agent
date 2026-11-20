package org.streamagent.infrastructure.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.jdbc.core.JdbcTemplate;
import java.util.*;

/** Authenticated read projection only. Callers must first enforce task/tenant ownership.
 * No writes, admission, worker lifecycle or physical execution authority belongs here.
 */
public final class PiObservationQueries {
    private PiObservationQueries() {}
    private static final int SNAPSHOT_BYTES = 32768;
    private static final long RETENTION = 7L * 24 * 60 * 60 * 1000;
    /** Only called AFTER ApiTasks.owned authenticated client/tenant/task checks. */
    public static Map<String, Object> readOwned(
            JdbcTemplate db, String run, String session, long epoch, long now) {
        var result = new LinkedHashMap<String, Object>();
        result.put("source", "pi_observation_snapshots");
        result.put("authoritative", false);
        result.put("complete_trace", false);
        result.put("execution_epoch", epoch);
        result.put("retention_days", 7);
        result.put("attempt_limit", 16);
        var snapshots = new ArrayList<Object>();
        boolean unavailable = false, truncated = false;
        try {
            var mapper = new ObjectMapper();
            List<Map<String,Object>> rows;
            String filter=" WHERE run_id=? AND session_id=? AND execution_epoch=? AND created_at>=? ORDER BY observed_at DESC LIMIT 17";
            try {rows=db.queryForList("SELECT snapshot_json FROM (SELECT * FROM agent_pi_observation UNION ALL SELECT * FROM agent_pi_pool_observation) observations"+filter,run,session,epoch,now-RETENTION);}
            catch(org.springframework.dao.DataAccessException optionalPoolUnavailable){rows=db.queryForList("SELECT snapshot_json FROM agent_pi_observation"+filter,run,session,epoch,now-RETENTION);}
            for (var row : rows) {
                if (snapshots.size() >= 16) {
                    truncated = true;
                    break;
                }
                String body = (String) row.get("snapshot_json");
                if (body.length() <= SNAPSHOT_BYTES) snapshots.add(mapper.readTree(body));
            }
        } catch (Exception missing) {
            unavailable = true;
        }
        result.put("attempts", snapshots);
        result.put("attempts_truncated", truncated);
        result.put(
                "availability",
                unavailable ? "unavailable" : snapshots.isEmpty() ? "no_snapshot" : "best_effort");
        result.put("coverage", "partial_even_when_no_drops_reported");
        result.put("missing_usage_is_zero", false);
        var receipts =
                db.queryForList(
                        "SELECT call_id,execution_epoch,ordinal,status,created_at,finished_at FROM"
                                + " agent_tool_call WHERE run_id=? AND session_id=? AND"
                                + " execution_epoch=? ORDER BY ordinal LIMIT 101",
                        run,
                        session,
                        epoch);
        result.put("tool_receipt_limit", 100);
        result.put("tool_receipts_truncated", receipts.size() > 100);
        result.put(
                "tool_receipts", List.copyOf(receipts.subList(0, Math.min(100, receipts.size()))));
        return result;
    }
}
