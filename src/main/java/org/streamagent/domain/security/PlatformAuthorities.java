package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;

/**
 * Platform authority is explicit, global and never inferred from a tenant role or a token claim.
 */
@Component
public final class PlatformAuthorities {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final AdminAudit audit;

    public PlatformAuthorities(JdbcTemplate db, TransactionTemplate tx, AdminAudit audit) {
        this.db = db;
        this.tx = tx;
        this.audit = audit;
    }

    public boolean administrator(String tenant, String user) {
        var rows =
                db.queryForList(
                        "SELECT p.tenant_id AS binding_tenant,p.user_id AS binding_user,a.tenant_id"
                            + " AS account_tenant,a.user_id AS account_user,m.tenant_id AS"
                            + " member_tenant,m.user_id AS member_user,o.tenant_id AS"
                            + " organization_tenant FROM agent_platform_administrator p JOIN"
                            + " agent_user_account a ON a.tenant_id=p.tenant_id AND"
                            + " a.user_id=p.user_id JOIN agent_org_member m ON"
                            + " m.tenant_id=p.tenant_id AND m.user_id=p.user_id JOIN"
                            + " agent_organization o ON o.tenant_id=p.tenant_id WHERE a.tenant_id=?"
                            + " AND a.user_id=? AND p.enabled=TRUE AND a.enabled=1 AND m.enabled=1"
                            + " AND o.enabled=1 AND NOT EXISTS (SELECT 1 FROM agent_identity_block"
                            + " b WHERE b.tenant_id=a.tenant_id AND (b.user_id='' OR"
                            + " b.user_id=a.user_id))",
                        tenant,
                        user);
        return rows.stream()
                .anyMatch(
                        row ->
                                List.of(
                                                        "binding_tenant",
                                                        "account_tenant",
                                                        "member_tenant",
                                                        "organization_tenant")
                                                .stream()
                                                .allMatch(k -> tenant.equals(row.get(k)))
                                        && List.of("binding_user", "account_user", "member_user")
                                                .stream()
                                                .allMatch(k -> user.equals(row.get(k))));
    }

    public void requireMember(String tenant, String user, long accountRevision) {
        if (TenantNamespaces.reserved(tenant)
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_user_account a JOIN agent_org_member m"
                                    + " ON m.tenant_id=a.tenant_id AND m.user_id=a.user_id JOIN"
                                    + " agent_organization o ON o.tenant_id=a.tenant_id WHERE"
                                    + " a.tenant_id=? AND a.user_id=? AND a.revision=? AND"
                                    + " a.enabled=1 AND m.enabled=1 AND o.enabled=1 AND NOT EXISTS"
                                    + " (SELECT 1 FROM agent_identity_block b WHERE"
                                    + " b.tenant_id=a.tenant_id AND (b.user_id='' OR"
                                    + " b.user_id=a.user_id))",
                                Integer.class,
                                tenant,
                                user,
                                accountRevision)
                        != 1) throw new UserLogins.Rejected(409, "authority_account_changed");
    }

    public Map<String, Object> directory() {
        var rows =
                db
                        .queryForList(
                                "SELECT"
                                    + " tenant_id,user_id,enabled,revision,authority_source,updated_at"
                                    + " FROM agent_platform_administrator ORDER BY"
                                    + " tenant_id,user_id")
                        .stream()
                        .map(
                                row -> {
                                    Map<String, Object> item = new LinkedHashMap<>();
                                    row.forEach((k, v) -> item.put(k.toLowerCase(Locale.ROOT), v));
                                    return item;
                                })
                        .toList();
        return Map.of("revision", revision(), "items", rows);
    }

    public long revision() {
        return db.queryForObject(
                "SELECT revision FROM agent_platform_authority_gate WHERE id=1", Long.class);
    }

    public void lock() {
        db.queryForObject(
                "SELECT revision FROM agent_platform_authority_gate WHERE id=1 FOR UPDATE",
                Long.class);
    }

    /**
     * Call inside the tenant mutation transaction. Revoke authority explicitly before disabling it.
     */
    public void protect(String tenant, String user) {
        lock();
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_platform_administrator WHERE tenant_id=? AND"
                                + " (?='' OR user_id=?) AND enabled=TRUE",
                        Integer.class,
                        tenant,
                        user,
                        user)
                > 0)
            throw new UserLogins.Rejected(409, "revoke_platform_authority_before_disabling");
    }

    public record Change(
            String operationId,
            long expectedRevision,
            String tenant,
            String user,
            long accountRevision,
            boolean enabled,
            String authoritySource) {}

    public Map<String, Object> plan(Change c) {
        validate(c);
        requireMember(c.tenant(), c.user(), c.accountRevision());
        if (c.enabled()
                && db.queryForObject(
                                "SELECT COUNT(*) FROM agent_user_account a WHERE a.tenant_id=? AND"
                                        + " a.user_id=? AND (a.password_hash IS NOT NULL OR"
                                        + " EXISTS(SELECT 1 FROM agent_oidc_binding o WHERE"
                                        + " o.tenant_id=a.tenant_id AND o.user_id=a.user_id))",
                                Integer.class,
                                c.tenant(),
                                c.user())
                        != 1) throw new UserLogins.Rejected(409, "administrator_login_not_ready");
        var bindings =
                db.queryForList(
                        "SELECT tenant_id,user_id FROM agent_platform_administrator WHERE"
                                + " tenant_id=? AND user_id=?",
                        c.tenant(),
                        c.user());
        if (bindings.stream()
                .anyMatch(
                        row ->
                                !c.tenant().equals(row.get("tenant_id"))
                                        || !c.user().equals(row.get("user_id"))))
            throw new UserLogins.Rejected(409, "authority_identity_conflict");
        if (revision() != c.expectedRevision())
            throw new UserLogins.Rejected(409, "authority_revision_conflict");
        return Map.of(
                "operationId",
                c.operationId(),
                "expectedRevision",
                c.expectedRevision(),
                "tenant",
                c.tenant(),
                "user",
                c.user(),
                "accountRevision",
                c.accountRevision(),
                "enabled",
                c.enabled(),
                "authoritySource",
                c.authoritySource(),
                "writes",
                false);
    }

    /** Bootstrap is available only to the explicit origin migration CLI, never an HTTP endpoint. */
    public long apply(Change c, String actor, boolean bootstrap) {
        validate(c);
        return tx.execute(
                s -> {
                    lock();
                    String hash = UserLogins.hash(c.toString());
                    var prior =
                            db.queryForList(
                                    "SELECT request_hash,result_revision FROM"
                                        + " agent_browser_authority_operation WHERE operation_id=?",
                                    c.operationId());
                    if (!prior.isEmpty()) {
                        if (!hash.equals(prior.getFirst().get("request_hash")))
                            throw new UserLogins.Rejected(409, "authority_operation_conflict");
                        return ((Number) prior.getFirst().get("result_revision")).longValue();
                    }
                    if (!bootstrap && !actorAdministrator(actor))
                        throw new UserLogins.Rejected(403, "platform_administrator_required");
                    plan(c);
                    if (bootstrap
                            && (!c.enabled()
                                    || db.queryForObject(
                                                    "SELECT COUNT(*) FROM"
                                                            + " agent_platform_administrator WHERE"
                                                            + " enabled=TRUE",
                                                    Integer.class)
                                            != 0))
                        throw new UserLogins.Rejected(409, "bootstrap_only_when_no_administrator");
                    boolean old = administrator(c.tenant(), c.user());
                    if (old && !c.enabled() && activeCount() <= 1)
                        throw new UserLogins.Rejected(409, "last_platform_administrator");
                    long next = c.expectedRevision() + 1, at = DatabaseClock.now(db);
                    if (db.update(
                                    "UPDATE agent_platform_administrator SET"
                                        + " enabled=?,revision=?,authority_source=?,updated_at=?"
                                        + " WHERE tenant_id=? AND user_id=?",
                                    c.enabled(),
                                    next,
                                    c.authoritySource(),
                                    at,
                                    c.tenant(),
                                    c.user())
                            == 0)
                        db.update(
                                "INSERT INTO agent_platform_administrator VALUES(?,?,?,?,?,?)",
                                c.tenant(),
                                c.user(),
                                c.enabled(),
                                next,
                                c.authoritySource(),
                                at);
                    db.update(
                            "UPDATE agent_platform_authority_gate SET revision=? WHERE id=1", next);
                    db.update(
                            "INSERT INTO agent_browser_authority_operation"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                            c.operationId(),
                            hash,
                            next,
                            actor,
                            c.authoritySource(),
                            at,
                            bootstrap ? "BOOTSTRAP" : "CHANGE",
                            c.tenant(),
                            c.user(),
                            old);
                    audit.record(
                            actor,
                            c.tenant(),
                            c.user(),
                            bootstrap ? "platform_admin_bootstrap" : "platform_admin_changed",
                            Map.of(
                                    "enabled",
                                    c.enabled(),
                                    "previous",
                                    old,
                                    "revision",
                                    next,
                                    "authority_source",
                                    c.authoritySource(),
                                    "operation_id",
                                    c.operationId()));
                    return next;
                });
    }

    private int activeCount() {
        return (int)
                db
                        .queryForList(
                                "SELECT tenant_id,user_id FROM agent_platform_administrator WHERE"
                                        + " enabled=TRUE")
                        .stream()
                        .filter(
                                row ->
                                        administrator(
                                                (String) row.get("tenant_id"),
                                                (String) row.get("user_id")))
                        .count();
    }

    /**
     * Exact bootstrap rollback only, following restoration of the reviewed legacy configuration.
     * Never exposed over HTTP. Subsequent authority changes fence this rollback.
     */
    public long rollbackBootstrap(String operation, long expected, String source, String actor) {
        if (source == null || source.isBlank() || source.length() > 512)
            throw new IllegalArgumentException("rollback authority required");
        return tx.execute(
                s -> {
                    lock();
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_browser_authority_operation WHERE"
                                            + " operation_id=?",
                                    operation);
                    if (rows.isEmpty() || !"BOOTSTRAP".equals(rows.getFirst().get("kind")))
                        throw new UserLogins.Rejected(409, "bootstrap_operation_required");
                    var row = rows.getFirst();
                    long applied = ((Number) row.get("result_revision")).longValue();
                    String tenant = (String) row.get("tenant_id"),
                            user = (String) row.get("user_id");
                    var current =
                            db.queryForList(
                                    "SELECT revision,enabled FROM agent_platform_administrator"
                                            + " WHERE tenant_id=? AND user_id=?",
                                    tenant,
                                    user);
                    if (current.isEmpty())
                        throw new UserLogins.Rejected(409, "bootstrap_rollback_conflict");
                    long currentRevision =
                            ((Number) current.getFirst().get("revision")).longValue();
                    if (revision() == applied + 1
                            && (expected == applied || expected == applied + 1)
                            && currentRevision == applied + 1
                            && !Boolean.TRUE.equals(current.getFirst().get("enabled")))
                        return applied + 1;
                    if (revision() != expected
                            || expected != applied
                            || currentRevision != applied
                            || !Boolean.TRUE.equals(current.getFirst().get("enabled")))
                        throw new UserLogins.Rejected(409, "bootstrap_rollback_conflict");
                    long next = expected + 1;
                    db.update(
                            "UPDATE agent_platform_administrator SET"
                                + " enabled=FALSE,revision=?,authority_source=?,updated_at=? WHERE"
                                + " tenant_id=? AND user_id=?",
                            next,
                            source,
                            DatabaseClock.now(db),
                            tenant,
                            user);
                    db.update(
                            "UPDATE agent_platform_authority_gate SET revision=? WHERE id=1", next);
                    audit.record(
                            actor,
                            tenant,
                            user,
                            "platform_bootstrap_rolled_back",
                            Map.of(
                                    "operation_id",
                                    operation,
                                    "revision",
                                    next,
                                    "authority_source",
                                    source));
                    return next;
                });
    }

    public static String actor(String tenant, String user) {
        return "account:" + UserLogins.hash(tenant + "\0" + user);
    }

    private boolean actorAdministrator(String actor) {
        if (actor == null) return false;
        return db
                .queryForList(
                        "SELECT tenant_id,user_id FROM agent_platform_administrator WHERE"
                                + " enabled=TRUE")
                .stream()
                .anyMatch(
                        p -> {
                            String t = (String) p.get("tenant_id"), u = (String) p.get("user_id");
                            return actor(t, u).equals(actor) && administrator(t, u);
                        });
    }

    private void validate(Change c) {
        if (c == null
                || c.operationId() == null
                || !c.operationId().matches("[A-Za-z0-9_-]{1,64}")
                || c.expectedRevision() < 0
                || c.accountRevision() < 1
                || c.authoritySource() == null
                || c.authoritySource().isBlank()
                || c.authoritySource().length() > 512)
            throw new IllegalArgumentException(
                    "reviewed authority source and exact revisions required");
        TenantNamespaces.requireUserTenant(c.tenant());
        TenantGovernance.validateId(c.user());
        if (!c.user().startsWith("account:"))
            throw new IllegalArgumentException("application account required");
    }
}
