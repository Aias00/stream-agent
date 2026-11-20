package org.streamagent.domain.access;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Finite evidence history. Task results and model usage are independent and remain intact. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ContextHistoryRetention {
    public record Result(int scanned, int deleted, int blocked, int failed) {}

    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContextRetentionPolicies retentionPolicies =
            new ContextRetentionPolicies(List.of(), List.of());

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final DurableStore store;
    private final List<String> clients;
    private final long retentionMs;
    private final int batch;
    private long cursorAt = Long.MIN_VALUE;
    private String cursorId = "";

    public ContextHistoryRetention(
            JdbcTemplate db,
            TransactionTemplate transactions,
            DurableStore store,
            @Value("${agent.api.context.history-clients:}") String clients,
            @Value("${agent.api.context.history-retention-ms:2592000000}") long retentionMs,
            @Value("${agent.api.context.history-cleanup-batch:32}") int batch) {
        this.db = db;
        this.store = store;
        this.clients =
                Arrays.stream(clients.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .distinct()
                        .sorted()
                        .toList();
        if (this.clients.stream().anyMatch(c -> !c.matches("[A-Za-z0-9_-]{1,64}"))
                || retentionMs < 1000
                || retentionMs > 31536000000L
                || batch < 1
                || batch > 256)
            throw new IllegalArgumentException("invalid context history retention");
        this.retentionMs = retentionMs;
        this.batch = batch;
        tx = new TransactionTemplate(transactions.getTransactionManager());
        tx.setIsolationLevel(TransactionDefinition.ISOLATION_READ_COMMITTED);
    }

    public boolean applies(String client) {
        return clients.contains(client);
    }

    public long retentionMs() {
        return retentionMs;
    }

    public synchronized Result cleanup() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("context history cleanup requires fresh transactions");
        if (clients.isEmpty()) return new Result(0, 0, 0, 0);
        long cutoff = store.now() - retentionMs;
        var page = page(cutoff);
        if (page.isEmpty()) {
            cursorAt = Long.MIN_VALUE;
            cursorId = "";
            page = page(cutoff);
        }
        int deleted = 0, blocked = 0, failed = 0;
        for (var candidate : page) {
            cursorAt = ((Number) candidate.get("purged_at")).longValue();
            cursorId = (String) candidate.get("resource_id");
            String id = cursorId, client = (String) candidate.get("client_id");
            try {
                if (Boolean.TRUE.equals(tx.execute(status -> expire(client, id, cutoff))))
                    deleted++;
                else blocked++;
            } catch (RuntimeException error) {
                failed++;
            }
        }
        return new Result(page.size(), deleted, blocked, failed);
    }

    private List<Map<String, Object>> page(long cutoff) {
        String in = String.join(",", Collections.nCopies(clients.size(), "?"));
        var args = new ArrayList<Object>(clients);
        args.add(cutoff);
        args.add(cursorAt);
        args.add(cursorAt);
        args.add(cursorId);
        args.add(batch);
        return db.queryForList(
                "SELECT resource_id,client_id,purged_at FROM agent_api_context_resource WHERE"
                        + " client_id IN ("
                        + in
                        + ") AND online_retained=FALSE AND body IS NULL AND purged_at>0 AND"
                        + " purged_at<=? AND (purged_at>? OR (purged_at=? AND resource_id>?)) ORDER"
                        + " BY purged_at,resource_id LIMIT ?",
                args.toArray());
    }

    /** Explicit owner-requested deletion uses the same terminal/lease checks, without a TTL. */
    public boolean forget(String client, String id) {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "context history deletion requires admission transaction");
        return expire(client, id, Long.MAX_VALUE);
    }

    private boolean expire(String client, String id, long cutoff) {
        if (db.queryForList(
                        "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id=? FOR UPDATE"
                                + " SKIP LOCKED",
                        String.class,
                        ApiAccess.tenant(client))
                .isEmpty()) return false;
        if (db.queryForList(
                        "SELECT client_id FROM agent_api_client WHERE client_id=? FOR UPDATE SKIP"
                                + " LOCKED",
                        String.class,
                        client)
                .isEmpty()) return false;
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_api_context_resource WHERE resource_id=? AND"
                                + " client_id=? FOR UPDATE SKIP LOCKED",
                        id,
                        client);
        if (rows.isEmpty()) return false;
        var row = rows.getFirst();
        long at = store.now();
        if (row.get("body") != null
                || row.get("purged_at") == null
                || number(row, "purged_at") <= 0
                || number(row, "purged_at") > cutoff) return false;
        // Generic lifecycle receipts and their identities are immutable. The legacy opt-in
        // history expiry path must not erase their metadata or deduplication identities.
        if (retentionPolicies.policy(client) != null
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_context_reference WHERE resource_id=?",
                                Integer.class,
                                id)
                        > 0
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_context_retirement WHERE resource_id=?",
                                Integer.class,
                                id)
                        > 0) return false;
        var refs =
                ContextResourceRetention.bindings(
                        db, row, at, store.executionFloor(), retentionPolicies);
        if (refs.blocked() > 0 || Math.max(number(row, "created_at"), refs.latest()) > cutoff)
            return false;
        // A terminal model Task may still belong to an unresolved WorkItem question/recovery.
        long unresolved =
                db.queryForObject(
                        """
                        SELECT COUNT(*) FROM agent_api_task_context c JOIN agent_work_attempt a ON a.task_id=c.task_id
                        JOIN agent_work_item w ON w.work_id=a.work_id WHERE c.resource_id=? AND w.status='OPEN' AND
                        (EXISTS(SELECT 1 FROM agent_work_attention q WHERE q.work_id=w.work_id AND q.state='OPEN')
                         OR EXISTS(SELECT 1 FROM agent_work_input i WHERE i.work_id=w.work_id AND i.state IN ('PENDING','RETURNED','DISPATCHED'))
                         OR NOT EXISTS(SELECT 1 FROM agent_work_report r WHERE r.attempt_id=a.attempt_id))
                        """,
                        Long.class,
                        id);
        if (unresolved > 0) return false;
        db.update(
                "UPDATE agent_api_task SET context_history_expired_at=CASE WHEN"
                        + " context_history_expired_at=0 THEN ? ELSE context_history_expired_at END"
                        + " WHERE task_id IN (SELECT task_id FROM agent_api_task_context WHERE"
                        + " resource_id=?)",
                at,
                id);
        db.update(
                "UPDATE agent_api_workflow SET context_history_expired_at=CASE WHEN"
                    + " context_history_expired_at=0 THEN ? ELSE context_history_expired_at END"
                    + " WHERE workflow_id IN (SELECT workflow_id FROM agent_api_workflow_context"
                    + " WHERE resource_id=?)",
                at,
                id);
        // Provenance duplicates attachment hashes; expire those entries as well, without
        // erasing model/configuration audit or token usage belonging to the Run.
        for (var context :
                db.queryForList(
                        "SELECT c.run_id,c.provenance FROM agent_run_context c JOIN agent_api_task"
                                + " t ON t.run_id=c.run_id JOIN agent_api_task_context b ON"
                                + " b.task_id=t.task_id WHERE b.resource_id=?",
                        id)) {
            try {
                var value = JSON.readTree((String) context.get("provenance"));
                if (!value.isObject())
                    throw new IllegalStateException("invalid context provenance");
                var object = (com.fasterxml.jackson.databind.node.ObjectNode) value;
                if (object.path("context_resources").isArray()) {
                    var retained = JSON.createArrayNode();
                    for (var entry : object.path("context_resources"))
                        if (!id.equals(entry.path("resource_id").asText())) retained.add(entry);
                    if (retained.isEmpty()) object.remove("context_resources");
                    else object.set("context_resources", retained);
                }
                object.put("context_history_expired", true);
                db.update(
                        "UPDATE agent_run_context SET provenance=? WHERE run_id=?",
                        JSON.writeValueAsString(object),
                        context.get("run_id"));
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException("invalid context provenance", invalid);
            }
        }
        db.update("DELETE FROM agent_resource_snapshot WHERE resource_id=?", id);
        db.update("DELETE FROM agent_api_task_context WHERE resource_id=?", id);
        db.update("DELETE FROM agent_api_workflow_context WHERE resource_id=?", id);
        return db.update("DELETE FROM agent_api_context_resource WHERE resource_id=?", id) == 1;
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }
}
