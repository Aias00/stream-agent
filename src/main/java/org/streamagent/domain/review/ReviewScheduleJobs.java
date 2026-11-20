package org.streamagent.domain.review;

import com.fasterxml.jackson.databind.*;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;

import java.util.*;

/** All PR repository/consumer checks stay at this trusted business adapter boundary. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.review-business-enabled"},
        havingValue = "true")
public final class ReviewScheduleJobs implements ApplicationScheduleJobs.Handler {
    public static final String TYPE = "review.native";

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.enabled:false}")
    private boolean local;

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ObjectMapper json;
    private final ObjectProvider<ReviewNativeExecution> nativeExecution;

    public ReviewScheduleJobs(
            JdbcTemplate db,
            ApiAccess access,
            ObjectMapper json,
            ObjectProvider<ReviewNativeExecution> nativeExecution) {
        this.db = db;
        this.access = access;
        this.json = json;
        this.nativeExecution = nativeExecution;
    }

    @Override
    public String type() {
        return TYPE;
    }

    @Override
    public List<ApplicationScheduleJobs.Descriptor> jobs(String client) {
        var owner = access.client(client);
        if (!owner.enabled() || !owner.scopes().contains("schedules:execute")) return List.of();
        var result = new ArrayList<ApplicationScheduleJobs.Descriptor>();
        for (var r :
                db.queryForList(
                        "SELECT r.* FROM agent_review_repository r JOIN agent_review_consumer c ON"
                                + " c.repository=r.repository AND c.scope_key=r.scope_key AND"
                                + " c.owner='JAVA' AND c.epoch>=1 WHERE r.client_id=? AND"
                                + " r.enabled=TRUE "
                                + (local ? " AND c.epoch=1" : "")
                                + " ORDER BY r.repository",
                        client)) {
            try {
                access.requireGrant(
                        owner,
                        (String) r.get("capability_id"),
                        (String) r.get("capability_version"));
                var tenant = (String) r.get("business_tenant");
                var subject = (String) r.get("business_subject");
                // Advisory read only; configure and the native adapter recheck under their gates.
                if (!access.businessCreationAllowed(
                        new ApiAccess.Principal(client, "", Set.of(), tenant, subject))) continue;
                result.add(
                        new ApplicationScheduleJobs.Descriptor(
                                "reviews:" + r.get("repository"),
                                TYPE,
                                1,
                                client,
                                tenant,
                                subject,
                                (String) r.get("repository"),
                                json.createObjectNode()
                                        .put("type", "object")
                                        .put("additionalProperties", false),
                                (String) r.get("capability_id"),
                                (String) r.get("capability_version"),
                                false));
            } catch (ApiProblem denied) {
                /* unrelated repository unavailable */
            }
        }
        return List.copyOf(result);
    }

    @Override
    public Map<String, Object> view(ApplicationScheduleJobs.Descriptor d) {
        var v = new LinkedHashMap<>(d.view());
        v.put("repository", d.label());
        return v;
    }

    @Override
    public JsonNode freeze(ApplicationScheduleJobs.Descriptor d, JsonNode input) {
        if (!jobs(d.clientId()).contains(d))
            throw new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED");
        return json.valueToTree(
                Map.of(
                        "job_type",
                        TYPE,
                        "job_key",
                        d.jobKey(),
                        "schema_version",
                        1,
                        "capability",
                        d.capabilityId(),
                        "version",
                        d.capabilityVersion()));
    }

    @Override
    public void execute(ApplicationScheduleJobs.Selection selection) {
        var registered =
                jobs(selection.client()).stream()
                        .anyMatch(
                                d ->
                                        d.jobKey().equals(selection.jobKey())
                                                && d.businessTenant()
                                                        .equals(selection.businessTenant())
                                                && d.businessSubject()
                                                        .equals(selection.businessSubject()));
        if (!registered) throw new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED");
        var executor = nativeExecution.getIfAvailable();
        if (executor == null) throw new ApiProblem(503, "REVIEW_NATIVE_EXECUTION_UNAVAILABLE");
        var rows =
                db.queryForList(
                        "SELECT r.scope_key,r.repository FROM agent_review_repository r WHERE"
                            + " r.client_id=? AND r.business_tenant=? AND r.business_subject=? AND"
                            + " CONCAT('reviews:',r.repository)=? AND r.enabled=TRUE",
                        selection.client(),
                        selection.businessTenant(),
                        selection.businessSubject(),
                        selection.jobKey());
        if (rows.size() != 1) throw new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED");
        executor.executeRegistered(
                (String) rows.getFirst().get("scope_key"),
                (String) rows.getFirst().get("repository"));
    }
}
