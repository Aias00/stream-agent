package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * One-use initial password enrollment for pre-authorized accounts. Never stores the invitation
 * secret.
 */
@Service
public class AccountInvitations {
    public static final long TTL_MS = 86400000;

    public record Draft(String loginName, String displayName, Set<String> roleIds) {
        public Draft {
            if (roleIds == null
                    || roleIds.isEmpty()
                    || roleIds.size() > 32
                    || roleIds.stream()
                            .anyMatch(role -> role == null || !role.matches("[A-Za-z0-9_-]{1,64}")))
                throw new IllegalArgumentException("explicit roles required");
            roleIds = Set.copyOf(roleIds);
        }
    }

    public record Issued(
            UserLogins.Account account, String token, long expiresAt, String publicOrigin) {
        @Override
        public String toString() {
            return "Invitation[redacted]";
        }
    }

    public record Info(
            boolean eligible, boolean pending, boolean revocable, long expiresAt, long revision) {}

    public record Target(String tenant, String loginName, String displayName, long expiresAt) {}

    private final JdbcTemplate db;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final OrganizationAccess organizations;
    private final UserLogins logins;
    private final AdminAudit audit;
    private final ObjectMapper json;

    public AccountInvitations(
            JdbcTemplate db,
            DurableStore store,
            TenantGovernance governance,
            OrganizationAccess organizations,
            UserLogins logins,
            AdminAudit audit,
            ObjectMapper json) {
        this.db = db;
        this.store = store;
        this.governance = governance;
        this.organizations = organizations;
        this.logins = logins;
        this.audit = audit;
        this.json = json;
    }

    UserLogins.PreparedCreation prepare(Draft draft) {
        available();
        return logins.prepareCreation(
                new UserLogins.Created(
                        draft.loginName(), draft.displayName(), null, false, draft.roleIds()));
    }

    public Issued create(String tenant, Draft draft, String actor) {
        var prepared = prepare(draft);
        return createPrepared(tenant, prepared, actor, null, 0);
    }

    Issued createPrepared(
            String tenant,
            UserLogins.PreparedCreation prepared,
            String actor,
            String issuer,
            long grantRevision) {
        TenantNamespaces.requireUserTenant(tenant);
        available();
        return governance.tenant(
                tenant,
                () -> {
                    capacity(tenant, "");
                    var account = logins.createPrepared(tenant, prepared, actor);
                    return issue(
                            tenant,
                            account.userId(),
                            account.revision(),
                            actor,
                            issuer,
                            grantRevision,
                            true);
                });
    }

    public Issued reissue(
            String tenant,
            String user,
            long revision,
            String actor,
            String issuer,
            long grantRevision) {
        available();
        return governance.tenant(
                tenant, () -> issue(tenant, user, revision, actor, issuer, grantRevision, false));
    }

    private Issued issue(
            String tenant,
            String user,
            long revision,
            String actor,
            String issuer,
            long grantRevision,
            boolean initial) {
        TenantNamespaces.requireUserTenant(tenant);
        var account = logins.account(tenant, user);
        var row = row(tenant, user);
        if (account.revision() != revision) throw new UserLogins.Conflict();
        if (!eligible(tenant, user, account, row, initial))
            throw new UserLogins.Rejected(409, "invitation_unavailable");
        capacity(tenant, user);
        var org = organizations.organization(tenant);
        var member = organizations.member(tenant, user);
        long issuerRevision = 0;
        if (issuer != null) {
            var issuingMember = organizations.member(tenant, issuer);
            issuerRevision = issuingMember.revision();
            if (!issuingMember.enabled() || !grantValid(tenant, issuer, grantRevision))
                throw new TenantAdministration.Denied();
        }
        String token = UserLogins.random();
        long expires = store.now() + TTL_MS;
        db.update(
                "UPDATE agent_user_account SET"
                    + " revision=revision+1,invitation_hash=?,invitation_expires=?,invitation_revision=?,invitation_member_revision=?,invitation_org_revision=?,invitation_roles_hash=?,invitation_issuer=?,invitation_grant_revision=?,invitation_issuer_revision=?,invitation_target_grant_revision=?,updated_at=?"
                    + " WHERE tenant_id=? AND user_id=?",
                UserLogins.hash(token),
                expires,
                revision + 1,
                member.revision(),
                org.revision(),
                rolesHash(tenant, member),
                issuer,
                grantRevision,
                issuerRevision,
                targetGrantRevision(tenant, user),
                store.now(),
                tenant,
                user);
        audit.record(
                actor,
                tenant,
                user,
                "account_invitation_issued",
                Map.of("expires_at", expires, "revision", revision + 1));
        return new Issued(
                logins.account(tenant, user), token, expires, logins.settings().publicOrigin());
    }

    public Info info(String tenant, String user) {
        available();
        var account = logins.account(tenant, user);
        var row = row(tenant, user);
        return new Info(
                eligible(tenant, user, account, row, false),
                valid(tenant, user, account, row),
                row.get("invitation_hash") != null,
                number(row, "invitation_expires"),
                account.revision());
    }

    public UserLogins.Account revoke(String tenant, String user, long revision, String actor) {
        available();
        return governance.tenant(
                tenant,
                () -> {
                    var account = logins.account(tenant, user);
                    if (account.revision() != revision) throw new UserLogins.Conflict();
                    if (row(tenant, user).get("invitation_hash") != null) {
                        db.update(
                                "UPDATE agent_user_account SET"
                                    + " revision=revision+1,invitation_hash=NULL,invitation_expires=0,updated_at=?"
                                    + " WHERE tenant_id=? AND user_id=?",
                                store.now(),
                                tenant,
                                user);
                        audit.record(
                                actor,
                                tenant,
                                user,
                                "account_invitation_revoked",
                                Map.of("revision", revision + 1));
                    }
                    return logins.account(tenant, user);
                });
    }

    public Target inspect(String token, String address) {
        available();
        admit(token, address);
        var owner = owner(token);
        return governance.tenant(
                owner[0],
                () -> {
                    db.queryForObject(
                            "SELECT revision FROM agent_platform_authority_gate WHERE id=1 FOR"
                                    + " UPDATE",
                            Long.class);
                    var account = logins.account(owner[0], owner[1]);
                    var row = row(owner[0], owner[1]);
                    requireValid(token, owner, account, row);
                    return new Target(
                            owner[0],
                            account.loginName(),
                            account.displayName(),
                            number(row, "invitation_expires"));
                });
    }

    public Target accept(String token, String password, String address) {
        available();
        admit(token, address);
        var owner = owner(token);
        var prepared = logins.preparePassword(password);
        return governance.tenant(
                owner[0],
                () -> {
                    db.queryForObject(
                            "SELECT revision FROM agent_platform_authority_gate WHERE id=1 FOR"
                                    + " UPDATE",
                            Long.class);
                    var account = logins.account(owner[0], owner[1]);
                    var row = row(owner[0], owner[1]);
                    requireValid(token, owner, account, row);
                    var saved =
                            logins.resetPrepared(
                                    owner[0],
                                    owner[1],
                                    account.revision(),
                                    false,
                                    "invitation:" + owner[1],
                                    prepared);
                    db.update(
                            "UPDATE agent_user_account SET"
                                + " invitation_hash=NULL,invitation_expires=0 WHERE tenant_id=? AND"
                                + " user_id=?",
                            owner[0],
                            owner[1]);
                    audit.record(
                            "invitation:" + owner[1],
                            owner[0],
                            owner[1],
                            "account_invitation_accepted",
                            Map.of("revision", saved.revision()));
                    return new Target(owner[0], saved.loginName(), saved.displayName(), 0);
                });
    }

    private void admit(String token, String address) {
        if (token == null || !token.matches("[A-Za-z0-9_-]{43}")) throw invalid();
        logins.invitationAdmission(UserLogins.hash(token), address);
    }

    private String[] owner(String token) {
        var rows =
                db.query(
                        "SELECT tenant_id,user_id FROM agent_user_account WHERE invitation_hash=?",
                        (r, i) -> new String[] {r.getString(1), r.getString(2)},
                        UserLogins.hash(token));
        if (rows.isEmpty() || TenantNamespaces.reserved(rows.getFirst()[0])) throw invalid();
        return rows.getFirst();
    }

    private void requireValid(
            String token, String[] owner, UserLogins.Account account, Map<String, Object> row) {
        if (!Objects.equals(row.get("invitation_hash"), UserLogins.hash(token))
                || !valid(owner[0], owner[1], account, row)) throw invalid();
    }

    private boolean valid(
            String tenant, String user, UserLogins.Account account, Map<String, Object> row) {
        if (row.get("invitation_hash") == null
                || number(row, "invitation_expires") <= store.now()
                || number(row, "invitation_revision") != account.revision()
                || !eligible(tenant, user, account, row, false)) return false;
        var member = organizations.member(tenant, user);
        if (member.revision() != number(row, "invitation_member_revision")
                || organizations.organization(tenant).revision()
                        != number(row, "invitation_org_revision")
                || targetGrantRevision(tenant, user)
                        != number(row, "invitation_target_grant_revision")
                || !Objects.equals(row.get("invitation_roles_hash"), rolesHash(tenant, member)))
            return false;
        String issuer = (String) row.get("invitation_issuer");
        return issuer == null
                || organizations.member(tenant, issuer).enabled()
                        && organizations.member(tenant, issuer).revision()
                                == number(row, "invitation_issuer_revision")
                        && grantValid(tenant, issuer, number(row, "invitation_grant_revision"));
    }

    private boolean eligible(
            String tenant,
            String user,
            UserLogins.Account account,
            Map<String, Object> row,
            boolean initial) {
        var org = organizations.organization(tenant);
        var member = organizations.member(tenant, user);
        return db.queryForObject(
                                "SELECT COUNT(*) FROM agent_platform_administrator WHERE"
                                        + " tenant_id=? AND user_id=? AND enabled=TRUE",
                                Integer.class,
                                tenant,
                                user)
                        == 0
                && (initial || number(row, "invitation_revision") > 0)
                && !account.hasPassword()
                && account.enabled()
                && org.managed()
                && org.enabled()
                && member.enabled()
                && !member.roleIds().isEmpty()
                && db.queryForObject(
                                "SELECT COUNT(*) FROM agent_oidc_binding WHERE tenant_id=? AND"
                                        + " user_id=?",
                                Integer.class,
                                tenant,
                                user)
                        == 0
                && member.roleIds().stream()
                        .allMatch(role -> organizations.role(tenant, role).enabled());
    }

    private boolean grantValid(String tenant, String user, long revision) {
        var rows =
                db.queryForList(
                        "SELECT capabilities_json FROM agent_tenant_admin WHERE tenant_id=? AND"
                                + " user_id=? AND revision=? AND enabled=1",
                        String.class,
                        tenant,
                        user,
                        revision);
        if (rows.isEmpty()) return false;
        try {
            return Arrays.asList(json.readValue(rows.getFirst(), String[].class))
                    .contains("accounts");
        } catch (Exception ex) {
            return false;
        }
    }

    private String rolesHash(String tenant, OrganizationAccess.Member member) {
        return UserLogins.hash(
                store.json(
                        organizations.roles(tenant).stream()
                                .filter(role -> member.roleIds().contains(role.id()))
                                .sorted(Comparator.comparing(OrganizationAccess.Role::id))
                                .map(
                                        role ->
                                                Arrays.asList(
                                                        role.id(),
                                                        role.revision(),
                                                        role.enabled(),
                                                        new TreeSet<>(role.permissions()),
                                                        role.allowedAgents() == null
                                                                ? null
                                                                : new TreeSet<>(
                                                                        role.allowedAgents())))
                                .toList()));
    }

    private long targetGrantRevision(String tenant, String user) {
        var rows =
                db.queryForList(
                        "SELECT revision FROM agent_tenant_admin WHERE tenant_id=? AND user_id=?",
                        Long.class,
                        tenant,
                        user);
        return rows.isEmpty() ? 0 : rows.getFirst();
    }

    private Map<String, Object> row(String tenant, String user) {
        return db.queryForMap(
                "SELECT"
                    + " invitation_hash,invitation_expires,invitation_revision,invitation_member_revision,invitation_org_revision,invitation_roles_hash,invitation_issuer,invitation_grant_revision,invitation_issuer_revision,invitation_target_grant_revision"
                    + " FROM agent_user_account WHERE tenant_id=? AND user_id=?",
                tenant,
                user);
    }

    private void capacity(String tenant, String except) {
        if (db.queryForList(
                                "SELECT 1 FROM agent_user_account WHERE tenant_id=? AND user_id<>?"
                                    + " AND invitation_hash IS NOT NULL AND invitation_expires>?"
                                    + " LIMIT 1000",
                                Integer.class,
                                tenant,
                                except,
                                store.now())
                        .size()
                >= 1000) throw new UserLogins.Rejected(409, "invitation_limit");
    }

    private static long number(Map<String, Object> row, String field) {
        return ((Number) row.get(field)).longValue();
    }

    private static UserLogins.Rejected invalid() {
        return new UserLogins.Rejected(401, "invitation_invalid");
    }

    private void available() {
        if (!logins.enabled()) throw new UserLogins.Rejected(404, "user_login_disabled");
    }
}
