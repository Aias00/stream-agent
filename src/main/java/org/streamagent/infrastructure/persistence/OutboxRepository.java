package org.streamagent.infrastructure.persistence;

import java.util.List;
import java.util.function.LongSupplier;
import org.springframework.jdbc.core.JdbcTemplate;

/** Ordered delivery SQL; transaction and abandonment policy remain with the store caller. */
final class OutboxRepository {
    private final JdbcTemplate db;
    private final LongSupplier clock;
    OutboxRepository(JdbcTemplate db, LongSupplier clock) { this.db=db; this.clock=clock; }
    /** Discard only explicitly abandoned delivery records; retain events for normal replay. */
    int discard(boolean enabled, boolean discardDisabled) {
        if (enabled || !discardDisabled) return 0;
        return db.update("DELETE FROM agent_outbox WHERE published=0 LIMIT 1000");
    }

    List<DurableStore.Pending> pending(int limit) {
        return db.query(
                "SELECT o.event_id,e.event_payload FROM agent_outbox o JOIN agent_event e ON"
                        + " e.event_id=o.event_id WHERE o.published=0 AND o.available_at<=? AND NOT"
                        + " EXISTS (SELECT 1 FROM agent_outbox prior WHERE"
                        + " prior.session_id=o.session_id AND prior.server_seq<o.server_seq AND"
                        + " prior.published=0) ORDER BY o.session_id,o.server_seq LIMIT ?",
                (r, i) -> new DurableStore.Pending(r.getString(1), r.getBytes(2)),
                clock.getAsLong(),
                limit);
    }

    void published(String event) {
        db.update("UPDATE agent_outbox SET published=1 WHERE event_id=?", event);
    }

    void retry(String event) {
        db.update(
                "UPDATE agent_outbox SET attempts=attempts+1,available_at=? WHERE event_id=?",
                clock.getAsLong() + 5000,
                event);
    }

}
