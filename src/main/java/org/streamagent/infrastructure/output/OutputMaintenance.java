package org.streamagent.infrastructure.output;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;

/**
 * Short shared work leases. No Redis request or Session mutation holds the coordination
 * transaction.
 */
@Component
public class OutputMaintenance {
    public static final int SHARDS = 16;

    public record Lease(
            String scope,
            String kind,
            int shard,
            String token,
            String cursor,
            int failures,
            long startedNanos) {}

    private final JdbcTemplate db;
    private final DurableStore store;
    private final OutputMaintenanceSettings settings;
    private final Set<String> initialized = ConcurrentHashMap.newKeySet();

    public OutputMaintenance(
            JdbcTemplate db, DurableStore store, OutputMaintenanceSettings settings) {
        this.db = db;
        this.store = store;
        this.settings = settings;
    }

    public Lease claim(String scope, String kind) {
        fresh();
        validate(scope, kind);
        ensure(scope, kind);
        long started = System.nanoTime();
        return store.transaction(
                () -> {
                    long now = store.now();
                    var rows =
                            db.queryForList(
                                    "SELECT shard_id,cursor_id,failures FROM"
                                        + " agent_output_maintenance WHERE scope_key=? AND"
                                        + " work_kind=? AND lease_until<=? AND next_at<=? ORDER BY"
                                        + " next_at,shard_id LIMIT 1 FOR UPDATE SKIP LOCKED",
                                    scope,
                                    kind,
                                    now,
                                    now);
                    if (rows.isEmpty()) return null;
                    var row = rows.getFirst();
                    int shard = ((Number) row.get("shard_id")).intValue();
                    String token = UUID.randomUUID().toString();
                    // Time is sampled after obtaining the row lock, not before a possible lock
                    // wait.
                    now = store.now();
                    db.update(
                            "UPDATE agent_output_maintenance SET lease_token=?,lease_until=? WHERE"
                                    + " scope_key=? AND work_kind=? AND shard_id=?",
                            token,
                            now + settings.leaseMs(),
                            scope,
                            kind,
                            shard);
                    return new Lease(
                            scope,
                            kind,
                            shard,
                            token,
                            (String) row.get("cursor_id"),
                            ((Number) row.get("failures")).intValue(),
                            started);
                });
    }

    public boolean hasBudget(Lease lease) {
        return System.nanoTime() - lease.startedNanos()
                < TimeUnit.MILLISECONDS.toNanos(settings.workBudgetMs());
    }

    public boolean finish(Lease lease, String cursor, boolean wrapped, boolean failed) {
        fresh();
        if (cursor == null || cursor.length() > 36)
            throw new IllegalArgumentException("invalid maintenance cursor");
        return store.transaction(
                () -> {
                    var rows =
                            db.queryForList(
                                    "SELECT lease_token,lease_until FROM agent_output_maintenance"
                                        + " WHERE scope_key=? AND work_kind=? AND shard_id=? FOR"
                                        + " UPDATE",
                                    lease.scope(),
                                    lease.kind(),
                                    lease.shard());
                    long now = store.now();
                    if (rows.isEmpty()
                            || !lease.token().equals(rows.getFirst().get("lease_token"))
                            || ((Number) rows.getFirst().get("lease_until")).longValue() <= now)
                        return false;
                    int failures = failed ? Math.min(20, lease.failures() + 1) : 0;
                    long delay =
                            failed
                                    ? Math.min(
                                            settings.maxFailureBackoffMs(),
                                            settings.failureBackoffMs()
                                                    * (1L << Math.min(19, failures - 1)))
                                    : wrapped ? settings.idleBackoffMs() : 0;
                    db.update(
                            "UPDATE agent_output_maintenance SET"
                                + " cursor_id=?,lease_token=NULL,lease_until=0,next_at=?,failures=?"
                                + " WHERE scope_key=? AND work_kind=? AND shard_id=?",
                            wrapped ? "" : cursor,
                            now + delay,
                            failures,
                            lease.scope(),
                            lease.kind(),
                            lease.shard());
                    return true;
                });
    }

    private void ensure(String scope, String kind) {
        String key = scope + ":" + kind;
        if (initialized.contains(key)) return;
        synchronized (initialized) {
            if (initialized.contains(key)) return;
            store.transaction(
                    () -> {
                        var batch = new ArrayList<Object[]>();
                        for (int shard = 0; shard < SHARDS; shard++)
                            batch.add(new Object[] {scope, kind, shard});
                        db.batchUpdate(
                                "INSERT INTO agent_output_maintenance(scope_key,work_kind,shard_id)"
                                    + " VALUES(?,?,?) ON DUPLICATE KEY UPDATE scope_key=scope_key",
                                batch);
                        return null;
                    });
            initialized.add(key);
        }
    }

    private static void validate(String scope, String kind) {
        if (scope == null
                || !scope.matches("[a-f0-9]{64}")
                || !Set.of("projection", "cleanup").contains(kind))
            throw new IllegalArgumentException("invalid maintenance scope");
    }

    private static void fresh() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("output maintenance requires a fresh transaction");
    }
}
