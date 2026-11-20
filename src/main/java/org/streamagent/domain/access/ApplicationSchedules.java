package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;

/**
 * Central fixed-delay clock. External executors pull leases; no arbitrary URLs or commands are
 * stored.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ApplicationSchedules {
    @org.springframework.beans.factory.annotation.Value("${agent.schedules.wheel.enabled:true}")
    private boolean wheelEnabled = true;

    @org.springframework.beans.factory.annotation.Value("${agent.local-execution.admit-after:0}")
    private long executionFloor;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<ApplicationScheduleWheel> timingWheel;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ApplicationScheduleJobs jobs;

    private ApplicationScheduleJobs jobs() {
        if (jobs == null) throw new ApiProblem(503, "SCHEDULE_REGISTRY_UNAVAILABLE");
        return jobs;
    }

    static final long LEASE_MS = 90000;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ApiAccess access;
    private final AdminAudit audit;

    public ApplicationSchedules(
            JdbcTemplate db, TransactionTemplate tx, ApiAccess access, AdminAudit audit) {
        this.db = db;
        this.tx = tx;
        this.access = access;
        this.audit = audit;
    }

    public record Configuration(
            long revision,
            String jobKey,
            String businessTenant,
            String businessSubject,
            boolean enabled,
            int intervalSeconds,
            long nextRunAt,
            String onUnknown) {
        public Configuration(
                long revision,
                String jobKey,
                String businessTenant,
                String businessSubject,
                boolean enabled,
                int intervalSeconds,
                long nextRunAt) {
            this(
                    revision,
                    jobKey,
                    businessTenant,
                    businessSubject,
                    enabled,
                    intervalSeconds,
                    nextRunAt,
                    "BLOCK");
        }

        public Configuration {
            if (onUnknown == null) onUnknown = "BLOCK";
            if (revision < 0
                    || jobKey == null
                    || !jobKey.matches("[A-Za-z0-9_.:/=-]{1,128}")
                    || businessTenant == null
                    || businessTenant.length() > 128
                    || businessSubject == null
                    || businessSubject.length() > 256
                    || intervalSeconds < 30
                    || intervalSeconds > 2592000
                    || nextRunAt < 0
                    || !Set.of("BLOCK", "ADVANCE").contains(onUnknown))
                throw new ApiProblem(400, "INVALID_SCHEDULE");
        }
    }

    private long now() {
        return DatabaseClock.now(db);
    }

    private void lock(String client) {
        access.lockedClient(client);
    }

    private static void id(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_.-]{1,64}"))
            throw new ApiProblem(400, "INVALID_SCHEDULE");
    }

    public Map<String, Object> save(String client, String id, Configuration c, String actor) {
        id(id);
        return tx.execute(
                t -> {
                    lock(client);
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    client,
                                    id);
                    long revision =
                            rows.isEmpty()
                                    ? 0
                                    : ((Number) rows.getFirst().get("revision")).longValue();
                    if (!rows.isEmpty()
                            && ((Number) rows.getFirst().get("deleted_at")).longValue() > 0)
                        throw new ApiProblem(409, "SCHEDULE_DELETED");
                    if (revision != c.revision()) throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (rows.isEmpty()) {
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_application_schedule WHERE"
                                                + " client_id=?",
                                        Integer.class,
                                        client)
                                >= 64) throw new ApiProblem(429, "SCHEDULE_LIMITED");
                        db.update(
                                "INSERT INTO"
                                    + " agent_application_schedule(client_id,schedule_id,revision,job_key,business_tenant,business_subject,enabled,interval_seconds,next_run_at,on_unknown)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                                client,
                                id,
                                1,
                                c.jobKey(),
                                c.businessTenant(),
                                c.businessSubject(),
                                c.enabled(),
                                c.intervalSeconds(),
                                c.nextRunAt() == 0 ? now() : c.nextRunAt(),
                                c.onUnknown());
                    } else {
                        var previous = rows.getFirst();
                        if (!c.jobKey().equals(previous.get("job_key"))
                                || !c.businessTenant().equals(previous.get("business_tenant"))
                                || !c.businessSubject().equals(previous.get("business_subject")))
                            throw new ApiProblem(409, "SCHEDULE_IDENTITY_IMMUTABLE");
                        if (previous.get("active_run") != null
                                && c.nextRunAt()
                                        != ((Number) previous.get("next_run_at")).longValue())
                            throw new ApiProblem(409, "SCHEDULE_RUN_ACTIVE");
                        db.update(
                                "UPDATE agent_application_schedule SET"
                                    + " revision=revision+1,enabled=?,interval_seconds=?,next_run_at=?,on_unknown=?"
                                    + " WHERE client_id=? AND schedule_id=?",
                                c.enabled(),
                                c.intervalSeconds(),
                                c.nextRunAt(),
                                c.onUnknown(),
                                client,
                                id);
                    }
                    db.update(
                            "DELETE FROM agent_application_schedule_due WHERE client_id=? AND"
                                    + " schedule_id=?",
                            client,
                            id);
                    wakeWheel();
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "schedule_saved",
                            Map.of(
                                    "schedule_id",
                                    id,
                                    "revision",
                                    revision + 1,
                                    "enabled",
                                    c.enabled(),
                                    "on_unknown",
                                    c.onUnknown()));
                    return view(client, id);
                });
    }

    /**
     * Retain foreign-key parents and immutable execution receipts; remove only configuration
     * visibility.
     */
    public Map<String, Object> delete(String client, String id, long revision, String actor) {
        id(id);
        return tx.execute(
                t -> {
                    lock(client);
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    client,
                                    id);
                    if (rows.isEmpty()) throw new ApiProblem(404, "SCHEDULE_NOT_FOUND");
                    var row = rows.getFirst();
                    if (((Number) row.get("deleted_at")).longValue() > 0)
                        return Map.of(
                                "deleted", true, "schedule_id", id, "history_preserved", true);
                    if (((Number) row.get("revision")).longValue() != revision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_application_schedule_run WHERE"
                                            + " client_id=? AND schedule_id=? AND status IN"
                                            + " ('CREATED','RUNNING') AND lease_until>?",
                                    Integer.class,
                                    client,
                                    id,
                                    now())
                            > 0) throw new ApiProblem(409, "SCHEDULE_RUN_ACTIVE");
                    db.update(
                            "UPDATE agent_application_schedule SET"
                                    + " enabled=FALSE,deleted_at=?,revision=revision+1 WHERE"
                                    + " client_id=? AND schedule_id=?",
                            now(),
                            client,
                            id);
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "schedule_deleted",
                            Map.of(
                                    "schedule_id",
                                    id,
                                    "job_key",
                                    row.get("job_key"),
                                    "history_preserved",
                                    true,
                                    "revision",
                                    revision + 1));
                    wakeWheel();
                    return Map.of("deleted", true, "schedule_id", id, "history_preserved", true);
                });
    }

    public Map<String, Object> list(String client) {
        access.client(client);
        return Map.of(
                "items",
                db
                        .queryForList(
                                "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                        + " deleted_at=0 ORDER BY schedule_id",
                                client)
                        .stream()
                        .map(ApplicationSchedules::lower)
                        .toList());
    }

    public Map<String, Object> view(String client, String id) {
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                + " schedule_id=?",
                        client,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "SCHEDULE_NOT_FOUND");
        var v = lower(rows.getFirst());
        v.put(
                "runs",
                db
                        .queryForList(
                                "SELECT"
                                    + " run_id,job_key,status,code,created_at,finished_at,lease_until,completed_late_at"
                                    + " FROM agent_application_schedule_run WHERE client_id=? AND"
                                    + " schedule_id=? ORDER BY created_at DESC,run_id LIMIT 50",
                                client,
                                id)
                        .stream()
                        .map(ApplicationSchedules::lower)
                        .toList());
        return v;
    }

    public Map<String, Object> claim(ApiAccess.Principal caller, List<String> jobs) {
        return claim(caller, jobs, UUID.randomUUID().toString());
    }

    public Map<String, Object> claim(ApiAccess.Principal caller, List<String> jobs, String token) {
        return claim(caller, jobs, token, false);
    }

    Map<String, Object> claimInvocation(
            ApiAccess.Principal caller, List<String> jobs, String token) {
        return claim(caller, jobs, token, true);
    }

    private Map<String, Object> claim(
            ApiAccess.Principal caller, List<String> jobs, String token, boolean invocation) {
        if (token == null || !token.matches("[a-f0-9-]{36}"))
            throw new ApiProblem(400, "INVALID_CLAIM_TOKEN");
        if (jobs == null
                || jobs.isEmpty()
                || jobs.size() > 64
                || jobs.stream().anyMatch(x -> x == null || !x.matches("[A-Za-z0-9_.:/=-]{1,128}")))
            throw new ApiProblem(400, "INVALID_SCHEDULE_JOBS");
        return tx.execute(
                t -> {
                    access.requireKey(caller, "schedules:execute");
                    lock(caller.clientId());
                    access.requireBusinessCreation(caller);
                    long now = now();
                    var replay =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule_run WHERE client_id=?"
                                            + " AND lease_hash=?",
                                    caller.clientId(),
                                    ApiAccess.hash(token));
                    if (!replay.isEmpty()) {
                        var r = replay.getFirst();
                        access.requireBusinessScope(
                                caller,
                                (String) r.get("business_tenant"),
                                (String) r.get("business_subject"),
                                "SCHEDULE_RUN_NOT_FOUND");
                        if (!"RUNNING".equals(r.get("status"))
                                || ((Number) r.get("lease_until")).longValue() <= now
                                || !jobs.contains(r.get("job_key")))
                            throw new ApiProblem(409, "SCHEDULE_LEASE_LOST");
                        return Map.of(
                                "run_id",
                                r.get("run_id"),
                                "schedule_id",
                                r.get("schedule_id"),
                                "job_key",
                                r.get("job_key"),
                                "lease_token",
                                token,
                                "lease_until",
                                r.get("lease_until"),
                                "lease_remaining_ms",
                                ((Number) r.get("lease_until")).longValue() - now);
                    }
                    // At most 64 schedules per client. Lock them before pruning run history,
                    // matching receipt/reconciliation order even for another business scope.
                    var schedules =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=?"
                                            + " ORDER BY next_run_at,schedule_id FOR UPDATE",
                                    caller.clientId());
                    db.update(
                            "DELETE FROM agent_application_schedule_run WHERE client_id=? AND"
                                    + " status IN ('COMPLETED','FAILED','RECONCILED') AND"
                                    + " finished_at<?"
                                    + (executionFloor > 0
                                            ? " AND created_at>" + executionFloor
                                            : ""),
                            caller.clientId(),
                            now - 7L * 86400000);
                    for (var s : schedules) {
                        boolean durable = Boolean.TRUE.equals(s.get("durable_invocation"));
                        if (durable != invocation || ((Number) s.get("deleted_at")).longValue() > 0)
                            continue;
                        if (!Objects.equals(caller.businessTenant(), s.get("business_tenant"))
                                || !Objects.equals(
                                        caller.businessSubject(), s.get("business_subject")))
                            continue;
                        String id = (String) s.get("schedule_id");
                        if (s.get("active_run") != null) {
                            expire(s, now);
                            // ADVANCE starts a fresh fixed delay, never immediate redelivery.
                            continue;
                        }
                        if (!(Boolean.TRUE.equals(s.get("enabled"))
                                        || s.get("enabled") instanceof Number n
                                                && n.intValue() == 1)
                                || ((Number) s.get("next_run_at")).longValue() > now
                                || !jobs.contains(s.get("job_key"))) continue;
                        if (wheelEnabled
                                && db.queryForObject(
                                                "SELECT COUNT(*) FROM"
                                                        + " agent_application_schedule_due WHERE"
                                                        + " client_id=? AND schedule_id=? AND"
                                                        + " schedule_revision=? AND due_at=?",
                                                Integer.class,
                                                caller.clientId(),
                                                id,
                                                s.get("revision"),
                                                s.get("next_run_at"))
                                        == 0) continue;
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_application_schedule_run WHERE"
                                                + " client_id=?",
                                        Integer.class,
                                        caller.clientId())
                                >= 100000) throw new ApiProblem(429, "SCHEDULE_HISTORY_LIMITED");
                        String run = UUID.randomUUID().toString(), lease = token;
                        long until = now + LEASE_MS;
                        db.update(
                                "INSERT INTO"
                                    + " agent_application_schedule_run(run_id,client_id,schedule_id,business_tenant,business_subject,job_key,lease_hash,lease_until,status,created_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                                run,
                                caller.clientId(),
                                id,
                                caller.businessTenant(),
                                caller.businessSubject(),
                                s.get("job_key"),
                                ApiAccess.hash(lease),
                                until,
                                "RUNNING",
                                now);
                        if (invocation)
                            db.update(
                                    "UPDATE agent_application_schedule_run SET"
                                        + " schedule_revision=?,scheduled_at=?,job_authority_json=?"
                                        + " WHERE run_id=?",
                                    s.get("revision"),
                                    s.get("next_run_at"),
                                    s.get("job_authority_json"),
                                    run);
                        db.update(
                                "UPDATE agent_application_schedule SET active_run=? WHERE"
                                        + " client_id=? AND schedule_id=?",
                                run,
                                caller.clientId(),
                                id);
                        db.update(
                                "DELETE FROM agent_application_schedule_due WHERE client_id=? AND"
                                        + " schedule_id=?",
                                caller.clientId(),
                                id);
                        return Map.of(
                                "run_id",
                                run,
                                "schedule_id",
                                id,
                                "job_key",
                                s.get("job_key"),
                                "lease_token",
                                lease,
                                "lease_until",
                                until,
                                "lease_remaining_ms",
                                LEASE_MS);
                    }
                    return Map.of("empty", true);
                });
    }

    public Map<String, Object> updateRun(
            ApiAccess.Principal caller,
            String id,
            String lease,
            boolean heartbeat,
            Boolean success,
            String code) {
        var result =
                tx.execute(
                        t -> {
                            access.requireControlPlaneKey(caller, "schedules:execute");
                            var scheduleIds =
                                    db.queryForList(
                                            "SELECT schedule_id FROM agent_application_schedule_run"
                                                    + " WHERE run_id=? AND client_id=?",
                                            String.class,
                                            id,
                                            caller.clientId());
                            if (scheduleIds.isEmpty())
                                throw new ApiProblem(404, "SCHEDULE_RUN_NOT_FOUND");
                            // All receipt, expiry and operator paths lock schedule before run.
                            var s =
                                    db.queryForMap(
                                            "SELECT * FROM agent_application_schedule WHERE"
                                                    + " client_id=? AND schedule_id=? FOR UPDATE",
                                            caller.clientId(),
                                            scheduleIds.getFirst());
                            var rows =
                                    db.queryForList(
                                            "SELECT * FROM agent_application_schedule_run WHERE"
                                                    + " run_id=? AND client_id=? FOR UPDATE",
                                            id,
                                            caller.clientId());
                            if (rows.isEmpty()) throw new ApiProblem(404, "SCHEDULE_RUN_NOT_FOUND");
                            var r = rows.getFirst();
                            access.requireBusinessScope(
                                    caller,
                                    (String) r.get("business_tenant"),
                                    (String) r.get("business_subject"),
                                    "SCHEDULE_RUN_NOT_FOUND");
                            if (lease == null || !ApiAccess.hash(lease).equals(r.get("lease_hash")))
                                throw new ApiProblem(409, "SCHEDULE_LEASE_LOST");
                            if (!heartbeat && "RECONCILED".equals(r.get("status"))) {
                                audit.record(
                                        caller.keyId(),
                                        ApiAccess.tenant(caller.clientId()),
                                        "",
                                        "schedule_receipt_rejected",
                                        Map.of("run_id", id, "reason", "OPERATOR_RECONCILED"));
                                // Throw after commit so the rejection audit survives the 409.
                                return Map.<String, Object>of("status", "RECONCILED");
                            }
                            if (!heartbeat
                                    && Set.of("COMPLETED", "FAILED").contains(r.get("status"))) {
                                if (!Objects.equals(r.get("code"), code)
                                        || !Objects.equals(
                                                "COMPLETED".equals(r.get("status")), success))
                                    throw new ApiProblem(409, "SCHEDULE_RECEIPT_CONFLICT");
                                return receipt(r);
                            }
                            long now = now();
                            boolean expired =
                                    "RUNNING".equals(r.get("status"))
                                            && ((Number) r.get("lease_until")).longValue() <= now;
                            boolean late =
                                    expired
                                            || ("UNKNOWN".equals(r.get("status"))
                                                    && ("EXECUTOR_OFFLINE".equals(r.get("code"))
                                                            || "EXECUTOR_LEASE_EXPIRED"
                                                                    .equals(r.get("code"))));
                            if (heartbeat) {
                                if (!"RUNNING".equals(r.get("status")) || expired)
                                    throw new ApiProblem(409, "SCHEDULE_LEASE_LOST");
                                db.update(
                                        "UPDATE agent_application_schedule_run SET lease_until=?"
                                                + " WHERE run_id=?",
                                        now + LEASE_MS,
                                        id);
                                return Map.<String, Object>of(
                                        "status",
                                        "RUNNING",
                                        "lease_until",
                                        now + LEASE_MS,
                                        "lease_remaining_ms",
                                        LEASE_MS);
                            }
                            if (!"RUNNING".equals(r.get("status")) && !late)
                                throw new ApiProblem(409, "SCHEDULE_LEASE_LOST");
                            if (success == null
                                    || code == null
                                    || !code.matches("[A-Z][A-Z0-9_]{0,63}"))
                                throw new ApiProblem(400, "INVALID_SCHEDULE_RECEIPT");
                            // Only the run still occupying active_run may change the schedule or
                            // due marker.
                            Long next = finishActive(s, id, now, success);
                            String status = success ? "COMPLETED" : "FAILED";
                            long lateAt = late ? now : 0;
                            db.update(
                                    "UPDATE agent_application_schedule_run SET"
                                        + " status=?,code=?,finished_at=?,completed_late_at=?,receipt_next_run_at=?"
                                        + " WHERE run_id=?",
                                    status,
                                    code,
                                    now,
                                    lateAt,
                                    next,
                                    id);
                            if (late)
                                audit.record(
                                        caller.keyId(),
                                        ApiAccess.tenant(caller.clientId()),
                                        "",
                                        "schedule_completed_late",
                                        Map.of(
                                                "run_id",
                                                id,
                                                "schedule_id",
                                                r.get("schedule_id"),
                                                "success",
                                                success,
                                                "code",
                                                code));
                            r.put("status", status);
                            r.put("completed_late_at", lateAt);
                            r.put("receipt_next_run_at", next);
                            return receipt(r);
                        });
        if ("RECONCILED".equals(result.get("status")))
            throw new ApiProblem(409, "SCHEDULE_RUN_RECONCILED");
        return result;
    }

    private static Map<String, Object> receipt(Map<String, Object> run) {
        var result = new LinkedHashMap<String, Object>();
        result.put("status", run.get("status"));
        result.put("late", ((Number) run.get("completed_late_at")).longValue() > 0);
        if (run.get("receipt_next_run_at") != null)
            result.put("next_run_at", run.get("receipt_next_run_at"));
        return result;
    }

    private Long finishActive(Map<String, Object> s, String run, long now, boolean success) {
        if (!Objects.equals(run, s.get("active_run"))) return null;
        int failures = success ? 0 : Math.min(30, ((Number) s.get("failures")).intValue() + 1);
        long delay = ((Number) s.get("interval_seconds")).longValue() * 1000;
        if ("CRON".equals(s.get("schedule_type"))) {
            long floor =
                    success
                            ? now
                            : now + Math.min(1800000L, 30000L * (1L << Math.min(6, failures - 1)));
            return releaseActive(s, run, nextCron(s, floor), failures);
        }
        if (!success)
            delay = Math.max(delay, Math.min(1800000L, 30000L * (1L << Math.min(6, failures - 1))));
        return releaseActive(s, run, now + delay, failures);
    }

    private void advanceActive(Map<String, Object> s, String run, long now) {
        if (Objects.equals(run, s.get("active_run")))
            releaseActive(
                    s,
                    run,
                    "CRON".equals(s.get("schedule_type"))
                            ? nextCron(s, now)
                            : now + ((Number) s.get("interval_seconds")).longValue() * 1000,
                    ((Number) s.get("failures")).intValue());
    }

    private long nextCron(Map<String, Object> row, long after) {
        return ScheduleTiming.next(
                        new ScheduleTiming.Specification(
                                "CRON",
                                ((Number) row.get("interval_seconds")).intValue(),
                                (String) row.get("cron_expression"),
                                (String) row.get("timezone")),
                        after,
                        1)
                .getFirst();
    }

    /** Deployment descriptors are filtered by handler, current grants and exact business scope. */
    public Map<String, Object> supportedJobs(String client) {
        access.client(client);
        return Map.of("items", jobs().views(client));
    }

    public record Editable(
            long revision,
            String jobKey,
            String businessTenant,
            String businessSubject,
            boolean enabled,
            String scheduleType,
            int intervalSeconds,
            String cronExpression,
            String timezone,
            String onUnknown,
            String jobType,
            Integer schemaVersion,
            com.fasterxml.jackson.databind.JsonNode input) {
        public Editable(
                long revision,
                String jobKey,
                String businessTenant,
                String businessSubject,
                boolean enabled,
                String scheduleType,
                int intervalSeconds,
                String cronExpression,
                String timezone) {
            this(
                    revision,
                    jobKey,
                    businessTenant,
                    businessSubject,
                    enabled,
                    scheduleType,
                    intervalSeconds,
                    cronExpression,
                    timezone,
                    null);
        }

        public Editable(
                long revision,
                String jobKey,
                String businessTenant,
                String businessSubject,
                boolean enabled,
                String scheduleType,
                int intervalSeconds,
                String cronExpression,
                String timezone,
                String onUnknown) {
            this(
                    revision,
                    jobKey,
                    businessTenant,
                    businessSubject,
                    enabled,
                    scheduleType,
                    intervalSeconds,
                    cronExpression,
                    timezone,
                    onUnknown,
                    null,
                    null,
                    null);
        }
    }

    public Map<String, Object> preview(Editable c) {
        var timing = timing(c);
        return Map.of(
                "timezone",
                timing.timezone(),
                "dialect",
                "SPRING_SIX_FIELD",
                "next_runs",
                ScheduleTiming.next(timing, now(), 5));
    }

    private ScheduleTiming.Specification timing(Editable c) {
        return new ScheduleTiming.Specification(
                c.scheduleType(), c.intervalSeconds(), c.cronExpression(), c.timezone());
    }

    public Map<String, Object> configure(String client, String id, Editable c, String actor) {
        id(id);
        var timing = timing(c);
        // Validate future availability at write time as well as in preview.
        ScheduleTiming.next(timing, now(), 5);
        return tx.execute(
                t -> {
                    lock(client);
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    client,
                                    id);
                    if (rows.isEmpty() && c.enabled())
                        throw new ApiProblem(400, "NEW_SCHEDULE_MUST_BE_DISABLED");
                    boolean pausing = false;
                    if (!rows.isEmpty() && !c.enabled()) {
                        var old = rows.getFirst();
                        boolean enabledBefore =
                                Boolean.TRUE.equals(old.get("enabled"))
                                        || old.get("enabled") instanceof Number n
                                                && n.intValue() == 1;
                        pausing =
                                enabledBefore
                                        && Objects.equals(
                                                old.get("schedule_type"), c.scheduleType())
                                        && ((Number) old.get("interval_seconds")).intValue()
                                                == c.intervalSeconds()
                                        && Objects.equals(
                                                old.get("cron_expression"), c.cronExpression())
                                        && Objects.equals(old.get("timezone"), c.timezone())
                                        && (c.onUnknown() == null
                                                || Objects.equals(
                                                        old.get("on_unknown"), c.onUnknown()))
                                        && (c.jobType() == null
                                                || Objects.equals(old.get("job_type"), c.jobType()))
                                        && (c.schemaVersion() == null
                                                || ((Number) old.get("job_schema_version"))
                                                                .intValue()
                                                        == c.schemaVersion())
                                        && (c.input() == null
                                                || Objects.equals(
                                                        old.get("job_input_json") == null
                                                                ? "{}"
                                                                : old.get("job_input_json"),
                                                        c.input().toString()));
                    }
                    ApplicationScheduleJobs.Frozen frozen = null;
                    if (!pausing) {
                        frozen = jobs().freeze(client, c);
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_application_schedule WHERE"
                                            + " client_id=? AND schedule_id<>? AND job_key=? AND"
                                            + " business_tenant=? AND business_subject=? AND"
                                            + " deleted_at=0",
                                        Integer.class,
                                        client,
                                        id,
                                        c.jobKey(),
                                        c.businessTenant(),
                                        c.businessSubject())
                                > 0) throw new ApiProblem(409, "SCHEDULE_JOB_ALREADY_CONFIGURED");
                        var owner = access.client(client);
                        if (!owner.enabled() || !owner.scopes().contains("schedules:execute"))
                            throw new ApiProblem(403, "SCHEDULE_JOB_NOT_AUTHORIZED");
                        var scope =
                                new ApiAccess.Principal(
                                        client,
                                        "",
                                        Set.of(),
                                        c.businessTenant(),
                                        c.businessSubject());
                        access.requireBusinessCreation(scope);
                    }
                    long next;
                    if (rows.isEmpty()) next = ScheduleTiming.next(timing, now(), 1).getFirst();
                    else {
                        var old = rows.getFirst();
                        boolean changed =
                                !Objects.equals(old.get("schedule_type"), c.scheduleType())
                                        || ((Number) old.get("interval_seconds")).intValue()
                                                != c.intervalSeconds()
                                        || !Objects.equals(
                                                old.get("cron_expression"), c.cronExpression())
                                        || !Objects.equals(old.get("timezone"), c.timezone());
                        if (changed && old.get("active_run") != null)
                            throw new ApiProblem(409, "SCHEDULE_RUN_ACTIVE");
                        boolean wasEnabled =
                                Boolean.TRUE.equals(old.get("enabled"))
                                        || old.get("enabled") instanceof Number n
                                                && n.intValue() == 1;
                        next =
                                changed || (!wasEnabled && c.enabled())
                                        ? ScheduleTiming.next(timing, now(), 1).getFirst()
                                        : ((Number) old.get("next_run_at")).longValue();
                    }
                    String unknown =
                            c.onUnknown() != null
                                    ? c.onUnknown()
                                    : rows.isEmpty()
                                            ? "BLOCK"
                                            : (String) rows.getFirst().get("on_unknown");
                    save(
                            client,
                            id,
                            new Configuration(
                                    c.revision(),
                                    c.jobKey(),
                                    c.businessTenant(),
                                    c.businessSubject(),
                                    c.enabled(),
                                    c.intervalSeconds(),
                                    next,
                                    unknown),
                            actor);
                    db.update(
                            "UPDATE agent_application_schedule SET"
                                + " schedule_type=?,cron_expression=?,timezone=? WHERE client_id=?"
                                + " AND schedule_id=?",
                            c.scheduleType(),
                            c.cronExpression(),
                            c.timezone(),
                            client,
                            id);
                    if (frozen != null) {
                        var d = frozen.descriptor();
                        if (!rows.isEmpty()
                                && !Objects.equals(rows.getFirst().get("job_type"), d.jobType()))
                            throw new ApiProblem(409, "SCHEDULE_IDENTITY_IMMUTABLE");
                        if (!rows.isEmpty()
                                && rows.getFirst().get("active_run") != null
                                && (!Objects.equals(
                                                rows.getFirst().get("job_input_json"),
                                                frozen.input().toString())
                                        || !Objects.equals(
                                                rows.getFirst().get("job_authority_json"),
                                                frozen.authority().toString())))
                            throw new ApiProblem(409, "SCHEDULE_RUN_ACTIVE");
                        db.update(
                                "UPDATE agent_application_schedule SET"
                                    + " job_type=?,job_schema_version=?,job_input_json=?,job_authority_json=?,durable_invocation=?"
                                    + " WHERE client_id=? AND schedule_id=?",
                                d.jobType(),
                                d.schemaVersion(),
                                frozen.input().toString(),
                                frozen.authority().toString(),
                                d.durableInvocation(),
                                client,
                                id);
                    }
                    return view(client, id);
                });
    }

    private long releaseActive(Map<String, Object> s, String run, long next, int failures) {
        db.update(
                "UPDATE agent_application_schedule SET active_run=NULL,next_run_at=?,failures=?"
                        + " WHERE client_id=? AND schedule_id=? AND active_run=?",
                next,
                failures,
                s.get("client_id"),
                s.get("schedule_id"),
                run);
        db.update(
                "DELETE FROM agent_application_schedule_due WHERE client_id=? AND schedule_id=?",
                s.get("client_id"),
                s.get("schedule_id"));
        wakeWheel();
        return next;
    }

    public Map<String, Object> reconcile(
            String client, String id, String run, String note, String actor) {
        if (note == null || note.isBlank() || note.length() > 2000)
            throw new ApiProblem(400, "INVALID_RECONCILIATION");
        return tx.execute(
                t -> {
                    lock(client);
                    var s =
                            db.queryForMap(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    client,
                                    id);
                    var runs =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule_run WHERE run_id=?"
                                            + " AND client_id=? AND schedule_id=? FOR UPDATE",
                                    run,
                                    client,
                                    id);
                    if (runs.isEmpty()) throw new ApiProblem(409, "SCHEDULE_RUN_CHANGED");
                    var r = runs.getFirst();
                    long now = now();
                    if ("RUNNING".equals(r.get("status"))
                            && ((Number) r.get("lease_until")).longValue() > now)
                        throw new ApiProblem(409, "SCHEDULE_RUN_ACTIVE");
                    if (!Set.of("RUNNING", "UNKNOWN").contains(r.get("status")))
                        throw new ApiProblem(409, "SCHEDULE_RUN_CHANGED");
                    db.update(
                            "UPDATE agent_application_schedule_run SET"
                                + " status='RECONCILED',code='OPERATOR_RECONCILED',finished_at=?"
                                + " WHERE run_id=?",
                            now,
                            run);
                    advanceActive(s, run, now);
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "schedule_reconciled",
                            Map.of("schedule_id", id, "run_id", run, "note", note));
                    return view(client, id);
                });
    }

    /**
     * Bounded, indexed recovery independent of executor polling, including when the wheel is off.
     */
    public int sweepExpired(int limit) {
        if (limit < 1 || limit > 256) throw new IllegalArgumentException("invalid expiry batch");
        var candidates =
                db.queryForList(
                        "SELECT client_id,schedule_id FROM agent_application_schedule_run WHERE"
                                + " status='RUNNING' AND lease_until<=?"
                                + (executionFloor > 0 ? " AND created_at>" + executionFloor : "")
                                + " ORDER BY lease_until,run_id"
                                + " LIMIT ?",
                        now(),
                        limit);
        int count = 0;
        for (var candidate : candidates) {
            count +=
                    tx.execute(
                            t -> {
                                var schedules =
                                        db.queryForList(
                                                "SELECT * FROM agent_application_schedule WHERE"
                                                    + " client_id=? AND schedule_id=? FOR UPDATE",
                                                candidate.get("client_id"),
                                                candidate.get("schedule_id"));
                                return schedules.isEmpty()
                                        ? 0
                                        : expire(schedules.getFirst(), now());
                            });
        }
        return count;
    }

    private int expire(Map<String, Object> s, long now) {
        if (!(s.get("active_run") instanceof String run)) return 0;
        var r =
                db.queryForMap(
                        "SELECT * FROM agent_application_schedule_run WHERE run_id=? FOR UPDATE",
                        run);
        if (executionFloor > 0 && ((Number) r.get("created_at")).longValue() <= executionFloor)
            return 0;
        if (!"RUNNING".equals(r.get("status")) || ((Number) r.get("lease_until")).longValue() > now)
            return 0;
        var seen =
                db.queryForList(
                        "SELECT last_seen_at FROM agent_application_schedule_executor WHERE"
                                + " client_id=?",
                        Long.class,
                        s.get("client_id"));
        String code =
                !seen.isEmpty() && seen.getFirst() > now - LEASE_MS
                        ? "EXECUTOR_LEASE_EXPIRED"
                        : "EXECUTOR_OFFLINE";
        db.update(
                "UPDATE agent_application_schedule_run SET status='UNKNOWN',code=?,finished_at=?"
                        + " WHERE run_id=?",
                code,
                now,
                run);
        if ("ADVANCE".equals(s.get("on_unknown"))) advanceActive(s, run, now);
        return 1;
    }

    public record Due(String client, String schedule, long revision, long dueAt) {}

    public record Window(long now, List<Due> entries) {}

    Window wheelWindow(long horizonMs, int limit) {
        long now = now();
        var rows =
                db.query(
                        "SELECT s.client_id,s.schedule_id,s.revision,s.next_run_at FROM"
                            + " agent_application_schedule s JOIN agent_api_client c ON"
                            + " c.client_id=s.client_id LEFT JOIN agent_application_schedule_due d"
                            + " ON d.client_id=s.client_id AND d.schedule_id=s.schedule_id WHERE"
                            + " s.enabled=TRUE AND c.enabled=TRUE AND s.active_run IS NULL AND"
                            + " s.next_run_at<=? AND (d.schedule_id IS NULL OR"
                            + " d.schedule_revision<>s.revision OR d.due_at<>s.next_run_at) ORDER"
                            + " BY s.next_run_at,s.client_id,s.schedule_id LIMIT ?",
                        (r, n) ->
                                new Due(r.getString(1), r.getString(2), r.getLong(3), r.getLong(4)),
                        now + horizonMs,
                        limit);
        return new Window(now, List.copyOf(rows));
    }

    /**
     * Timer callbacks remain advisory until current database identity and time are verified under
     * the client gate.
     */
    long markReady(Due due) {
        return tx.execute(
                t -> {
                    lock(due.client());
                    if (!access.client(due.client()).enabled()) return -1L;
                    var rows =
                            db.queryForList(
                                    "SELECT enabled,active_run,revision,next_run_at FROM"
                                            + " agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    due.client(),
                                    due.schedule());
                    if (rows.isEmpty()) return -1L;
                    var s = rows.getFirst();
                    long now = now();
                    if (!(Boolean.TRUE.equals(s.get("enabled"))
                                    || s.get("enabled") instanceof Number n && n.intValue() == 1)
                            || s.get("active_run") != null
                            || ((Number) s.get("revision")).longValue() != due.revision()
                            || ((Number) s.get("next_run_at")).longValue() != due.dueAt()
                            || due.dueAt() > now) return -1L;
                    var ready =
                            db.queryForList(
                                    "SELECT schedule_revision,due_at FROM"
                                        + " agent_application_schedule_due WHERE client_id=? AND"
                                        + " schedule_id=?",
                                    due.client(),
                                    due.schedule());
                    if (!ready.isEmpty()
                            && ((Number) ready.getFirst().get("schedule_revision")).longValue()
                                    == due.revision()
                            && ((Number) ready.getFirst().get("due_at")).longValue() == due.dueAt())
                        return -1L;
                    db.update(
                            "DELETE FROM agent_application_schedule_due WHERE client_id=? AND"
                                    + " schedule_id=?",
                            due.client(),
                            due.schedule());
                    db.update(
                            "INSERT INTO agent_application_schedule_due VALUES(?,?,?,?,?)",
                            due.client(),
                            due.schedule(),
                            due.revision(),
                            due.dueAt(),
                            now);
                    return Math.max(0, now - due.dueAt());
                });
    }

    private void wakeWheel() {
        if (!wheelEnabled || timingWheel == null) return;
        org.springframework.transaction.support.TransactionSynchronizationManager
                .registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                var wheel = timingWheel.getIfAvailable();
                                if (wheel != null) wheel.refreshSoon();
                            }
                        });
    }

    private static Map<String, Object> lower(Map<String, Object> row) {
        var v = new LinkedHashMap<String, Object>();
        row.forEach((k, x) -> v.put(k.toLowerCase(Locale.ROOT), x));
        return v;
    }
}
