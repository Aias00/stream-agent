package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Provisioning owns newly allocated accounts; it never adopts existing local identities. */
@Service
public final class ScimUsers {
    public static final class Rejected extends RuntimeException {
        public final int status;
        public final String code;

        private Rejected(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }

    public record Draft(
            String userName,
            String displayName,
            String externalId,
            boolean active,
            String subject) {
        public Draft {
            userName = UserLogins.loginName(userName);
            UserLogins.label(displayName);
            UserLogins.validateSubject(subject);
            if (externalId != null
                    && (externalId.isEmpty()
                            || externalId.length() > 255
                            || externalId.codePoints().anyMatch(Character::isISOControl)))
                throw new IllegalArgumentException("invalid external identifier");
        }

        @Override
        public String toString() {
            return "ScimDraft[redacted]";
        }
    }

    public record User(
            String id,
            String userName,
            String displayName,
            String externalId,
            boolean active,
            String subject,
            long revision,
            long createdAt,
            long updatedAt) {
        @Override
        public String toString() {
            return "ScimUser[redacted]";
        }
    }

    private record Owned(
            String id,
            String user,
            String provider,
            String subjectHash,
            String external,
            long revision,
            long accountRevision,
            long memberRevision,
            boolean deleted,
            long created,
            long updated) {}

    private final ScimAccess access;
    private final UserLogins logins;
    private final OrganizationAccess organizations;
    private final TenantGovernance governance;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final AdminAudit audit;

    public ScimUsers(
            ScimAccess access,
            UserLogins logins,
            OrganizationAccess organizations,
            TenantGovernance governance,
            JdbcTemplate db,
            DurableStore store,
            AdminAudit audit) {
        this.access = access;
        this.logins = logins;
        this.organizations = organizations;
        this.governance = governance;
        this.db = db;
        this.store = store;
        this.audit = audit;
    }

    public User create(String tenant, List<String> headers, Draft draft) {
        var grant = access.authorize(tenant, headers);
        var prepared =
                logins.prepareCreation(
                        new UserLogins.Created(
                                draft.userName(),
                                draft.displayName(),
                                null,
                                false,
                                grant.roleIds()));
        return store.transaction(
                () ->
                        governance.tenant(
                                tenant,
                                () -> {
                                    creationPolicy(grant);
                                    var account = logins.createPrepared(tenant, prepared, "scim");
                                    logins.updateOidcBinding(
                                            tenant,
                                            account.userId(),
                                            new UserLogins.OidcBindingUpdate(
                                                    account.revision(), draft.subject()),
                                            "scim");
                                    account = logins.account(tenant, account.userId());
                                    if (!draft.active())
                                        account =
                                                logins.update(
                                                        tenant,
                                                        account.userId(),
                                                        account.revision(),
                                                        account.displayName(),
                                                        false,
                                                        "scim");
                                    String id = UUID.randomUUID().toString();
                                    long at = store.now();
                                    var member = organizations.member(tenant, account.userId());
                                    db.update(
                                            "INSERT INTO"
                                                + " agent_scim_user(tenant_id,resource_id,user_id,provider_key,subject_hash,external_id,external_hash,revision,account_revision,member_revision,deleted,created_at,updated_at)"
                                                + " VALUES(?,?,?,?,?,?,?,1,?,?,0,?,?)",
                                            tenant,
                                            id,
                                            account.userId(),
                                            grant.providerKey(),
                                            UserLogins.hash(draft.subject()),
                                            draft.externalId(),
                                            externalHash(draft.externalId()),
                                            account.revision(),
                                            member.revision(),
                                            at,
                                            at);
                                    audit.record(
                                            "scim",
                                            tenant,
                                            account.userId(),
                                            "scim_user_created",
                                            Map.of("resource", id));
                                    return view(tenant, owned(tenant, id));
                                }));
    }

    public User get(String tenant, List<String> headers, String id) {
        var grant = access.authorize(tenant, headers);
        return store.transaction(
                () ->
                        governance.tenant(
                                tenant,
                                () -> {
                                    var owned = owned(tenant, id);
                                    guard(grant, owned);
                                    return view(tenant, owned);
                                }));
    }

    public User document(
            String tenant,
            List<String> headers,
            String id,
            long expected,
            com.fasterxml.jackson.databind.JsonNode body,
            boolean patch) {
        access.authorize(tenant, headers);
        return store.transaction(
                () ->
                        governance.tenant(
                                tenant,
                                () -> {
                                    var old = get(tenant, headers, id);
                                    if (expected != 0 && expected != old.revision())
                                        throw new Rejected(412, "version_mismatch");
                                    var draft =
                                            patch
                                                    ? ScimProtocol.patch(body, old)
                                                    : ScimProtocol.draft(body, old);
                                    return replace(tenant, headers, id, old.revision(), draft);
                                }));
    }

    public void deleteDocument(String tenant, List<String> headers, String id, long expected) {
        access.authorize(tenant, headers);
        store.transaction(
                () ->
                        governance.tenant(
                                tenant,
                                () -> {
                                    var old = get(tenant, headers, id);
                                    if (expected != 0 && expected != old.revision())
                                        throw new Rejected(412, "version_mismatch");
                                    delete(tenant, headers, id, old.revision());
                                    return null;
                                }));
    }

    public record Page(long total, int startIndex, List<User> users) {
        public Page {
            users = List.copyOf(users);
        }
    }

    private record Listed(long total, User user) {}

    public Page list(
            String tenant,
            List<String> headers,
            String expression,
            int requestedStart,
            int requestedCount) {
        var grant = access.authorize(tenant, headers);
        var filter = ScimProtocol.filter(expression);
        int start = Math.max(1, requestedStart), count = Math.max(0, Math.min(100, requestedCount));
        if (start > 10001) throw new ScimProtocol.Invalid(400, "tooMany");
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("SCIM listing requires a fresh database read");
        {
            var args = new ArrayList<Object>();
            args.add(tenant);
            args.add(grant.providerKey());
            var roles = new TreeSet<>(grant.roleIds());
            String placeholders = String.join(",", Collections.nCopies(roles.size(), "?"));
            String where =
                    "u.tenant_id=? AND u.provider_key=? AND u.deleted=0 AND a.password_hash IS NULL"
                        + " AND a.invitation_hash IS NULL AND a.revision=u.account_revision AND"
                        + " m.revision=u.member_revision AND NOT EXISTS(SELECT 1 FROM"
                        + " agent_tenant_admin d WHERE d.tenant_id=u.tenant_id AND"
                        + " d.user_id=u.user_id) AND NOT EXISTS(SELECT 1 FROM agent_org_member_role"
                        + " r WHERE r.tenant_id=u.tenant_id AND r.user_id=u.user_id AND r.role_id"
                        + " NOT IN ("
                            + placeholders
                            + ")) AND (SELECT COUNT(*) FROM agent_org_member_role r WHERE"
                            + " r.tenant_id=u.tenant_id AND r.user_id=u.user_id)=? AND NOT"
                            + " EXISTS(SELECT 1 FROM agent_org_member_role r JOIN"
                            + " agent_org_member_role ar ON ar.tenant_id=r.tenant_id AND"
                            + " ar.role_id=r.role_id JOIN agent_tenant_admin d ON"
                            + " d.tenant_id=ar.tenant_id AND d.user_id=ar.user_id WHERE"
                            + " r.tenant_id=u.tenant_id AND r.user_id=u.user_id) AND ("
                            + filter.sql()
                            + ")";
            args.addAll(roles);
            args.add(roles.size());
            args.addAll(filter.values());
            String from =
                    " FROM agent_scim_user u JOIN agent_user_account a ON a.tenant_id=u.tenant_id"
                        + " AND a.user_id=u.user_id JOIN agent_org_member m ON"
                        + " m.tenant_id=u.tenant_id AND m.user_id=u.user_id JOIN agent_oidc_binding"
                        + " b ON b.tenant_id=u.tenant_id AND b.user_id=u.user_id AND"
                        + " b.provider_key=u.provider_key AND b.subject_hash=u.subject_hash WHERE "
                            + where;
            args.add(count);
            args.add(start - 1);
            args.add(tenant);
            // One statement supplies count and page from the same snapshot, without a tenant write
            // lock.
            // Materialize only eligible IDs; join the bounded page to its response fields
            // afterward.
            String sql =
                    "WITH eligible AS (SELECT u.resource_id"
                            + from
                            + ") SELECT"
                            + " totals.total_results,u.resource_id,a.login_name,a.display_name,u.external_id,a.enabled,b.subject_value,u.revision,u.created_at,u.updated_at"
                            + " FROM (SELECT COUNT(*) AS total_results FROM eligible) totals LEFT"
                            + " JOIN (SELECT resource_id FROM eligible ORDER BY resource_id LIMIT ?"
                            + " OFFSET ?) picked ON 1=1 LEFT JOIN agent_scim_user u ON"
                            + " u.tenant_id=? AND u.resource_id=picked.resource_id LEFT JOIN"
                            + " agent_user_account a ON a.tenant_id=u.tenant_id AND"
                            + " a.user_id=u.user_id LEFT JOIN agent_oidc_binding b ON"
                            + " b.tenant_id=u.tenant_id AND b.user_id=u.user_id AND"
                            + " b.provider_key=u.provider_key AND b.subject_hash=u.subject_hash"
                            + " ORDER BY picked.resource_id";
            var rows =
                    db.query(
                            sql,
                            (r, i) ->
                                    new Listed(
                                            r.getLong(1),
                                            r.getString(2) == null
                                                    ? null
                                                    : new User(
                                                            r.getString(2),
                                                            r.getString(3),
                                                            r.getString(4),
                                                            r.getString(5),
                                                            r.getInt(6) != 0,
                                                            r.getString(7),
                                                            r.getLong(8),
                                                            r.getLong(9),
                                                            r.getLong(10))),
                            args.toArray());
            if (rows.isEmpty()) throw new IllegalStateException("SCIM count result missing");
            return new Page(
                    rows.getFirst().total(),
                    start,
                    rows.stream().map(Listed::user).filter(Objects::nonNull).toList());
        }
    }

    public User replace(
            String tenant, List<String> headers, String id, long expectedRevision, Draft draft) {
        var grant = access.authorize(tenant, headers);
        return store.transaction(
                () ->
                        governance.tenant(
                                tenant,
                                () -> {
                                    var old = owned(tenant, id);
                                    guard(grant, old);
                                    version(old, expectedRevision);
                                    if (!old.subjectHash().equals(UserLogins.hash(draft.subject())))
                                        throw new Rejected(400, "mutability");
                                    var account = logins.account(tenant, old.user());
                                    if (!account.loginName().equals(draft.userName())) {
                                        if (!db.queryForList(
                                                        "SELECT 1 FROM agent_user_account WHERE"
                                                            + " tenant_id=? AND login_name=? AND"
                                                            + " user_id<>?",
                                                        tenant,
                                                        draft.userName(),
                                                        old.user())
                                                .isEmpty()) throw new UserLogins.Conflict();
                                        db.update(
                                                "UPDATE agent_user_account SET login_name=? WHERE"
                                                        + " tenant_id=? AND user_id=?",
                                                draft.userName(),
                                                tenant,
                                                old.user());
                                    }
                                    account =
                                            logins.update(
                                                    tenant,
                                                    old.user(),
                                                    account.revision(),
                                                    draft.displayName(),
                                                    draft.active(),
                                                    "scim");
                                    var member = organizations.member(tenant, old.user());
                                    member =
                                            organizations.updateMember(
                                                    tenant,
                                                    new OrganizationAccess.Member(
                                                            member.userId(),
                                                            member.revision(),
                                                            draft.displayName(),
                                                            member.enabled(),
                                                            member.roleIds(),
                                                            0),
                                                    "scim");
                                    db.update(
                                            "UPDATE agent_scim_user SET"
                                                + " external_id=?,external_hash=?,revision=revision+1,account_revision=?,member_revision=?,updated_at=?"
                                                + " WHERE tenant_id=? AND resource_id=?",
                                            draft.externalId(),
                                            externalHash(draft.externalId()),
                                            account.revision(),
                                            member.revision(),
                                            store.now(),
                                            tenant,
                                            id);
                                    audit.record(
                                            "scim",
                                            tenant,
                                            old.user(),
                                            "scim_user_updated",
                                            Map.of("resource", id, "active", draft.active()));
                                    return view(tenant, owned(tenant, id));
                                }));
    }

    public void delete(String tenant, List<String> headers, String id, long expectedRevision) {
        var grant = access.authorize(tenant, headers);
        store.transaction(
                () ->
                        governance.tenant(
                                tenant,
                                () -> {
                                    var old = owned(tenant, id);
                                    guard(grant, old);
                                    version(old, expectedRevision);
                                    var account = logins.account(tenant, old.user());
                                    account =
                                            logins.update(
                                                    tenant,
                                                    old.user(),
                                                    account.revision(),
                                                    account.displayName(),
                                                    false,
                                                    "scim");
                                    logins.updateOidcBinding(
                                            tenant,
                                            old.user(),
                                            new UserLogins.OidcBindingUpdate(
                                                    account.revision(), ""),
                                            "scim");
                                    // Retain the old disabled principal and all history, freeing
                                    // only the reusable login name.
                                    db.update(
                                            "UPDATE agent_user_account SET login_name=? WHERE"
                                                    + " tenant_id=? AND user_id=?",
                                            "scim-deleted-" + UUID.randomUUID(),
                                            tenant,
                                            old.user());
                                    db.update(
                                            "UPDATE agent_scim_user SET"
                                                + " deleted=1,external_hash=NULL,revision=revision+1,updated_at=?"
                                                + " WHERE tenant_id=? AND resource_id=?",
                                            store.now(),
                                            tenant,
                                            id);
                                    audit.record(
                                            "scim",
                                            tenant,
                                            old.user(),
                                            "scim_user_deleted",
                                            Map.of("resource", id));
                                    return null;
                                }));
    }

    private void creationPolicy(ScimAccess.Grant grant) {
        var org = organizations.organization(grant.tenant());
        if (org.revision() == 0 || !org.enabled() || !org.managed())
            throw new Rejected(409, "organization_unavailable");
        for (String role : grant.roleIds()) {
            var configured = organizations.role(grant.tenant(), role);
            if (configured == null || !configured.enabled() || protectedRole(grant.tenant(), role))
                throw new Rejected(409, "role_unavailable");
        }
    }

    private boolean protectedRole(String tenant, String role) {
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_org_member_role m JOIN agent_tenant_admin a ON"
                            + " a.tenant_id=m.tenant_id AND a.user_id=m.user_id WHERE m.tenant_id=?"
                            + " AND m.role_id=?",
                        Integer.class,
                        tenant,
                        role)
                > 0;
    }

    private void guard(ScimAccess.Grant grant, Owned owned) {
        db.queryForObject(
                "SELECT revision FROM agent_platform_authority_gate WHERE id=1 FOR UPDATE",
                Long.class);
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_platform_administrator WHERE tenant_id=? AND"
                                + " user_id=? AND enabled=TRUE",
                        Integer.class,
                        grant.tenant(),
                        owned.user())
                > 0) throw new Rejected(409, "ownership_changed");
        if (owned.deleted()) throw new Rejected(404, "not_found");
        var account = logins.account(grant.tenant(), owned.user());
        var member = organizations.member(grant.tenant(), owned.user());
        var binding = logins.oidcBinding(grant.tenant(), owned.user());
        if (!owned.provider().equals(grant.providerKey())
                || !owned.subjectHash().equals(UserLogins.hash(binding.subject()))
                || !binding.configured()
                || account.hasPassword()
                || account.revision() != owned.accountRevision()
                || member.revision() != owned.memberRevision()
                || !member.roleIds().equals(grant.roleIds())
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tenant_admin WHERE tenant_id=? AND"
                                        + " user_id=?",
                                Integer.class,
                                grant.tenant(),
                                owned.user())
                        > 0
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_user_account WHERE tenant_id=? AND"
                                        + " user_id=? AND invitation_hash IS NOT NULL",
                                Integer.class,
                                grant.tenant(),
                                owned.user())
                        > 0
                || member.roleIds().stream().anyMatch(role -> protectedRole(grant.tenant(), role)))
            throw new Rejected(409, "ownership_changed");
    }

    private Owned owned(String tenant, String id) {
        if (id == null || !id.matches("[a-f0-9-]{36}")) throw new Rejected(404, "not_found");
        var rows =
                db.query(
                        "SELECT"
                            + " resource_id,user_id,provider_key,subject_hash,external_id,revision,account_revision,member_revision,deleted,created_at,updated_at"
                            + " FROM agent_scim_user WHERE tenant_id=? AND resource_id=?",
                        (r, i) ->
                                new Owned(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getString(3),
                                        r.getString(4),
                                        r.getString(5),
                                        r.getLong(6),
                                        r.getLong(7),
                                        r.getLong(8),
                                        r.getInt(9) != 0,
                                        r.getLong(10),
                                        r.getLong(11)),
                        tenant,
                        id);
        if (rows.isEmpty()) throw new Rejected(404, "not_found");
        return rows.getFirst();
    }

    private User view(String tenant, Owned owned) {
        var account = logins.account(tenant, owned.user());
        return new User(
                owned.id(),
                account.loginName(),
                account.displayName(),
                owned.external(),
                account.enabled(),
                logins.oidcBinding(tenant, owned.user()).subject(),
                owned.revision(),
                owned.created(),
                owned.updated());
    }

    private static void version(Owned owned, long expected) {
        if (expected != owned.revision() || expected < 1 || expected == Long.MAX_VALUE)
            throw new Rejected(412, "version_mismatch");
    }

    private static String externalHash(String external) {
        return external == null ? null : UserLogins.hash(external);
    }
}
