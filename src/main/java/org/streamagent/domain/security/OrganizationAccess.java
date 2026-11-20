package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.function.Supplier;

/** Organization roles constrain a verified identity; they never manufacture JWT grants. */
@Service
public class OrganizationAccess {
    public record Organization(
            String tenantId,
            long revision,
            String name,
            boolean managed,
            boolean enabled,
            long updatedAt) {
        public Organization {
            TenantGovernance.validateId(tenantId);
            version(revision);
            label(name);
        }
    }

    public record Role(
            String id,
            long revision,
            String name,
            boolean enabled,
            Set<String> permissions,
            Set<String> allowedAgents,
            long updatedAt) {
        public Role {
            roleId(id);
            version(revision);
            label(name);
            permissions = scopes(permissions);
            allowedAgents = agents(allowedAgents);
        }
    }

    public record Member(
            String userId,
            long revision,
            String displayName,
            boolean enabled,
            Set<String> roleIds,
            long updatedAt) {
        public Member {
            TenantGovernance.validateId(userId);
            version(revision);
            label(displayName);
            if (roleIds == null || roleIds.size() > 32)
                throw new IllegalArgumentException("invalid member roles");
            roleIds.forEach(OrganizationAccess::roleId);
            roleIds = Set.copyOf(roleIds);
        }
    }

    private record Access(Set<String> permissions, Set<String> agents) {}

    public static final class Conflict extends RuntimeException {
        public Conflict() {
            super("organization policy changed");
        }
    }

    public static final class Missing extends RuntimeException {
        public Missing() {
            super("organization or role not found");
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformAuthorities platformAuthorities;

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TenantGovernance governance;
    private final DurableStore store;
    private final AdminAudit audit;
    private final boolean requireManaged;

    public OrganizationAccess(
            JdbcTemplate db,
            ObjectMapper json,
            TenantGovernance governance,
            DurableStore store,
            AdminAudit audit) {
        this(db, json, governance, store, audit, false);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public OrganizationAccess(
            JdbcTemplate db,
            ObjectMapper json,
            TenantGovernance governance,
            DurableStore store,
            AdminAudit audit,
            @org.springframework.beans.factory.annotation.Value(
                            "${agent.organization.require-managed:false}")
                    boolean requireManaged) {
        if (requireManaged && !governance.enabled())
            throw new IllegalArgumentException("managed organizations require authentication");
        this.db = db;
        this.json = json;
        this.governance = governance;
        this.store = store;
        this.audit = audit;
        this.requireManaged = requireManaged;
    }

    public boolean requiresManaged() {
        return requireManaged;
    }

    public Organization organization(String tenant) {
        TenantGovernance.validateId(tenant);
        var rows =
                db.query(
                        "SELECT revision,name,managed,enabled,updated_at FROM agent_organization"
                                + " WHERE tenant_id=?",
                        (r, i) ->
                                new Organization(
                                        tenant,
                                        r.getLong(1),
                                        r.getString(2),
                                        r.getInt(3) != 0,
                                        r.getInt(4) != 0,
                                        r.getLong(5)),
                        tenant);
        return rows.isEmpty()
                ? new Organization(tenant, 0, tenant, false, true, 0)
                : rows.getFirst();
    }

    public List<Role> roles(String tenant) {
        TenantGovernance.validateId(tenant);
        return db.query(
                "SELECT"
                    + " role_id,revision,name,enabled,permissions_json,allowed_agents_json,updated_at"
                    + " FROM agent_org_role WHERE tenant_id=? ORDER BY role_id LIMIT 64",
                (r, i) ->
                        new Role(
                                r.getString(1),
                                r.getLong(2),
                                r.getString(3),
                                r.getInt(4) != 0,
                                parse(r.getString(5)),
                                r.getString(6) == null ? null : parse(r.getString(6)),
                                r.getLong(7)),
                tenant);
    }

    public Role role(String tenant, String id) {
        roleId(id);
        return roles(tenant).stream()
                .filter(r -> r.id().equals(id))
                .findFirst()
                .orElseThrow(Missing::new);
    }

    public Member member(String tenant, String user) {
        TenantGovernance.validateId(tenant);
        TenantGovernance.validateId(user);
        var rows =
                db.query(
                        "SELECT revision,display_name,enabled,updated_at FROM agent_org_member"
                                + " WHERE tenant_id=? AND user_id=?",
                        (r, i) ->
                                new Member(
                                        user,
                                        r.getLong(1),
                                        r.getString(2),
                                        r.getInt(3) != 0,
                                        Set.of(),
                                        r.getLong(4)),
                        tenant,
                        user);
        if (rows.isEmpty()) return new Member(user, 0, user, false, Set.of(), 0);
        // Finish the outer query before borrowing for roles: non-transactional reads need only one
        // connection.
        var member = rows.getFirst();
        var roleIds =
                new HashSet<>(
                        db.queryForList(
                                "SELECT role_id FROM agent_org_member_role WHERE tenant_id=? AND"
                                        + " user_id=? ORDER BY role_id",
                                String.class,
                                tenant,
                                user));
        return new Member(
                user,
                member.revision(),
                member.displayName(),
                member.enabled(),
                roleIds,
                member.updatedAt());
    }

    public Map<String, Object> members(String tenant, String after, int limit) {
        TenantGovernance.validateId(tenant);
        if (after == null
                || after.length() > 128
                || !after.isEmpty() && !after.matches("[A-Za-z0-9_.:@-]+")
                || limit < 1
                || limit > 100) throw new IllegalArgumentException("invalid member page");
        var ids =
                db.queryForList(
                        "SELECT user_id FROM agent_org_member WHERE tenant_id=? AND user_id>? ORDER"
                                + " BY user_id LIMIT ?",
                        String.class,
                        tenant,
                        after,
                        limit + 1);
        boolean more = ids.size() > limit;
        var page = ids.subList(0, Math.min(limit, ids.size()));
        return Map.of(
                "items",
                page.stream().map(id -> member(tenant, id)).toList(),
                "hasMore",
                more,
                "nextCursor",
                more ? page.getLast() : "");
    }

    public Organization update(Organization requested, String actor) {
        return mutate(
                requested.tenantId(),
                () -> {
                    if ((!requested.enabled() || !requested.managed())
                            && platformAuthorities != null)
                        platformAuthorities.protect(requested.tenantId(), "");
                    var old = organization(requested.tenantId());
                    if (old.revision() != requested.revision()) throw new Conflict();
                    long revision = old.revision() + 1, at = store.now();
                    if (old.revision() == 0)
                        db.update(
                                "INSERT INTO"
                                    + " agent_organization(tenant_id,revision,name,managed,enabled,updated_at)"
                                    + " VALUES(?,?,?,?,?,?)",
                                requested.tenantId(),
                                revision,
                                requested.name(),
                                requested.managed() ? 1 : 0,
                                requested.enabled() ? 1 : 0,
                                at);
                    else
                        db.update(
                                "UPDATE agent_organization SET"
                                    + " revision=?,name=?,managed=?,enabled=?,updated_at=? WHERE"
                                    + " tenant_id=?",
                                revision,
                                requested.name(),
                                requested.managed() ? 1 : 0,
                                requested.enabled() ? 1 : 0,
                                at,
                                requested.tenantId());
                    if (old.revision() > 0 && old.enabled() != requested.enabled())
                        LoginEpoch.advance(db, requested.tenantId(), null);
                    int revoked =
                            old.revision() > 0 && old.enabled() != requested.enabled()
                                    ? db.update(
                                            "UPDATE agent_login_session SET revoked=1 WHERE"
                                                    + " tenant_id=? AND revoked=0",
                                            requested.tenantId())
                                    : 0;
                    int fenced =
                            old.managed() != requested.managed()
                                            || old.enabled() != requested.enabled()
                                    ? fence(
                                            "s.tenant_id=?",
                                            new Object[] {requested.tenantId()},
                                            "organization_changed")
                                    : 0;
                    audit.record(
                            actor,
                            requested.tenantId(),
                            "",
                            "organization_updated",
                            Map.of(
                                    "revision",
                                    revision,
                                    "managed",
                                    requested.managed(),
                                    "enabled",
                                    requested.enabled(),
                                    "fenced_sessions",
                                    fenced,
                                    "revoked_logins",
                                    revoked));
                    return organization(requested.tenantId());
                });
    }

    public Role updateRole(String tenant, Role requested, String actor) {
        return mutate(
                tenant,
                () -> {
                    var organization = requireOrganization(tenant);
                    var old =
                            roles(tenant).stream()
                                    .filter(r -> r.id().equals(requested.id()))
                                    .findFirst()
                                    .orElse(null);
                    if ((old == null ? 0 : old.revision()) != requested.revision())
                        throw new Conflict();
                    if (old == null && roles(tenant).size() >= 64)
                        throw new IllegalArgumentException("role limit reached");
                    long revision = requested.revision() + 1, at = store.now();
                    String scopes = store.json(new TreeSet<>(requested.permissions())),
                            agents =
                                    requested.allowedAgents() == null
                                            ? null
                                            : store.json(new TreeSet<>(requested.allowedAgents()));
                    if (old == null)
                        db.update(
                                "INSERT INTO"
                                    + " agent_org_role(tenant_id,role_id,revision,name,enabled,permissions_json,allowed_agents_json,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                                tenant,
                                requested.id(),
                                revision,
                                requested.name(),
                                requested.enabled() ? 1 : 0,
                                scopes,
                                agents,
                                at);
                    else
                        db.update(
                                "UPDATE agent_org_role SET"
                                    + " revision=?,name=?,enabled=?,permissions_json=?,allowed_agents_json=?,updated_at=?"
                                    + " WHERE tenant_id=? AND role_id=?",
                                revision,
                                requested.name(),
                                requested.enabled() ? 1 : 0,
                                scopes,
                                agents,
                                at,
                                tenant,
                                requested.id());
                    int fenced =
                            organization.managed()
                                            && old != null
                                            && (old.enabled() != requested.enabled()
                                                    || !old.permissions()
                                                            .equals(requested.permissions())
                                                    || !Objects.equals(
                                                            old.allowedAgents(),
                                                            requested.allowedAgents()))
                                    ? fence(
                                            "s.tenant_id=? AND s.user_id IN (SELECT user_id FROM"
                                                    + " agent_org_member_role WHERE tenant_id=? AND"
                                                    + " role_id=?)",
                                            new Object[] {tenant, tenant, requested.id()},
                                            "role_changed")
                                    : 0;
                    var details = new LinkedHashMap<String, Object>();
                    details.put("role_id", requested.id());
                    details.put("revision", revision);
                    details.put("enabled", requested.enabled());
                    details.put("permissions", new TreeSet<>(requested.permissions()));
                    details.put("allowedAgents", requested.allowedAgents());
                    details.put("fenced_sessions", fenced);
                    audit.record(actor, tenant, "", "organization_role_updated", details);
                    return role(tenant, requested.id());
                });
    }

    public Member updateMember(String tenant, Member requested, String actor) {
        return mutate(
                tenant,
                () -> {
                    var organization = requireOrganization(tenant);
                    if (!requested.enabled() && platformAuthorities != null)
                        platformAuthorities.protect(tenant, requested.userId());
                    var old = member(tenant, requested.userId());
                    if (old.revision() != requested.revision()) throw new Conflict();
                    var known = new HashSet<>(roles(tenant).stream().map(Role::id).toList());
                    if (!known.containsAll(requested.roleIds())) throw new Missing();
                    long revision = requested.revision() + 1, at = store.now();
                    if (old.revision() == 0)
                        db.update(
                                "INSERT INTO"
                                    + " agent_org_member(tenant_id,user_id,revision,display_name,enabled,updated_at)"
                                    + " VALUES(?,?,?,?,?,?)",
                                tenant,
                                requested.userId(),
                                revision,
                                requested.displayName(),
                                requested.enabled() ? 1 : 0,
                                at);
                    else
                        db.update(
                                "UPDATE agent_org_member SET"
                                        + " revision=?,display_name=?,enabled=?,updated_at=? WHERE"
                                        + " tenant_id=? AND user_id=?",
                                revision,
                                requested.displayName(),
                                requested.enabled() ? 1 : 0,
                                at,
                                tenant,
                                requested.userId());
                    // Deleting an empty key range before inserting can deadlock concurrent tenants
                    // on an InnoDB gap.
                    // Only remove known primary keys; unchanged assignments need no write.
                    for (String id : new TreeSet<>(old.roleIds()))
                        if (!requested.roleIds().contains(id))
                            db.update(
                                    "DELETE FROM agent_org_member_role WHERE tenant_id=? AND"
                                            + " user_id=? AND role_id=?",
                                    tenant,
                                    requested.userId(),
                                    id);
                    for (String id : new TreeSet<>(requested.roleIds()))
                        if (!old.roleIds().contains(id))
                            db.update(
                                    "INSERT INTO agent_org_member_role(tenant_id,user_id,role_id)"
                                            + " VALUES(?,?,?)",
                                    tenant,
                                    requested.userId(),
                                    id);
                    if (old.revision() > 0 && old.enabled() != requested.enabled())
                        LoginEpoch.advance(db, tenant, requested.userId());
                    int revoked =
                            old.revision() > 0 && old.enabled() != requested.enabled()
                                    ? db.update(
                                            "UPDATE agent_login_session SET revoked=1 WHERE"
                                                    + " tenant_id=? AND user_id=? AND revoked=0",
                                            tenant,
                                            requested.userId())
                                    : 0;
                    int fenced =
                            (organization.managed()
                                                    && (old.enabled() != requested.enabled()
                                                            || !old.roleIds()
                                                                    .equals(requested.roleIds()))
                                            || revoked > 0)
                                    ? fence(
                                            "s.tenant_id=? AND s.user_id=?",
                                            new Object[] {tenant, requested.userId()},
                                            "membership_changed")
                                    : 0;
                    audit.record(
                            actor,
                            tenant,
                            requested.userId(),
                            "organization_member_updated",
                            Map.of(
                                    "revision",
                                    revision,
                                    "enabled",
                                    requested.enabled(),
                                    "roles",
                                    new TreeSet<>(requested.roleIds()),
                                    "fenced_sessions",
                                    fenced,
                                    "revoked_logins",
                                    revoked));
                    return member(tenant, requested.userId());
                });
    }

    public SessionSecurity.Identity effective(SessionSecurity.Identity identity, String agent) {
        var access = access(identity.tenant(), identity.user());
        if (access == null) return identity;
        if (agent != null && access.agents() != null && !access.agents().contains(agent))
            throw SessionSecurity.denied();
        var permissions = new HashSet<>(identity.permissions());
        permissions.retainAll(access.permissions());
        return identity.withPermissions(permissions);
    }

    public Set<String> loginPermissions(String tenant, String user) {
        var access = access(tenant, user);
        if (access == null) throw SessionSecurity.denied();
        return access.permissions();
    }

    public boolean allowsAgent(SessionSecurity.Identity identity, String agent) {
        var access = access(identity.tenant(), identity.user());
        return access == null || access.agents() == null || access.agents().contains(agent);
    }

    private Access access(String tenant, String user) {
        var org = organization(tenant);
        if (!org.enabled()) throw SessionSecurity.denied();
        if (!org.managed()) {
            if (requireManaged) throw SessionSecurity.denied();
            return null;
        }
        var enabled =
                db.queryForList(
                        "SELECT enabled FROM agent_org_member WHERE tenant_id=? AND user_id=?",
                        Integer.class,
                        tenant,
                        user);
        if (enabled.isEmpty() || enabled.getFirst() != 1) throw SessionSecurity.denied();
        var rows =
                db.queryForList(
                        "SELECT r.permissions_json,r.allowed_agents_json FROM agent_org_member_role"
                                + " m JOIN agent_org_role r ON r.tenant_id=m.tenant_id AND"
                                + " r.role_id=m.role_id WHERE m.tenant_id=? AND m.user_id=? AND"
                                + " r.enabled=1",
                        tenant,
                        user);
        var permissions = new HashSet<String>();
        var agents = new HashSet<String>();
        boolean all = false;
        for (var row : rows) {
            permissions.addAll(scopes(parse((String) row.get("permissions_json"))));
            if (row.get("allowed_agents_json") == null) all = true;
            else agents.addAll(agents(parse((String) row.get("allowed_agents_json"))));
        }
        return new Access(Set.copyOf(permissions), all ? null : Set.copyOf(agents));
    }

    private Organization requireOrganization(String tenant) {
        var organization = organization(tenant);
        if (organization.revision() == 0) throw new Missing();
        return organization;
    }

    private <T> T mutate(String tenant, Supplier<T> action) {
        TenantNamespaces.requireUserTenant(tenant);
        if (!governance.enabled())
            throw new IllegalStateException("organization management requires authentication");
        return governance.tenant(tenant, action);
    }

    private int fence(String predicate, Object[] args, String reason) {
        // Only live connections and active tasks need fencing; dormant history resumes through
        // fresh policy checks.
        return AuthorizationFencing.affected(db, store, predicate, args, reason);
    }

    private Set<String> parse(String body) {
        try {
            String[] values = json.readValue(body, String[].class);
            if (values == null || values.length > 128)
                throw new IllegalArgumentException("invalid stored organization policy");
            return Set.copyOf(Arrays.asList(values));
        } catch (java.io.IOException | IllegalArgumentException ex) {
            throw new IllegalStateException("invalid stored organization policy", ex);
        }
    }

    private static void version(long revision) {
        if (revision < 0 || revision == Long.MAX_VALUE)
            throw new IllegalArgumentException("invalid policy revision");
    }

    private static void label(String value) {
        if (value == null
                || value.isBlank()
                || value.length() > 128
                || value.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid display name");
    }

    private static void roleId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid role id");
    }

    private static Set<String> scopes(Set<String> values) {
        if (values == null
                || values.size() > 128
                || values.stream().anyMatch(v -> v == null || !v.matches("[a-zA-Z0-9_.:-]{1,100}")))
            throw new IllegalArgumentException("invalid role permissions");
        return Set.copyOf(values);
    }

    private static Set<String> agents(Set<String> values) {
        if (values == null) return null;
        if (values.size() > 64
                || values.stream().anyMatch(v -> v == null || !v.matches("[A-Za-z0-9_-]{1,64}")))
            throw new IllegalArgumentException("invalid role agents");
        return Set.copyOf(values);
    }
}
