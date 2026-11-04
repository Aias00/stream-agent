package org.streamagent.domain.security;

import java.util.Arrays;
import java.util.Set;
import java.util.stream.Collectors;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/** Operator-controlled accounting-only mode; clients cannot opt themselves out of quotas. */
@Component
public final class TokenBudgetPolicy {
    private final JdbcTemplate db;
    private final Set<String> observeOnlyClients;
    public TokenBudgetPolicy(JdbcTemplate db,@Value("${agent.models.token-budget.observe-only-clients:}")String clients) {
        this.db=db;
        observeOnlyClients=Arrays.stream(clients.split(",")).map(String::trim).filter(s->!s.isEmpty()).collect(Collectors.toUnmodifiableSet());
        if(observeOnlyClients.stream().anyMatch(s->!s.matches("[A-Za-z0-9_-]{1,64}")))throw new IllegalArgumentException("invalid accounting-only client id");
    }
    public boolean observeOnlyClient(String client){return client!=null && observeOnlyClients.contains(client);}
    public boolean observeOnlySession(String session) {
        if(observeOnlyClients.isEmpty())return false;
        // Trusted persisted task ownership, never request headers or user-supplied profile fields.
        var clients=db.queryForList("SELECT client_id FROM agent_api_task WHERE session_id=? UNION ALL SELECT client_id FROM agent_conversation WHERE session_id=?",String.class,session,session);
        return clients.size()==1 && observeOnlyClient(clients.getFirst());
    }
}
