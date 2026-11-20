package org.streamagent.domain.review;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.*;

import java.util.*;

/**
 * Explicit human-to-existing-business-scope mapping. Administration never substitutes for this ACL.
 */
@Component
@ConditionalOnProperty(name = "agent.api.review-business-enabled", havingValue = "true")
public final class BrowserReviewAccess {
    private final JdbcTemplate db;

    public BrowserReviewAccess(JdbcTemplate db) {
        this.db = db;
    }

    private static final String MATCH =
            " FROM agent_browser_repository_grant g JOIN agent_review_repository r ON"
                + " r.scope_key=g.scope_key AND r.repository=g.repository AND"
                + " r.client_id=g.client_id AND r.business_tenant=g.business_tenant AND"
                + " r.business_subject=g.business_subject JOIN agent_api_client c ON"
                + " c.client_id=r.client_id WHERE g.tenant_id=? AND g.user_id=? AND g.enabled=TRUE"
                + " AND r.enabled=TRUE AND c.enabled=TRUE";

    public boolean allowed(UserLogins.LoginSession s, String scope, String repo) {
        var rows =
                db.queryForList(
                        "SELECT g.tenant_id AS account_tenant,g.user_id AS account_user,"
                                + "g.scope_key AS grant_scope,g.repository AS grant_repository,"
                                + "g.client_id AS grant_client,g.business_tenant AS grant_tenant,"
                                + "g.business_subject AS grant_subject,r.scope_key,r.repository,"
                                + "r.client_id,r.business_tenant,r.business_subject,"
                                + "c.client_id AS canonical_client"
                                + MATCH
                                + " AND g.scope_key=? AND g.repository=?",
                        s.tenant(),
                        s.user(),
                        scope,
                        ReviewStore.repository(repo));
        return rows.size() == 1
                && s.tenant().equals(rows.getFirst().get("account_tenant"))
                && s.user().equals(rows.getFirst().get("account_user"))
                && scope.equals(rows.getFirst().get("grant_scope"))
                && scope.equals(rows.getFirst().get("scope_key"))
                && ReviewStore.repository(repo).equals(rows.getFirst().get("grant_repository"))
                && ReviewStore.repository(repo).equals(rows.getFirst().get("repository"))
                && rows.getFirst().get("grant_client").equals(rows.getFirst().get("client_id"))
                && rows.getFirst()
                        .get("grant_client")
                        .equals(rows.getFirst().get("canonical_client"))
                && rows.getFirst()
                        .get("grant_tenant")
                        .equals(rows.getFirst().get("business_tenant"))
                && rows.getFirst()
                        .get("grant_subject")
                        .equals(rows.getFirst().get("business_subject"))
                && registered(
                        (String) rows.getFirst().get("client_id"),
                        (String) rows.getFirst().get("business_tenant"),
                        (String) rows.getFirst().get("business_subject"));
    }

    private boolean registered(String client, String tenant, String subject) {
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_business_tenant t JOIN"
                            + " agent_api_business_subject s ON s.client_id=t.client_id AND"
                            + " s.tenant_hash=t.tenant_hash WHERE t.client_id=? AND t.tenant_hash=?"
                            + " AND s.subject_hash=? AND t.business_tenant=? AND"
                            + " s.business_subject=?",
                        Integer.class,
                        client,
                        org.streamagent.domain.access.ApiAccess.hash(tenant),
                        org.streamagent.domain.access.ApiAccess.hash(subject),
                        tenant,
                        subject)
                == 1;
    }

    public void require(UserLogins.LoginSession s, String scope, String repo) {
        if (!allowed(s, scope, repo)) throw new ApiProblem(403, "REVIEW_REPOSITORY_ACCESS_DENIED");
    }

    public void event(UserLogins.LoginSession s, String scope, String event) {
        var repos =
                db.queryForList(
                        "SELECT repository FROM agent_review_event WHERE scope_key=? AND"
                                + " event_id=?",
                        String.class,
                        scope,
                        event);
        if (repos.isEmpty()) throw new ApiProblem(404, "REVIEW_EVENT_NOT_FOUND");
        require(s, scope, repos.getFirst());
    }

    public Map<String, Object> repositories(
            UserLogins.LoginSession s, Map<String, Object> original) {
        var result = new LinkedHashMap<>(original);
        @SuppressWarnings("unchecked")
        var repos = (List<Map<String, Object>>) original.get("repositories");
        result.put(
                "repositories",
                repos.stream()
                        .filter(
                                r ->
                                        allowed(
                                                s,
                                                (String) r.get("scope_key"),
                                                (String) r.get("repository")))
                        .toList());
        return result;
    }

    public record Mapping(
            String operationId,
            String tenant,
            String user,
            long accountRevision,
            String scope,
            String repository,
            String client,
            String businessTenant,
            String businessSubject,
            long expectedRevision,
            boolean enabled,
            String authoritySource) {}

    public Map<String, Object> plan(Mapping m, PlatformAuthorities authorities) {
        if (m.operationId() == null
                || !m.operationId().matches("[A-Za-z0-9_-]{1,64}")
                || m.authoritySource() == null
                || m.authoritySource().isBlank()
                || m.authoritySource().length() > 512
                || m.expectedRevision() < 0)
            throw new IllegalArgumentException("reviewed mapping authority required");
        authorities.requireMember(m.tenant(), m.user(), m.accountRevision());
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_review_repository r JOIN agent_api_client c ON"
                            + " c.client_id=r.client_id WHERE r.scope_key=? AND r.repository=? AND"
                            + " r.client_id=? AND r.business_tenant=? AND r.business_subject=? AND"
                            + " r.enabled=TRUE AND c.enabled=TRUE",
                        Integer.class,
                        m.scope(),
                        ReviewStore.repository(m.repository()),
                        m.client(),
                        m.businessTenant(),
                        m.businessSubject())
                != 1) throw new ApiProblem(409, "REVIEW_MAPPING_SOURCE_CHANGED");
        if (!registered(m.client(), m.businessTenant(), m.businessSubject()))
            throw new ApiProblem(409, "REVIEW_BUSINESS_SCOPE_NOT_REGISTERED");
        var canonical =
                db.queryForList(
                        "SELECT scope_key,repository,client_id,business_tenant,business_subject"
                            + " FROM agent_review_repository WHERE scope_key=? AND repository=?",
                        m.scope(),
                        m.repository());
        if (canonical.size() != 1
                || !m.scope().equals(canonical.getFirst().get("scope_key"))
                || !m.repository().equals(canonical.getFirst().get("repository"))
                || !m.client().equals(canonical.getFirst().get("client_id"))
                || !m.businessTenant().equals(canonical.getFirst().get("business_tenant"))
                || !m.businessSubject().equals(canonical.getFirst().get("business_subject")))
            throw new ApiProblem(409, "REVIEW_MAPPING_SOURCE_CHANGED");
        var revisions =
                db.queryForList(
                        "SELECT tenant_id,user_id,scope_key,repository,revision,enabled FROM"
                            + " agent_browser_repository_grant WHERE tenant_id=? AND user_id=? AND"
                            + " scope_key=? AND repository=?",
                        m.tenant(),
                        m.user(),
                        m.scope(),
                        m.repository());
        if (revisions.stream()
                .anyMatch(
                        row ->
                                !m.tenant().equals(row.get("tenant_id"))
                                        || !m.user().equals(row.get("user_id"))
                                        || !m.scope().equals(row.get("scope_key"))
                                        || !m.repository().equals(row.get("repository"))))
            throw new ApiProblem(409, "REVIEW_MAPPING_IDENTITY_CONFLICT");
        if ((revisions.isEmpty() ? 0 : ((Number) revisions.getFirst().get("revision")).longValue())
                != m.expectedRevision())
            throw new ApiProblem(409, "REVIEW_MAPPING_REVISION_CONFLICT");
        return Map.of(
                "mapping",
                m,
                "writes",
                false,
                "previousEnabled",
                !revisions.isEmpty() && Boolean.TRUE.equals(revisions.getFirst().get("enabled")));
    }

    public long apply(Mapping m, PlatformAuthorities authorities, AdminAudit audit, String actor) {
        // Caller holds authority gate in a transaction; original repository ACL/publication gates
        // remain.
        authorities.lock();
        String requestHash = org.streamagent.domain.access.ApiAccess.hash(m.toString());
        var prior =
                db.queryForList(
                        "SELECT request_hash,result_revision FROM agent_browser_authority_operation"
                                + " WHERE operation_id=?",
                        m.operationId());
        if (!prior.isEmpty()) {
            if (!requestHash.equals(prior.getFirst().get("request_hash")))
                throw new ApiProblem(409, "REVIEW_MAPPING_OPERATION_CONFLICT");
            return ((Number) prior.getFirst().get("result_revision")).longValue();
        }
        var plan = plan(m, authorities);
        long next = m.expectedRevision() + 1,
                at = org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
        if (db.update(
                        "UPDATE agent_browser_repository_grant SET"
                            + " client_id=?,business_tenant=?,business_subject=?,enabled=?,revision=?,authority_source=?,updated_at=?"
                            + " WHERE tenant_id=? AND user_id=? AND scope_key=? AND repository=?"
                            + " AND revision=?",
                        m.client(),
                        m.businessTenant(),
                        m.businessSubject(),
                        m.enabled(),
                        next,
                        m.authoritySource(),
                        at,
                        m.tenant(),
                        m.user(),
                        m.scope(),
                        m.repository(),
                        m.expectedRevision())
                == 0)
            db.update(
                    "INSERT INTO agent_browser_repository_grant VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    m.tenant(),
                    m.user(),
                    m.scope(),
                    m.repository(),
                    m.client(),
                    m.businessTenant(),
                    m.businessSubject(),
                    m.enabled(),
                    next,
                    m.authoritySource(),
                    at);
        db.update(
                "INSERT INTO agent_browser_authority_operation VALUES(?,?,?,?,?,?,?,?,?,?)",
                m.operationId(),
                requestHash,
                next,
                actor,
                m.authoritySource(),
                at,
                "MAPPING",
                m.tenant(),
                m.user(),
                plan.get("previousEnabled"));
        audit.record(
                actor,
                m.tenant(),
                m.user(),
                "browser_repo_mapping_changed",
                Map.of(
                        "scope",
                        m.scope(),
                        "repository",
                        m.repository(),
                        "client",
                        m.client(),
                        "revision",
                        next,
                        "enabled",
                        m.enabled(),
                        "authority_source",
                        m.authoritySource()));
        return next;
    }
}
