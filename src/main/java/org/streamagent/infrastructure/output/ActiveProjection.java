package org.streamagent.infrastructure.output;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;

/** Transactional coalesced work hints. Reliable output remains in agent_event. */
@Component
public class ActiveProjection {
    public static final int MAX_SCOPES = 8;

    public record Lease(
            String scope,
            String session,
            String token,
            long target,
            int failures,
            long startedNanos) {}

    private final JdbcTemplate db;
    private final DurableStore store;
    private final OutputMaintenanceSettings maintenance;
    private final ActiveProjectionSettings settings;
    private final Set<String> registered = ConcurrentHashMap.newKeySet();
    private long rounds;

    public ActiveProjection(
            JdbcTemplate db,
            DurableStore store,
            OutputMaintenanceSettings maintenance,
            ActiveProjectionSettings settings) {
        this.db = db;
        this.store = store;
        this.maintenance = maintenance;
        this.settings = settings;
    }

    public synchronized boolean repairDue() {
        return Math.floorMod(rounds++, settings.repairEvery()) == 0;
    }

    public void register(String scope) {
        fresh();
        validate(scope);
        if (registered.contains(scope)) return;
        synchronized (registered) {
            if (registered.contains(scope)) return;
            store.transaction(
                    () -> {
                        db.queryForList(
                                "SELECT registry_id FROM agent_output_projection_registry WHERE"
                                        + " registry_id=1 FOR UPDATE");
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_output_projection_scope WHERE"
                                                + " scope_key=?",
                                        Integer.class,
                                        scope)
                                == 0) {
                            if (db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_output_projection_scope",
                                            Integer.class)
                                    >= MAX_SCOPES)
                                throw new IllegalStateException(
                                        "output cache scope limit reached; retire unused scopes"
                                                + " during maintenance");
                            db.update(
                                    "INSERT INTO"
                                            + " agent_output_projection_scope(scope_key,created_at)"
                                            + " VALUES(?,?)",
                                    scope,
                                    store.now());
                        }
                        return null;
                    });
            registered.add(scope);
        }
    }

    public Lease claim(String scope) {
        fresh();
        validate(scope);
        long started = System.nanoTime();
        return store.transaction(
                () -> {
                    long now = store.now();
                    var rows =
                            db.queryForList(
                                    "SELECT session_id,target_seq,failures FROM agent_output_active"
                                            + " WHERE scope_key=? AND lease_until<=? AND next_at<=?"
                                            + " ORDER BY next_at,session_id LIMIT 1 FOR UPDATE SKIP"
                                            + " LOCKED",
                                    scope,
                                    now,
                                    now);
                    if (rows.isEmpty()) return null;
                    var row = rows.getFirst();
                    String session = (String) row.get("session_id"),
                            token = UUID.randomUUID().toString();
                    db.update(
                            "UPDATE agent_output_active SET lease_token=?,lease_until=? WHERE"
                                    + " scope_key=? AND session_id=?",
                            token,
                            store.now() + maintenance.leaseMs(),
                            scope,
                            session);
                    return new Lease(
                            scope,
                            session,
                            token,
                            ((Number) row.get("target_seq")).longValue(),
                            ((Number) row.get("failures")).intValue(),
                            started);
                });
    }

    public boolean hasBudget(Lease lease) {
        return System.nanoTime() - lease.startedNanos()
                < TimeUnit.MILLISECONDS.toNanos(maintenance.workBudgetMs());
    }

    public boolean finish(Lease lease, long projected, boolean failed) {
        fresh();
        if (projected < 0) throw new IllegalArgumentException("invalid projected sequence");
        return store.transaction(
                () -> {
                    var rows =
                            db.queryForList(
                                    "SELECT lease_token,lease_until,target_seq FROM"
                                        + " agent_output_active WHERE scope_key=? AND session_id=?"
                                        + " FOR UPDATE",
                                    lease.scope(),
                                    lease.session());
                    long now = store.now();
                    if (rows.isEmpty()
                            || !lease.token().equals(rows.getFirst().get("lease_token"))
                            || ((Number) rows.getFirst().get("lease_until")).longValue() <= now)
                        return false;
                    if (!failed
                            && projected
                                    >= ((Number) rows.getFirst().get("target_seq")).longValue())
                        db.update(
                                "DELETE FROM agent_output_active WHERE scope_key=? AND"
                                        + " session_id=?",
                                lease.scope(),
                                lease.session());
                    else {
                        int failures = failed ? Math.min(20, lease.failures() + 1) : 0;
                        long delay =
                                failed
                                        ? Math.min(
                                                maintenance.maxFailureBackoffMs(),
                                                maintenance.failureBackoffMs()
                                                        * (1L << Math.min(19, failures - 1)))
                                        : 100;
                        db.update(
                                "UPDATE agent_output_active SET"
                                    + " lease_token=NULL,lease_until=0,next_at=?,failures=? WHERE"
                                    + " scope_key=? AND session_id=?",
                                now + delay,
                                failures,
                                lease.scope(),
                                lease.session());
                    }
                    return true;
                });
    }

    private static void validate(String scope) {
        if (scope == null || !scope.matches("[a-f0-9]{64}"))
            throw new IllegalArgumentException("invalid output cache scope");
    }

    private static void fresh() {
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("active projection requires a fresh transaction");
    }
}
