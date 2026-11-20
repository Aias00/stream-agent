package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Bounded, read-only external delivery reconciliation coordinator. Never re-issues external writes;
 * locks strictly follow {@code tenant -> client -> delivery_tool_call -> delivery_reconciliation}.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class DeliveryReconciliations {
    static final long[] DELAYS = {120_000L, 300_000L, 900_000L};
    static final int MAX_ATTEMPTS = 3;
    private static final String TOOL_KEY_PATTERN = "[a-z][a-z0-9_]{0,63}@[A-Za-z0-9_.-]{1,32}";
    private static final String CODE_PATTERN = "[A-Za-z0-9_.:-]{1,64}";
    private static final String RECEIPT_ID_PATTERN = "[A-Za-z0-9_.:-]{1,128}";

    public record Result(
            int scanned, int reconciled, int deferred, int held, int exhausted, int failed) {
        public static final Result EMPTY = new Result(0, 0, 0, 0, 0, 0);

        private Result plus(Result other) {
            return new Result(
                    scanned + other.scanned,
                    reconciled + other.reconciled,
                    deferred + other.deferred,
                    held + other.held,
                    exhausted + other.exhausted,
                    failed + other.failed);
        }
    }

    private record Cursor(long nextCheck, String operationId) {}

    private enum ClaimStatus {
        SKIPPED,
        ALREADY_COMPLETED,
        HELD,
        READY
    }

    private record Claimed(
            ClaimStatus status,
            DeliveryReconciler.Context context,
            DeliveryReconciler reconciler) {}

    private static final Cursor START = new Cursor(Long.MIN_VALUE, "");
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final ObjectMapper json;
    private final Map<String, DeliveryReconciler> reconcilers;
    private final List<String> toolKeys;
    private final boolean enabled;
    private final int batchSize;
    private final long leaseMs;

    @Value("${agent.local-execution.enabled:false}")
    private boolean localExecution;

    private final Object cursorLock = new Object();
    private Cursor cursor = START;

    public DeliveryReconciliations(
            JdbcTemplate db,
            TransactionTemplate transactions,
            DurableStore store,
            TenantGovernance governance,
            ObjectMapper json,
            List<DeliveryReconciler> reconcilers,
            @Value("${agent.delivery.reconciliation.enabled:false}") boolean enabled,
            @Value("${agent.delivery.reconciliation.batch-size:16}") int batchSize,
            @Value("${agent.delivery.reconciliation.lease-ms:30000}") long leaseMs) {
        if (batchSize < 1 || batchSize > 256 || leaseMs < 1000 || leaseMs > 300_000)
            throw new IllegalArgumentException("invalid delivery reconciliation limits");
        this.db = Objects.requireNonNull(db);
        this.store = Objects.requireNonNull(store);
        this.governance = governance;
        this.json = Objects.requireNonNull(json);
        this.tx =
                new TransactionTemplate(
                        Objects.requireNonNull(transactions.getTransactionManager()));
        this.tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
        var map = new LinkedHashMap<String, DeliveryReconciler>();
        for (var r : reconcilers == null ? List.<DeliveryReconciler>of() : reconcilers) {
            Objects.requireNonNull(r, "reconciler");
            String key = r.toolKey();
            if (key == null || !key.matches(TOOL_KEY_PATTERN))
                throw new IllegalArgumentException("invalid delivery reconciler tool key");
            if (map.put(key, r) != null)
                throw new IllegalArgumentException("duplicate delivery reconciler: " + key);
        }
        this.reconcilers = Map.copyOf(map);
        this.toolKeys = map.keySet().stream().sorted().toList();
        this.enabled = enabled;
        this.batchSize = batchSize;
        this.leaseMs = leaseMs;
    }

    public boolean enabled() {
        return enabled && !reconcilers.isEmpty() && (!localExecution || store.executionFloor() > 0);
    }

    /** Idempotently enqueue a started delivery operation; never overwrites terminal states. */
    public void enqueue(String operationId, String clientId, String toolKey) {
        enqueue(operationId, clientId, toolKey, store.now());
    }

    void enqueue(String operationId, String clientId, String toolKey, long now) {
        if (operationId == null
                || operationId.isBlank()
                || operationId.length() > 36
                || clientId == null
                || clientId.isBlank()
                || clientId.length() > 64
                || toolKey == null
                || !toolKey.matches(TOOL_KEY_PATTERN))
            throw new IllegalArgumentException("invalid delivery reconciliation enqueue arguments");
        long nextCheckAt = Math.addExact(now, DELAYS[0]);
        db.update(
                "INSERT INTO agent_delivery_reconciliation("
                        + "operation_id,client_id,tool_key,state,attempts,max_attempts,"
                        + "next_check_at,lease_until,created_at,updated_at)"
                        + " VALUES(?,?,?,'PENDING',0,?,?,0,?,?)"
                        + " ON DUPLICATE KEY UPDATE operation_id=operation_id",
                operationId,
                clientId,
                toolKey,
                MAX_ATTEMPTS,
                nextCheckAt,
                now,
                now);
    }

    /** Close out reconciliation when a normal receipt or manual reconciliation commits. */
    public void markReconciled(String operationId) {
        if (operationId == null || operationId.isBlank()) return;
        db.update(
                "UPDATE agent_delivery_reconciliation SET"
                        + " state='RECONCILED',last_code='RECEIPT_RECORDED',hold_reason=NULL,"
                        + " lease_owner=NULL,lease_until=0,updated_at=?"
                        + " WHERE operation_id=? AND state<>'RECONCILED'",
                store.now(),
                operationId);
    }

    /** Bounded, restartable worker sweep. External reads run strictly outside DB transactions. */
    public Result sweep(String workerId) {
        if (workerId == null || !workerId.matches("[A-Za-z0-9_-]{1,128}"))
            throw new IllegalArgumentException("invalid reconciliation worker id");
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("delivery reconciliation requires a fresh transaction");
        if (!enabled()) return Result.EMPTY;
        long at = store.now();
        List<Map<String, Object>> candidates;
        synchronized (cursorLock) {
            candidates = page(at, cursor);
            if (candidates.isEmpty() && !cursor.equals(START)) {
                cursor = START;
                candidates = page(at, cursor);
            }
            if (!candidates.isEmpty()) {
                var last = candidates.getLast();
                cursor =
                        new Cursor(
                                number(last, "next_check_at"), (String) last.get("operation_id"));
            }
        }
        var result = Result.EMPTY;
        for (var candidate : candidates) {
            String opId = (String) candidate.get("operation_id");
            String clientId = (String) candidate.get("client_id");
            String toolKey = (String) candidate.get("tool_key");
            var reconciler = reconcilers.get(toolKey);
            if (reconciler == null) continue;
            try {
                Claimed claimed =
                        Objects.requireNonNull(
                                tx.execute(s -> claim(opId, clientId, toolKey, workerId)));
                switch (claimed.status()) {
                    case SKIPPED -> result = result.plus(new Result(1, 0, 0, 0, 0, 0));
                    case ALREADY_COMPLETED -> result = result.plus(new Result(1, 1, 0, 0, 0, 0));
                    case HELD -> result = result.plus(new Result(1, 0, 0, 1, 0, 0));
                    case READY -> {
                        DeliveryReconciler.Outcome outcome;
                        try {
                            outcome = reconciler.reconcile(claimed.context());
                            if (outcome == null)
                                outcome =
                                        new DeliveryReconciler.Outcome.RetryLater(
                                                "RECONCILIATION_EMPTY_OUTCOME");
                        } catch (RuntimeException unavailable) {
                            outcome =
                                    new DeliveryReconciler.Outcome.RetryLater(
                                            "RECONCILIATION_UNAVAILABLE");
                        }
                        final var resolved = outcome;
                        Result settled =
                                Objects.requireNonNull(
                                        tx.execute(
                                                s ->
                                                        settle(
                                                                opId,
                                                                clientId,
                                                                workerId,
                                                                claimed.context(),
                                                                claimed.reconciler(),
                                                                resolved)));
                        result = result.plus(settled);
                    }
                }
            } catch (RuntimeException failure) {
                result = result.plus(new Result(1, 0, 0, 0, 0, 1));
            }
        }
        return result;
    }

    private List<Map<String, Object>> page(long cutoff, Cursor from) {
        if (toolKeys.isEmpty()) return List.of();
        long floor = store.executionFloor();
        if (localExecution && floor <= 0) return List.of();
        var args = new ArrayList<Object>();
        String placeholders = String.join(",", Collections.nCopies(toolKeys.size(), "?"));
        args.addAll(toolKeys);
        String floorClause = "";
        if (floor > 0) {
            floorClause = " AND r.created_at>?";
            args.add(floor);
        }
        args.add(cutoff);
        args.add(cutoff);
        args.add(from.nextCheck());
        args.add(from.nextCheck());
        args.add(from.operationId());
        args.add(batchSize);
        return rows(
                "SELECT r.operation_id,r.client_id,r.tool_key,r.next_check_at"
                        + " FROM agent_delivery_reconciliation r"
                        + " WHERE r.state='PENDING'"
                        + " AND r.tool_key IN ("
                        + placeholders
                        + ")"
                        + floorClause
                        + " AND r.next_check_at<=?"
                        + " AND r.lease_until<=?"
                        + " AND (r.next_check_at>? OR (r.next_check_at=? AND r.operation_id>?))"
                        + " ORDER BY r.next_check_at,r.operation_id LIMIT ?",
                args.toArray());
    }

    private Claimed claim(String opId, String clientId, String toolKey, String workerId) {
        if (!lockGates(clientId, true)) return new Claimed(ClaimStatus.SKIPPED, null, null);
        var calls =
                rows(
                        "SELECT * FROM agent_delivery_tool_call WHERE operation_id=?"
                                + " FOR UPDATE SKIP LOCKED",
                        opId);
        if (calls.isEmpty()) return new Claimed(ClaimStatus.SKIPPED, null, null);
        var recons =
                rows(
                        "SELECT * FROM agent_delivery_reconciliation WHERE operation_id=?"
                                + " FOR UPDATE SKIP LOCKED",
                        opId);
        if (recons.isEmpty()) return new Claimed(ClaimStatus.SKIPPED, null, null);
        var call = calls.getFirst();
        var recon = recons.getFirst();
        long now = store.now();
        long floor = store.executionFloor();
        if (floor > 0 && number(recon, "created_at") <= floor)
            return new Claimed(ClaimStatus.SKIPPED, null, null);
        if (!"PENDING".equals(recon.get("state"))
                || !clientId.equals(recon.get("client_id"))
                || !toolKey.equals(recon.get("tool_key"))
                || number(recon, "next_check_at") > now
                || number(recon, "lease_until") > now)
            return new Claimed(ClaimStatus.SKIPPED, null, null);
        String callStatus = (String) call.get("status");
        if ("COMPLETED".equals(callStatus)) {
            db.update(
                    "UPDATE agent_delivery_reconciliation SET"
                            + " state='RECONCILED',last_code='RECEIPT_RECORDED',hold_reason=NULL,"
                            + " lease_owner=NULL,lease_until=0,updated_at=? WHERE operation_id=?",
                    now,
                    opId);
            return new Claimed(ClaimStatus.ALREADY_COMPLETED, null, null);
        }
        if (!"STARTED".equals(callStatus)) {
            db.update(
                    "UPDATE agent_delivery_reconciliation SET"
                            + " state='HELD',last_code='DELIVERY_NOT_STARTED',"
                            + " hold_reason='DELIVERY_NOT_STARTED',lease_owner=NULL,lease_until=0,"
                            + " updated_at=? WHERE operation_id=?",
                    now,
                    opId);
            return new Claimed(ClaimStatus.HELD, null, null);
        }
        TaskDeliveryTools.Request request;
        try {
            request =
                    json.readValue(
                            (String) call.get("request_json"), TaskDeliveryTools.Request.class);
        } catch (Exception invalid) {
            db.update(
                    "UPDATE agent_delivery_reconciliation SET"
                            + " state='HELD',last_code='INVALID_DELIVERY_REQUEST',"
                            + " hold_reason='INVALID_DELIVERY_REQUEST',lease_owner=NULL,"
                            + " lease_until=0,updated_at=? WHERE operation_id=?",
                    now,
                    opId);
            return new Claimed(ClaimStatus.HELD, null, null);
        }
        if (request == null || !toolKey.equals(request.tool() + "@" + request.version())) {
            db.update(
                    "UPDATE agent_delivery_reconciliation SET"
                            + " state='HELD',last_code='DELIVERY_TOOL_MISMATCH',"
                            + " hold_reason='DELIVERY_TOOL_MISMATCH',lease_owner=NULL,"
                            + " lease_until=0,updated_at=? WHERE operation_id=?",
                    now,
                    opId);
            return new Claimed(ClaimStatus.HELD, null, null);
        }
        long leaseUntil = Math.addExact(now, leaseMs);
        db.update(
                "UPDATE agent_delivery_reconciliation SET"
                        + " lease_owner=?,lease_until=?,updated_at=? WHERE operation_id=?",
                workerId,
                leaseUntil,
                now,
                opId);
        var context =
                new DeliveryReconciler.Context(
                        opId,
                        (String) call.get("task_id"),
                        clientId,
                        request.tool(),
                        request.version(),
                        request.operation(),
                        request.resource(),
                        request.parameters(),
                        number(recon, "created_at"));
        return new Claimed(ClaimStatus.READY, context, reconcilers.get(toolKey));
    }

    private Result settle(
            String opId,
            String clientId,
            String workerId,
            DeliveryReconciler.Context context,
            DeliveryReconciler reconciler,
            DeliveryReconciler.Outcome outcome) {
        if (!lockGates(clientId, false)) return new Result(1, 0, 0, 0, 0, 0);
        var calls =
                rows(
                        "SELECT * FROM agent_delivery_tool_call WHERE operation_id=? FOR UPDATE",
                        opId);
        var recons =
                rows(
                        "SELECT * FROM agent_delivery_reconciliation WHERE operation_id=?"
                                + " FOR UPDATE",
                        opId);
        if (calls.isEmpty() || recons.isEmpty()) return new Result(1, 0, 0, 0, 0, 0);
        var call = calls.getFirst();
        var recon = recons.getFirst();
        long now = store.now();
        if (!"PENDING".equals(recon.get("state"))
                || !workerId.equals(recon.get("lease_owner"))
                || number(recon, "lease_until") < now) return new Result(1, 0, 0, 0, 0, 0);
        String callStatus = (String) call.get("status");
        if ("COMPLETED".equals(callStatus)) {
            db.update(
                    "UPDATE agent_delivery_reconciliation SET"
                            + " state='RECONCILED',last_code='RECEIPT_RECORDED',hold_reason=NULL,"
                            + " lease_owner=NULL,lease_until=0,updated_at=? WHERE operation_id=?",
                    now,
                    opId);
            return new Result(1, 1, 0, 0, 0, 0);
        }
        if (!"STARTED".equals(callStatus)) {
            holdRow(opId, "DELIVERY_NOT_STARTED", now);
            return new Result(1, 0, 0, 1, 0, 0);
        }
        int currentAttempts = ((Number) recon.get("attempts")).intValue();
        int maxAttempts = Math.max(1, ((Number) recon.get("max_attempts")).intValue());
        if (outcome instanceof DeliveryReconciler.Outcome.Matched matched) {
            JsonNode receipt = matched.receiptJson();
            if (!validReceipt(receipt)) {
                holdRow(opId, "INVALID_DELIVERY_RECEIPT", now);
                return new Result(1, 0, 0, 1, 0, 0);
            }
            String holdCode = reconciler.onMatched(context, receipt);
            if (holdCode != null && !holdCode.isBlank()) {
                holdRow(opId, safeCode(holdCode, "RECONCILIATION_HELD"), now);
                return new Result(1, 0, 0, 1, 0, 0);
            }
            int updated =
                    db.update(
                            "UPDATE agent_delivery_tool_call SET"
                                    + " status='COMPLETED',receipt_json=?,updated_at=?"
                                    + " WHERE operation_id=? AND status='STARTED'",
                            receipt.toString(),
                            now,
                            opId);
            if (updated != 1) throw new IllegalStateException("delivery tool call state conflict");
            db.update(
                    "UPDATE agent_delivery_reconciliation SET"
                            + " state='RECONCILED',attempts=attempts+1,last_code='RECONCILED',"
                            + " hold_reason=NULL,lease_owner=NULL,lease_until=0,updated_at=?"
                            + " WHERE operation_id=?",
                    now,
                    opId);
            return new Result(1, 1, 0, 0, 0, 0);
        }
        if (outcome instanceof DeliveryReconciler.Outcome.Hold hold) {
            holdRow(opId, safeCode(hold.code(), "RECONCILIATION_HELD"), now);
            return new Result(1, 0, 0, 1, 0, 0);
        }
        String code;
        if (outcome instanceof DeliveryReconciler.Outcome.NotFound notFound) {
            code = safeCode(notFound.code(), "DELIVERY_REMOTE_NOT_FOUND");
        } else if (outcome instanceof DeliveryReconciler.Outcome.RetryLater retryLater) {
            code = safeCode(retryLater.code(), "RECONCILIATION_RETRY_LATER");
        } else {
            code = "RECONCILIATION_UNAVAILABLE";
        }
        int nextAttempts = currentAttempts + 1;
        if (nextAttempts >= maxAttempts) {
            db.update(
                    "UPDATE agent_delivery_reconciliation SET"
                            + " state='EXHAUSTED',attempts=?,last_code=?,hold_reason=?,"
                            + " lease_owner=NULL,lease_until=0,updated_at=? WHERE operation_id=?",
                    nextAttempts,
                    code,
                    code,
                    now,
                    opId);
            return new Result(1, 0, 0, 0, 1, 0);
        }
        long delay = DELAYS[Math.min(nextAttempts, DELAYS.length - 1)];
        db.update(
                "UPDATE agent_delivery_reconciliation SET"
                        + " state='PENDING',attempts=?,next_check_at=?,last_code=?,"
                        + " lease_owner=NULL,lease_until=0,updated_at=? WHERE operation_id=?",
                nextAttempts,
                Math.addExact(now, delay),
                code,
                now,
                opId);
        return new Result(1, 0, 1, 0, 0, 0);
    }

    private void holdRow(String opId, String code, long now) {
        db.update(
                "UPDATE agent_delivery_reconciliation SET"
                        + " state='HELD',attempts=attempts+1,last_code=?,hold_reason=?,"
                        + " lease_owner=NULL,lease_until=0,updated_at=? WHERE operation_id=?",
                code,
                code,
                now,
                opId);
    }

    private boolean lockGates(String clientId, boolean skipLocked) {
        String lockClause = skipLocked ? " FOR UPDATE SKIP LOCKED" : " FOR UPDATE";
        if (governance != null && governance.enabled()) {
            if (db.queryForList(
                            "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id=?"
                                    + lockClause,
                            String.class,
                            ApiAccess.tenant(clientId))
                    .isEmpty()) return false;
        }
        return !db.queryForList(
                        "SELECT client_id FROM agent_api_client WHERE client_id=? AND enabled=TRUE"
                                + lockClause,
                        String.class,
                        clientId)
                .isEmpty();
    }

    private static boolean validReceipt(JsonNode receipt) {
        if (receipt == null || !receipt.isObject()) return false;
        String encoded = receipt.toString();
        if (encoded.length() > 8192 || encoded.getBytes(StandardCharsets.UTF_8).length > 8192)
            return false;
        return receipt.path("external_id").isTextual()
                && receipt.path("external_id").asText().matches(RECEIPT_ID_PATTERN);
    }

    private static String safeCode(String value, String fallback) {
        if (value != null && value.matches(CODE_PATTERN)) return value;
        return fallback;
    }

    private List<Map<String, Object>> rows(String sql, Object... args) {
        return db.queryForList(sql, args).stream()
                .map(
                        r -> {
                            Map<String, Object> m = new LinkedHashMap<>();
                            r.forEach((k, v) -> m.put(k.toLowerCase(Locale.ROOT), v));
                            return m;
                        })
                .toList();
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }
}
