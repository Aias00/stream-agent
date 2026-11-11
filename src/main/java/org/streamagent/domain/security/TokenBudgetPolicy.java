package org.streamagent.domain.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;

/** Operator-controlled accounting-only mode; clients cannot opt themselves out of quotas. */
@Component
public final class TokenBudgetPolicy {
    private final JdbcTemplate db;
    private final boolean observeAll;
    private final Set<String> observeOnlyClients;
    private final Set<String> observeOnlyTenants;

    public TokenBudgetPolicy(JdbcTemplate db, String clients) {
        this(db, clients, "");
    }

    public TokenBudgetPolicy(JdbcTemplate db, String clients, String tenants) {
        this(db, clients, tenants, "enforced");
    }

    @org.springframework.beans.factory.annotation.Autowired
    public TokenBudgetPolicy(
            JdbcTemplate db,
            @Value("${agent.models.token-budget.observe-only-clients:}") String clients,
            @Value("${agent.models.token-budget.observe-only-tenants:}") String tenants,
            @Value("${agent.models.token-budget.mode:enforced}") String mode) {
        if (!Set.of("enforced", "observe-only").contains(mode))
            throw new IllegalArgumentException("invalid token budget mode");
        observeAll = "observe-only".equals(mode);
        this.db = db;
        observeOnlyTenants =
                Arrays.stream(tenants.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toUnmodifiableSet());
        observeOnlyTenants.forEach(TenantGovernance::validateId);
        observeOnlyClients =
                Arrays.stream(clients.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(Collectors.toUnmodifiableSet());
        if (observeOnlyClients.stream().anyMatch(s -> !s.matches("[A-Za-z0-9_-]{1,64}")))
            throw new IllegalArgumentException("invalid accounting-only client id");
    }

    public boolean observeOnlyClient(String client) {
        return client != null && (observeAll || observeOnlyClients.contains(client));
    }

    public boolean observeOnlyTenant(String tenant) {
        return tenant != null && (observeAll || observeOnlyTenants.contains(tenant));
    }

    public boolean observeAll() {
        return observeAll;
    }

    public boolean observeOnlySession(String session) {
        if (observeAll) return true;
        if (!observeOnlyTenants.isEmpty()) {
            var tenants =
                    db.queryForList(
                            "SELECT tenant_id FROM agent_session WHERE session_id=?",
                            String.class,
                            session);
            if (tenants.size() == 1 && observeOnlyTenant(tenants.getFirst())) return true;
        }
        if (observeOnlyClients.isEmpty()) return false;
        // Trusted persisted task ownership, never request headers or user-supplied profile fields.
        var clients =
                db.queryForList(
                        "SELECT client_id FROM agent_api_task WHERE session_id=? UNION ALL SELECT"
                                + " client_id FROM agent_conversation WHERE session_id=?",
                        String.class,
                        session,
                        session);
        return clients.size() == 1 && observeOnlyClient(clients.getFirst());
    }
}
