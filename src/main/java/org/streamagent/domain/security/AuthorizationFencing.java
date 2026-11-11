package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Callers hold the Session row lock; all changes and events join their authorization transaction.
 */
final class AuthorizationFencing {
    private AuthorizationFencing() {}

    static void cancelRuns(JdbcTemplate db, DurableStore store, String session, String reason) {
        store.cancelForAuthorization(session, reason);
    }

    static void session(JdbcTemplate db, DurableStore store, String session, String reason) {
        cancelRuns(db, store, session, reason);
        db.update(
                "UPDATE agent_session SET"
                        + " connection_epoch=connection_epoch+1,connection_lease_until=0 WHERE"
                        + " session_id=?",
                session);
    }

    static int affected(
            JdbcTemplate db, DurableStore store, String predicate, Object[] args, String reason) {
        var lockArgs = new ArrayList<>(Arrays.asList(args));
        lockArgs.add(store.now());
        var sessions =
                db.queryForList(
                        "SELECT s.session_id FROM agent_session s WHERE "
                                + predicate
                                + " AND (s.connection_lease_until>? OR EXISTS (SELECT 1 FROM"
                                + " agent_run r WHERE r.session_id=s.session_id AND r.status IN"
                                + " ('CREATED','RUNNING'))) ORDER BY s.session_id FOR UPDATE",
                        String.class,
                        lockArgs.toArray());
        var active =
                db.queryForList(
                        "SELECT DISTINCT r.session_id FROM agent_run r JOIN agent_session s ON"
                                + " s.session_id=r.session_id WHERE "
                                + predicate
                                + " AND r.status IN ('CREATED','RUNNING') ORDER BY r.session_id",
                        String.class,
                        args);
        for (String session : active) cancelRuns(db, store, session, reason);
        for (int i = 0; i < sessions.size(); i += 250) {
            var batch = sessions.subList(i, Math.min(sessions.size(), i + 250));
            db.update(
                    "UPDATE agent_session SET"
                            + " connection_epoch=connection_epoch+1,connection_lease_until=0 WHERE"
                            + " session_id IN ("
                            + String.join(",", Collections.nCopies(batch.size(), "?"))
                            + ")",
                    batch.toArray());
        }
        return sessions.size();
    }
}
