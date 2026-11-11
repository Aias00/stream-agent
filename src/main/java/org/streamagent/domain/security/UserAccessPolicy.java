package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** A server-side ceiling on verified JWT scopes; never a source of additional grants. */
@Component
public class UserAccessPolicy {
    /** A null permissions value denotes inheritance from the verified JWT (revision zero). */
    public record Policy(
            long revision, Set<String> permissions, long updated_at, Set<String> allowedAgents) {
        public Policy(long revision, Set<String> permissions, long updated_at) {
            this(revision, permissions, updated_at, null);
        }
    }

    public static class Conflict extends RuntimeException {
        public Conflict() {
            super("user policy revision conflict");
        }
    }

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final TenantGovernance governance;
    private final DurableStore store;
    private final AdminAudit audit;

    public UserAccessPolicy(
            JdbcTemplate db,
            TransactionTemplate tx,
            ObjectMapper json,
            TenantGovernance governance,
            DurableStore store,
            AdminAudit audit) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.governance = governance;
        this.store = store;
        this.audit = audit;
    }

    public Policy get(String tenant, String user) {
        validateIdentity(tenant, user);
        var rows =
                db.query(
                        "SELECT revision,permissions_json,updated_at,allowed_agents_json FROM"
                                + " agent_user_policy WHERE tenant_id=? AND user_id=?",
                        (r, i) -> {
                            try {
                                var permissions = json.readValue(r.getString(2), String[].class);
                                if (permissions == null)
                                    throw new IllegalArgumentException("null stored permissions");
                                String agentJson = r.getString(4);
                                Set<String> agents =
                                        agentJson == null ? null : parseAgents(agentJson);
                                return new Policy(
                                        r.getLong(1),
                                        validatePermissions(
                                                new HashSet<>(Arrays.asList(permissions))),
                                        r.getLong(3),
                                        agents);
                            } catch (java.io.IOException | IllegalArgumentException ex) {
                                throw new IllegalStateException("invalid stored user policy", ex);
                            }
                        },
                        tenant,
                        user);
        return rows.isEmpty() ? new Policy(0, null, 0) : rows.getFirst();
    }

    public SessionSecurity.Identity effective(SessionSecurity.Identity identity) {
        var policy = get(identity.tenant(), identity.user());
        return effective(identity, policy);
    }

    public SessionSecurity.Identity effective(SessionSecurity.Identity identity, String agent) {
        var policy = get(identity.tenant(), identity.user());
        if (!allowsAgent(policy, agent)) throw SessionSecurity.denied();
        return effective(identity, policy);
    }

    private SessionSecurity.Identity effective(SessionSecurity.Identity identity, Policy policy) {
        if (policy.permissions() == null) return identity;
        return identity.withPermissions(intersect(identity.permissions(), policy.permissions()));
    }

    public boolean allowsAgent(SessionSecurity.Identity identity, String agent) {
        return allowsAgent(get(identity.tenant(), identity.user()), agent);
    }

    private static boolean allowsAgent(Policy policy, String agent) {
        return validAgent(agent)
                && (policy.allowedAgents() == null || policy.allowedAgents().contains(agent));
    }

    public Policy update(
            String tenant,
            String user,
            Set<String> permissions,
            long expectedRevision,
            String actor) {
        return updateInternal(tenant, user, permissions, null, true, expectedRevision, actor);
    }

    public Policy update(
            String tenant,
            String user,
            Set<String> permissions,
            Set<String> allowedAgents,
            long expectedRevision,
            String actor) {
        return updateInternal(
                tenant, user, permissions, allowedAgents, false, expectedRevision, actor);
    }

    private Policy updateInternal(
            String tenant,
            String user,
            Set<String> permissions,
            Set<String> allowedAgents,
            boolean preserveAgents,
            long expectedRevision,
            String actor) {
        TenantNamespaces.requireUserTenant(tenant);
        validateIdentity(tenant, user);
        var validated = validatePermissions(permissions);
        var validatedAgents = validateAgents(allowedAgents);
        if (expectedRevision < 0 || expectedRevision == Long.MAX_VALUE)
            throw new IllegalArgumentException("invalid policy revision");
        // Match identity bind/refresh/admission: tenant first, then each session in a stable order.
        return governance.tenant(
                tenant,
                () ->
                        tx.execute(
                                status -> {
                                    var previous = get(tenant, user);
                                    if (previous.revision() != expectedRevision)
                                        throw new Conflict();
                                    Set<String> nextAgents =
                                            preserveAgents
                                                    ? previous.allowedAgents()
                                                    : validatedAgents;
                                    var sessions =
                                            db.queryForList(
                                                    "SELECT session_id FROM agent_session WHERE"
                                                            + " tenant_id=? AND user_id=? ORDER BY"
                                                            + " session_id",
                                                    String.class,
                                                    tenant,
                                                    user);
                                    var revoked = new ArrayList<String>();
                                    for (String session : sessions) {
                                        var rows =
                                                db.queryForList(
                                                        "SELECT identity_json,agent_id FROM"
                                                            + " agent_session WHERE session_id=?"
                                                            + " FOR UPDATE",
                                                        session);
                                        if (rows.isEmpty()) continue;
                                        SessionSecurity.Identity identity;
                                        try {
                                            identity =
                                                    json.readValue(
                                                            (String)
                                                                    rows.getFirst()
                                                                            .get("identity_json"),
                                                            SessionSecurity.Identity.class);
                                        } catch (java.io.IOException
                                                | IllegalArgumentException ex) {
                                            throw new IllegalStateException(
                                                    "invalid stored identity", ex);
                                        }
                                        if (!tenant.equals(identity.tenant())
                                                || !user.equals(identity.user()))
                                            throw new IllegalStateException(
                                                    "stored identity owner mismatch");
                                        Set<String> before =
                                                previous.permissions() == null
                                                        ? identity.permissions()
                                                        : intersect(
                                                                identity.permissions(),
                                                                previous.permissions());
                                        Set<String> after =
                                                intersect(identity.permissions(), validated);
                                        String agent = (String) rows.getFirst().get("agent_id");
                                        boolean beforeAllowed =
                                                validAgent(agent)
                                                        && (previous.allowedAgents() == null
                                                                || previous.allowedAgents()
                                                                        .contains(agent));
                                        boolean afterAllowed =
                                                validAgent(agent)
                                                        && (nextAgents == null
                                                                || nextAgents.contains(agent));
                                        if (beforeAllowed
                                                && (!afterAllowed || !after.containsAll(before))) {
                                            cancelActive(session);
                                            revoked.add(session);
                                        }
                                    }
                                    long at = store.now(), revision = expectedRevision + 1;
                                    String body, agentBody;
                                    try {
                                        body = json.writeValueAsString(new TreeSet<>(validated));
                                        agentBody =
                                                nextAgents == null
                                                        ? null
                                                        : json.writeValueAsString(
                                                                new TreeSet<>(nextAgents));
                                    } catch (java.io.IOException ex) {
                                        throw new IllegalStateException(
                                                "policy serialization failed", ex);
                                    }
                                    if (expectedRevision == 0)
                                        db.update(
                                                "INSERT INTO"
                                                    + " agent_user_policy(tenant_id,user_id,revision,permissions_json,allowed_agents_json,updated_at)"
                                                    + " VALUES(?,?,?,?,?,?)",
                                                tenant,
                                                user,
                                                revision,
                                                body,
                                                agentBody,
                                                at);
                                    else if (db.update(
                                                    "UPDATE agent_user_policy SET"
                                                        + " revision=?,permissions_json=?,allowed_agents_json=?,updated_at=?"
                                                        + " WHERE tenant_id=? AND user_id=? AND"
                                                        + " revision=?",
                                                    revision,
                                                    body,
                                                    agentBody,
                                                    at,
                                                    tenant,
                                                    user,
                                                    expectedRevision)
                                            != 1) throw new Conflict();
                                    var details = new LinkedHashMap<String, Object>();
                                    details.put("revision", revision);
                                    details.put("permissions", new TreeSet<>(validated));
                                    details.put(
                                            "allowedAgents",
                                            nextAgents == null ? null : new TreeSet<>(nextAgents));
                                    details.put("fenced_sessions", revoked.size());
                                    audit.record(
                                            actor,
                                            tenant,
                                            user,
                                            "user_permissions_updated",
                                            details);
                                    return new Policy(revision, validated, at, nextAgents);
                                }));
    }

    private void cancelActive(String session) {
        AuthorizationFencing.session(db, store, session, "permissions_changed");
    }

    private static Set<String> intersect(Set<String> jwt, Set<String> cap) {
        var result = new HashSet<>(jwt);
        result.retainAll(cap);
        return Set.copyOf(result);
    }

    private static Set<String> validatePermissions(Set<String> permissions) {
        if (permissions == null || permissions.size() > 128)
            throw new IllegalArgumentException("invalid permission list");
        for (String permission : permissions)
            if (permission == null || !permission.matches("[a-zA-Z0-9_.:-]{1,100}"))
                throw new IllegalArgumentException("invalid permission scope");
        return Set.copyOf(permissions);
    }

    private Set<String> parseAgents(String body) throws java.io.IOException {
        String[] agents = json.readValue(body, String[].class);
        if (agents == null) throw new IllegalArgumentException("null stored agent list");
        return validateAgents(new HashSet<>(Arrays.asList(agents)));
    }

    private static boolean validAgent(String agent) {
        return agent != null && agent.matches("[A-Za-z0-9_-]{1,64}");
    }

    private static Set<String> validateAgents(Set<String> agents) {
        if (agents == null) return null;
        if (agents.size() > 64 || agents.stream().anyMatch(agent -> !validAgent(agent)))
            throw new IllegalArgumentException("invalid agent list");
        return Set.copyOf(agents);
    }

    private static void validateIdentity(String tenant, String user) {
        TenantGovernance.validateId(tenant);
        TenantGovernance.validateId(user);
    }
}
