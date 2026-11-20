package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.execution.BusinessExecutionAdmission;
import org.streamagent.domain.execution.ExecutionAdmissions;

import java.util.*;

/** Review ownership policy. Loaded even if intake is disabled so queued reviews stay fenced. */
@Component
public final class ReviewExecutionAdmission implements BusinessExecutionAdmission {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final boolean local;

    @Value("${agent.api.review-business-enabled:false}")
    private boolean enabled;

    public ReviewExecutionAdmission(
            JdbcTemplate db,
            ObjectMapper json,
            @Value("${agent.local-execution.enabled:false}") boolean local) {
        this.db = db;
        this.json = json;
        this.local = local;
    }

    @Override
    public String id() {
        return "review";
    }

    /** Existing consumer row lock, scoped to the actual principal and canonical repository. */
    long requireConsumer(ApiAccess.Principal p, String repository, boolean locked) {
        String repo = ReviewStore.repository(repository), scope = ReviewStore.scope(p);
        var configurations =
                db.queryForList(
                        "SELECT * FROM agent_review_repository"
                                + " WHERE scope_key=? AND repository=?",
                        scope,
                        repo);
        if (configurations.isEmpty()) throw new ApiProblem(404, "REVIEW_REPOSITORY_NOT_FOUND");
        var configuration = configurations.getFirst();
        if (!p.clientId().equals(configuration.get("client_id"))
                || !p.businessTenant().equals(configuration.get("business_tenant"))
                || !p.businessSubject().equals(configuration.get("business_subject")))
            throw new ApiProblem(403, "REVIEW_NATIVE_IDENTITY_DENIED");
        if (!Boolean.TRUE.equals(configuration.get("enabled")))
            throw new ApiProblem(403, "REVIEW_REPOSITORY_DISABLED");
        var consumers =
                db.queryForList(
                        "SELECT owner,scope_key,epoch FROM agent_review_consumer"
                                + " WHERE repository=?"
                                + (locked ? " FOR UPDATE" : ""),
                        repo);
        if (consumers.isEmpty()) throw new ApiProblem(409, "REVIEW_CONSUMER_NOT_PREPARED");
        var consumer = consumers.getFirst();
        if (!"JAVA".equals(consumer.get("owner"))
                || !scope.equals(consumer.get("scope_key"))
                || !(consumer.get("epoch") instanceof Number epoch)
                || epoch.longValue() < 1
                || local && epoch.longValue() != 1)
            throw new ApiProblem(409, "REVIEW_CONSUMER_FENCED");
        return ((Number) consumer.get("epoch")).longValue();
    }

    @Override
    public void requireClaim(ExecutionAdmissions.Binding binding) {
        require(binding, true);
    }

    @Override
    public void requireActive(ExecutionAdmissions.Binding binding) {
        require(binding, false);
    }

    private void require(ExecutionAdmissions.Binding binding, boolean locked) {
        if (!enabled) throw new ApiProblem(503, "REVIEW_BUSINESS_DISABLED");
        // Identity is the adapter's immutable event/task association, NOT caller
        // business_reference,
        // a capability name, a ThreadLocal, or current repository configuration alone.
        var rows =
                db.queryForList(
                        "SELECT e.repository,e.scope_key,e.import_id,e.state,e.snapshot_json,"
                            + " t.client_id,t.key_id,t.capability_id,t.capability_version,s.tenant_id,"
                            + " sc.client_id AS"
                            + " scoped_client,sc.business_tenant,sc.business_subject FROM"
                            + " agent_review_event e JOIN agent_api_task t ON t.task_id=e.task_id"
                            + " JOIN agent_session s ON s.session_id=t.session_id LEFT JOIN"
                            + " agent_api_session_scope sc ON sc.session_id=t.session_id WHERE"
                            + " e.event_id=? AND t.run_id=?",
                        binding.subjectId(),
                        binding.runId());
        if (!id().equals(binding.providerId()) || rows.size() != 1)
            throw new ApiProblem(409, "REVIEW_EXECUTION_IDENTITY_DENIED");
        var row = rows.getFirst();
        var p =
                new ApiAccess.Principal(
                        (String) row.get("client_id"),
                        (String) row.get("key_id"),
                        Set.of(),
                        (String) row.get("business_tenant"),
                        (String) row.get("business_subject"));
        if (row.get("import_id") != null
                || !"RUNNING".equals(row.get("state"))
                || !binding.scopeKey().equals(row.get("scope_key"))
                || !binding.scopeKey().equals(ReviewStore.scope(p))
                || !ApiAccess.tenant(p.clientId()).equals(row.get("tenant_id"))
                || row.get("scoped_client") != null
                        && !p.clientId().equals(row.get("scoped_client")))
            throw new ApiProblem(409, "REVIEW_EXECUTION_IDENTITY_DENIED");
        try {
            var frozen =
                    json.readTree((String) row.get("snapshot_json")).path("review_configuration");
            if (!binding.scopeKey().equals(frozen.path("scope_key").asText())
                    || !p.clientId().equals(frozen.path("client_id").asText())
                    || !p.businessTenant().equals(frozen.path("business_tenant").asText())
                    || !p.businessSubject().equals(frozen.path("business_subject").asText())
                    || !row.get("repository").equals(frozen.path("repository").asText())
                    || !row.get("capability_id").equals(frozen.path("capability_id").asText())
                    || !row.get("capability_version")
                            .equals(frozen.path("capability_version").asText()))
                throw new ApiProblem(409, "REVIEW_EXECUTION_IDENTITY_DENIED");
        } catch (java.io.IOException invalid) {
            throw new ApiProblem(409, "REVIEW_EXECUTION_IDENTITY_DENIED");
        }
        long epoch = requireConsumer(p, (String) row.get("repository"), locked);
        if (epoch != binding.authorityEpoch()) throw new ApiProblem(409, "REVIEW_CONSUMER_FENCED");
    }

    boolean ready(ApiAccess.Principal p, String repository) {
        try {
            requireConsumer(p, repository, false);
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }
}
