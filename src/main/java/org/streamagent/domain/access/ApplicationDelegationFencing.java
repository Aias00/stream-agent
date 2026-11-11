package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Caller holds tenant -> client. Session locks serialize revocation with in-flight output
 * transactions.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApplicationDelegationFencing {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ObjectProvider<DurableStore> stores;

    public ApplicationDelegationFencing(
            JdbcTemplate db, ObjectProvider<DurableStore> stores, ObjectMapper json) {
        this.db = db;
        this.json = json;
        this.stores = stores;
    }

    public void delegation(String clientId, String delegationId) {
        fence(clientId, delegationId, null);
    }

    public void policy(String clientId) {
        fence(clientId, null, null);
    }

    public void connection(String clientId, String connectionId) {
        fence(clientId, null, connectionId);
    }

    private void fence(String clientId, String delegationId, String connectionId) {
        var args = new ArrayList<Object>();
        args.add(clientId);
        if (delegationId != null) args.add(delegationId);
        // These ownership links and snapshots are immutable. No parent lock is
        // needed, and no new child can be admitted while this client gate is held.
        var rows =
                db.queryForList(
                        "SELECT DISTINCT t.session_id,w.delegation_json FROM agent_api_task t JOIN"
                            + " agent_api_workflow_node n ON n.task_id=t.task_id JOIN"
                            + " agent_api_workflow w ON w.workflow_id=n.workflow_id JOIN agent_run"
                            + " r ON r.run_id=t.run_id WHERE w.client_id=? AND w.delegation_id IS"
                            + " NOT NULL AND r.status IN ('CREATED','RUNNING')"
                                + (delegationId == null ? "" : " AND w.delegation_id=?"),
                        args.toArray());
        var sessions = new TreeSet<String>();
        for (var row : rows) {
            if (connectionId != null) {
                try {
                    var snapshot = json.readTree((String) row.get("delegation_json"));
                    if (snapshot == null || !snapshot.path("connections").isObject())
                        throw new IllegalStateException("invalid stored delegation authority");
                    if (!snapshot.path("connections").has(connectionId)) continue;
                } catch (java.io.IOException invalid) {
                    throw new IllegalStateException("invalid stored delegation authority");
                }
            }
            sessions.add((String) row.get("session_id"));
        }
        if (sessions.isEmpty()) return;
        var store = stores == null ? null : stores.getIfAvailable();
        if (store == null) throw new ApiProblem(503, "DELEGATION_FENCING_UNAVAILABLE");
        for (String session : sessions) {
            db.queryForList(
                    "SELECT session_id FROM agent_session WHERE session_id=? FOR UPDATE", session);
            store.cancelForAuthorization(session, "AUTHORIZATION_REVOKED");
        }
    }

    static ApplicationDelegationFencing available(
            ApplicationDelegationFencing wired, JdbcTemplate db) {
        // Standalone domain fixtures may have no runs. If an actual delegated run
        // exists, this fallback fails closed rather than returning a false revoke success.
        return wired == null
                ? new ApplicationDelegationFencing(db, null, new ObjectMapper())
                : wired;
    }
}
