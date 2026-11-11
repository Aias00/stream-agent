package org.streamagent.domain.access;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.time.Instant;
import java.time.ZoneOffset;
import java.util.*;

/**
 * Nested quotas beneath an application's existing tenant. Admission, claim and reservations run
 * under that app's tenant gate; HTTP rate accounting instead uses the existing client lock and must
 * never acquire the tenant gate after it. Scope labels are trusted backend assertions, not
 * independent user credentials.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApplicationTenants {
    public record Limits(
            int maxPending,
            int maxRunning,
            int requestsPerMinute,
            long dailyTokens,
            long monthlyTokens) {
        public Limits {
            if (maxPending < 1
                    || maxPending > 10000
                    || maxRunning < 1
                    || maxRunning > maxPending
                    || requestsPerMinute < 1
                    || requestsPerMinute > 10000
                    || dailyTokens < 1
                    || dailyTokens > 1000000000L
                    || monthlyTokens < dailyTokens
                    || monthlyTokens > 31000000000L)
                throw new IllegalArgumentException("invalid application scope limits");
        }
    }

    public record Policy(
            String clientId,
            boolean enabled,
            boolean required,
            long revision,
            Limits tenant,
            Limits subject,
            int maxTenants,
            int maxSubjectsPerTenant) {
        public Policy {
            if (clientId == null
                    || !clientId.matches("[A-Za-z0-9_-]{1,64}")
                    || revision < 0
                    || revision > 9007199254740991L
                    || tenant == null
                    || subject == null
                    || maxTenants < 1
                    || maxTenants > 10000
                    || maxSubjectsPerTenant < 1
                    || maxSubjectsPerTenant > 10000)
                throw new IllegalArgumentException("invalid application tenant policy");
        }
    }

    private static final ObjectMapper JSON = new ObjectMapper();

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgetPolicy;

    private final JdbcTemplate db;
    private final TenantGovernance governance;
    private final AdminAudit audit;

    public ApplicationTenants(JdbcTemplate db, TenantGovernance governance, AdminAudit audit) {
        this.db = db;
        this.governance = governance;
        this.audit = audit;
    }

    public static Policy defaults(String clientId) {
        return new Policy(
                clientId,
                false,
                false,
                0,
                new Limits(8, 2, 60, 250000, 7750000),
                new Limits(4, 1, 30, 100000, 3100000),
                1024,
                1024);
    }

    private String canonicalClient(String clientId) {
        var rows =
                db.queryForList(
                        "SELECT client_id FROM agent_api_client WHERE client_id=?",
                        String.class,
                        clientId);
        if (rows.isEmpty()) throw new ApiProblem(404, "CLIENT_NOT_FOUND");
        return rows.getFirst();
    }

    public Policy get(String clientId) {
        String canonical = canonicalClient(clientId);
        return policy(canonical, false);
    }

    private Policy policy(String canonical, boolean current) {
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_api_tenant_policy WHERE client_id=?"
                                + (current ? " FOR UPDATE" : ""),
                        String.class,
                        canonical);
        if (rows.isEmpty()) return defaults(canonical);
        try {
            return JSON.readValue(rows.getFirst(), Policy.class);
        } catch (JsonProcessingException invalid) {
            throw new IllegalStateException("invalid stored application tenant policy", invalid);
        }
    }

    public Policy save(String clientId, Policy value, String actor) {
        String canonical = canonicalClient(clientId);
        if (!canonical.equals(value.clientId())) throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
        return governance.tenant(
                ApiAccess.tenant(canonical),
                () -> {
                    db.queryForList(
                            "SELECT client_id FROM agent_api_client WHERE client_id=? FOR UPDATE",
                            String.class,
                            canonical);
                    var old = get(canonical);
                    if (old.revision() != value.revision())
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (old.revision() >= 9007199254740991L)
                        throw new ApiProblem(409, "REVISION_EXHAUSTED");
                    var saved =
                            new Policy(
                                    canonical,
                                    value.enabled(),
                                    value.required(),
                                    old.revision() + 1,
                                    value.tenant(),
                                    value.subject(),
                                    value.maxTenants(),
                                    value.maxSubjectsPerTenant());
                    String body;
                    try {
                        body = JSON.writeValueAsString(saved);
                    } catch (JsonProcessingException impossible) {
                        throw new IllegalArgumentException(
                                "invalid application tenant policy", impossible);
                    }
                    long at = DatabaseClock.now(db);
                    if (old.revision() == 0)
                        db.update(
                                "INSERT INTO"
                                    + " agent_api_tenant_policy(client_id,revision,definition_json,updated_at)"
                                    + " VALUES(?,?,?,?)",
                                canonical,
                                saved.revision(),
                                body,
                                at);
                    else
                        db.update(
                                "UPDATE agent_api_tenant_policy SET"
                                        + " revision=?,definition_json=?,updated_at=? WHERE"
                                        + " client_id=?",
                                saved.revision(),
                                body,
                                at,
                                canonical);
                    audit.record(
                            actor,
                            ApiAccess.tenant(canonical),
                            "",
                            "application_tenant_policy_saved",
                            Map.of(
                                    "revision",
                                    saved.revision(),
                                    "enabled",
                                    saved.enabled(),
                                    "required",
                                    saved.required()));
                    return saved;
                });
    }

    public Policy save(Policy value, String actor) {
        return save(value.clientId(), value, actor);
    }

    /** Validates the pair without normalizing case or accepting whitespace aliases. */
    public static boolean scoped(ApiAccess.Principal caller) {
        String tenant = caller.businessTenant(), subject = caller.businessSubject();
        if (tenant == null || subject == null) throw new ApiProblem(400, "INVALID_BUSINESS_SCOPE");
        if (tenant.isEmpty() && subject.isEmpty()) return false;
        if (!tenant.matches("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}")
                || !subject.matches("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}"))
            throw new ApiProblem(400, "INVALID_BUSINESS_SCOPE");
        return true;
    }

    /**
     * Called in authentication's client-lock transaction; rejected calls roll back both scoped
     * counters.
     */
    public ApiAccess.Principal authenticate(ApiAccess.Principal caller) {
        if (!scoped(caller)) return caller;
        transactionRequired();
        // API-key verification may already have established a MySQL RR snapshot.
        // Current reads after the client gate must observe the preceding request's counters.
        var policy = policy(caller.clientId(), true);
        String tenant = hash(caller.businessTenant()), subject = hash(caller.businessSubject());
        var tenants =
                db.queryForList(
                        "SELECT business_tenant,rate_window,rate_count FROM"
                            + " agent_api_business_tenant WHERE client_id=? AND tenant_hash=? FOR"
                            + " UPDATE",
                        caller.clientId(),
                        tenant);
        var subjects =
                db.queryForList(
                        "SELECT business_subject,rate_window,rate_count FROM"
                            + " agent_api_business_subject WHERE client_id=? AND tenant_hash=? AND"
                            + " subject_hash=? FOR UPDATE",
                        caller.clientId(),
                        tenant,
                        subject);
        if (!policy.enabled() && (tenants.isEmpty() || subjects.isEmpty()))
            throw new ApiProblem(403, "BUSINESS_TENANCY_DISABLED");
        long now = DatabaseClock.now(db), window = now / 60000;
        if (tenants.isEmpty()) {
            int count =
                    db.queryForList(
                                    "SELECT tenant_hash FROM agent_api_business_tenant WHERE"
                                            + " client_id=? FOR UPDATE",
                                    String.class,
                                    caller.clientId())
                            .size();
            if (count >= policy.maxTenants()) throw new ApiProblem(429, "BUSINESS_TENANT_LIMITED");
            db.update(
                    "INSERT INTO"
                        + " agent_api_business_tenant(client_id,tenant_hash,business_tenant,created_at)"
                        + " VALUES(?,?,?,?)",
                    caller.clientId(),
                    tenant,
                    caller.businessTenant(),
                    now);
        } else if (!caller.businessTenant().equals(tenants.getFirst().get("business_tenant")))
            throw new IllegalStateException("business tenant hash collision");
        if (subjects.isEmpty()) {
            int count =
                    db.queryForList(
                                    "SELECT subject_hash FROM agent_api_business_subject WHERE"
                                            + " client_id=? AND tenant_hash=? FOR UPDATE",
                                    String.class,
                                    caller.clientId(),
                                    tenant)
                            .size();
            if (count >= policy.maxSubjectsPerTenant())
                throw new ApiProblem(429, "BUSINESS_SUBJECT_LIMITED");
            db.update(
                    "INSERT INTO"
                        + " agent_api_business_subject(client_id,tenant_hash,subject_hash,business_subject,created_at)"
                        + " VALUES(?,?,?,?,?)",
                    caller.clientId(),
                    tenant,
                    subject,
                    caller.businessSubject(),
                    now);
        } else if (!caller.businessSubject().equals(subjects.getFirst().get("business_subject")))
            throw new IllegalStateException("business subject hash collision");
        long tenantCount = rate(tenants, window), subjectCount = rate(subjects, window);
        if (tenantCount >= policy.tenant().requestsPerMinute())
            throw new ApiProblem(429, "BUSINESS_TENANT_RATE_LIMITED");
        if (subjectCount >= policy.subject().requestsPerMinute())
            throw new ApiProblem(429, "BUSINESS_SUBJECT_RATE_LIMITED");
        db.update(
                "UPDATE agent_api_business_tenant SET rate_window=?,rate_count=? WHERE client_id=?"
                        + " AND tenant_hash=?",
                window,
                tenantCount + 1,
                caller.clientId(),
                tenant);
        db.update(
                "UPDATE agent_api_business_subject SET rate_window=?,rate_count=? WHERE client_id=?"
                        + " AND tenant_hash=? AND subject_hash=?",
                window,
                subjectCount + 1,
                caller.clientId(),
                tenant,
                subject);
        return caller;
    }

    /** Lease maintenance only uses identities already registered when the work was claimed. */
    public void authenticateControlPlane(ApiAccess.Principal caller) {
        if (scoped(caller)) registered(caller);
    }

    private long rate(List<Map<String, Object>> rows, long window) {
        return rows.isEmpty() || ((Number) rows.getFirst().get("rate_window")).longValue() != window
                ? 0
                : ((Number) rows.getFirst().get("rate_count")).longValue();
    }

    /** New durable work needs an enabled identity policy, without consuming task pending quota. */
    public void requireCreation(ApiAccess.Principal caller) {
        transactionRequired();
        var policy = get(caller.clientId());
        if (!scoped(caller)) {
            if (policy.required()) throw new ApiProblem(400, "BUSINESS_SCOPE_REQUIRED");
            return;
        }
        if (!policy.enabled()) throw new ApiProblem(403, "BUSINESS_TENANCY_DISABLED");
        registered(caller);
    }

    public void admit(ApiAccess.Principal caller) {
        admission(caller, true, false);
    }

    /**
     * Continuation of accepted parents/trials: legacy identity remains valid after required is
     * enabled.
     */
    public void admitDerived(ApiAccess.Principal caller) {
        admission(caller, false, false);
    }

    /**
     * Parent work and leaf work have independent pending counters so a parent cannot block its own
     * children.
     */
    public void admitWorkflow(ApiAccess.Principal caller) {
        admission(caller, true, true);
    }

    private void admission(ApiAccess.Principal caller, boolean requireScope, boolean workflow) {
        transactionRequired();
        boolean scoped = scoped(caller);
        var policy = get(caller.clientId());
        if (!scoped) {
            if (requireScope && policy.required())
                throw new ApiProblem(400, "BUSINESS_SCOPE_REQUIRED");
            return;
        }
        if (requireScope && !policy.enabled())
            throw new ApiProblem(403, "BUSINESS_TENANCY_DISABLED");
        registered(caller);
        long tenant, subject;
        if (workflow) {
            // At most 64 active parents per app. Java equality preserves opaque ID case on all
            // databases.
            var rows =
                    db.queryForList(
                            "SELECT business_tenant,business_subject FROM agent_api_workflow WHERE"
                                    + " client_id=? AND status IN ('QUEUED','RUNNING')",
                            caller.clientId());
            tenant =
                    rows.stream()
                            .filter(
                                    row ->
                                            caller.businessTenant()
                                                    .equals(row.get("business_tenant")))
                            .count();
            subject =
                    rows.stream()
                            .filter(
                                    row ->
                                            caller.businessTenant()
                                                            .equals(row.get("business_tenant"))
                                                    && caller.businessSubject()
                                                            .equals(row.get("business_subject")))
                            .count();
        } else {
            tenant = countRuns(caller, false, false, 0);
            subject = countRuns(caller, true, false, 0);
        }
        if (tenant >= policy.tenant().maxPending())
            throw new ApiProblem(429, "BUSINESS_TENANT_QUEUE_LIMITED");
        if (subject >= policy.subject().maxPending())
            throw new ApiProblem(429, "BUSINESS_SUBJECT_QUEUE_LIMITED");
    }

    /**
     * Replace a native session's active turn without counting that same turn twice. Caller holds
     * the app gate.
     */
    public void admitReplacement(ApiAccess.Principal caller, String session) {
        requireCreation(caller);
        var policy = get(caller.clientId());
        long replaced =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run r JOIN agent_api_session_scope s ON"
                            + " s.session_id=r.session_id WHERE r.session_id=? AND s.client_id=?"
                            + " AND s.tenant_hash=? AND s.subject_hash=? AND r.status IN"
                            + " ('CREATED','RUNNING')",
                        Long.class,
                        session,
                        caller.clientId(),
                        hash(caller.businessTenant()),
                        hash(caller.businessSubject()));
        if (countRuns(caller, false, false, 0) - replaced >= policy.tenant().maxPending())
            throw new ApiProblem(429, "BUSINESS_TENANT_QUEUE_LIMITED");
        if (countRuns(caller, true, false, 0) - replaced >= policy.subject().maxPending())
            throw new ApiProblem(429, "BUSINESS_SUBJECT_QUEUE_LIMITED");
    }

    /**
     * Bound before store.accept: that call performs admission before the task's run_id has been
     * filled.
     */
    public void bindSession(ApiAccess.Principal caller, String sessionId) {
        if (!scoped(caller)) return;
        transactionRequired();
        registered(caller);
        var owners =
                db.queryForList(
                        "SELECT tenant_id FROM agent_session WHERE session_id=?",
                        String.class,
                        sessionId);
        if (owners.isEmpty() || !ApiAccess.tenant(caller.clientId()).equals(owners.getFirst()))
            throw new ApiProblem(403, "BUSINESS_SCOPE_DENIED");
        var previous = sessionPrincipal(sessionId);
        if (previous != null) {
            requireOwned(
                    caller,
                    previous.businessTenant(),
                    previous.businessSubject(),
                    "BUSINESS_SCOPE_DENIED");
            if (!caller.clientId().equals(previous.clientId()))
                throw new ApiProblem(403, "BUSINESS_SCOPE_DENIED");
            return;
        }
        db.update(
                "INSERT INTO"
                    + " agent_api_session_scope(session_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash)"
                    + " VALUES(?,?,?,?,?,?)",
                sessionId,
                caller.clientId(),
                caller.businessTenant(),
                caller.businessSubject(),
                hash(caller.businessTenant()),
                hash(caller.businessSubject()));
    }

    /**
     * The returned key is intentionally empty: this durable resource identity is not a credential.
     */
    public ApiAccess.Principal sessionPrincipal(String sessionId) {
        var rows =
                db.query(
                        "SELECT client_id,business_tenant,business_subject FROM"
                                + " agent_api_session_scope WHERE session_id=?",
                        (r, n) ->
                                new ApiAccess.Principal(
                                        r.getString(1),
                                        "",
                                        Set.of(),
                                        r.getString(2),
                                        r.getString(3)),
                        sessionId);
        return rows.isEmpty() ? null : rows.getFirst();
    }

    public boolean canExecute(String sessionId, long at) {
        var caller = sessionPrincipal(sessionId);
        if (caller == null) return true;
        var policy = get(caller.clientId());
        return countRuns(caller, false, true, at) < policy.tenant().maxRunning()
                && countRuns(caller, true, true, at) < policy.subject().maxRunning();
    }

    /**
     * Advisory page-level screening; claim still checks under the app gate. No identity
     * authentication occurs here.
     */
    public Set<String> executableSessions(Collection<String> sessions, long at) {
        Objects.requireNonNull(sessions);
        if (sessions.size() > 64)
            throw new IllegalArgumentException("candidate scope batch exceeds 64 sessions");
        var allowed = new LinkedHashSet<String>(sessions);
        if (allowed.contains(null)) throw new IllegalArgumentException("null candidate session");
        if (allowed.isEmpty()) return Set.of();
        String placeholders = String.join(",", Collections.nCopies(allowed.size(), "?"));
        var args = new ArrayList<Object>();
        args.add(at);
        args.add(at);
        args.addAll(allowed);
        var rows =
                db.queryForList(
                        """
                        SELECT s.session_id,s.client_id,p.definition_json,
                               COALESCE(t.running,0) AS tenant_running,COALESCE(u.running,0) AS subject_running
                        FROM agent_api_session_scope s
                        LEFT JOIN agent_api_tenant_policy p ON p.client_id=s.client_id
                        LEFT JOIN (
                            SELECT sc.client_id,sc.tenant_hash,COUNT(*) AS running
                            FROM agent_run r JOIN agent_api_session_scope sc ON sc.session_id=r.session_id
                            WHERE r.status='RUNNING' AND r.lease_until>?
                            GROUP BY sc.client_id,sc.tenant_hash
                        ) t ON t.client_id=s.client_id AND t.tenant_hash=s.tenant_hash
                        LEFT JOIN (
                            SELECT sc.client_id,sc.tenant_hash,sc.subject_hash,COUNT(*) AS running
                            FROM agent_run r JOIN agent_api_session_scope sc ON sc.session_id=r.session_id
                            WHERE r.status='RUNNING' AND r.lease_until>?
                            GROUP BY sc.client_id,sc.tenant_hash,sc.subject_hash
                        ) u ON u.client_id=s.client_id AND u.tenant_hash=s.tenant_hash AND u.subject_hash=s.subject_hash
                        WHERE s.session_id IN (
                        """
                                + placeholders
                                + ")",
                        args.toArray());
        var policies = new HashMap<String, Policy>();
        for (var row : rows) {
            String clientId = (String) row.get("client_id");
            var policy =
                    policies.computeIfAbsent(
                            clientId,
                            id -> {
                                String body = (String) row.get("definition_json");
                                if (body == null) return defaults(id);
                                try {
                                    return JSON.readValue(body, Policy.class);
                                } catch (JsonProcessingException invalid) {
                                    throw new IllegalStateException(
                                            "invalid stored application tenant policy", invalid);
                                }
                            });
            if (((Number) row.get("tenant_running")).longValue() >= policy.tenant().maxRunning()
                    || ((Number) row.get("subject_running")).longValue()
                            >= policy.subject().maxRunning())
                allowed.remove((String) row.get("session_id"));
        }
        return Set.copyOf(allowed);
    }

    private long countRuns(ApiAccess.Principal caller, boolean subject, boolean running, long at) {
        var args = new ArrayList<Object>();
        args.add(caller.clientId());
        args.add(hash(caller.businessTenant()));
        if (subject) args.add(hash(caller.businessSubject()));
        if (running) args.add(at);
        return db.queryForObject(
                "SELECT COUNT(*) FROM agent_run r JOIN agent_api_session_scope s ON"
                        + " s.session_id=r.session_id WHERE s.client_id=? AND s.tenant_hash=?"
                        + (subject ? " AND s.subject_hash=?" : "")
                        + (running
                                ? " AND r.status='RUNNING' AND r.lease_until>?"
                                : " AND r.status IN ('CREATED','RUNNING')"),
                Long.class,
                args.toArray());
    }

    /**
     * Accepted work retains its budgets after disabling new scoped admission. App and nested writes
     * share a transaction.
     */
    public void reserve(String sessionId, long tokens, long now) {
        if (tokens < 1) throw new IllegalArgumentException("invalid business token reservation");
        var caller = sessionPrincipal(sessionId);
        if (caller == null) return;
        transactionRequired();
        var policy = get(caller.clientId());
        var date = Instant.ofEpochMilli(now).atZone(ZoneOffset.UTC).toLocalDate();
        String day = "d:" + date, month = "m:" + date.toString().substring(0, 7);
        boolean enforce =
                tokenBudgetPolicy == null
                        || !tokenBudgetPolicy.observeOnlyClient(caller.clientId());
        reservePeriod(caller, "", day, policy.tenant().dailyTokens(), tokens, enforce);
        reservePeriod(caller, "", month, policy.tenant().monthlyTokens(), tokens, enforce);
        String subject = hash(caller.businessSubject());
        reservePeriod(caller, subject, day, policy.subject().dailyTokens(), tokens, enforce);
        reservePeriod(caller, subject, month, policy.subject().monthlyTokens(), tokens, enforce);
    }

    private void reservePeriod(
            ApiAccess.Principal caller,
            String subject,
            String period,
            long limit,
            long tokens,
            boolean enforce) {
        String tenant = hash(caller.businessTenant());
        var rows =
                db.queryForList(
                        "SELECT reserved_tokens FROM agent_api_business_usage WHERE client_id=? AND"
                                + " tenant_hash=? AND subject_hash=? AND period_key=?",
                        Long.class,
                        caller.clientId(),
                        tenant,
                        subject,
                        period);
        long used = rows.isEmpty() ? 0 : rows.getFirst();
        if (enforce && tokens > limit - used) throw new TenantGovernance.Limited();
        if (rows.isEmpty())
            db.update(
                    "INSERT INTO"
                        + " agent_api_business_usage(client_id,tenant_hash,subject_hash,period_key,reserved_tokens)"
                        + " VALUES(?,?,?,?,?)",
                    caller.clientId(),
                    tenant,
                    subject,
                    period,
                    tokens);
        else
            db.update(
                    "UPDATE agent_api_business_usage SET reserved_tokens=reserved_tokens+? WHERE"
                            + " client_id=? AND tenant_hash=? AND subject_hash=? AND period_key=?",
                    tokens,
                    caller.clientId(),
                    tenant,
                    subject,
                    period);
    }

    public void requireOwned(
            ApiAccess.Principal caller, String tenant, String subject, String errorCode) {
        scoped(caller);
        if (!Objects.equals(caller.businessTenant(), tenant)
                || !Objects.equals(caller.businessSubject(), subject))
            throw new ApiProblem(404, errorCode);
    }

    private void registered(ApiAccess.Principal caller) {
        var rows =
                db.queryForList(
                        "SELECT t.business_tenant,s.business_subject FROM agent_api_business_tenant"
                            + " t JOIN agent_api_business_subject s ON s.client_id=t.client_id AND"
                            + " s.tenant_hash=t.tenant_hash WHERE t.client_id=? AND t.tenant_hash=?"
                            + " AND s.subject_hash=?",
                        caller.clientId(),
                        hash(caller.businessTenant()),
                        hash(caller.businessSubject()));
        if (rows.isEmpty()
                || !caller.businessTenant().equals(rows.getFirst().get("business_tenant"))
                || !caller.businessSubject().equals(rows.getFirst().get("business_subject")))
            throw new ApiProblem(403, "BUSINESS_SCOPE_NOT_REGISTERED");
    }

    private static String hash(String value) {
        return ApiAccess.hash(value);
    }

    private static void transactionRequired() {
        if (!TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException(
                    "application scope operation requires its admission transaction");
    }
}
