package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.execution.*;

import java.util.*;

/** Queued and active scheduled Runs retain their exact configuration/identity authority. */
@Component
@org.springframework.boot.autoconfigure.condition.ConditionalOnProperty(
        name = "agent.api.enabled",
        havingValue = "true")
public final class ScheduleExecutionAdmission implements BusinessExecutionAdmission {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final ObjectProvider<ApplicationScheduleJobs> registry;
    private final ApiAccess access;

    public ScheduleExecutionAdmission(
            JdbcTemplate db,
            ObjectMapper json,
            ObjectProvider<ApplicationScheduleJobs> registry,
            @org.springframework.context.annotation.Lazy ApiAccess access) {
        this.db = db;
        this.json = json;
        this.registry = registry;
        this.access = access;
    }

    @Override
    public String id() {
        return "schedule";
    }

    @Override
    public void requireClaim(ExecutionAdmissions.Binding b) {
        require(b, true);
    }

    @Override
    public void requireActive(ExecutionAdmissions.Binding b) {
        require(b, false);
    }

    private void require(ExecutionAdmissions.Binding b, boolean locked) {
        var links =
                db.queryForList(
                        "SELECT"
                            + " st.*,t.run_id,t.key_id,t.capability_id,t.capability_version,r.input_text"
                            + " FROM agent_schedule_task st JOIN agent_api_task t ON"
                            + " t.task_id=st.task_id JOIN agent_run r ON r.run_id=t.run_id WHERE"
                            + " st.task_id=? AND t.run_id=?",
                        b.subjectId(),
                        b.runId());
        if (!id().equals(b.providerId()) || links.size() != 1)
            throw new ApiProblem(409, "SCHEDULE_EXECUTION_IDENTITY_DENIED");
        var link = links.getFirst();
        String client = (String) link.get("client_id");
        // Same order as config/dispatch: tenant -> client -> schedule -> session.
        var owner = locked ? access.lockedClient(client) : null;
        var schedules =
                db.queryForList(
                        "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                + " schedule_id=?"
                                + (locked ? " FOR UPDATE" : ""),
                        client,
                        link.get("schedule_id"));
        if (schedules.size() != 1) throw new ApiProblem(403, "SCHEDULE_AUTHORITY_REVOKED");
        var s = schedules.getFirst();
        if (!Boolean.TRUE.equals(s.get("durable_invocation"))
                || ((Number) s.get("job_schema_version")).intValue() != 1
                || !Boolean.TRUE.equals(s.get("enabled"))
                || ((Number) s.get("deleted_at")).longValue() > 0
                || ((Number) s.get("revision")).longValue() != b.authorityEpoch()
                || ((Number) link.get("schedule_revision")).longValue() != b.authorityEpoch()
                || !Objects.equals(link.get("scope_key"), b.scopeKey())
                || !Objects.equals(s.get("job_authority_json"), link.get("authority_json")))
            throw new ApiProblem(403, "SCHEDULE_AUTHORITY_REVOKED");
        try {
            var f = json.readTree((String) link.get("authority_json"));
            var input = json.readTree((String) s.get("job_input_json"));
            if (input == null
                    || !ApiAccess.hash(input.toString()).equals(f.path("input_hash").asText())
                    || !input.equals(json.readTree((String) link.get("input_text"))))
                throw new ApiProblem(409, "SCHEDULE_INPUT_IDENTITY_DENIED");
            String scope =
                    ApiAccess.hash(
                            client
                                    + "\n"
                                    + s.get("business_tenant")
                                    + "\n"
                                    + s.get("business_subject"));
            if (!scope.equals(b.scopeKey())
                    || !client.equals(f.path("client").asText())
                    || !s.get("business_tenant").equals(f.path("tenant").asText())
                    || !s.get("business_subject").equals(f.path("subject").asText())
                    || !link.get("key_id").equals(f.path("key").asText())
                    || !link.get("capability_id").equals(f.path("capability").asText())
                    || !link.get("capability_version").equals(f.path("version").asText())
                    || !s.get("job_key").equals(f.path("job_key").asText()))
                throw new ApiProblem(409, "SCHEDULE_EXECUTION_IDENTITY_DENIED");
            if (locked) {
                var p =
                        new ApiAccess.Principal(
                                client,
                                (String) link.get("key_id"),
                                Set.of(),
                                (String) s.get("business_tenant"),
                                (String) s.get("business_subject"));
                for (String permission : List.of("schedules:execute", "tasks:create", "tasks:read"))
                    access.requireKey(p, permission);
                access.requireGrant(
                        owner,
                        (String) link.get("capability_id"),
                        (String) link.get("capability_version"));
                access.requireBusinessCreation(p);
            }
            var r = registry.getIfAvailable();
            if (r == null || !r.current((String) s.get("job_type"), f))
                throw new ApiProblem(403, "SCHEDULE_AUTHORITY_REVOKED");
        } catch (java.io.IOException invalid) {
            throw new ApiProblem(409, "SCHEDULE_AUTHORITY_INVALID");
        }
    }
}
