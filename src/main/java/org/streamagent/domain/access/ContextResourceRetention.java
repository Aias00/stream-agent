package org.streamagent.domain.access;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Optional body retirement. Finite metadata expiry is handled by ContextHistoryRetention. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ContextResourceRetention {
    private static final long MAX_RETENTION_MS = 365L * 24 * 60 * 60 * 1000;
    private static final long NEVER = Long.MAX_VALUE;

    public record Result(
            int scanned, int eligible, int purged, long purgedBytes, int skipped, int failed) {
        private static final Result EMPTY = new Result(0, 0, 0, 0, 0, 0);

        private Result plus(Result other) {
            return new Result(
                    scanned + other.scanned,
                    eligible + other.eligible,
                    purged + other.purged,
                    purgedBytes + other.purgedBytes,
                    skipped + other.skipped,
                    failed + other.failed);
        }
    }

    private record Cursor(long nextCheck, String id) {}

    private static final Cursor START = new Cursor(Long.MIN_VALUE, "");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DurableStore store;
    private final long unusedRetentionMs, terminalRetentionMs, cleanupDelayMs;
    private final boolean dryRun;
    private final int cleanupBatch;
    private Cursor cursor = START;
    private long sweepAt = Long.MIN_VALUE;

    public ContextResourceRetention(
            JdbcTemplate db,
            TransactionTemplate transactions,
            DurableStore store,
            @Value("${agent.api.context.unused-retention-ms:0}") long unusedRetentionMs,
            @Value("${agent.api.context.terminal-retention-ms:0}") long terminalRetentionMs,
            @Value("${agent.api.context.cleanup-dry-run:true}") boolean dryRun,
            @Value("${agent.api.context.cleanup-batch:32}") int cleanupBatch,
            @Value("${agent.api.context.cleanup-delay-ms:60000}") long cleanupDelayMs) {
        retention(unusedRetentionMs);
        retention(terminalRetentionMs);
        if (cleanupBatch < 1
                || cleanupBatch > 256
                || cleanupDelayMs < 1000
                || cleanupDelayMs > 3600000)
            throw new IllegalArgumentException("invalid context retention scan limits");
        this.db = Objects.requireNonNull(db);
        this.store = Objects.requireNonNull(store);
        this.tx =
                new TransactionTemplate(
                        Objects.requireNonNull(transactions.getTransactionManager()));
        // Each candidate is evaluated from committed state after obtaining its admission gate.
        // A caller's existing repeatable-read snapshot must not hide a newly committed reference.
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        this.unusedRetentionMs = unusedRetentionMs;
        this.terminalRetentionMs = terminalRetentionMs;
        this.dryRun = dryRun;
        this.cleanupBatch = cleanupBatch;
        this.cleanupDelayMs = cleanupDelayMs;
    }

    private static void retention(long value) {
        if (value != 0 && (value < 1000 || value > MAX_RETENTION_MS))
            throw new IllegalArgumentException("invalid context retention window");
    }

    public boolean enabled() {
        return unusedRetentionMs > 0 || terminalRetentionMs > 0;
    }

    public boolean dryRun() {
        return dryRun;
    }

    /**
     * Bounded, restartable scan; only committed per-resource transactions contribute purge counts.
     */
    public synchronized Result cleanup() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("context retention requires a fresh transaction");
        if (!enabled()) return Result.EMPTY;
        long at = store.now();
        if (sweepAt == Long.MIN_VALUE) sweepAt = at;
        var candidates = page(sweepAt);
        if (candidates.isEmpty() && !cursor.equals(START)) {
            cursor = START;
            sweepAt = at;
            candidates = page(sweepAt);
        } else if (candidates.isEmpty()) {
            // An empty first page must not retain an old cutoff forever when resources arrive
            // later.
            sweepAt = at;
            candidates = page(sweepAt);
        }
        var result = Result.EMPTY;
        for (var candidate : candidates) {
            // Advance even on a busy tenant. Otherwise a permanently locked prefix can hide
            // every later resource. Durable next_cleanup_at handles ordinary retained rows.
            String id = (String) candidate.get("resource_id");
            cursor = new Cursor(number(candidate, "next_cleanup_at"), id);
            try {
                var committed =
                        tx.execute(status -> inspect(id, (String) candidate.get("client_id")));
                result = result.plus(Objects.requireNonNull(committed));
            } catch (RuntimeException failed) {
                // The transaction rolled back. Neither body bytes nor uncommitted eligibility
                // are reported as purged; another scan retries this resource independently.
                result = result.plus(new Result(1, 0, 0, 0, 0, 1));
            }
        }
        return result;
    }

    private List<Map<String, Object>> page(long cutoff) {
        return db.queryForList(
                """
                SELECT resource_id,client_id,next_cleanup_at FROM agent_api_context_resource
                WHERE body IS NOT NULL AND next_cleanup_at<=? AND created_at<=?
                    AND (next_cleanup_at>? OR (next_cleanup_at=? AND resource_id>?))
                ORDER BY next_cleanup_at,resource_id LIMIT ?
                """,
                cutoff,
                cutoff,
                cursor.nextCheck(),
                cursor.nextCheck(),
                cursor.id(),
                cleanupBatch);
    }

    private Result inspect(String id, String client) {
        // Upload, new task admission and inherited workflow dispatch use this same ordering.
        // Do not create missing policy/client rows or wait while holding a resource lock.
        if (db.queryForList(
                        "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id=? FOR UPDATE"
                                + " SKIP LOCKED",
                        String.class,
                        ApiAccess.tenant(client))
                .isEmpty()) return skipped();
        if (db.queryForList(
                        "SELECT client_id FROM agent_api_client WHERE client_id=? FOR UPDATE SKIP"
                                + " LOCKED",
                        String.class,
                        client)
                .isEmpty()) return skipped();
        var rows =
                db.queryForList(
                        """
                        SELECT resource_id,client_id,revision,sha256,
                            created_at,byte_count,next_cleanup_at,CASE WHEN body IS NULL THEN 0 ELSE 1 END AS has_body
                        FROM agent_api_context_resource WHERE resource_id=? AND client_id=? FOR UPDATE SKIP LOCKED
                        """,
                        id,
                        client);
        if (rows.isEmpty()) return skipped();
        var resource = rows.getFirst();
        long at = store.now();
        if (number(resource, "has_body") == 0 || number(resource, "next_cleanup_at") > at)
            return skipped();

        var bindings = bindings(db, resource, client, at, id);
        boolean unused = bindings.refs() == 0;
        long window = unused ? unusedRetentionMs : terminalRetentionMs;
        long anchor = Math.max(number(resource, "created_at"), bindings.latest());
        boolean eligible =
                window > 0
                        && bindings.blocked() == 0
                        && anchor > 0
                        && anchor <= at
                        && at - anchor >= window;
        // A fixed sweep cutoff ensures repeatedly due active rows cannot keep pushing the
        // cursor forward forever and hide earlier rows that were busy during this sweep.
        long next = Math.addExact(Math.max(at, sweepAt), cleanupDelayMs);
        if (!eligible || dryRun) {
            db.update(
                    "UPDATE agent_api_context_resource SET next_cleanup_at=? WHERE resource_id=?",
                    next,
                    id);
            return new Result(1, eligible ? 1 : 0, 0, 0, 0, 0);
        }
        int changed =
                db.update(
                        """
                        UPDATE agent_api_context_resource SET body=NULL,online_retained=FALSE,purged_at=?,next_cleanup_at=?,
                            deleted_at=CASE WHEN deleted_at=0 THEN ? ELSE deleted_at END
                        WHERE resource_id=? AND body IS NOT NULL
                        """,
                        at,
                        NEVER,
                        at,
                        id);
        return new Result(1, 1, changed, changed == 0 ? 0 : number(resource, "byte_count"), 0, 0);
    }

    record Bindings(long refs, long blocked, long latest) {}

    /** Caller holds the same application admission gate and resource lock as binding. */
    static Bindings bindings(
            JdbcTemplate db, Map<String, Object> resource, String client, long at, String id) {
        var tasks =
                db.queryForMap(
                        """
                        SELECT COUNT(*) AS refs,COALESCE(MAX(r.finished_at),0) AS latest,
                            COALESCE(SUM(CASE WHEN t.task_id IS NULL OR t.client_id<>? OR r.run_id IS NULL
                                OR r.session_id<>t.session_id OR b.revision<>? OR b.sha256<>?
                                OR r.status IS NULL OR r.status NOT IN ('COMPLETED','FAILED','CANCELLED')
                                OR r.finished_at IS NULL OR r.finished_at<=0
                                OR r.lease_until IS NULL OR r.lease_until>? THEN 1 ELSE 0 END),0) AS blocked
                        FROM agent_api_task_context b LEFT JOIN agent_api_task t ON t.task_id=b.task_id
                            LEFT JOIN agent_run r ON r.run_id=t.run_id WHERE b.resource_id=?
                        """,
                        client,
                        number(resource, "revision"),
                        resource.get("sha256"),
                        at,
                        id);
        var workflows =
                db.queryForMap(
                        """
                        SELECT COUNT(*) AS refs,COALESCE(MAX(w.finished_at),0) AS latest,
                            COALESCE(SUM(CASE WHEN w.workflow_id IS NULL OR w.client_id<>?
                                OR b.revision<>? OR b.sha256<>? OR w.status IS NULL
                                OR w.status NOT IN ('COMPLETED','FAILED','CANCELLED','EXPIRED')
                                OR w.finished_at IS NULL OR w.finished_at<=0 THEN 1 ELSE 0 END),0) AS blocked
                        FROM agent_api_workflow_context b LEFT JOIN agent_api_workflow w ON w.workflow_id=b.workflow_id
                        WHERE b.resource_id=?
                        """,
                        client,
                        number(resource, "revision"),
                        resource.get("sha256"),
                        id);
        return new Bindings(
                number(tasks, "refs") + number(workflows, "refs"),
                number(tasks, "blocked") + number(workflows, "blocked"),
                Math.max(number(tasks, "latest"), number(workflows, "latest")));
    }

    private static Result skipped() {
        return new Result(1, 0, 0, 0, 1, 0);
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }
}
