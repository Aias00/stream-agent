package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.infrastructure.observability.LoginCleanupMetrics;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;

/**
 * Revocable, database-backed login sessions; bearer and cookie secrets are stored only as hashes.
 */
@Service
public class UserLogins {
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(UserLogins.class);

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private LoginCleanupMetrics cleanupMetrics;

    public static final class Rejected extends RuntimeException {
        public final int status;
        public final String code;

        public Rejected(int status, String code) {
            super(code);
            this.status = status;
            this.code = code;
        }
    }

    public static final class Conflict extends RuntimeException {}

    public static final class Missing extends RuntimeException {}

    public record Account(
            String userId,
            String loginName,
            String displayName,
            boolean enabled,
            boolean hasPassword,
            boolean passwordChangeRequired,
            long revision,
            long updatedAt) {}

    public record Created(
            String loginName,
            String displayName,
            String password,
            Boolean mustChangePassword,
            Set<String> roleIds) {
        @Override
        public String toString() {
            return "Created[credentials redacted]";
        }
    }

    public record Password(String password, Boolean mustChangePassword, long revision) {
        @Override
        public String toString() {
            return "Password[redacted]";
        }
    }

    public record OidcBinding(
            long revision, String subject, String issuer, String clientId, boolean configured) {}

    public record OidcBindingUpdate(long revision, String subject) {}

    public record Issued(Map<String, Object> body, String cookie) {
        @Override
        public String toString() {
            return "Issued[credentials redacted]";
        }
    }

    public record LoginSession(
            String id,
            String csrf,
            String tenant,
            String user,
            long expiresAt,
            boolean passwordChangeRequired,
            String displayName,
            boolean hasPassword) {}

    public record DeviceSession(
            String id, String source, long createdAt, long expiresAt, boolean current) {}

    public record DeviceSessions(List<DeviceSession> items, String nextCursor) {}

    private record Stored(
            String tenant,
            String user,
            String name,
            String hash,
            long passwordRevision,
            boolean enabled,
            boolean changeRequired,
            long revision) {}

    private static final SecureRandom RANDOM = new SecureRandom();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformAuthorities platformAuthorities;

    private final JdbcTemplate db;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final OrganizationAccess organizations;
    private final UserAccessPolicy policies;
    private final AdminAudit audit;
    private final CredentialHasher hasher;
    private final UserLoginSettings settings;
    private final ObjectMapper json;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.bootstrap.deployment.DeploymentSettings deployment =
            new org.streamagent.bootstrap.deployment.DeploymentSettings("all");

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private OidcSettings oidc = new OidcSettings();

    public UserLogins(
            JdbcTemplate db,
            DurableStore store,
            TenantGovernance governance,
            OrganizationAccess organizations,
            UserAccessPolicy policies,
            AdminAudit audit,
            CredentialHasher hasher,
            UserLoginSettings settings,
            ObjectMapper json) {
        this.db = db;
        this.store = store;
        this.governance = governance;
        this.organizations = organizations;
        this.policies = policies;
        this.audit = audit;
        this.hasher = hasher;
        this.settings = settings;
        this.json = json;
        if (settings.enabled() && !governance.enabled())
            throw new IllegalArgumentException("user login requires authentication");
    }

    public boolean enabled() {
        return settings.enabled();
    }

    public boolean oidcEnabled() {
        return oidc.enabled();
    }

    public boolean oidcConfigured() {
        return oidc.configured();
    }

    @jakarta.annotation.PostConstruct
    public void validateOidc() {
        if (!oidc.enabled()) return;
        if (!enabled() || settings.publicOrigin().isEmpty())
            throw new IllegalArgumentException(
                    "OIDC requires user login and an explicit public origin");
        var origin = java.net.URI.create(settings.publicOrigin());
        if (!origin.getScheme().equals("https")
                && !Set.of("127.0.0.1", "localhost", "[::1]").contains(origin.getHost()))
            throw new IllegalArgumentException("OIDC callback requires HTTPS or loopback HTTP");
    }

    public boolean isApplicationSubject(String tenant, String user) {
        return user.startsWith("account:")
                && db.queryForObject(
                                "SELECT COUNT(*) FROM agent_user_account WHERE tenant_id=? AND"
                                        + " user_id=?",
                                Integer.class,
                                tenant,
                                user)
                        > 0;
    }

    public UserLoginSettings settings() {
        return settings;
    }

    static final class PreparedCreation {
        private final String name, displayName, hash;
        private final boolean change;
        private final Set<String> roles;

        private PreparedCreation(
                String name, String displayName, String hash, boolean change, Set<String> roles) {
            this.name = name;
            this.displayName = displayName;
            this.hash = hash;
            this.change = change;
            this.roles = roles;
        }

        @Override
        public String toString() {
            return "PreparedCreation[redacted]";
        }
    }

    static final class PreparedPassword {
        private final String hash;

        private PreparedPassword(String hash) {
            this.hash = hash;
        }

        @Override
        public String toString() {
            return "PreparedPassword[redacted]";
        }
    }

    /**
     * Expensive hashing stays outside the caller's tenant transaction. Prepared values cannot be
     * supplied by HTTP.
     */
    PreparedCreation prepareCreation(Created request) {
        hashOutsideTransaction();
        requireManagement();
        String name = loginName(request.loginName());
        label(request.displayName());
        if (request.roleIds() == null
                || request.roleIds().size() > 32
                || request.roleIds().stream()
                        .anyMatch(id -> id == null || !id.matches("[A-Za-z0-9_-]{1,64}")))
            throw new IllegalArgumentException("member roles required");
        var roles = Set.copyOf(request.roleIds());
        String hash =
                request.password() == null || request.password().isEmpty()
                        ? null
                        : hasher.encode(request.password());
        return new PreparedCreation(
                name,
                request.displayName(),
                hash,
                hash != null && !Boolean.FALSE.equals(request.mustChangePassword()),
                roles);
    }

    PreparedPassword preparePassword(String password) {
        hashOutsideTransaction();
        requireManagement();
        return new PreparedPassword(hasher.encode(password));
    }

    private static void hashOutsideTransaction() {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("credential hashing requires no outer transaction");
    }

    public Account create(String tenant, Created request, String actor) {
        TenantNamespaces.requireUserTenant(tenant);
        return createPrepared(tenant, prepareCreation(request), actor);
    }

    Account createPrepared(String tenant, PreparedCreation prepared, String actor) {
        TenantNamespaces.requireUserTenant(tenant);
        requireManagement();
        return governance.tenant(
                tenant,
                () -> {
                    if (organizations.organization(tenant).revision() == 0)
                        throw new OrganizationAccess.Missing();
                    if (!db.queryForList(
                                    "SELECT user_id FROM agent_user_account WHERE tenant_id=? AND"
                                            + " login_name=?",
                                    tenant,
                                    prepared.name)
                            .isEmpty()) throw new Conflict();
                    String user = "account:" + UUID.randomUUID();
                    long at = store.now();
                    organizations.updateMember(
                            tenant,
                            new OrganizationAccess.Member(
                                    user, 0, prepared.displayName, true, prepared.roles, 0),
                            actor);
                    db.update(
                            "INSERT INTO"
                                + " agent_user_account(tenant_id,user_id,login_name,revision,display_name,enabled,password_hash,password_revision,password_change_required,updated_at)"
                                + " VALUES(?,?,?,1,?,1,?,1,?,?)",
                            tenant,
                            user,
                            prepared.name,
                            prepared.displayName,
                            prepared.hash,
                            prepared.change ? 1 : 0,
                            at);
                    audit.record(
                            actor,
                            tenant,
                            user,
                            "account_created",
                            Map.of("has_password", prepared.hash != null, "revision", 1));
                    return account(tenant, user);
                });
    }

    public Account account(String tenant, String user) {
        TenantGovernance.validateId(tenant);
        TenantGovernance.validateId(user);
        var rows =
                db.query(
                        "SELECT login_name,display_name,enabled,CASE WHEN password_hash IS NULL"
                            + " THEN 0 ELSE 1 END,password_change_required,revision,updated_at FROM"
                            + " agent_user_account WHERE tenant_id=? AND user_id=?",
                        (r, i) ->
                                new Account(
                                        user,
                                        r.getString(1),
                                        r.getString(2),
                                        r.getInt(3) == 1,
                                        r.getInt(4) == 1,
                                        r.getInt(5) == 1,
                                        r.getLong(6),
                                        r.getLong(7)),
                        tenant,
                        user);
        if (rows.isEmpty()) throw new Missing();
        return rows.getFirst();
    }

    public Map<String, Object> accounts(String tenant, String after, int limit) {
        TenantGovernance.validateId(tenant);
        if (after == null || after.length() > 128 || limit < 1 || limit > 100)
            throw new IllegalArgumentException("invalid account page");
        var ids =
                db.queryForList(
                        "SELECT user_id FROM agent_user_account WHERE tenant_id=? AND user_id>?"
                                + " ORDER BY user_id LIMIT ?",
                        String.class,
                        tenant,
                        after,
                        limit + 1);
        boolean more = ids.size() > limit;
        var page = ids.subList(0, Math.min(limit, ids.size()));
        return Map.of(
                "items",
                page.stream().map(id -> account(tenant, id)).toList(),
                "hasMore",
                more,
                "nextCursor",
                more ? page.getLast() : "");
    }

    public Account update(
            String tenant,
            String user,
            long revision,
            String displayName,
            boolean enabled,
            String actor) {
        requireManagement();
        label(displayName);
        return governance.tenant(
                tenant,
                () -> {
                    var old = account(tenant, user);
                    if (!enabled && platformAuthorities != null)
                        platformAuthorities.protect(tenant, user);
                    if (old.revision() != revision) throw new Conflict();
                    db.update(
                            "UPDATE agent_user_account SET"
                                + " revision=revision+1,display_name=?,enabled=?,updated_at=? WHERE"
                                + " tenant_id=? AND user_id=?",
                            displayName,
                            enabled ? 1 : 0,
                            store.now(),
                            tenant,
                            user);
                    if (old.enabled() != enabled) revokeAccount(tenant, user, "account_disabled");
                    audit.record(
                            actor,
                            tenant,
                            user,
                            "account_updated",
                            Map.of("enabled", enabled, "revision", revision + 1));
                    return account(tenant, user);
                });
    }

    public Account resetPassword(String tenant, String user, Password password, String actor) {
        return resetPrepared(
                tenant,
                user,
                password.revision(),
                !Boolean.FALSE.equals(password.mustChangePassword()),
                actor,
                preparePassword(password.password()));
    }

    Account resetPrepared(
            String tenant,
            String user,
            long revision,
            boolean mustChange,
            String actor,
            PreparedPassword prepared) {
        requireManagement();
        return governance.tenant(
                tenant,
                () -> {
                    var old = account(tenant, user);
                    if (old.revision() != revision) throw new Conflict();
                    db.update(
                            "UPDATE agent_user_account SET"
                                + " revision=revision+1,password_hash=?,password_revision=password_revision+1,password_change_required=?,updated_at=?"
                                + " WHERE tenant_id=? AND user_id=?",
                            prepared.hash,
                            mustChange ? 1 : 0,
                            store.now(),
                            tenant,
                            user);
                    revokeAccount(tenant, user, "credentials_changed");
                    audit.record(
                            actor,
                            tenant,
                            user,
                            "account_password_reset",
                            Map.of("revision", revision + 1));
                    return account(tenant, user);
                });
    }

    /**
     * Shared attempt admission is committed even when hashing or the later authorization check
     * fails.
     */
    private static final class CredentialAdmissionLimited extends RuntimeException {}

    void delegatedCredentialAdmission(
            String tenant, String user, TenantAdminAccountSettings limits) {
        try {
            store.transaction(
                    () -> {
                        long at = store.now();
                        if (!bucket(
                                        hash("tenant-admin-credentials:tenant:" + tenant),
                                        at,
                                        60000,
                                        limits.credentialAttemptsPerTenant())
                                || !bucket(
                                        hash(
                                                "tenant-admin-credentials:actor:"
                                                        + tenant
                                                        + "\0"
                                                        + user),
                                        at,
                                        60000,
                                        limits.credentialAttemptsPerAdmin()))
                            throw new CredentialAdmissionLimited();
                        return null;
                    });
        } catch (CredentialAdmissionLimited limited) {
            throw new Rejected(429, "tenant_admin_rate_limited");
        }
    }

    public OidcBinding oidcBinding(String tenant, String user) {
        var account = account(tenant, user);
        var subjects =
                db.queryForList(
                        "SELECT subject_value FROM agent_oidc_binding WHERE tenant_id=? AND"
                                + " user_id=? AND provider_key=?",
                        String.class,
                        tenant,
                        user,
                        oidc.providerKey());
        return new OidcBinding(
                account.revision(),
                subjects.isEmpty() ? "" : subjects.getFirst(),
                oidc.issuer(),
                oidc.clientId(),
                oidc.configured());
    }

    public OidcBinding updateOidcBinding(
            String tenant, String user, OidcBindingUpdate update, String actor) {
        requireManagement();
        if (!oidc.configured()) throw new Rejected(409, "oidc_not_configured");
        if (update.subject() == null) throw new IllegalArgumentException("subject required");
        if (!update.subject().isEmpty()) validateSubject(update.subject());
        return governance.tenant(
                tenant,
                () -> {
                    var account = account(tenant, user);
                    if (update.subject().isEmpty()
                            && !account.hasPassword()
                            && platformAuthorities != null)
                        platformAuthorities.protect(tenant, user);
                    if (account.revision() != update.revision()) throw new Conflict();
                    if (!update.subject().isEmpty()
                            && !db.queryForList(
                                            "SELECT user_id FROM agent_oidc_binding WHERE"
                                                    + " tenant_id=? AND provider_key=? AND"
                                                    + " subject_hash=? AND user_id<>?",
                                            tenant,
                                            oidc.providerKey(),
                                            hash(update.subject()),
                                            user)
                                    .isEmpty()) throw new Conflict();
                    db.update(
                            "DELETE FROM agent_oidc_binding WHERE tenant_id=? AND user_id=? AND"
                                    + " provider_key=?",
                            tenant,
                            user,
                            oidc.providerKey());
                    if (!update.subject().isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_oidc_binding(tenant_id,user_id,provider_key,subject_hash,subject_value)"
                                    + " VALUES(?,?,?,?,?)",
                                tenant,
                                user,
                                oidc.providerKey(),
                                hash(update.subject()),
                                update.subject());
                    db.update(
                            "UPDATE agent_user_account SET revision=revision+1,updated_at=? WHERE"
                                    + " tenant_id=? AND user_id=?",
                            store.now(),
                            tenant,
                            user);
                    revokeAccount(tenant, user, "identity_binding_changed");
                    audit.record(
                            actor,
                            tenant,
                            user,
                            "account_oidc_binding_updated",
                            Map.of(
                                    "bound",
                                    !update.subject().isEmpty(),
                                    "provider_key",
                                    oidc.providerKey(),
                                    "revision",
                                    update.revision() + 1));
                    return oidcBinding(tenant, user);
                });
    }

    /** Called only after a server-side OIDC code exchange and ID token verification. */
    Issued oidc(
            String tenant,
            String subject,
            String providerKey,
            String expectedAccountKey,
            String sid,
            long issuedAt,
            long flowDeadline,
            long flowEpoch) {
        available();
        requireLoginTenant(tenant);
        if (!oidc.enabled() || !oidc.providerKey().equals(providerKey))
            throw new Rejected(401, "invalid_login");
        validateSubject(subject);
        return store.transaction(
                () -> {
                    lockOidcLifecycle();
                    return governance.tenant(
                            tenant,
                            () -> {
                                long at = store.now();
                                if (at >= flowDeadline) throw new Rejected(401, "invalid_login");
                                if (!db.queryForList(
                                                "SELECT 1 FROM agent_oidc_logout_event WHERE"
                                                    + " provider_key=? AND expires_at>? AND"
                                                    + " issued_at>=? AND (subject_hash IS NULL OR"
                                                    + " subject_hash=?) AND (sid_hash IS NULL OR"
                                                    + " sid_hash=?) LIMIT 1",
                                                providerKey,
                                                at,
                                                issuedAt,
                                                hash(subject),
                                                sid == null ? null : hash(sid))
                                        .isEmpty()) throw new Rejected(401, "invalid_login");
                                var users =
                                        db.queryForList(
                                                "SELECT user_id FROM agent_oidc_binding WHERE"
                                                        + " tenant_id=? AND provider_key=? AND"
                                                        + " subject_hash=?",
                                                String.class,
                                                tenant,
                                                providerKey,
                                                hash(subject));
                                if (users.isEmpty()) throw new Rejected(401, "invalid_login");
                                var account = stored(tenant, users.getFirst(), true).getFirst();
                                var epochs =
                                        db.queryForMap(
                                                "SELECT a.auth_epoch AS account_epoch,p.auth_epoch"
                                                    + " AS organization_epoch,p.login_epoch FROM"
                                                    + " agent_user_account a JOIN"
                                                    + " agent_tenant_policy p ON"
                                                    + " p.tenant_id=a.tenant_id WHERE a.tenant_id=?"
                                                    + " AND a.user_id=?",
                                                tenant,
                                                account.user());
                                long
                                        accountEpoch =
                                                ((Number) epochs.get("account_epoch")).longValue(),
                                        organizationEpoch =
                                                ((Number) epochs.get("organization_epoch"))
                                                        .longValue(),
                                        currentEpoch =
                                                ((Number) epochs.get("login_epoch")).longValue();
                                long required = Math.max(accountEpoch, organizationEpoch);
                                if (!account.enabled()
                                        || flowEpoch < 0
                                        || flowEpoch > currentEpoch
                                        || accountEpoch < 0
                                        || organizationEpoch < 0
                                        || required > flowEpoch)
                                    throw new Rejected(401, "invalid_login");
                                checkExpected(account, expectedAccountKey);
                                permissions(account);
                                return open(
                                        account,
                                        providerKey,
                                        hash(subject),
                                        sid == null ? null : hash(sid));
                            });
                });
    }

    private void lockOidcLifecycle() {
        if (db.queryForList("SELECT lock_id FROM agent_oidc_logout_lock WHERE lock_id=1 FOR UPDATE")
                        .size()
                != 1) throw new IllegalStateException("OIDC lifecycle lock missing");
    }

    boolean backchannelLogout(
            String provider,
            String subject,
            String sid,
            String jti,
            long issuedAt,
            long expiration) {
        return store.transaction(
                () -> {
                    lockOidcLifecycle();
                    long at = store.now();
                    if (issuedAt < at - 300000 || issuedAt > at + 30000 || expiration <= at)
                        throw new Rejected(400, "invalid_logout_token");
                    db.update(
                            "DELETE FROM agent_oidc_logout_event WHERE expires_at<=? LIMIT 1000",
                            at);
                    String event = hash(jti),
                            subjectHash = subject == null ? null : hash(subject),
                            sidHash = sid == null ? null : hash(sid);
                    if (!db.queryForList(
                                    "SELECT 1 FROM agent_oidc_logout_event WHERE provider_key=? AND"
                                            + " jti_hash=?",
                                    provider,
                                    event)
                            .isEmpty()) return false;
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_oidc_logout_event", Integer.class)
                            >= 10000) throw new Rejected(503, "oidc_logout_busy");
                    var params = new ArrayList<Object>();
                    params.add(provider);
                    String predicate = "auth_source='oidc' AND provider_key=? AND revoked=0";
                    if (subjectHash != null) {
                        predicate += " AND subject_hash=?";
                        params.add(subjectHash);
                    }
                    if (sidHash != null) {
                        predicate += " AND sid_hash=?";
                        params.add(sidHash);
                    }
                    final String where = predicate;
                    final Object[] values = params.toArray();
                    var sessions =
                            db.queryForList(
                                    "SELECT session_id,tenant_id,user_id FROM agent_login_session"
                                            + " WHERE "
                                            + where
                                            + " LIMIT 4097",
                                    values);
                    if (sessions.size() > 4096) throw new Rejected(503, "oidc_logout_busy");
                    var tenants = new TreeSet<String>();
                    sessions.forEach(row -> tenants.add((String) row.get("tenant_id")));
                    if (tenants.size() > 512) throw new Rejected(503, "oidc_logout_busy");
                    Runnable revoke =
                            () -> {
                                var current =
                                        db.queryForList(
                                                "SELECT session_id,tenant_id,user_id FROM"
                                                        + " agent_login_session WHERE "
                                                        + where
                                                        + " LIMIT 4097 FOR UPDATE",
                                                values);
                                if (current.size() > 4096)
                                    throw new Rejected(503, "oidc_logout_busy");
                                var ids =
                                        current.stream()
                                                .map(row -> (String) row.get("session_id"))
                                                .toList();
                                for (int offset = 0; offset < ids.size(); offset += 250) {
                                    var batch =
                                            ids.subList(offset, Math.min(ids.size(), offset + 250));
                                    String slots =
                                            String.join(
                                                    ",", Collections.nCopies(batch.size(), "?"));
                                    db.update(
                                            "UPDATE agent_login_session SET revoked=1 WHERE"
                                                    + " session_id IN ("
                                                    + slots
                                                    + ")",
                                            batch.toArray());
                                    var affected = new ArrayList<Object>(batch);
                                    affected.addAll(batch);
                                    AuthorizationFencing.affected(
                                            db,
                                            store,
                                            "(s.login_session_id IN ("
                                                    + slots
                                                    + ") OR EXISTS (SELECT 1 FROM agent_run lr"
                                                    + " WHERE lr.session_id=s.session_id AND"
                                                    + " lr.login_session_id IN ("
                                                    + slots
                                                    + ") AND lr.status IN ('CREATED','RUNNING')))",
                                            affected.toArray(),
                                            "login_revoked");
                                }
                                for (var row : current)
                                    audit.record(
                                            "oidc",
                                            (String) row.get("tenant_id"),
                                            (String) row.get("user_id"),
                                            "oidc_backchannel_logout",
                                            Map.of("login_session", row.get("session_id")));
                            };
                    if (tenants.isEmpty()) revoke.run();
                    else
                        governance.connectionRenewals(
                                tenants,
                                () -> {
                                    revoke.run();
                                    return null;
                                });
                    db.update(
                            "INSERT INTO"
                                + " agent_oidc_logout_event(provider_key,jti_hash,subject_hash,sid_hash,issued_at,expires_at)"
                                + " VALUES(?,?,?,?,?,?)",
                            provider,
                            event,
                            subjectHash,
                            sidHash,
                            issuedAt,
                            at + 900000);
                    return true;
                });
    }

    static void validateSubject(String subject) {
        if (subject == null || subject.isBlank() || !subject.matches("[\\x20-\\x7e]{1,255}"))
            throw new IllegalArgumentException("invalid OIDC subject");
    }

    /**
     * Resolve a unique account name without revealing tenant membership. Explicit tenant remains
     * API-compatible.
     */
    public Issued password(
            String tenant,
            String name,
            String password,
            String address,
            String expectedAccountKey) {
        if (tenant != null && !tenant.isBlank())
            return passwordInTenant(tenant, name, password, address, expectedAccountKey);
        available();
        String normalized = loginName(name);
        throttle("account-discovery", normalized, address);
        var tenants =
                db.queryForList(
                        "SELECT tenant_id FROM agent_user_account WHERE login_name=? ORDER BY"
                                + " tenant_id LIMIT 2",
                        String.class,
                        normalized);
        if (tenants.size() != 1) {
            hasher.matches(password, null);
            throw new Rejected(401, "invalid_login");
        }
        return passwordInTenant(
                tenants.getFirst(), normalized, password, address, expectedAccountKey);
    }

    private Issued passwordInTenant(
            String tenant,
            String name,
            String password,
            String address,
            String expectedAccountKey) {
        available();
        requireLoginTenant(tenant);
        name = loginName(name);
        TenantGovernance.validateId(tenant);
        throttle(tenant, name, address);
        var rows = stored(tenant, name, false);
        var candidate = rows.isEmpty() ? null : rows.getFirst();
        boolean matches = hasher.matches(password, candidate == null ? null : candidate.hash());
        if (!matches || candidate == null || !candidate.enabled())
            throw new Rejected(401, "invalid_login");
        var observed = candidate;
        return governance.tenant(
                tenant,
                () -> {
                    var current = stored(tenant, observed.user(), true).getFirst();
                    if (!current.enabled()
                            || !Objects.equals(current.hash(), observed.hash())
                            || current.passwordRevision() != observed.passwordRevision())
                        throw new Rejected(401, "invalid_login");
                    checkExpected(current, expectedAccountKey);
                    permissions(current);
                    return open(current);
                });
    }

    public LoginSession browserToken(String token) {
        var identity = identity(token);
        return live(identity.loginSession(), false);
    }

    public void requireBrowserAccess(LoginSession session) {
        permissions(stored(session.tenant(), session.user(), true).getFirst());
    }

    public LoginSession cookie(String raw) {
        available();
        if (raw == null || !raw.matches("[A-Za-z0-9_-]{43}"))
            throw new Rejected(401, "login_session_required");
        var rows =
                db.queryForList(
                        "SELECT session_id FROM agent_login_session WHERE cookie_hash=?",
                        hash(raw));
        if (rows.isEmpty()) throw new Rejected(401, "login_session_required");
        return live((String) rows.getFirst().get("session_id"), false);
    }

    public Issued token(String raw, String csrf, String expectedAccountKey) {
        var session = cookie(raw);
        sessionCsrf(session, csrf);
        boolean accepted =
                store.transaction(
                        () -> bucket(hash("refresh:" + session.id()), store.now(), 60000, 60));
        if (!accepted) throw new Rejected(429, "login_rate_limited");
        return governance.tenant(
                session.tenant(),
                () -> {
                    sessionCsrf(session, csrf);
                    var current = live(session.id(), false);
                    var account = stored(current.tenant(), current.user(), true).getFirst();
                    checkExpected(account, expectedAccountKey);
                    if (current.passwordChangeRequired())
                        throw new Rejected(409, "password_change_required");
                    return issue(current, permissions(account), null);
                });
    }

    public Issued changePassword(
            String raw,
            String csrf,
            String currentPassword,
            String newPassword,
            String address,
            String expectedAccountKey) {
        var session = cookie(raw);
        sessionCsrf(session, csrf);
        var observed = stored(session.tenant(), session.user(), true).getFirst();
        throttle(session.tenant(), account(session.tenant(), session.user()).loginName(), address);
        if (!hasher.matches(currentPassword, observed.hash()))
            throw new Rejected(401, "invalid_login");
        CredentialHasher.validate(newPassword);
        if (Objects.equals(currentPassword, newPassword))
            throw new IllegalArgumentException("new password must differ");
        String hash = hasher.encode(newPassword);
        return governance.tenant(
                session.tenant(),
                () -> {
                    var active = live(session.id(), false);
                    var current = stored(active.tenant(), active.user(), true).getFirst();
                    checkExpected(current, expectedAccountKey);
                    if (current.passwordRevision() != observed.passwordRevision()
                            || !Objects.equals(current.hash(), observed.hash()))
                        throw new Rejected(401, "login_session_expired");
                    permissions(current);
                    db.update(
                            "UPDATE agent_user_account SET"
                                + " revision=revision+1,password_hash=?,password_revision=password_revision+1,password_change_required=0,updated_at=?"
                                + " WHERE tenant_id=? AND user_id=?",
                            hash,
                            store.now(),
                            active.tenant(),
                            active.user());
                    revokeAccount(active.tenant(), active.user(), "credentials_changed");
                    audit.record(
                            "user:" + active.user(),
                            active.tenant(),
                            active.user(),
                            "account_password_changed",
                            Map.of());
                    return open(stored(active.tenant(), active.user(), true).getFirst());
                });
    }

    /** Lists only the current account's unexpired, non-revoked logins; IDs are not credentials. */
    public DeviceSessions sessions(String raw, String expectedAccountKey, String cursor) {
        if (expectedAccountKey == null || expectedAccountKey.isBlank())
            throw new IllegalArgumentException("account key required");
        var session = cookie(raw);
        checkExpected(
                stored(session.tenant(), session.user(), true).getFirst(), expectedAccountKey);
        String after = cursor == null ? "" : cursor;
        if (!after.isEmpty() && !after.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("invalid session cursor");
        var items =
                db.query(
                        "SELECT session_id,auth_source,created_at,expires_at FROM"
                            + " agent_login_session WHERE tenant_id=? AND user_id=? AND revoked=0"
                            + " AND expires_at>? AND session_id>? ORDER BY session_id LIMIT 51",
                        (r, i) ->
                                new DeviceSession(
                                        r.getString(1),
                                        r.getString(2),
                                        r.getLong(3),
                                        r.getLong(4),
                                        session.id().equals(r.getString(1))),
                        session.tenant(),
                        session.user(),
                        store.now(),
                        after);
        boolean more = items.size() > 50;
        var page = List.copyOf(items.subList(0, Math.min(50, items.size())));
        return new DeviceSessions(page, more ? page.getLast().id() : "");
    }

    public void revokeSession(String raw, String csrf, String expectedAccountKey, String id) {
        if (expectedAccountKey == null || expectedAccountKey.isBlank())
            throw new IllegalArgumentException("account key required");
        var session = cookie(raw);
        sessionCsrf(session, csrf);
        if (id == null || !id.matches("[0-9a-f]{8}(-[0-9a-f]{4}){3}-[0-9a-f]{12}"))
            throw new IllegalArgumentException("invalid login session");
        governance.tenant(
                session.tenant(),
                () -> {
                    var active = live(session.id(), false);
                    checkExpected(
                            stored(active.tenant(), active.user(), true).getFirst(),
                            expectedAccountKey);
                    if (id.equals(active.id()))
                        throw new Rejected(409, "use_logout_for_current_session");
                    var rows =
                            db.queryForList(
                                    "SELECT revoked FROM agent_login_session WHERE session_id=? AND"
                                            + " tenant_id=? AND user_id=?",
                                    id,
                                    active.tenant(),
                                    active.user());
                    if (rows.isEmpty()) throw new Rejected(404, "login_session_not_found");
                    if (((Number) rows.getFirst().get("revoked")).intValue() == 0) {
                        revokeSession(active.tenant(), active.user(), id);
                        audit.record(
                                "user:" + active.user(),
                                active.tenant(),
                                active.user(),
                                "user_login_revoked",
                                Map.of("login_session", id));
                    }
                    return null;
                });
    }

    private void revokeSession(String tenant, String user, String id) {
        db.update(
                "UPDATE agent_login_session SET revoked=1 WHERE session_id=? AND tenant_id=? AND"
                        + " user_id=?",
                id,
                tenant,
                user);
        AuthorizationFencing.affected(
                db,
                store,
                "s.tenant_id=? AND s.user_id=? AND (s.login_session_id=? OR EXISTS (SELECT 1 FROM"
                    + " agent_run lr WHERE lr.session_id=s.session_id AND lr.login_session_id=? AND"
                    + " lr.status IN ('CREATED','RUNNING')))",
                new Object[] {tenant, user, id, id},
                "login_revoked");
    }

    public int revokeOtherSessions(String raw, String csrf, String expectedAccountKey) {
        if (expectedAccountKey == null || expectedAccountKey.isBlank())
            throw new IllegalArgumentException("account key required");
        var session = cookie(raw);
        sessionCsrf(session, csrf);
        return governance.tenant(
                session.tenant(),
                () -> {
                    var current = live(session.id(), false);
                    checkExpected(
                            stored(current.tenant(), current.user(), true).getFirst(),
                            expectedAccountKey);
                    int changed =
                            db.update(
                                    "UPDATE agent_login_session SET revoked=1 WHERE tenant_id=? AND"
                                            + " user_id=? AND session_id<>? AND revoked=0",
                                    current.tenant(),
                                    current.user(),
                                    current.id());
                    if (changed > 0) {
                        AuthorizationFencing.affected(
                                db,
                                store,
                                "s.tenant_id=? AND s.user_id=? AND (EXISTS (SELECT 1 FROM"
                                    + " agent_login_session l WHERE l.session_id=s.login_session_id"
                                    + " AND l.tenant_id=s.tenant_id AND l.user_id=s.user_id AND"
                                    + " l.revoked=1 AND l.session_id<>?) OR EXISTS (SELECT 1 FROM"
                                    + " agent_run lr JOIN agent_login_session l ON"
                                    + " l.session_id=lr.login_session_id WHERE"
                                    + " lr.session_id=s.session_id AND lr.status IN"
                                    + " ('CREATED','RUNNING') AND l.tenant_id=s.tenant_id AND"
                                    + " l.user_id=s.user_id AND l.revoked=1 AND l.session_id<>?))",
                                new Object[] {
                                    current.tenant(), current.user(), current.id(), current.id()
                                },
                                "login_revoked");
                        audit.record(
                                "user:" + current.user(),
                                current.tenant(),
                                current.user(),
                                "user_other_logins_revoked",
                                Map.of("count", changed));
                    }
                    return changed;
                });
    }

    /**
     * Returns whether the browser cookie belongs to the revoked session; other-account cookies stay
     * intact.
     */
    public boolean logout(String rawCookie, String bearer, String csrf) {
        available();
        LoginSession session;
        if (bearer != null && bearer.startsWith("Bearer sa_")) {
            var rows =
                    db.queryForList(
                            "SELECT session_id FROM agent_login_token WHERE token_hash=?",
                            hash(bearer.substring(7)));
            if (rows.isEmpty()) throw new Rejected(401, "login_session_required");
            session = live((String) rows.getFirst().get("session_id"), false);
        } else session = cookie(rawCookie);
        var target = session;
        return governance.tenant(
                target.tenant(),
                () -> {
                    sessionCsrf(target, csrf);
                    live(target.id(), false);
                    revokeSession(target.tenant(), target.user(), target.id());
                    audit.record(
                            "user:" + target.user(),
                            target.tenant(),
                            target.user(),
                            "user_logout",
                            Map.of());
                    return rawCookie != null
                            && !db.queryForList(
                                            "SELECT session_id FROM agent_login_session WHERE"
                                                    + " session_id=? AND cookie_hash=?",
                                            target.id(),
                                            hash(rawCookie))
                                    .isEmpty();
                });
    }

    public SessionSecurity.Identity identity(String raw) {
        available();
        if (raw == null || !raw.matches("sa_[A-Za-z0-9_-]{43}")) throw SessionSecurity.denied();
        var rows =
                db.queryForList(
                        "SELECT session_id,permissions_json,expires_at FROM agent_login_token WHERE"
                                + " token_hash=?",
                        hash(raw));
        if (rows.isEmpty()) throw SessionSecurity.denied();
        var row = rows.getFirst();
        long expiry = ((Number) row.get("expires_at")).longValue();
        if (expiry <= store.now()) throw SessionSecurity.denied();
        var session = live((String) row.get("session_id"), true);
        try {
            String[] values = json.readValue((String) row.get("permissions_json"), String[].class);
            if (values == null
                    || values.length > 128
                    || Arrays.stream(values)
                            .anyMatch(v -> v == null || !v.matches("[a-zA-Z0-9_.:-]{1,100}")))
                throw SessionSecurity.denied();
            return new SessionSecurity.Identity(
                    session.tenant(),
                    session.user(),
                    Set.copyOf(Arrays.asList(values)),
                    Map.of("display_name", session.displayName()),
                    Math.min(expiry, session.expiresAt()),
                    session.id());
        } catch (java.io.IOException ex) {
            throw SessionSecurity.denied();
        }
    }

    /** An accepted task outlives its short access token, but never its revocable login session. */
    public SessionSecurity.Identity acceptedRunIdentity(SessionSecurity.Identity identity) {
        var session = live(identity.loginSession(), true);
        if (!session.tenant().equals(identity.tenant())
                || !session.user().equals(identity.user())
                || identity.expiresAt() > session.expiresAt()) throw SessionSecurity.denied();
        return new SessionSecurity.Identity(
                identity.tenant(),
                identity.user(),
                identity.permissions(),
                identity.profile(),
                session.expiresAt(),
                identity.loginSession());
    }

    public void requireLive(SessionSecurity.Identity identity) {
        var live = live(identity.loginSession(), true);
        if (!live.tenant().equals(identity.tenant())
                || !live.user().equals(identity.user())
                || identity.expiresAt() > live.expiresAt()) throw SessionSecurity.denied();
    }

    private LoginSession live(String id, boolean business) {
        available();
        var rows =
                db.queryForList(
                        "SELECT"
                            + " l.session_id,l.csrf_token,l.tenant_id,l.user_id,l.password_revision,l.revoked,l.expires_at,l.auth_source,l.provider_key,l.subject_hash,a.enabled"
                            + " AS account_enabled,a.password_revision AS"
                            + " current_revision,a.password_change_required,a.display_name,CASE"
                            + " WHEN a.password_hash IS NULL THEN 0 ELSE 1 END AS has_password FROM"
                            + " agent_login_session l JOIN agent_user_account a ON"
                            + " a.tenant_id=l.tenant_id AND a.user_id=l.user_id WHERE"
                            + " l.session_id=?",
                        id);
        if (rows.isEmpty()) throw new Rejected(401, "login_session_expired");
        var row = rows.getFirst();
        long expiry = ((Number) row.get("expires_at")).longValue();
        if (TenantNamespaces.reserved((String) row.get("tenant_id")))
            throw new Rejected(401, "login_session_expired");
        boolean federated = "oidc".equals(row.get("auth_source"));
        if (federated
                && (!oidc.enabled()
                        || !oidc.providerKey().equals(row.get("provider_key"))
                        || db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_oidc_binding WHERE tenant_id=?"
                                                + " AND user_id=? AND provider_key=? AND"
                                                + " subject_hash=?",
                                        Integer.class,
                                        row.get("tenant_id"),
                                        row.get("user_id"),
                                        row.get("provider_key"),
                                        row.get("subject_hash"))
                                != 1)) throw new Rejected(401, "login_session_expired");
        boolean change =
                !federated && ((Number) row.get("password_change_required")).intValue() == 1;
        if (((Number) row.get("revoked")).intValue() != 0
                || ((Number) row.get("account_enabled")).intValue() != 1
                || expiry <= store.now()
                || ((Number) row.get("password_revision")).longValue()
                        != ((Number) row.get("current_revision")).longValue()
                || business && change) throw new Rejected(401, "login_session_expired");
        return new LoginSession(
                id,
                (String) row.get("csrf_token"),
                (String) row.get("tenant_id"),
                (String) row.get("user_id"),
                expiry,
                change,
                (String) row.get("display_name"),
                ((Number) row.get("has_password")).intValue() == 1);
    }

    private Issued open(Stored account) {
        return open(account, null, null, null);
    }

    private Issued open(Stored account, String providerKey, String subjectHash, String sidHash) {
        long at = store.now();
        String id = UUID.randomUUID().toString(), cookie = random(), csrf = random();
        if (db.queryForList(
                                "SELECT 1 FROM agent_login_session l WHERE tenant_id=? AND"
                                    + " user_id=? AND revoked=0 AND expires_at>? AND"
                                    + " password_revision=? AND (auth_source='password' OR"
                                    + " (auth_source='oidc' AND provider_key=? AND EXISTS (SELECT 1"
                                    + " FROM agent_oidc_binding b WHERE b.tenant_id=l.tenant_id AND"
                                    + " b.user_id=l.user_id AND b.provider_key=l.provider_key AND"
                                    + " b.subject_hash=l.subject_hash))) LIMIT ?",
                                Integer.class,
                                account.tenant(),
                                account.user(),
                                at,
                                account.passwordRevision(),
                                oidc.enabled() ? oidc.providerKey() : "",
                                settings.maxActiveSessions())
                        .size()
                >= settings.maxActiveSessions()) throw new Rejected(429, "login_session_limit");
        db.update(
                "INSERT INTO"
                    + " agent_login_session(session_id,cookie_hash,csrf_token,tenant_id,user_id,password_revision,revoked,expires_at,created_at,auth_source,provider_key,subject_hash,sid_hash)"
                    + " VALUES(?,?,?,?,?,?,0,?,?,?,?,?,?)",
                id,
                hash(cookie),
                csrf,
                account.tenant(),
                account.user(),
                account.passwordRevision(),
                at + settings.sessionTtlMs(),
                at,
                providerKey == null ? "password" : "oidc",
                providerKey,
                subjectHash,
                sidHash);
        audit.record(
                "user:" + account.user(),
                account.tenant(),
                account.user(),
                "user_login",
                Map.of(
                        "password_change_required",
                        providerKey == null && account.changeRequired(),
                        "source",
                        providerKey == null ? "password" : "oidc"));
        var session = live(id, false);
        if (providerKey != null) return new Issued(Map.of(), cookie);
        if (account.changeRequired())
            return new Issued(
                    Map.of(
                            "passwordChangeRequired",
                            true,
                            "csrfToken",
                            csrf,
                            "expiresAt",
                            session.expiresAt(),
                            "accountKey",
                            key(account)),
                    cookie);
        return issue(session, permissions(account), cookie);
    }

    private Issued issue(LoginSession session, Set<String> permissions, String cookie) {
        if (permissions.size() > 128) throw new Rejected(409, "login_policy_invalid");
        long at = store.now(), expiry = Math.min(at + settings.accessTtlMs(), session.expiresAt());
        String token = "sa_" + random();
        // Callers hold the tenant transaction lock, so every node shares this bound.
        db.update(
                "DELETE FROM agent_login_token WHERE session_id=? AND expires_at<=? LIMIT ?",
                session.id(),
                at,
                settings.maxActiveTokens());
        if (db.queryForList(
                                "SELECT 1 FROM agent_login_token WHERE session_id=? AND"
                                        + " expires_at>? LIMIT ?",
                                Integer.class,
                                session.id(),
                                at,
                                settings.maxActiveTokens())
                        .size()
                >= settings.maxActiveTokens()) throw new Rejected(429, "login_token_limit");
        db.update(
                "INSERT INTO"
                    + " agent_login_token(token_hash,session_id,permissions_json,expires_at,created_at)"
                    + " VALUES(?,?,?,?,?)",
                hash(token),
                session.id(),
                store.json(new TreeSet<>(permissions)),
                expiry,
                at);
        return new Issued(
                Map.of(
                        "accessToken",
                        token,
                        "expiresAt",
                        expiry,
                        "csrfToken",
                        session.csrf(),
                        "passwordChangeRequired",
                        false,
                        "accountKey",
                        SessionSecurity.accountKey(
                                new SessionSecurity.Identity(
                                        session.tenant(), session.user(), Set.of(), Map.of(), 0))),
                cookie);
    }

    private Set<String> permissions(Stored account) {
        requireLoginTenant(account.tenant());
        var blocked =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_identity_block WHERE tenant_id=? AND"
                                + " (user_id='' OR user_id=?)",
                        Integer.class,
                        account.tenant(),
                        account.user());
        if (blocked > 0) throw new Rejected(401, "invalid_login");
        var identity =
                new SessionSecurity.Identity(
                        account.tenant(),
                        account.user(),
                        organizations.loginPermissions(account.tenant(), account.user()),
                        Map.of(),
                        Long.MAX_VALUE);
        return policies.effective(identity).permissions();
    }

    private List<Stored> stored(String tenant, String name, boolean user) {
        return db.query(
                "SELECT"
                    + " user_id,display_name,password_hash,password_revision,enabled,password_change_required,revision"
                    + " FROM agent_user_account WHERE tenant_id=? AND "
                        + (user ? "user_id" : "login_name")
                        + "=?",
                (r, i) ->
                        new Stored(
                                tenant,
                                r.getString(1),
                                r.getString(2),
                                r.getString(3),
                                r.getLong(4),
                                r.getInt(5) == 1,
                                r.getInt(6) == 1,
                                r.getLong(7)),
                tenant,
                name);
    }

    private void revokeAccount(String tenant, String user, String reason) {
        LoginEpoch.advance(db, tenant, user);
        db.update(
                "UPDATE agent_login_session SET revoked=1 WHERE tenant_id=? AND user_id=?",
                tenant,
                user);
        AuthorizationFencing.affected(
                db, store, "s.tenant_id=? AND s.user_id=?", new Object[] {tenant, user}, reason);
    }

    @org.springframework.scheduling.annotation.Scheduled(fixedDelay = 60000)
    public void cleanup() {
        if (!enabled() || !deployment.enabled("worker")) return;
        final long at;
        try {
            at = store.now();
        } catch (org.springframework.dao.DataAccessException ex) {
            for (var table : LoginCleanupMetrics.Table.values())
                if (cleanupMetrics != null) cleanupMetrics.failure(table);
            LOG.warn("Login cleanup clock unavailable: type={}", ex.getClass().getSimpleName());
            return;
        }
        cleanup(
                LoginCleanupMetrics.Table.TOKENS,
                "DELETE FROM agent_login_token WHERE expires_at<? LIMIT 1000",
                at - 86400000,
                at);
        cleanup(
                LoginCleanupMetrics.Table.SESSIONS,
                "DELETE FROM agent_login_session WHERE expires_at<? AND NOT EXISTS (SELECT 1 FROM"
                        + " agent_login_token t WHERE t.session_id=agent_login_session.session_id)"
                        + " LIMIT 1000",
                at - 86400000,
                at);
        cleanup(
                LoginCleanupMetrics.Table.THROTTLE,
                "DELETE FROM agent_login_throttle WHERE window_start<? LIMIT 1000",
                at - 3600000,
                at);
        cleanup(
                LoginCleanupMetrics.Table.OIDC_FLOWS,
                "DELETE FROM agent_oidc_flow WHERE expires_at<? LIMIT 1000",
                at,
                at);
    }

    private void cleanup(LoginCleanupMetrics.Table table, String sql, long cutoff, long at) {
        try {
            int deleted = db.update(sql, cutoff);
            if (cleanupMetrics != null) cleanupMetrics.success(table, deleted, at);
        } catch (org.springframework.dao.DataAccessException ex) {
            if (cleanupMetrics != null) cleanupMetrics.failure(table);
            LOG.warn(
                    "Login cleanup failed: table={} type={}", table, ex.getClass().getSimpleName());
        }
    }

    private void throttle(String tenant, String name, String address) {
        boolean accepted =
                store.transaction(
                        () -> {
                            long at = store.now();
                            if (!bucket(
                                    hash("address:" + address),
                                    at,
                                    60000,
                                    settings.attemptsPerAddress())) return false;
                            return bucket(
                                    hash("account:" + tenant + "\0" + name),
                                    at,
                                    600000,
                                    settings.attemptsPerAccount());
                        });
        if (!accepted) throw new Rejected(429, "login_rate_limited");
    }

    void invitationAdmission(String tokenHash, String address) {
        throttle("invitation", tokenHash, address);
    }

    private boolean bucket(String key, long at, long window, int max) {
        db.update(
                "INSERT INTO agent_login_throttle(bucket_hash,window_start,attempts) VALUES(?,?,0)"
                        + " ON DUPLICATE KEY UPDATE bucket_hash=bucket_hash",
                key,
                at);
        var row =
                db.queryForMap(
                        "SELECT window_start,attempts FROM agent_login_throttle WHERE bucket_hash=?"
                                + " FOR UPDATE",
                        key);
        int attempts =
                at - ((Number) row.get("window_start")).longValue() >= window
                        ? 0
                        : ((Number) row.get("attempts")).intValue();
        long start = attempts == 0 ? at : ((Number) row.get("window_start")).longValue();
        if (attempts >= max) return false;
        db.update(
                "UPDATE agent_login_throttle SET attempts=?,window_start=? WHERE bucket_hash=?",
                attempts + 1,
                start,
                key);
        return true;
    }

    long oidcLoginEpoch(String tenant) {
        return LoginEpoch.current(db, tenant);
    }

    void oidcStartThrottle(String tenant, String address) {
        requireLoginTenant(tenant);
        TenantGovernance.validateId(tenant);
        boolean accepted =
                store.transaction(
                        () -> {
                            long at = store.now();
                            if (!bucket(
                                    hash("oidc-address:" + address),
                                    at,
                                    60000,
                                    settings.attemptsPerAddress())) return false;
                            return bucket(
                                    hash("oidc-tenant:" + tenant),
                                    at,
                                    60000,
                                    settings.attemptsPerAddress());
                        });
        if (!accepted) throw new Rejected(429, "login_rate_limited");
    }

    private void sessionCsrf(LoginSession session, String csrf) {
        if (csrf == null
                || !MessageDigest.isEqual(
                        session.csrf().getBytes(StandardCharsets.UTF_8),
                        csrf.getBytes(StandardCharsets.UTF_8)))
            throw new Rejected(403, "invalid_login_csrf");
    }

    private static void requireLoginTenant(String tenant) {
        if (TenantNamespaces.reserved(tenant)) throw new Rejected(401, "invalid_login");
    }

    private void checkExpected(Stored account, String expected) {
        if (expected != null && !expected.isEmpty() && !key(account).equals(expected))
            throw new Rejected(409, "login_account_changed");
    }

    private String key(Stored account) {
        return SessionSecurity.accountKey(
                new SessionSecurity.Identity(
                        account.tenant(), account.user(), Set.of(), Map.of(), 0));
    }

    private void available() {
        if (!enabled()) throw new Rejected(404, "user_login_disabled");
    }

    private void requireManagement() {
        if (!governance.enabled()) throw new Rejected(409, "user_authentication_disabled");
    }

    static String loginName(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.@-]{3,128}"))
            throw new IllegalArgumentException("invalid login name");
        return value.toLowerCase(Locale.ROOT);
    }

    static void label(String value) {
        if (value == null
                || value.isBlank()
                || value.length() > 128
                || value.codePoints().anyMatch(Character::isISOControl))
            throw new IllegalArgumentException("invalid account name");
    }

    static String random() {
        byte[] bytes = new byte[32];
        RANDOM.nextBytes(bytes);
        return Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
    }

    static String hash(String value) {
        try {
            return HexFormat.of()
                    .formatHex(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException(ex);
        }
    }
}
