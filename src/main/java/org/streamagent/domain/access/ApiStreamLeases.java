package org.streamagent.domain.access;

import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.UUID;

/** Shared admission for every application protocol and transport in this Gateway process. */
final class ApiStreamLeases {
    record ReadClock(long databaseMillis, long monotonicNanos) {}

    private static final String GATEWAY = UUID.randomUUID().toString();
    private static final long LEASE_MS = 30000;
    private final JdbcTemplate db;
    private final DurableStore store;

    ApiStreamLeases(JdbcTemplate db, DurableStore store) {
        this.db = db;
        this.store = store;
    }

    /** Called under the shared api-control:streams admission transaction, before the task lock. */
    long prune() {
        long at = store.now();
        db.update("DELETE FROM agent_api_stream_lease WHERE lease_until<=?", at);
        return at;
    }

    String acquire(ApiAccess.Principal caller, long at) {
        if (db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_stream_lease WHERE client_id=?",
                                Integer.class,
                                caller.clientId())
                        >= 8
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_stream_lease WHERE gateway_id=?",
                                Integer.class,
                                GATEWAY)
                        >= 128) throw new ApiProblem(429, "STREAM_LIMITED");
        String id = UUID.randomUUID().toString();
        db.update(
                "INSERT INTO agent_api_stream_lease(stream_id,gateway_id,client_id,lease_until)"
                        + " VALUES(?,?,?,?)",
                id,
                GATEWAY,
                caller.clientId(),
                at + LEASE_MS);
        return id;
    }

    ReadClock renew(ApiTaskEvents.Subscription subscription) {
        var leases =
                db.queryForList(
                        "SELECT lease_until FROM agent_api_stream_lease WHERE stream_id=? AND"
                                + " client_id=? FOR UPDATE",
                        Long.class,
                        subscription.id(),
                        subscription.caller().clientId());
        long at = store.now(), observed = System.nanoTime();
        if (leases.isEmpty() || leases.getFirst() <= at)
            throw new ApiProblem(409, "STREAM_LEASE_EXPIRED");
        if (leases.getFirst() < at + 20000
                && db.update(
                                "UPDATE agent_api_stream_lease SET lease_until=? WHERE stream_id=?"
                                        + " AND client_id=? AND lease_until>?",
                                at + LEASE_MS,
                                subscription.id(),
                                subscription.caller().clientId(),
                                at)
                        != 1) throw new ApiProblem(409, "STREAM_LEASE_EXPIRED");
        return new ReadClock(at, observed);
    }

    void close(ApiTaskEvents.Subscription subscription) {
        db.update(
                "DELETE FROM agent_api_stream_lease WHERE stream_id=? AND client_id=?",
                subscription.id(),
                subscription.caller().clientId());
    }
}
