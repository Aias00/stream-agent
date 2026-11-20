package org.streamagent.domain.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.time.*;
import java.util.*;
import java.util.function.Supplier;

/** Cross-session quotas serialized by a tenant row; lock order is tenant -> session. */
@Component
public class TenantGovernance {
    public static class Limited extends RuntimeException {
        public Limited() {
            super("tenant quota exceeded");
        }
    }

    public record Policy(int maxActiveRuns, long dailyTokens, long monthlyTokens) {
        public Policy {
            if (maxActiveRuns < 1
                    || maxActiveRuns > 10000
                    || dailyTokens < 1
                    || monthlyTokens < dailyTokens)
                throw new IllegalArgumentException("invalid tenant quota");
        }
    }

    public record Resources(int maxConnections, int maxRunningRuns) {
        public Resources {
            if (maxConnections < 1
                    || maxConnections > 100000
                    || maxRunningRuns < 1
                    || maxRunningRuns > 10000)
                throw new IllegalArgumentException("invalid tenant resources");
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TokenBudgetPolicy tokenBudgetPolicy;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private PlatformAuthorities platformAuthorities;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final String renewalLock;
    private final boolean enabled;
    private final Policy defaults;
    private final TenantResourceSettings resourceDefaults;
    private final org.streamagent.domain.admin.AdminAudit adminAudit;

    @org.springframework.beans.factory.annotation.Autowired
    @org.springframework.context.annotation.Lazy
    private DurableStore store;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.access.ApplicationTenants>
            applicationTenants;

    public TenantGovernance(
            JdbcTemplate db,
            TransactionTemplate tx,
            boolean enabled,
            int active,
            long daily,
            long monthly) {
        this(db, tx, enabled, active, daily, monthly, new TenantResourceSettings());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TenantGovernance(
            JdbcTemplate db,
            TransactionTemplate tx,
            @Value("${agent.auth.enabled:false}") boolean enabled,
            @Value("${agent.tenant.max-active-runs:16}") int active,
            @Value("${agent.tenant.daily-tokens:1000000}") long daily,
            @Value("${agent.tenant.monthly-tokens:20000000}") long monthly,
            TenantResourceSettings resources) {
        this.db = db;
        this.tx = tx;
        this.enabled = enabled;
        this.resourceDefaults = resources;
        defaults = new Policy(active, daily, monthly);
        adminAudit =
                new org.streamagent.domain.admin.AdminAudit(
                        db, new com.fasterxml.jackson.databind.ObjectMapper());
        // MySQL renewals may share the tenant gate; admission/policy changes still
        // take its exclusive lock. H2 has no shared row lock syntax.
        renewalLock =
                db.execute(
                        (org.springframework.jdbc.core.ConnectionCallback<String>)
                                connection ->
                                        "MySQL"
                                                        .equals(
                                                                connection
                                                                        .getMetaData()
                                                                        .getDatabaseProductName())
                                                ? " FOR SHARE SKIP LOCKED"
                                                : " FOR UPDATE");
    }

    private void ensure(String tenant) {
        db.update(
                "INSERT INTO"
                    + " agent_tenant_policy(tenant_id,max_active_runs,daily_tokens,monthly_tokens,updated_at,max_connections,max_running_runs)"
                    + " VALUES(?,?,?,?,?,?,?) ON DUPLICATE KEY UPDATE tenant_id=tenant_id",
                tenant,
                defaults.maxActiveRuns(),
                defaults.dailyTokens(),
                defaults.monthlyTokens(),
                System.currentTimeMillis(),
                resourceDefaults.maxConnections(),
                resourceDefaults.maxRunningRuns());
    }

    public boolean enabled() {
        return enabled;
    }

    public long connectionLeaseMs() {
        return resourceDefaults.connectionLeaseMs();
    }

    /**
     * Complete exclusive gate, also used by multi-tenant login revocation. Never skip tenants here.
     */
    public <T> T connectionRenewals(Collection<String> tenants, Supplier<T> action) {
        var sorted = new TreeSet<>(tenants);
        if (sorted.isEmpty() || sorted.size() > 512)
            throw new IllegalArgumentException("invalid renewal tenants");
        sorted.forEach(TenantGovernance::validateId);
        return tx.execute(
                status -> {
                    var locked =
                            db.queryForList(
                                    "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id IN ("
                                            + String.join(
                                                    ",", Collections.nCopies(sorted.size(), "?"))
                                            + ") ORDER BY tenant_id FOR UPDATE",
                                    String.class,
                                    sorted.toArray());
                    if (locked.size() != sorted.size())
                        throw new IllegalStateException("connection tenant not found");
                    return action.get();
                });
    }

    /**
     * Keep admission exclusive while renewing only tenants whose gates are immediately available.
     */
    public <T> T withRenewableTenants(
            Collection<String> tenants, java.util.function.Function<Set<String>, T> action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("renewal checkpoint requires a fresh transaction");
        var sorted = new TreeSet<>(tenants);
        if (sorted.isEmpty() || sorted.size() > 512)
            throw new IllegalArgumentException("invalid renewal tenants");
        sorted.forEach(TenantGovernance::validateId);
        var placeholders = String.join(",", Collections.nCopies(sorted.size(), "?"));
        // Validate outside the renewal transaction: a plain read inside MySQL's
        // REPEATABLE READ transaction would freeze the later authorization snapshot.
        if (db.queryForList(
                                "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id IN ("
                                        + placeholders
                                        + ")",
                                String.class,
                                sorted.toArray())
                        .size()
                != sorted.size()) throw new IllegalStateException("connection tenant not found");
        return tx.execute(
                status -> {
                    var locked =
                            db.queryForList(
                                    "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id IN ("
                                            + placeholders
                                            + ") ORDER BY tenant_id"
                                            + renewalLock,
                                    String.class,
                                    sorted.toArray());
                    return action.apply(Set.copyOf(locked));
                });
    }

    public Resources resourceDefaults() {
        return new Resources(resourceDefaults.maxConnections(), resourceDefaults.maxRunningRuns());
    }

    public Resources resources(String tenant) {
        validateId(tenant);
        var rows =
                db.query(
                        "SELECT max_connections,max_running_runs FROM agent_tenant_policy WHERE"
                                + " tenant_id=?",
                        (r, i) -> new Resources(r.getInt(1), r.getInt(2)),
                        tenant);
        return rows.isEmpty() ? resourceDefaults() : rows.getFirst();
    }

    public Resources updateResources(String tenant, Resources policy, String actor) {
        return tenant(
                tenant,
                () -> {
                    db.update(
                            "UPDATE agent_tenant_policy SET"
                                    + " max_connections=?,max_running_runs=?,updated_at=? WHERE"
                                    + " tenant_id=?",
                            policy.maxConnections(),
                            policy.maxRunningRuns(),
                            System.currentTimeMillis(),
                            tenant);
                    adminAudit.record(
                            actor,
                            tenant,
                            "",
                            "resources_updated",
                            Map.of(
                                    "maxConnections",
                                    policy.maxConnections(),
                                    "maxRunningRuns",
                                    policy.maxRunningRuns()));
                    return policy;
                });
    }

    /** Caller holds the tenant lock; reconnection replaces the same Session's lease. */
    public void checkConnectionAdmission(String session, long at) {
        if (!enabled) return;
        String tenant =
                db.queryForObject(
                        "SELECT tenant_id FROM agent_session WHERE session_id=?",
                        String.class,
                        session);
        long count =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_session WHERE tenant_id=? AND session_id<>? AND"
                                + " connection_lease_until>?",
                        Long.class,
                        tenant,
                        session,
                        at);
        if (count >= resources(tenant).maxConnections()) throw new Limited();
    }

    public boolean canExecute(String session, long at) {
        if (!enabled) return true;
        String tenant =
                db.queryForObject(
                        "SELECT tenant_id FROM agent_session WHERE session_id=?",
                        String.class,
                        session);
        long count =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                                + " s.session_id=r.session_id WHERE s.tenant_id=? AND"
                                + " r.status='RUNNING' AND r.lease_until>?",
                        Long.class,
                        tenant,
                        at);
        return count < resources(tenant).maxRunningRuns() && canExecuteBusiness(session, at);
    }

    /**
     * Candidate screening is advisory; claim repeats this check under the application tenant lock.
     */
    public boolean canExecuteBusiness(String session, long at) {
        var service = applicationTenants == null ? null : applicationTenants.getIfAvailable();
        return service == null || service.canExecute(session, at);
    }

    public Set<String> executableBusinessSessions(Collection<String> sessions, long at) {
        var service = applicationTenants == null ? null : applicationTenants.getIfAvailable();
        return service == null ? Set.copyOf(sessions) : service.executableSessions(sessions, at);
    }

    public void dispatched(String session, long at) {
        if (enabled)
            db.update(
                    "UPDATE agent_tenant_policy SET last_dispatch_at=? WHERE tenant_id=(SELECT"
                            + " tenant_id FROM agent_session WHERE session_id=?)",
                    at,
                    session);
    }

    public List<String> candidates(long at) {
        return candidatesForProtocols(at, null);
    }

    /** Filter before tenant ranking so unsupported API work cannot hide executable work. */
    public List<String> candidates(long at, boolean agentTasksEnabled) {
        return candidatesForProtocols(at, agentTasksEnabled ? 2 : 1);
    }

    private List<String> candidatesForProtocols(long at, Integer agentTaskProtocol) {
        String protocolFilter =
                agentTaskProtocol == null
                        ? ""
                        : " AND (s.execution_kind<>'API' OR EXISTS (SELECT 1 FROM agent_api_task t"
                                + " WHERE t.session_id=s.session_id AND t.protocol_version IN"
                                + " (?,?)))";
        var parameters = new ArrayList<Object>();
        parameters.add(at);
        if (agentTaskProtocol != null) {
            parameters.add(1);
            parameters.add(agentTaskProtocol);
        }
        parameters.add(at);
        return db.queryForList(
                """
                WITH queued AS (
                    SELECT r.run_id,r.created_at,s.tenant_id,
                        ROW_NUMBER() OVER (PARTITION BY s.tenant_id ORDER BY r.created_at,r.run_id) AS tenant_rank
                    FROM agent_run r JOIN agent_session s ON s.session_id=r.session_id WHERE r.status='CREATED' AND r.model_not_before<=?
                """
                        + protocolFilter
                        + """
                        ), executing AS (
                            SELECT s.tenant_id,COUNT(*) AS running FROM agent_run r JOIN agent_session s ON s.session_id=r.session_id
                            WHERE r.status='RUNNING' AND r.lease_until>? GROUP BY s.tenant_id
                        )
                        SELECT q.run_id FROM queued q JOIN agent_tenant_policy p ON p.tenant_id=q.tenant_id
                        LEFT JOIN executing e ON e.tenant_id=q.tenant_id
                        WHERE q.tenant_rank=1 AND COALESCE(e.running,0)<p.max_running_runs
                        ORDER BY p.last_dispatch_at,q.created_at,q.run_id LIMIT 32
                        """,
                String.class,
                parameters.toArray());
    }

    public <T> T session(String session, Supplier<T> work) {
        if (!enabled) return work.get();
        var owners =
                db.queryForList("SELECT tenant_id FROM agent_session WHERE session_id=?", session);
        if (owners.isEmpty()) throw SessionSecurity.denied();
        return tenant((String) owners.getFirst().get("tenant_id"), work);
    }

    /** Maintenance skips busy tenant gates and keeps the ordinary tenant -> session lock order. */
    public <T> T trySession(String session, Supplier<T> work, T busy) {
        if (!enabled) return work.get();
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("maintenance checkpoint requires a fresh transaction");
        var owners =
                db.queryForList(
                        "SELECT tenant_id FROM agent_session WHERE session_id=?",
                        String.class,
                        session);
        if (owners.isEmpty()) return busy;
        return tx.execute(
                status -> {
                    var locked =
                            db.queryForList(
                                    "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id=?"
                                            + " FOR UPDATE SKIP LOCKED",
                                    String.class,
                                    owners.getFirst());
                    return locked.isEmpty() ? busy : work.get();
                });
    }

    public <T> T tenant(String tenant, Supplier<T> work) {
        if (!enabled) return work.get();
        validateId(tenant);
        ensure(tenant);
        return tx.execute(
                status -> {
                    db.queryForList(
                            "SELECT tenant_id FROM agent_tenant_policy WHERE tenant_id=? FOR"
                                    + " UPDATE",
                            tenant);
                    return work.get();
                });
    }

    public void checkAdmission(String session) {
        if (!enabled) return;
        String tenant =
                db.queryForObject(
                        "SELECT tenant_id FROM agent_session WHERE session_id=?",
                        String.class,
                        session);
        int limit =
                db.queryForObject(
                        "SELECT max_active_runs FROM agent_tenant_policy WHERE tenant_id=?",
                        Integer.class,
                        tenant);
        int count =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                            + " s.session_id=r.session_id WHERE s.tenant_id=? AND r.session_id<>?"
                            + " AND r.status IN ('CREATED','RUNNING')",
                        Integer.class,
                        tenant,
                        session);
        if (count >= limit) throw new Limited();
    }

    public void reserve(String session, long tokens, long now) {
        if (!enabled) return;
        if (tokens < 1) throw new IllegalArgumentException("invalid token reservation");
        String tenant =
                db.queryForObject(
                        "SELECT tenant_id FROM agent_session WHERE session_id=?",
                        String.class,
                        session);
        var policy = policy(tenant);
        var date = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate();
        boolean enforce =
                tokenBudgetPolicy == null || !tokenBudgetPolicy.observeOnlySession(session);
        reservePeriod(tenant, "d:" + date, policy.dailyTokens(), tokens, enforce);
        reservePeriod(
                tenant,
                "m:" + date.toString().substring(0, 7),
                policy.monthlyTokens(),
                tokens,
                enforce);
        var service = applicationTenants == null ? null : applicationTenants.getIfAvailable();
        if (service != null) service.reserve(session, tokens, now);
    }

    private void reservePeriod(
            String tenant, String period, long limit, long tokens, boolean enforce) {
        var rows =
                db.queryForList(
                        "SELECT reserved_tokens FROM agent_tenant_usage WHERE tenant_id=? AND"
                                + " period_key=?",
                        tenant,
                        period);
        long used =
                rows.isEmpty() ? 0 : ((Number) rows.getFirst().get("reserved_tokens")).longValue();
        if (enforce && tokens > limit - used) throw new Limited();
        if (rows.isEmpty())
            db.update(
                    "INSERT INTO agent_tenant_usage(tenant_id,period_key,reserved_tokens)"
                            + " VALUES(?,?,?)",
                    tenant,
                    period,
                    tokens);
        else
            db.update(
                    "UPDATE agent_tenant_usage SET reserved_tokens=reserved_tokens+? WHERE"
                            + " tenant_id=? AND period_key=?",
                    tokens,
                    tenant,
                    period);
    }

    public Policy policy(String tenant) {
        return db.queryForObject(
                "SELECT max_active_runs,daily_tokens,monthly_tokens FROM agent_tenant_policy WHERE"
                        + " tenant_id=?",
                (r, i) -> new Policy(r.getInt(1), r.getLong(2), r.getLong(3)),
                tenant);
    }

    public Policy defaults() {
        return defaults;
    }

    public Map<String, Object> usage(String session) {
        return session(session, () -> usageUnderTenantLock(session));
    }

    /**
     * Reads usage after the caller has acquired the tenant lock; used to compose tenant -> session
     * authorization transactions.
     */
    public Map<String, Object> usageUnderTenantLock(String session) {
        String tenant =
                db.queryForObject(
                        "SELECT tenant_id FROM agent_session WHERE session_id=?",
                        String.class,
                        session);
        long at = org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
        return Map.of(
                "tenant_id",
                tenant,
                "policy",
                policy(tenant),
                "resources",
                resources(tenant),
                "connections",
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_session WHERE tenant_id=? AND"
                                + " connection_lease_until>?",
                        Long.class,
                        tenant,
                        at),
                "usage",
                db.queryForList(
                        "SELECT period_key,reserved_tokens FROM agent_tenant_usage WHERE"
                                + " tenant_id=? ORDER BY period_key DESC LIMIT 64",
                        tenant));
    }

    public void update(String tenant, Policy policy) {
        update(tenant, policy, "legacy-ops");
    }

    public void update(String tenant, Policy policy, String actor) {
        tenant(
                tenant,
                () -> {
                    db.update(
                            "UPDATE agent_tenant_policy SET"
                                + " max_active_runs=?,daily_tokens=?,monthly_tokens=?,updated_at=?"
                                + " WHERE tenant_id=?",
                            policy.maxActiveRuns(),
                            policy.dailyTokens(),
                            policy.monthlyTokens(),
                            System.currentTimeMillis(),
                            tenant);
                    adminAudit.record(
                            actor,
                            tenant,
                            "",
                            "quota_updated",
                            Map.of(
                                    "maxActiveRuns",
                                    policy.maxActiveRuns(),
                                    "dailyTokens",
                                    policy.dailyTokens(),
                                    "monthlyTokens",
                                    policy.monthlyTokens()));
                    return null;
                });
    }

    public void block(String tenant, String user, boolean blocked) {
        block(tenant, user, blocked, "legacy-ops");
    }

    public void block(String tenant, String user, boolean blocked, String actor) {
        validateId(tenant);
        if (!user.isEmpty()) validateId(user);
        tenant(
                tenant,
                () -> {
                    if (blocked && platformAuthorities != null)
                        platformAuthorities.protect(tenant, user);
                    db.update(
                            "DELETE FROM agent_identity_block WHERE tenant_id=? AND user_id=?",
                            tenant,
                            user);
                    if (blocked)
                        db.update(
                                "INSERT INTO agent_identity_block(tenant_id,user_id,created_at)"
                                        + " VALUES(?,?,?)",
                                tenant,
                                user,
                                System.currentTimeMillis());
                    if (blocked) {
                        var sessions =
                                db.queryForList(
                                        "SELECT session_id FROM agent_session WHERE tenant_id=? AND"
                                                + " (?='' OR user_id=?) ORDER BY session_id",
                                        tenant,
                                        user,
                                        user);
                        for (var row : sessions) {
                            String session = (String) row.get("session_id");
                            db.queryForList(
                                    "SELECT session_id FROM agent_session WHERE session_id=? FOR"
                                            + " UPDATE",
                                    session);
                            store.cancelForAuthorization(session, "identity_revoked");
                            db.update(
                                    "UPDATE agent_session SET"
                                        + " token_hash='',identity_expires_at=-1,connection_epoch=connection_epoch+1,connection_lease_until=0"
                                        + " WHERE session_id=?",
                                    session);
                        }
                    }
                    adminAudit.record(
                            actor,
                            tenant,
                            user,
                            blocked ? "identity_blocked" : "identity_unblocked",
                            Map.of("blocked", blocked));
                    return null;
                });
    }

    public static void validateId(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.:@-]{1,128}"))
            throw new IllegalArgumentException("invalid identity id");
    }
}
