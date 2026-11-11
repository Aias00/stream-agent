package org.streamagent.worker.tools;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.domain.tools.ToolTimeouts;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/** Cluster-wide admission. Never holds a database transaction while calling a tool. */
@Component
@EnabledRole("worker")
public class ToolConcurrency {
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ToolConcurrencySettings settings;
    private final ExecutionTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Value("${agent.sandbox.max-concurrent:2}")
    private int sandboxLimit = 2;

    public ToolConcurrency(
            JdbcTemplate db,
            DurableStore store,
            ToolConcurrencySettings settings,
            ExecutionTelemetry telemetry) {
        this.db = db;
        this.store = store;
        this.settings = settings;
        this.telemetry = telemetry;
    }

    public Permit acquire(DurableStore.Run run, String callId, String tool, long deadlineNanos) {
        requireNoTransaction();
        if (callId == null
                || !callId.matches("[0-9a-f-]{36}")
                || tool == null
                || !tool.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid tool permit identity");
        var result = new AtomicReference<Permit>();
        // Admissions use capacity -> Session; releases use capacity only. No cancellation path
        // takes this lock.
        store.transaction(
                () -> {
                    lockCapacity();
                    var capacity = capacityPolicy();
                    boolean active =
                            store.fenced(
                                    run,
                                    () -> {
                                        if (db.queryForObject(
                                                        "SELECT COUNT(*) FROM agent_tool_call WHERE"
                                                            + " call_id=? AND run_id=? AND"
                                                            + " execution_epoch=? AND tool_name=?"
                                                            + " AND status='STARTED'",
                                                        Integer.class,
                                                        callId,
                                                        run.id(),
                                                        run.epoch(),
                                                        tool)
                                                != 1)
                                            throw new IllegalStateException(
                                                    "tool call is not eligible for admission");
                                        String tenant =
                                                db.queryForObject(
                                                        "SELECT tenant_id FROM agent_session WHERE"
                                                                + " session_id=?",
                                                        String.class,
                                                        run.sessionId());
                                        String
                                                tenantKey =
                                                        TextTerms.hash(
                                                                tenant == null ? "" : tenant),
                                                toolKey = TextTerms.hash(tool);
                                        long at = store.now();
                                        // An expired owner lease does not prove that a remote
                                        // sandbox has stopped.
                                        db.update(
                                                "DELETE FROM agent_tool_permit WHERE"
                                                    + " (lease_until<=? OR release_requested=1) AND"
                                                    + " NOT EXISTS (SELECT 1 FROM"
                                                    + " agent_sandbox_execution e WHERE"
                                                    + " e.call_id=agent_tool_permit.call_id AND"
                                                    + " e.status<>'CLEANED')",
                                                at);
                                        // Locking read observes the latest commits, including
                                        // releases under MySQL REPEATABLE READ.
                                        var live =
                                                db.queryForList(
                                                        "SELECT call_id,tenant_key,tool_key FROM"
                                                                + " agent_tool_permit FOR UPDATE");
                                        if (live.stream()
                                                .anyMatch(row -> callId.equals(row.get("call_id"))))
                                            reject("duplicate");
                                        if (live.size() >= capacity.global()) reject("global");
                                        if (live.stream()
                                                        .filter(
                                                                row ->
                                                                        tenantKey.equals(
                                                                                row.get(
                                                                                        "tenant_key")))
                                                        .count()
                                                >= capacity.tenant()) reject("tenant");
                                        if (live.stream()
                                                        .filter(
                                                                row ->
                                                                        toolKey.equals(
                                                                                row.get(
                                                                                        "tool_key")))
                                                        .count()
                                                >= capacity.tool()) reject("tool");
                                        if ("sandbox_execute".equals(tool)
                                                && live.stream()
                                                                .filter(
                                                                        row ->
                                                                                toolKey.equals(
                                                                                        row.get(
                                                                                                "tool_key")))
                                                                .count()
                                                        >= capacity.sandbox()) reject("sandbox");
                                        long beforeClock = System.nanoTime();
                                        long checkedAt = store.now();
                                        long remaining = deadlineNanos - System.nanoTime();
                                        if (remaining <= 0
                                                || Thread.currentThread().isInterrupted())
                                            throw new CancellationException(
                                                    "tool admission expired or interrupted");
                                        // Match the bounded per-attempt ToolEngine/MCP ceiling,
                                        // including long checkpointed reads.
                                        if (remaining
                                                > TimeUnit.MILLISECONDS.toNanos(
                                                        ToolTimeouts.MAX_ATTEMPT_MS))
                                            throw new ToolFailure("tool_deadline_invalid", false);
                                        long until =
                                                checkedAt
                                                        + TimeUnit.NANOSECONDS.toMillis(
                                                                deadlineNanos - beforeClock)
                                                        + 1
                                                        + capacity.grace();
                                        String token = UUID.randomUUID().toString();
                                        db.update(
                                                "INSERT INTO"
                                                    + " agent_tool_permit(call_id,permit_token,run_id,execution_epoch,tenant_key,tool_key,lease_until)"
                                                    + " VALUES(?,?,?,?,?,?,?)",
                                                callId,
                                                token,
                                                run.id(),
                                                run.epoch(),
                                                tenantKey,
                                                toolKey,
                                                until);
                                        result.set(new Permit(callId, token));
                                    });
                    if (!active) throw new CancellationException("tool admission fenced");
                    return null;
                });
        event("agent.tool.admission", "accepted");
        return result.get();
    }

    private void reject(String reason) {
        event("agent.tool.admission", reason + "_limited");
        throw new ToolFailure("tool_capacity_exceeded", false);
    }

    private void event(String operation, String outcome) {
        // Observation must not lose a committed permit or replace the admission/release result.
        try {
            telemetry.event(operation, outcome);
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(ToolConcurrency.class)
                    .warn(
                            "Tool capacity observation unavailable operation={} outcome={}",
                            operation,
                            outcome);
        }
    }

    private void lockCapacity() {
        if (db.queryForList(
                                "SELECT lock_id FROM agent_tool_capacity_lock WHERE lock_id=1 FOR"
                                        + " UPDATE")
                        .size()
                != 1) throw new IllegalStateException("tool capacity lock missing");
    }

    private record Capacity(int global, int tenant, int tool, int sandbox, long grace) {}

    /**
     * The first worker seeds the policy under the shared admission lock. Drift never overwrites it.
     */
    private Capacity capacityPolicy() {
        if (sandboxLimit < 1 || sandboxLimit > 8)
            throw new IllegalStateException("invalid shared sandbox limit");
        var configured =
                new Capacity(
                        settings.maxConcurrent(),
                        settings.maxTenantConcurrent(),
                        settings.maxToolConcurrent(),
                        sandboxLimit,
                        settings.expiryGraceMs());
        var rows =
                db.query(
                        "SELECT"
                            + " max_concurrent,max_tenant_concurrent,max_tool_concurrent,max_sandbox_concurrent,expiry_grace_ms"
                            + " FROM agent_tool_capacity_policy WHERE policy_id=1 FOR UPDATE",
                        (rs, n) ->
                                new Capacity(
                                        rs.getInt(1),
                                        rs.getInt(2),
                                        rs.getInt(3),
                                        rs.getInt(4),
                                        rs.getLong(5)));
        if (rows.isEmpty()) {
            db.update(
                    "INSERT INTO"
                        + " agent_tool_capacity_policy(policy_id,revision,max_concurrent,max_tenant_concurrent,max_tool_concurrent,max_sandbox_concurrent,expiry_grace_ms,updated_at)"
                        + " VALUES(1,1,?,?,?,?,?,?)",
                    configured.global(),
                    configured.tenant(),
                    configured.tool(),
                    configured.sandbox(),
                    configured.grace(),
                    store.now());
            return configured;
        }
        if (!configured.equals(rows.getFirst())) {
            event("agent.tool.admission", "policy_mismatch");
            throw new ToolFailure("tool_capacity_policy_mismatch", false);
        }
        return rows.getFirst();
    }

    public void checkConfiguration() {
        requireNoTransaction();
        store.transaction(
                () -> {
                    lockCapacity();
                    capacityPolicy();
                    return null;
                });
    }

    private static void requireNoTransaction() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException(
                    "tool invocation cannot hold an outer database transaction");
    }

    public final class Permit implements AutoCloseable {
        private final String callId, token;
        private boolean closed;

        private Permit(String callId, String token) {
            this.callId = callId;
            this.token = token;
        }

        @Override
        public synchronized void close() {
            requireNoTransaction();
            if (closed) return;
            final int removed;
            try {
                removed =
                        store.transaction(
                                () -> {
                                    // Serialize secondary-index changes with admission's expiry
                                    // scan to avoid InnoDB gap-lock cycles.
                                    lockCapacity();
                                    if (db.queryForObject(
                                                    "SELECT COUNT(*) FROM agent_sandbox_execution"
                                                        + " WHERE call_id=? AND status<>'CLEANED'",
                                                    Integer.class,
                                                    callId)
                                            > 0) {
                                        int retained =
                                                db.update(
                                                        "UPDATE agent_tool_permit SET"
                                                            + " release_requested=1 WHERE call_id=?"
                                                            + " AND permit_token=?",
                                                        callId,
                                                        token);
                                        return retained > 0 ? -1 : 0;
                                    }
                                    return db.update(
                                            "DELETE FROM agent_tool_permit WHERE call_id=? AND"
                                                    + " permit_token=?",
                                            callId,
                                            token);
                                });
            } catch (RuntimeException failure) {
                event("agent.tool.release", "error");
                throw failure;
            }
            // A failed/ambiguous commit may be retried safely with the same fenced token.
            closed = true;
            event(
                    "agent.tool.release",
                    removed < 0 ? "cleanup_pending" : removed == 0 ? "absent" : "released");
        }
    }
}
