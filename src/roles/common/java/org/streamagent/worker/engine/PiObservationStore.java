package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Separate from ToolLedger and accounting. Private channel/Java journal is the sole identity. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("worker")
public final class PiObservationStore {
    public static final int SLOTS = 2048, SNAPSHOT_BYTES = 32768;
    public static final long RETENTION = 7L * 24 * 60 * 60 * 1000;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final SandboxExecutions journal;
    private final ObjectMapper json;

    public PiObservationStore(
            JdbcTemplate db, DurableStore store, SandboxExecutions journal, ObjectMapper json) {
        this.db = db;
        this.store = store;
        this.journal = journal;
        this.json = json;
    }

    public record Binding(
            ExecutionContext context, String physical, String owner, String backend) {}

    public Binding bind(ExecutionContext context, String physical) {
        context.checkActive();
        var run = store.run(context.runId());
        var execution = journal.find(physical);
        if (execution == null) {
            var rows=db.queryForList("SELECT worker_owner,daemon_id FROM agent_pi_pool_lease WHERE physical_id=? AND run_id=? AND session_id=? AND execution_epoch=? AND state IN ('PREPARED','RUNNING')",physical,context.runId(),context.sessionId(),context.epoch());
            if(run==null||!store.active(run)||run.epoch()!=context.epoch()||rows.size()!=1||!run.owner().equals(rows.getFirst().get("worker_owner")))throw new IllegalArgumentException("pool observation owner fenced");
            return new Binding(context,physical,run.owner(),"pi-pool:"+rows.getFirst().get("daemon_id"));
        }
        if (run == null
                || execution == null
                || run.epoch() != context.epoch()
                || !store.active(run)
                || !run.sessionId().equals(context.sessionId())
                || !execution.runId().equals(run.id())
                || !execution.sessionId().equals(run.sessionId())
                || execution.epoch() != run.epoch()
                || !execution.owner().equals(run.owner())
                || !execution.id().equals(physical))
            throw new IllegalArgumentException("observation owner fenced");
        return new Binding(context, physical, execution.owner(), execution.backendId());
    }

    boolean valid(Binding b) {
        var c = b.context();
        var run = store.run(c.runId());
        if(b.backend().startsWith("pi-pool:"))return run!=null&&run.epoch()==c.epoch()&&run.sessionId().equals(c.sessionId())&&db.queryForObject("SELECT COUNT(*) FROM agent_pi_pool_lease WHERE physical_id=? AND run_id=? AND session_id=? AND execution_epoch=? AND worker_owner=? AND daemon_id=?",Integer.class,b.physical(),c.runId(),c.sessionId(),c.epoch(),b.owner(),b.backend().substring(8))==1;
        var e = journal.find(b.physical());
        return run != null
                && run.epoch() == c.epoch()
                && run.sessionId().equals(c.sessionId())
                && e != null
                && e.id().equals(b.physical())
                && e.runId().equals(c.runId())
                && e.sessionId().equals(c.sessionId())
                && e.epoch() == c.epoch()
                && e.owner().equals(b.owner())
                && e.backendId().equals(b.backend());
    }

    // Called only by the collector's bounded writer pool. No exception reaches engine callbacks.
    public boolean save(Binding b, Map<String, Object> snapshot) throws Exception {
        if (!valid(b)) return false;
        var copy = new LinkedHashMap<String, Object>(snapshot);
        var c = b.context();
        copy.put("run_id", c.runId());
        copy.put("session_id", c.sessionId());
        copy.put("execution_epoch", c.epoch());
        copy.put("physical_id", b.physical());
        copy.put(
                "traceparent",
                org.streamagent.infrastructure.observability.ExecutionTelemetry.validParent(
                                c.traceParent())
                        ? c.traceParent()
                        : null);
        copy.put("source", "untrusted_pi_observation");
        copy.put("identity_source", "java_execution_context_and_physical_journal");
        copy.put("tool_join", "unjoined_sdk_call_hash_not_mcp_or_ledger_id");
        copy.put("usage_source", "sdk_unverified_including_sdk_zero_defaults");
        copy.put("authoritative", false);
        copy.put("complete_trace", false);
        String body = json.writeValueAsString(copy);
        if (body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > SNAPSHOT_BYTES)
            return false;
        long now = store.now();
        String table=b.backend().startsWith("pi-pool:")?"agent_pi_pool_observation":"agent_pi_observation";
        // Existing physical snapshots update by their immutable indexed identity.
        if (db.update(
                        "UPDATE "+table+" SET snapshot_json=?,observed_at=? WHERE"
                            + " physical_id=? AND run_id=? AND execution_epoch=?",
                        body,
                        now,
                        b.physical(),
                        c.runId(),
                        c.epoch())
                == 1) return true;
        db.update(
                "DELETE FROM "+table+" WHERE run_id=? AND created_at<?",
                c.runId(),
                now - RETENTION);
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM "+table+" WHERE run_id=?",
                        Integer.class,
                        c.runId())
                >= 16) return false;
        int initial = Math.floorMod(b.physical().hashCode(), SLOTS);
        int runSlot = (int) Math.floorMod(c.epoch(), 16);
        // Hard DB slot and per-Run unique constraints hold across concurrent workers. Probe at
        // most16 global slots, then disclose a drop rather than evicting unexpired metadata.
        for (int probe = 0; probe < 16; probe++) {
            int slot = (initial + probe) % SLOTS;
            db.update(
                    "DELETE FROM "+table+" WHERE slot_id=? AND created_at<?",
                    slot,
                    now - RETENTION);
            try {
                return db.update(
                                "INSERT INTO"
                                    + " "+table+"(slot_id,run_slot,physical_id,run_id,session_id,execution_epoch,created_at,observed_at,snapshot_json)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?)",
                                slot,
                                runSlot,
                                b.physical(),
                                c.runId(),
                                c.sessionId(),
                                c.epoch(),
                                now,
                                now,
                                body)
                        == 1;
            } catch (org.springframework.dao.DuplicateKeyException occupied) {
                /* bounded probe */
            }
        }
        return false;
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void cleanup() {
        PiObservationCollector.maintenance(this::prune);
    }

    public void prune() {
        // Independent observational TTL, including deployments preserving imported business
        // history.
        long cutoff = store.now() - RETENTION;
        try {db.update("DELETE FROM agent_pi_pool_observation WHERE created_at<?",cutoff);}catch(org.springframework.dao.DataAccessException missing){}
        for (var r :
                db.queryForList(
                        "SELECT slot_id FROM agent_pi_observation WHERE created_at<? ORDER BY"
                                + " created_at LIMIT 256",
                        cutoff))
            db.update(
                    "DELETE FROM agent_pi_observation WHERE slot_id=? AND created_at<?",
                    r.get("slot_id"),
                    cutoff);
    }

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
