package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.execution.ExecutionAdmissions;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

/** Capability admission is atomic with the existing schedule lease/receipt and durable Task/Run. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class CapabilityScheduleJobs implements ApplicationScheduleJobs.Handler {
    public static final String TYPE = "capability.call";
    private static final Set<String> PERMISSIONS =
            Set.of("schedules:execute", "tasks:create", "tasks:read");
    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final ObjectMapper json;
    private final TenantGovernance governance;
    private final ObjectProvider<ApplicationSchedules> schedules;
    private final ObjectProvider<ExecutionAdmissions> admissions;
    private final List<CapabilityScheduleRegistration> registrations;

    public CapabilityScheduleJobs(
            JdbcTemplate db,
            ApiAccess access,
            ApiTasks tasks,
            ObjectMapper json,
            TenantGovernance governance,
            ObjectProvider<ApplicationSchedules> schedules,
            ObjectProvider<ExecutionAdmissions> admissions,
            List<CapabilityScheduleRegistration> registrations) {
        this(db, access, tasks, json, governance, schedules, admissions, registrations, List.of());
    }

    @org.springframework.beans.factory.annotation.Autowired
    public CapabilityScheduleJobs(
            JdbcTemplate db,
            ApiAccess access,
            ApiTasks tasks,
            ObjectMapper json,
            TenantGovernance governance,
            ObjectProvider<ApplicationSchedules> schedules,
            ObjectProvider<ExecutionAdmissions> admissions,
            List<CapabilityScheduleRegistration> registrations,
            List<CapabilityScheduleRegistration.Provider> providers) {
        var combined = new ArrayList<>(registrations);
        for (var provider : providers) combined.addAll(provider.registrations());
        registrations = combined;
        if (registrations.size() > 256)
            throw new IllegalArgumentException("too many capability schedule registrations");
        this.db = db;
        this.access = access;
        this.tasks = tasks;
        this.json = json;
        this.governance = governance;
        this.schedules = schedules;
        this.admissions = admissions;
        this.registrations = List.copyOf(registrations);
        var ids = new HashSet<String>();
        for (var r : registrations) {
            var c = r.contract();
            try {
                descriptor(c);
            } catch (ApiProblem invalid) {
                throw new IllegalArgumentException("invalid capability schedule registration");
            }
            if (!ids.add(identity(c)))
                throw new IllegalArgumentException("duplicate capability schedule registration");
        }
    }

    @Override
    public String type() {
        return TYPE;
    }

    private String identity(CapabilityScheduleRegistration.Contract c) {
        return c.clientId()
                + "\n"
                + c.jobKey()
                + "\n"
                + c.businessTenant()
                + "\n"
                + c.businessSubject();
    }

    private String fingerprint(CapabilityScheduleRegistration.Contract c) {
        var v = new TreeMap<String, Object>();
        v.put("identity", identity(c));
        v.put("capability", c.capabilityId() + "@" + c.capabilityVersion());
        v.put("revision", c.revision());
        v.put("features", new TreeSet<>(c.requiredFeatures()));
        v.put("deadline", c.deadlineSeconds() == null ? 0 : c.deadlineSeconds());
        return ApiAccess.hash(json.valueToTree(v).toString());
    }

    private ApplicationScheduleJobs.Descriptor descriptor(
            CapabilityScheduleRegistration.Contract c) {
        var d = access.definition(c.capabilityId(), c.capabilityVersion(), true);
        return new ApplicationScheduleJobs.Descriptor(
                c.jobKey(),
                TYPE,
                1,
                c.clientId(),
                c.businessTenant(),
                c.businessSubject(),
                c.label(),
                d.capability().inputSchema(),
                c.capabilityId(),
                c.capabilityVersion(),
                true);
    }

    private CapabilityScheduleRegistration registration(ApplicationScheduleJobs.Descriptor d) {
        return registrations.stream()
                .filter(
                        r -> {
                            var c = r.contract();
                            return c.enabled()
                                    && c.clientId().equals(d.clientId())
                                    && c.jobKey().equals(d.jobKey())
                                    && c.businessTenant().equals(d.businessTenant())
                                    && c.businessSubject().equals(d.businessSubject());
                        })
                .findFirst()
                .orElseThrow(() -> new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED"));
    }

    private ApiAccess.Principal authorize(CapabilityScheduleRegistration r) {
        var c = r.contract();
        var p = r.authenticate();
        if (!c.enabled()
                || !c.clientId().equals(p.clientId())
                || !c.businessTenant().equals(p.businessTenant())
                || !c.businessSubject().equals(p.businessSubject()))
            throw new ApiProblem(403, "SCHEDULE_IDENTITY_DENIED");
        for (var permission : PERMISSIONS) access.requireKey(p, permission);
        access.requireBusinessCreation(p);
        access.requireGrant(
                access.lockedClient(p.clientId()), c.capabilityId(), c.capabilityVersion());
        return p;
    }

    @Override
    public List<ApplicationScheduleJobs.Descriptor> jobs(String client) {
        var result = new ArrayList<ApplicationScheduleJobs.Descriptor>();
        for (var r : registrations)
            if (r.contract().clientId().equals(client) && r.contract().enabled()) {
                try {
                    governance.tenant(
                            ApiAccess.tenant(client),
                            () -> {
                                authorize(r);
                                return null;
                            });
                    result.add(descriptor(r.contract()));
                } catch (ApiProblem denied) {
                    /* only this registration is unavailable */
                }
            }
        return List.copyOf(result);
    }

    @Override
    public ApplicationScheduleJobs.Descriptor resolve(
            String client, String key, String tenant, String subject) {
        var r =
                registrations.stream()
                        .filter(
                                x -> {
                                    var c = x.contract();
                                    return c.enabled()
                                            && c.clientId().equals(client)
                                            && c.jobKey().equals(key)
                                            && c.businessTenant().equals(tenant)
                                            && c.businessSubject().equals(subject);
                                })
                        .findFirst()
                        .orElseThrow(() -> new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED"));
        return descriptor(r.contract());
    }

    @Override
    public JsonNode freeze(ApplicationScheduleJobs.Descriptor d, JsonNode input) {
        var r = registration(d);
        var c = r.contract();
        var p = authorize(r);
        var definition = access.definition(c.capabilityId(), c.capabilityVersion(), true);
        var frozen = json.createObjectNode();
        frozen.put("registration", identity(c));
        frozen.put("registration_hash", fingerprint(c));
        frozen.put("client", p.clientId());
        frozen.put("key", p.keyId());
        frozen.put("tenant", p.businessTenant());
        frozen.put("subject", p.businessSubject());
        frozen.put("job_key", c.jobKey());
        frozen.put("capability", c.capabilityId());
        frozen.put("version", c.capabilityVersion());
        frozen.put("protocol", definition.protocolVersion());
        frozen.put("definition_hash", ApiAccess.hash(json.valueToTree(definition).toString()));
        frozen.put("input_hash", ApiAccess.hash(input.toString()));
        frozen.set("permissions", json.valueToTree(new TreeSet<>(PERMISSIONS)));
        frozen.set("features", json.valueToTree(new TreeSet<>(c.requiredFeatures())));
        if (c.deadlineSeconds() != null) frozen.put("deadline", c.deadlineSeconds());
        // Validate the complete typed Task request too (protocol/features/deadline), without
        // admitting a task.
        request(frozen, input);
        if (definition.protocolVersion() == 1
                && (!c.requiredFeatures().isEmpty() || c.deadlineSeconds() != null))
            throw new ApiProblem(400, "SCHEDULE_PROTOCOL_INVALID");
        if (definition.protocolVersion() == 2
                && !definition.agentTaskPolicy().features().containsAll(c.requiredFeatures()))
            throw new ApiProblem(422, "FEATURE_UNSUPPORTED");
        if (c.deadlineSeconds() != null
                && c.deadlineSeconds()
                        > Math.min(
                                access.client(p.clientId()).maxTaskSeconds(),
                                definition.capability().deadlineSeconds()))
            throw new ApiProblem(422, "TASK_DEADLINE_TOO_LARGE");
        return frozen;
    }

    private ApiTasks.Request request(JsonNode f, JsonNode input) {
        var body = json.createObjectNode();
        body.put("capability_id", f.path("capability").asText());
        body.put("capability_version", f.path("version").asText());
        body.set("input", input);
        if (f.path("protocol").asInt() == 2) {
            body.set("required_features", f.path("features"));
            if (f.has("deadline")) body.set("deadline_seconds", f.get("deadline"));
        }
        return tasks.request(body, f.path("protocol").asInt());
    }

    private JsonNode storedInput(Map<String, Object> schedule, JsonNode frozen) {
        try {
            var input = json.readTree((String) schedule.get("job_input_json"));
            if (input == null
                    || !ApiAccess.hash(input.toString()).equals(frozen.path("input_hash").asText()))
                throw new ApiProblem(409, "SCHEDULE_INPUT_IDENTITY_DENIED");
            return input;
        } catch (java.io.IOException invalid) {
            throw new ApiProblem(409, "SCHEDULE_INPUT_IDENTITY_DENIED");
        }
    }

    /** No locks, secret reads or rate consumption: safe under an existing session lock. */
    @Override
    public boolean current(JsonNode f) {
        try {
            var registration =
                    registrations.stream()
                            .filter(
                                    r ->
                                            identity(r.contract())
                                                    .equals(f.path("registration").asText()))
                            .findFirst()
                            .orElse(null);
            if (registration == null
                    || !registration.contract().enabled()
                    || !fingerprint(registration.contract())
                            .equals(f.path("registration_hash").asText())) return false;
            var c = registration.contract();
            if (!access.businessCreationAllowed(
                    new ApiAccess.Principal(
                            c.clientId(),
                            f.path("key").asText(),
                            PERMISSIONS,
                            c.businessTenant(),
                            c.businessSubject()))) return false;
            var owner = access.client(c.clientId());
            if (!owner.enabled()
                    || !owner.grants().contains(c.capabilityId() + "@" + c.capabilityVersion())
                    || !owner.scopes().containsAll(PERMISSIONS)) return false;
            access.requireGrant(owner, c.capabilityId(), c.capabilityVersion());
            var keys =
                    db.queryForList(
                            "SELECT scopes_json FROM agent_api_key WHERE key_id=? AND client_id=?"
                                    + " AND revoked=FALSE AND expires_at>?",
                            f.path("key").asText(),
                            c.clientId(),
                            org.streamagent.infrastructure.persistence.DatabaseClock.now(db));
            if (keys.size() != 1) return false;
            var permissions = new HashSet<String>();
            json.readTree((String) keys.getFirst().get("scopes_json"))
                    .forEach(n -> permissions.add(n.asText()));
            if (!permissions.containsAll(PERMISSIONS)
                    || !f.path("permissions").equals(json.valueToTree(new TreeSet<>(PERMISSIONS))))
                return false;
            var definition = access.definition(c.capabilityId(), c.capabilityVersion(), true);
            return f.path("definition_hash")
                    .asText()
                    .equals(ApiAccess.hash(json.valueToTree(definition).toString()));
        } catch (RuntimeException | java.io.IOException unavailable) {
            return false;
        }
    }

    @Override
    public void execute(ApplicationScheduleJobs.Selection selection) {
        try {
            dispatch(selection);
        } catch (ApiProblem rejected) {
            if (Set.of(
                            "QUEUE_LIMITED",
                            "EXECUTION_QUEUE_LIMITED",
                            "RATE_LIMITED",
                            "REQUEST_LIMITED",
                            "BUSINESS_TENANT_RATE_LIMITED",
                            "BUSINESS_SUBJECT_RATE_LIMITED",
                            "BUSINESS_TENANT_QUEUE_LIMITED",
                            "BUSINESS_SUBJECT_QUEUE_LIMITED")
                    .contains(rejected.code)) {
                // The admission transaction has rolled back: preserve the existing schedule's
                // failed receipt/backoff without admitting a Task or inventing another retry queue.
                try {
                    backoff(selection, rejected.code);
                } catch (RuntimeException unavailable) {
                    rejected.addSuppressed(unavailable);
                }
            }
            throw rejected;
        }
    }

    private void backoff(ApplicationScheduleJobs.Selection selection, String code) {
        governance.tenant(
                ApiAccess.tenant(selection.client()),
                () -> {
                    access.lockedClient(selection.client());
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    selection.client(),
                                    selection.schedule());
                    if (rows.isEmpty()) return null;
                    var s = rows.getFirst();
                    if (!Boolean.TRUE.equals(s.get("enabled"))
                            || ((Number) s.get("deleted_at")).longValue() > 0
                            || ((Number) s.get("revision")).longValue() != selection.revision()
                            || ((Number) s.get("next_run_at")).longValue() != selection.dueAt()
                            || !TYPE.equals(s.get("job_type"))
                            || s.get("active_run") != null) return null;
                    JsonNode f;
                    try {
                        f = json.readTree((String) s.get("job_authority_json"));
                    } catch (Exception invalid) {
                        return null;
                    }
                    if (!current(f)) return null;
                    var r =
                            registrations.stream()
                                    .filter(
                                            x ->
                                                    identity(x.contract())
                                                            .equals(
                                                                    f.path("registration")
                                                                            .asText()))
                                    .findFirst()
                                    .orElseThrow();
                    var p = authorize(r);
                    if (!p.keyId().equals(f.path("key").asText())) return null;
                    var lease =
                            schedules
                                    .getIfAvailable()
                                    .claimInvocation(
                                            p,
                                            List.of(selection.jobKey()),
                                            UUID.randomUUID().toString());
                    if (!lease.containsKey("run_id")) return null;
                    if (!selection.schedule().equals(lease.get("schedule_id")))
                        throw new ApiProblem(409, "SCHEDULE_SELECTION_CHANGED");
                    schedules
                            .getIfAvailable()
                            .updateRun(
                                    p,
                                    (String) lease.get("run_id"),
                                    (String) lease.get("lease_token"),
                                    false,
                                    false,
                                    code);
                    return null;
                });
    }

    private void dispatch(ApplicationScheduleJobs.Selection selection) {
        governance.tenant(
                ApiAccess.tenant(selection.client()),
                () -> {
                    access.lockedClient(selection.client());
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    selection.client(),
                                    selection.schedule());
                    if (rows.isEmpty()) return null;
                    var s = rows.getFirst();
                    if (!Boolean.TRUE.equals(s.get("enabled"))
                            || ((Number) s.get("deleted_at")).longValue() > 0
                            || ((Number) s.get("revision")).longValue() != selection.revision()
                            || ((Number) s.get("next_run_at")).longValue() != selection.dueAt()
                            || !TYPE.equals(s.get("job_type"))
                            || s.get("active_run") != null) return null;
                    JsonNode f;
                    try {
                        f = json.readTree((String) s.get("job_authority_json"));
                    } catch (Exception invalid) {
                        throw new ApiProblem(409, "SCHEDULE_AUTHORITY_INVALID");
                    }
                    if (!current(f)) throw new ApiProblem(403, "SCHEDULE_AUTHORITY_REVOKED");
                    var d =
                            new ApplicationScheduleJobs.Descriptor(
                                    (String) s.get("job_key"),
                                    TYPE,
                                    1,
                                    selection.client(),
                                    (String) s.get("business_tenant"),
                                    (String) s.get("business_subject"),
                                    "dispatch",
                                    json.createObjectNode().put("type", "object"),
                                    f.path("capability").asText(),
                                    f.path("version").asText(),
                                    true);
                    var p = authorize(registration(d));
                    if (!p.keyId().equals(f.path("key").asText()))
                        throw new ApiProblem(403, "SCHEDULE_IDENTITY_CHANGED");
                    // A queued/running/uncertain earlier slot must settle before another invocation
                    // is admitted.
                    if (!db.queryForList(
                                    "SELECT st.task_id FROM agent_schedule_task st JOIN"
                                        + " agent_api_task t ON t.task_id=st.task_id JOIN agent_run"
                                        + " r ON r.run_id=t.run_id WHERE st.client_id=? AND"
                                        + " st.schedule_id=? AND (r.status IN"
                                        + " ('CREATED','RUNNING','RECOVERY_REQUIRED') OR"
                                        + " EXISTS(SELECT 1 FROM agent_tool_call w WHERE"
                                        + " w.run_id=r.run_id AND w.is_write=1 AND (w.status IN"
                                        + " ('STARTED','UNKNOWN') OR (w.status='COMPLETED' AND"
                                        + " r.status IN ('FAILED','CANCELLED'))))) LIMIT 1",
                                    selection.client(),
                                    selection.schedule())
                            .isEmpty()) return null;
                    var lease =
                            schedules
                                    .getIfAvailable()
                                    .claimInvocation(
                                            p,
                                            List.of(selection.jobKey()),
                                            UUID.randomUUID().toString());
                    if (!lease.containsKey("run_id")) return null;
                    if (!selection.schedule().equals(lease.get("schedule_id")))
                        throw new ApiProblem(409, "SCHEDULE_SELECTION_CHANGED");
                    String slot =
                            ApiAccess.hash(
                                    selection.client()
                                            + "\n"
                                            + selection.schedule()
                                            + "\n"
                                            + selection.revision()
                                            + "\n"
                                            + selection.dueAt());
                    var task =
                            tasks.submitSchedule(
                                    p,
                                    slot,
                                    request(f, storedInput(s, f)),
                                    f.path("protocol").asInt());
                    String taskId = (String) task.get("id"),
                            run = (String) task.get("run_id"),
                            scheduleRun = (String) lease.get("run_id");
                    if (run == null)
                        run =
                                db.queryForObject(
                                        "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                        String.class,
                                        taskId);
                    String scope =
                            ApiAccess.hash(
                                    selection.client()
                                            + "\n"
                                            + p.businessTenant()
                                            + "\n"
                                            + p.businessSubject());
                    db.update(
                            "INSERT INTO"
                                + " agent_schedule_task(task_id,schedule_run_id,client_id,schedule_id,schedule_revision,scheduled_at,scope_key,authority_json)"
                                + " VALUES(?,?,?,?,?,?,?,?)",
                            taskId,
                            scheduleRun,
                            selection.client(),
                            selection.schedule(),
                            selection.revision(),
                            selection.dueAt(),
                            scope,
                            f.toString());
                    admissions
                            .getIfAvailable()
                            .bind(
                                    new ExecutionAdmissions.Binding(
                                            run, "schedule", taskId, scope, selection.revision()));
                    schedules
                            .getIfAvailable()
                            .updateRun(
                                    p,
                                    scheduleRun,
                                    (String) lease.get("lease_token"),
                                    false,
                                    true,
                                    "TASK_ACCEPTED");
                    return null;
                });
    }
}
