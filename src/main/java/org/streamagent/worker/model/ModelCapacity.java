package org.streamagent.worker.model;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.execution.WorkerNotifications;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;

/** Shared chat admission, inside the existing application -> session -> capacity transaction. */
@Component("sharedModelCapacity")
@EnabledRole("worker")
public final class ModelCapacity {
    public static final class Limited extends IllegalStateException
            implements org.streamagent.domain.execution.RecoveryDecisions.CodedFailure {
        private final String code;
        private final long retryAt;

        public Limited(String code) {
            this(code, 0);
        }

        public Limited(String code, long retryAt) {
            super(code);
            if (retryAt < 0 || (retryAt > 0 && !"model_capacity_exceeded".equals(code)))
                throw new IllegalArgumentException("invalid model capacity retry");
            this.code = code;
            this.retryAt = retryAt;
        }

        @Override
        public String recoveryCode() {
            return code.toUpperCase(java.util.Locale.ROOT);
        }

        @Override
        public org.streamagent.domain.execution.RecoveryDecisions.Category recoveryCategory() {
            return temporary()
                    ? org.streamagent.domain.execution.RecoveryDecisions.Category.CAPACITY_DEFERRED
                    : org.streamagent.domain.execution.RecoveryDecisions.Category
                            .OPERATOR_ATTENTION;
        }

        public String code() {
            return code;
        }

        public boolean temporary() {
            return retryAt > 0;
        }

        /**
         * Earliest next admission attempt in shared database milliseconds; zero means permanent.
         */
        public long retryAt() {
            return retryAt;
        }
    }

    private record Limits(int concurrent, long rpm, long tpm) {}

    private final JdbcTemplate db;
    private final DurableStore store;
    private final ExecutionTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkerNotifications workerNotifications;

    private final boolean enabled, hasRoutes;
    private final long callNanos, callMillis, grace;
    private final Map<String, String> routes;
    private final Map<String, Limits> buckets;
    private final String policy;

    public ModelCapacity(
            JdbcTemplate db,
            DurableStore store,
            ModelCapacitySettings settings,
            ModelSettings models,
            ExecutionTelemetry telemetry) {
        this.db = db;
        this.store = store;
        this.telemetry = telemetry;
        settings.validate();
        enabled = settings.isEnabled();
        callNanos = TimeUnit.SECONDS.toNanos(settings.getMaxCallSeconds());
        callMillis = TimeUnit.SECONDS.toMillis(settings.getMaxCallSeconds());
        grace = settings.getExpiryGraceMs();
        var mapping = new TreeMap<String, String>();
        if ("compatible".equals(models.getMode()))
            mapping.put("default", models.getCapacityBucket());
        models.getRoutes()
                .forEach(
                        (id, route) -> {
                            if (route.isEnabled()) mapping.put(id, route.getCapacityBucket());
                        });
        routes = Collections.unmodifiableMap(mapping);
        hasRoutes = !routes.isEmpty();
        var limits = new TreeMap<String, Limits>();
        var serialized = new TreeMap<String, Object>();
        settings.getBuckets()
                .forEach(
                        (id, bucket) -> {
                            limits.put(
                                    id,
                                    new Limits(
                                            bucket.getMaxConcurrent(),
                                            bucket.getRequestsPerMinute(),
                                            bucket.getTokensPerMinute()));
                            serialized.put(
                                    id,
                                    new TreeMap<>(
                                            Map.of(
                                                    "concurrent",
                                                    bucket.getMaxConcurrent(),
                                                    "rpm",
                                                    bucket.getRequestsPerMinute(),
                                                    "tpm",
                                                    bucket.getTokensPerMinute())));
                        });
        buckets = Collections.unmodifiableMap(limits);
        if (enabled && routes.values().stream().anyMatch(bucket -> !buckets.containsKey(bucket)))
            throw new IllegalArgumentException("model route references an unknown capacity bucket");
        // No endpoint, credentials, model name or free-form provider label in the persistent
        // policy.
        var configured = new TreeMap<String, Object>();
        configured.put("version", 1);
        configured.put("enabled", enabled);
        if (enabled) {
            configured.put("routes", routes);
            configured.put("buckets", serialized);
            configured.put("maxCallSeconds", settings.getMaxCallSeconds());
            configured.put("expiryGraceMs", grace);
        }
        policy = store.json(configured);
    }

    public boolean enforced() {
        return enabled;
    }

    /**
     * Caller owns the live run's session fence and transaction. Never opens a network request here.
     */
    public Permit admit(
            DurableStore.Run run, String callId, String route, String bucket, long reservedTokens) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("model admission requires a fenced transaction");
        if (run == null
                || callId == null
                || !callId.matches("[0-9a-f-]{36}")
                || reservedTokens < 0
                || reservedTokens > Integer.MAX_VALUE)
            throw new IllegalArgumentException("invalid model admission");
        lock();
        checkPolicy();
        if (!enabled) return null;
        if (!Objects.equals(routes.get(route), bucket) || !buckets.containsKey(bucket))
            throw new Limited("model_capacity_policy_mismatch");
        var limit = buckets.get(bucket);
        // A request larger than the whole bucket can never fit, even after another call releases.
        if (limit.tpm() > 0 && reservedTokens > limit.tpm()) reject("tpm", 0);
        long at = store.now();
        // Execution ownership expiry alone says nothing about an in-flight upstream request.
        db.update("DELETE FROM agent_model_permit WHERE lease_until<=?", at);
        var live =
                db.queryForList(
                        "SELECT call_id FROM agent_model_permit WHERE bucket_id=? FOR UPDATE",
                        String.class,
                        bucket);
        if (live.size() >= limit.concurrent()) reject("concurrency", Math.addExact(at, 1000));
        var rows =
                db.queryForList(
                        "SELECT minute_start,request_count,reserved_tokens FROM"
                                + " agent_model_capacity_window WHERE bucket_id=? FOR UPDATE",
                        bucket);
        long minute = Math.floorDiv(at, 60000L) * 60000L, requests = 0, tokens = 0;
        if (!rows.isEmpty()) {
            var row = rows.getFirst();
            long previous = ((Number) row.get("minute_start")).longValue();
            // A backwards database clock never refreshes the same quota early.
            if (previous >= minute) {
                minute = previous;
                requests = ((Number) row.get("request_count")).longValue();
                tokens = ((Number) row.get("reserved_tokens")).longValue();
            }
        }
        if (limit.rpm() > 0 && requests >= limit.rpm()) reject("rpm", Math.addExact(minute, 60000));
        if (limit.tpm() > 0 && tokens > limit.tpm() - reservedTokens)
            reject("tpm", Math.addExact(minute, 60000));
        if (Thread.currentThread().isInterrupted())
            throw new CancellationException("model admission interrupted");
        if (rows.isEmpty())
            db.update(
                    "INSERT INTO"
                        + " agent_model_capacity_window(bucket_id,minute_start,request_count,reserved_tokens)"
                        + " VALUES(?,?,?,?)",
                    bucket,
                    minute,
                    1,
                    reservedTokens);
        else
            db.update(
                    "UPDATE agent_model_capacity_window SET"
                            + " minute_start=?,request_count=?,reserved_tokens=? WHERE bucket_id=?",
                    minute,
                    Math.addExact(requests, 1),
                    Math.addExact(tokens, reservedTokens),
                    bucket);
        long beforeClock = System.nanoTime();
        long checkedAt = store.now();
        String token = UUID.randomUUID().toString();
        db.update(
                "INSERT INTO"
                    + " agent_model_permit(call_id,permit_token,run_id,execution_epoch,bucket_id,lease_until)"
                    + " VALUES(?,?,?,?,?,?)",
                callId,
                token,
                run.id(),
                run.epoch(),
                bucket,
                checkedAt + callMillis + grace);
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        event("agent.model.admission", "accepted");
                    }
                });
        return new Permit(callId, token, beforeClock + callNanos);
    }

    private void reject(String reason, long retryAt) {
        event("agent.model.admission", reason + "_limited");
        throw new Limited("model_capacity_exceeded", retryAt);
    }

    private void event(String operation, String outcome) {
        try {
            telemetry.event(operation, outcome);
        } catch (RuntimeException failure) {
            org.slf4j.LoggerFactory.getLogger(ModelCapacity.class)
                    .warn(
                            "Model capacity observation unavailable operation={} outcome={}",
                            operation,
                            outcome);
        }
    }

    private void lock() {
        if (db.queryForList(
                                "SELECT lock_id FROM agent_model_capacity_lock WHERE lock_id=1 FOR"
                                        + " UPDATE")
                        .size()
                != 1) throw new IllegalStateException("model capacity lock missing");
    }

    private void checkPolicy() {
        var saved =
                db.queryForList(
                        "SELECT policy_json FROM agent_model_capacity_policy WHERE policy_id=1 FOR"
                                + " UPDATE",
                        String.class);
        if (saved.isEmpty())
            db.update(
                    "INSERT INTO"
                        + " agent_model_capacity_policy(policy_id,revision,policy_json,updated_at)"
                        + " VALUES(1,1,?,?)",
                    policy,
                    store.now());
        else if (!policy.equals(saved.getFirst())) {
            event("agent.model.admission", "policy_mismatch");
            throw new Limited("model_capacity_policy_mismatch");
        }
    }

    public void checkConfiguration() {
        if (!hasRoutes) return; // A fake-only worker cannot contact a model provider.
        requireStandalone();
        store.transaction(
                () -> {
                    lock();
                    checkPolicy();
                    return null;
                });
    }

    private static void requireStandalone() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "model permit cleanup requires a standalone transaction");
    }

    public final class Permit implements AutoCloseable {
        private final String callId, token;
        private final long deadlineNanos;
        private volatile boolean closed;

        private Permit(String callId, String token, long deadlineNanos) {
            this.callId = callId;
            this.token = token;
            this.deadlineNanos = deadlineNanos;
        }

        public Duration remaining() {
            long nanos = deadlineNanos - System.nanoTime();
            if (closed || nanos <= 0) throw new Limited("model_capacity_call_expired");
            return Duration.ofNanos(nanos);
        }

        @Override
        public synchronized void close() {
            requireStandalone();
            if (closed) return;
            final int removed;
            try {
                removed =
                        store.transaction(
                                () -> {
                                    lock();
                                    int deleted =
                                            db.update(
                                                    "DELETE FROM agent_model_permit WHERE call_id=?"
                                                            + " AND permit_token=?",
                                                    callId,
                                                    token);
                                    if (deleted > 0 && workerNotifications != null)
                                        TransactionSynchronizationManager.registerSynchronization(
                                                new TransactionSynchronization() {
                                                    @Override
                                                    public void afterCommit() {
                                                        try {
                                                            workerNotifications.committed();
                                                        } catch (RuntimeException failure) {
                                                            org.slf4j.LoggerFactory.getLogger(
                                                                            ModelCapacity.class)
                                                                    .warn(
                                                                            "Model permit release"
                                                                                    + " wakeup"
                                                                                    + " unavailable"
                                                                                    + " type={}",
                                                                            failure.getClass()
                                                                                    .getSimpleName());
                                                        }
                                                    }
                                                });
                                    return deleted;
                                });
            } catch (RuntimeException failure) {
                event("agent.model.release", "error");
                throw failure;
            }
            closed = true;
            event("agent.model.release", removed == 0 ? "absent" : "released");
        }
    }
}
