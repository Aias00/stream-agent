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

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<ApplicationScheduleWheel> timingWheel;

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
            long nextRunAt) {
        public Configuration {
            if (revision < 0
                    || jobKey == null
                    || !jobKey.matches("[A-Za-z0-9_.:/=-]{1,128}")
                    || businessTenant == null
                    || businessTenant.length() > 128
                    || businessSubject == null
                    || businessSubject.length() > 256
                    || intervalSeconds < 30
                    || intervalSeconds > 2592000
                    || nextRunAt < 0) throw new ApiProblem(400, "INVALID_SCHEDULE");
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
                                    + " agent_application_schedule(client_id,schedule_id,revision,job_key,business_tenant,business_subject,enabled,interval_seconds,next_run_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?,?)",
                                client,
                                id,
                                1,
                                c.jobKey(),
                                c.businessTenant(),
                                c.businessSubject(),
                                c.enabled(),
                                c.intervalSeconds(),
                                c.nextRunAt() == 0 ? now() : c.nextRunAt());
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
                                    + " revision=revision+1,enabled=?,interval_seconds=?,next_run_at=?"
                                    + " WHERE client_id=? AND schedule_id=?",
                                c.enabled(),
                                c.intervalSeconds(),
                                c.nextRunAt(),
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
                                    c.enabled()));
                    return view(client, id);
                });
    }

    public Map<String, Object> list(String client) {
        access.client(client);
        return Map.of(
                "items",
                db
                        .queryForList(
                                "SELECT * FROM agent_application_schedule WHERE client_id=? ORDER"
                                        + " BY schedule_id",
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
                                    + " run_id,job_key,status,code,created_at,finished_at,lease_until"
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
                    db.update(
                            "DELETE FROM agent_application_schedule_run WHERE client_id=? AND"
                                    + " status IN ('COMPLETED','FAILED','RECONCILED') AND"
                                    + " finished_at<?",
                            caller.clientId(),
                            now - 7L * 86400000);
                    var schedules =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " business_tenant=? AND business_subject=? ORDER BY"
                                            + " next_run_at,schedule_id",
                                    caller.clientId(),
                                    caller.businessTenant(),
                                    caller.businessSubject());
                    for (var s : schedules) {
                        String id = (String) s.get("schedule_id");
                        if (s.get("active_run") instanceof String active) {
                            var run =
                                    db.queryForMap(
                                            "SELECT status,lease_until FROM"
                                                + " agent_application_schedule_run WHERE run_id=?",
                                            active);
                            if ("RUNNING".equals(run.get("status"))
                                    && ((Number) run.get("lease_until")).longValue() <= now)
                                db.update(
                                        "UPDATE agent_application_schedule_run SET"
                                            + " status='UNKNOWN',code='EXECUTOR_LEASE_EXPIRED',finished_at=?"
                                            + " WHERE run_id=? AND status='RUNNING' AND"
                                            + " lease_until<=?",
                                        now,
                                        active,
                                        now);
                            continue; // Unknown effects require reconciliation, never blind
                            // redelivery.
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
                        long until = now + 90000;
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
                                90000);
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
        return tx.execute(
                t -> {
                    access.requireControlPlaneKey(caller, "schedules:execute");
                    var scheduleIds =
                            db.queryForList(
                                    "SELECT schedule_id FROM agent_application_schedule_run WHERE"
                                            + " run_id=? AND client_id=?",
                                    String.class,
                                    id,
                                    caller.clientId());
                    if (scheduleIds.isEmpty()) throw new ApiProblem(404, "SCHEDULE_RUN_NOT_FOUND");
                    // Keep the schedule -> run lock order used by reconciliation, without taking
                    // the application rate gate. Business requests never lock this schedule row.
                    var s =
                            db.queryForMap(
                                    "SELECT * FROM agent_application_schedule WHERE client_id=? AND"
                                            + " schedule_id=? FOR UPDATE",
                                    caller.clientId(),
                                    scheduleIds.getFirst());
                    var rows =
                            db.queryForList(
                                    "SELECT * FROM agent_application_schedule_run WHERE run_id=?"
                                            + " AND client_id=? FOR UPDATE",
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
                    if (!heartbeat && Set.of("COMPLETED", "FAILED").contains(r.get("status"))) {
                        if (!Objects.equals(r.get("code"), code)
                                || !Objects.equals("COMPLETED".equals(r.get("status")), success))
                            throw new ApiProblem(409, "SCHEDULE_RECEIPT_CONFLICT");
                        return Map.of("status", r.get("status"));
                    }
                    long now = now();
                    if (!"RUNNING".equals(r.get("status"))
                            || ((Number) r.get("lease_until")).longValue() <= now)
                        throw new ApiProblem(409, "SCHEDULE_LEASE_LOST");
                    if (heartbeat) {
                        db.update(
                                "UPDATE agent_application_schedule_run SET lease_until=? WHERE"
                                        + " run_id=?",
                                now + 90000,
                                id);
                        return Map.of(
                                "status",
                                "RUNNING",
                                "lease_until",
                                now + 90000,
                                "lease_remaining_ms",
                                90000);
                    }
                    if (success == null || code == null || !code.matches("[A-Z][A-Z0-9_]{0,63}"))
                        throw new ApiProblem(400, "INVALID_SCHEDULE_RECEIPT");
                    int failures =
                            success ? 0 : Math.min(30, ((Number) s.get("failures")).intValue() + 1);
                    long delay = ((Number) s.get("interval_seconds")).longValue() * 1000;
                    if (!success)
                        delay =
                                Math.max(
                                        delay,
                                        Math.min(
                                                1800000L,
                                                30000L * (1L << Math.min(6, failures - 1))));
                    String status = success ? "COMPLETED" : "FAILED";
                    db.update(
                            "UPDATE agent_application_schedule_run SET"
                                    + " status=?,code=?,finished_at=? WHERE run_id=?",
                            status,
                            code,
                            now,
                            id);
                    db.update(
                            "UPDATE agent_application_schedule SET"
                                + " active_run=NULL,next_run_at=?,failures=? WHERE client_id=? AND"
                                + " schedule_id=? AND active_run=?",
                            now + delay,
                            failures,
                            caller.clientId(),
                            r.get("schedule_id"),
                            id);
                    db.update(
                            "DELETE FROM agent_application_schedule_due WHERE client_id=? AND"
                                    + " schedule_id=?",
                            caller.clientId(),
                            r.get("schedule_id"));
                    wakeWheel();
                    return Map.of("status", status, "next_run_at", now + delay);
                });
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
                    if (!Objects.equals(run, s.get("active_run")))
                        throw new ApiProblem(409, "SCHEDULE_RUN_CHANGED");
                    var r =
                            db.queryForMap(
                                    "SELECT status,lease_until FROM agent_application_schedule_run"
                                            + " WHERE run_id=?",
                                    run);
                    if ("RUNNING".equals(r.get("status"))
                            && ((Number) r.get("lease_until")).longValue() > now())
                        throw new ApiProblem(409, "SCHEDULE_RUN_ACTIVE");
                    db.update(
                            "UPDATE agent_application_schedule_run SET"
                                + " status='RECONCILED',code='OPERATOR_RECONCILED',finished_at=?"
                                + " WHERE run_id=?",
                            now(),
                            run);
                    db.update(
                            "UPDATE agent_application_schedule SET active_run=NULL,next_run_at=?"
                                    + " WHERE client_id=? AND schedule_id=?",
                            now() + ((Number) s.get("interval_seconds")).longValue() * 1000,
                            client,
                            id);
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
                            "schedule_reconciled",
                            Map.of("schedule_id", id, "run_id", run, "note", note));
                    return view(client, id);
                });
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
