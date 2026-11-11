package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.List;

/**
 * Shared write-attempt budget, committed before a provisioning transaction can fail or roll back.
 */
@Service
public final class ScimMutationLimits {
    private final ScimAccess access;
    private final TenantGovernance governance;
    private final JdbcTemplate db;
    private final DurableStore store;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry meters;

    public ScimMutationLimits(
            ScimAccess access, TenantGovernance governance, JdbcTemplate db, DurableStore store) {
        if (access.enabled() && !governance.enabled())
            throw new IllegalArgumentException("SCIM write admission requires tenant governance");
        this.access = access;
        this.governance = governance;
        this.db = db;
        this.store = store;
    }

    public void admit(String tenant, List<String> headers) {
        var grant = access.authorize(tenant, headers);
        if (TransactionSynchronizationManager.isActualTransactionActive())
            throw new IllegalStateException("SCIM write admission requires a fresh transaction");
        boolean accepted;
        try {
            accepted =
                    store.transaction(
                            () ->
                                    governance.tenant(
                                            grant.tenant(),
                                            () -> {
                                                var row =
                                                        db.queryForMap(
                                                                "SELECT"
                                                                    + " scim_mutation_window,scim_mutation_attempts"
                                                                    + " FROM agent_tenant_policy"
                                                                    + " WHERE tenant_id=?",
                                                                grant.tenant());
                                                long
                                                        start =
                                                                ((Number)
                                                                                row.get(
                                                                                        "scim_mutation_window"))
                                                                        .longValue(),
                                                        at = store.now();
                                                int attempts =
                                                        ((Number) row.get("scim_mutation_attempts"))
                                                                .intValue();
                                                if (start < 0 || at < 0 || attempts < 0)
                                                    throw new IllegalStateException(
                                                            "invalid SCIM write budget");
                                                if (at >= start && at - start >= 60000) {
                                                    start = at;
                                                    attempts = 0;
                                                }
                                                if (attempts
                                                        >= access.settings()
                                                                .mutationRequestsPerMinute())
                                                    return false;
                                                db.update(
                                                        "UPDATE agent_tenant_policy SET"
                                                            + " scim_mutation_window=?,scim_mutation_attempts=?"
                                                            + " WHERE tenant_id=?",
                                                        start,
                                                        attempts + 1,
                                                        grant.tenant());
                                                return true;
                                            }));
        } catch (RuntimeException failure) {
            event("unavailable");
            throw failure;
        }
        event(accepted ? "accepted" : "limited");
        if (!accepted) throw new ScimProtocol.Invalid(429, "");
    }

    private void event(String outcome) {
        if (meters != null)
            meters.counter("agent.scim.mutation.admission", "outcome", outcome).increment();
    }
}
