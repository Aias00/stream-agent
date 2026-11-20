package org.streamagent.domain.review;

import java.util.Map;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.PlatformAuthorities;
import org.streamagent.infrastructure.persistence.DatabaseClock;

/** Exact repository enablement change, called only inside an authenticated admin transaction. */
@Component
public final class BrowserRepositoryAdministration {
    public record Change(String operationId, String scope, String repository, String client,
                         String businessTenant, String businessSubject, boolean expectedEnabled,
                         boolean enabled, String authoritySource) {}
    private final JdbcTemplate db;
    private final PlatformAuthorities authorities;
    private final AdminAudit audit;
    public BrowserRepositoryAdministration(JdbcTemplate db, PlatformAuthorities authorities, AdminAudit audit) {
        this.db = db; this.authorities = authorities; this.audit = audit;
    }
    public Map<String, Object> apply(Change c, String actor) {
        if (c == null || c.operationId() == null || !c.operationId().matches("[A-Za-z0-9_-]{1,64}")
                || c.scope() == null || !c.scope().matches("[a-f0-9]{64}")
                || c.client() == null || c.businessTenant() == null || c.businessSubject() == null
                || c.authoritySource() == null || c.authoritySource().isBlank() || c.authoritySource().length() > 512
                || c.expectedEnabled() == c.enabled()) throw new IllegalArgumentException("invalid repository change");
        String repository = ReviewStore.repository(c.repository());
        if (!repository.equals(c.repository())) throw new IllegalArgumentException("noncanonical repository");
        authorities.lock();
        String hash = ApiAccess.hash("repository-enable\n" + c.toString());
        var prior = db.queryForList("SELECT request_hash FROM agent_browser_authority_operation WHERE operation_id=?", c.operationId());
        if (!prior.isEmpty()) {
            if (!hash.equals(prior.getFirst().get("request_hash"))) throw new ApiProblem(409, "REPOSITORY_OPERATION_CONFLICT");
            return Map.of("operationId", c.operationId(), "enabled", c.enabled(), "replayed", true);
        }
        // Reject case-insensitive database collation matches before the CAS.
        var rows = db.queryForList("SELECT scope_key,repository,client_id,business_tenant,business_subject FROM agent_review_repository WHERE scope_key=? AND repository=? FOR UPDATE", c.scope(), repository);
        if (rows.size() != 1 || !c.scope().equals(rows.getFirst().get("scope_key"))
                || !repository.equals(rows.getFirst().get("repository")) || !c.client().equals(rows.getFirst().get("client_id"))
                || !c.businessTenant().equals(rows.getFirst().get("business_tenant"))
                || !c.businessSubject().equals(rows.getFirst().get("business_subject")))
            throw new ApiProblem(409, "REPOSITORY_STATE_CONFLICT");
        // Exact identity and old value form the CAS; configuration, history and schedules are untouched.
        int changed = db.update("UPDATE agent_review_repository SET enabled=? WHERE scope_key=? AND repository=? AND client_id=? AND business_tenant=? AND business_subject=? AND enabled=?",
                c.enabled(), c.scope(), repository, c.client(), c.businessTenant(), c.businessSubject(), c.expectedEnabled());
        if (changed != 1) throw new ApiProblem(409, "REPOSITORY_STATE_CONFLICT");
        db.update("INSERT INTO agent_browser_authority_operation VALUES(?,?,?,?,?,?,?,?,?,?)", c.operationId(), hash, 1L,
                actor, c.authoritySource(), DatabaseClock.now(db), "REPOSITORY_ENABLED", "", "", c.expectedEnabled());
        audit.record(actor, "", "", "review_repository_enabled", Map.of("operationId", c.operationId(), "scope", c.scope(),
                "repository", repository, "client", c.client(), "businessTenant", c.businessTenant(),
                "businessSubject", c.businessSubject(), "previousEnabled", c.expectedEnabled(), "enabled", c.enabled(), "authoritySource", c.authoritySource()));
        return Map.of("operationId", c.operationId(), "enabled", c.enabled(), "replayed", false);
    }
}
