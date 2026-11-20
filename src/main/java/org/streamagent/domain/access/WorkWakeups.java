package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Persistent, scoped wakeups produce inputs only. A timer never dispatches a model or grants
 * authority.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.work-items-enabled"},
        havingValue = "true")
public final class WorkWakeups {
    public static final int MAX_WAKEUPS = 128;
    private final WorkItems work;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ApiAccess access;
    private final TenantGovernance governance;

    public WorkWakeups(
            WorkItems work,
            JdbcTemplate db,
            DurableStore store,
            ApiAccess access,
            TenantGovernance governance) {
        this.work = work;
        this.db = db;
        this.store = store;
        this.access = access;
        this.governance = governance;
    }

    private static void key(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.:-]{1,64}"))
            throw new ApiProblem(400, "INVALID_WAKEUP_KEY");
    }

    public Map<String, Object> schedule(
            ApiAccess.Principal caller,
            String id,
            String idem,
            long expected,
            String key,
            String source,
            long due,
            String about) {
        key(key);
        WorkItems.text(about, 1000);
        WorkItems.text(source, 36);
        String identity = ApiAccess.hash(key);
        return work.command(
                caller,
                "work:write",
                () -> {
                    var parent = work.owned(caller, id);
                    return work.journal(
                            id,
                            idem,
                            List.of("wakeup", expected, key, source, due, about),
                            () -> {
                                work.revision(parent, expected);
                                work.open(parent);
                                var input = work.inputLocked(id, source);
                                if (!Set.of("PENDING", "DISPATCHED", "PROCESSED")
                                        .contains(input.get("state")))
                                    throw new ApiProblem(409, "WORK_WAKEUP_SOURCE_INVALID");
                                if (((Number) input.get("lineage_depth")).intValue()
                                        >= WorkItems.MAX_LINEAGE_DEPTH)
                                    throw new ApiProblem(409, "WORK_LINEAGE_LIMITED");
                                if (due <= store.now()
                                        || due >= ((Number) parent.get("deadline")).longValue())
                                    throw new ApiProblem(400, "INVALID_WAKEUP_TIME");
                                if (db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_work_wakeup WHERE"
                                                        + " work_id=?",
                                                Integer.class,
                                                id)
                                        >= MAX_WAKEUPS)
                                    throw new ApiProblem(429, "WORK_WAKEUP_LIMITED");
                                int version =
                                        db.queryForObject(
                                                "SELECT COALESCE(MAX(version),0)+1 FROM"
                                                        + " agent_work_wakeup WHERE work_id=? AND"
                                                        + " wakeup_hash=?",
                                                Integer.class,
                                                id,
                                                identity);
                                db.update(
                                        "UPDATE agent_work_wakeup SET"
                                            + " status='SUPERSEDED',finished_at=? WHERE work_id=?"
                                            + " AND wakeup_hash=? AND status='SCHEDULED'",
                                        store.now(),
                                        id,
                                        identity);
                                String wakeup = UUID.randomUUID().toString();
                                db.update(
                                        "INSERT INTO"
                                            + " agent_work_wakeup(wakeup_id,work_id,wakeup_key,wakeup_hash,version,source_input_id,about,due_at,next_check_at,created_at)"
                                            + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                                        wakeup,
                                        id,
                                        key,
                                        identity,
                                        version,
                                        source,
                                        about,
                                        due,
                                        due,
                                        store.now());
                                work.history(
                                        id,
                                        source,
                                        "WAKEUP_SCHEDULE",
                                        null,
                                        "Scheduled " + key + " version " + version);
                                work.advance(id);
                                return Map.of(
                                        "wakeup_id",
                                        wakeup,
                                        "key",
                                        key,
                                        "version",
                                        version,
                                        "status",
                                        "SCHEDULED",
                                        "due_at",
                                        due);
                            });
                });
    }

    public Map<String, Object> cancel(
            ApiAccess.Principal caller,
            String id,
            String idem,
            long expected,
            String key,
            String reason) {
        key(key);
        WorkItems.text(reason, 1000);
        String identity = ApiAccess.hash(key);
        return work.command(
                caller,
                "work:write",
                () -> {
                    var parent = work.owned(caller, id);
                    return work.journal(
                            id,
                            idem,
                            List.of("cancel-wakeup", expected, key, reason),
                            () -> {
                                work.revision(parent, expected);
                                work.open(parent);
                                var rows =
                                        db.queryForList(
                                                "SELECT wakeup_id,status,source_input_id FROM"
                                                    + " agent_work_wakeup WHERE work_id=? AND"
                                                    + " wakeup_hash=? ORDER BY version DESC LIMIT"
                                                    + " 1",
                                                id,
                                                identity);
                                if (rows.isEmpty())
                                    throw new ApiProblem(404, "WORK_WAKEUP_NOT_FOUND");
                                var row = rows.getFirst();
                                if (!"SCHEDULED".equals(row.get("status")))
                                    throw new ApiProblem(409, "WORK_WAKEUP_NOT_SCHEDULED");
                                db.update(
                                        "UPDATE agent_work_wakeup SET"
                                            + " status='CANCELLED',finished_at=? WHERE wakeup_id=?",
                                        store.now(),
                                        row.get("wakeup_id"));
                                work.history(
                                        id,
                                        (String) row.get("source_input_id"),
                                        "WAKEUP_CANCEL",
                                        null,
                                        reason);
                                work.advance(id);
                                return Map.of(
                                        "wakeup_id", row.get("wakeup_id"), "status", "CANCELLED");
                            });
                });
    }

    public record Sweep(int fired, int blocked, int failed) {}

    public Sweep sweep() {
        var candidates =
                db.queryForList(
                        "SELECT"
                            + " t.wakeup_id,t.work_id,w.client_id,w.business_tenant,w.business_subject"
                            + " FROM agent_work_wakeup t JOIN agent_work_item w ON"
                            + " w.work_id=t.work_id WHERE t.status='SCHEDULED' AND"
                            + " t.next_check_at<=?"
                            + (store.executionFloor()>0?" AND t.created_at>"+store.executionFloor():"")
                            + " ORDER BY t.next_check_at,t.wakeup_id LIMIT 32",
                        store.now());
        int fired = 0, blocked = 0, failed = 0;
        for (var candidate : candidates)
            try {
                int result =
                        governance.tenant(
                                ApiAccess.tenant((String) candidate.get("client_id")),
                                () -> fire(candidate));
                if (result == 1) fired++;
                else if (result == 2) blocked++;
            } catch (RuntimeException failure) {
                failed++;
            }
        return new Sweep(fired, blocked, failed);
    }

    private int fire(Map<String, Object> candidate) {
        String id = (String) candidate.get("work_id"), wakeup = (String) candidate.get("wakeup_id");
        var caller =
                new ApiAccess.Principal(
                        (String) candidate.get("client_id"),
                        "",
                        Set.of(),
                        (String) candidate.get("business_tenant"),
                        (String) candidate.get("business_subject"));
        var parent = work.owned(caller, id);
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_work_wakeup WHERE wakeup_id=? AND work_id=? FOR"
                                + " UPDATE",
                        wakeup,
                        id);
        if (rows.isEmpty()) return 0;
        var timer = rows.getFirst();
        long now = store.now();
        if (!"SCHEDULED".equals(timer.get("status"))
                || ((Number) timer.get("next_check_at")).longValue() > now) return 0;
        if (!"OPEN".equals(parent.get("status"))
                || ((Number) parent.get("deadline")).longValue() <= now) {
            db.update(
                    "UPDATE agent_work_wakeup SET"
                            + " status='CANCELLED',last_error='WORK_NOT_OPEN',finished_at=? WHERE"
                            + " wakeup_id=?",
                    now,
                    wakeup);
            work.advance(id);
            return 2;
        }
        Map<String, Object> input;
        try {
            if (!access.client(caller.clientId()).enabled())
                throw new ApiProblem(403, "APPLICATION_DISABLED");
            access.requireBusinessCreation(caller);
            work.inputQuota(id);
            input = work.inputLocked(id, (String) timer.get("source_input_id"));
        } catch (ApiProblem blocked) {
            db.update(
                    "UPDATE agent_work_wakeup SET next_check_at=?,last_error=? WHERE wakeup_id=?",
                    now + 60000,
                    blocked.code,
                    wakeup);
            return 2;
        }
        boolean depth =
                ((Number) input.get("lineage_depth")).intValue() >= WorkItems.MAX_LINEAGE_DEPTH;
        boolean exhausted =
                db.queryForObject(
                                "SELECT COUNT(*) FROM agent_work_attempt WHERE work_id=?",
                                Integer.class,
                                id)
                        >= WorkItems.MAX_ATTEMPTS;
        if (depth || exhausted) {
            db.update(
                    "UPDATE agent_work_wakeup SET status='BLOCKED',last_error=?,finished_at=? WHERE"
                            + " wakeup_id=?",
                    depth ? "WORK_LINEAGE_LIMITED" : "WORK_ATTEMPT_LIMITED",
                    now,
                    wakeup);
            work.history(
                    id,
                    (String) input.get("input_id"),
                    "WAKEUP_BLOCKED",
                    null,
                    "Automatic continuation limit exhausted");
            work.advance(id);
            return 2;
        }
        String text = "Scheduled follow-up: " + timer.get("about");
        String next =
                work.insertLinkedInput(
                        id,
                        ApiAccess.hash("wakeup\n" + wakeup),
                        ApiAccess.hash(text),
                        text,
                        (String) timer.get("source_input_id"),
                        true);
        db.update(
                "UPDATE agent_work_wakeup SET"
                    + " status='FIRED',input_id=?,last_error=NULL,finished_at=? WHERE wakeup_id=?",
                next,
                now,
                wakeup);
        work.history(
                id,
                next,
                "WAKEUP_FIRED",
                null,
                "Wakeup " + timer.get("wakeup_key") + " version " + timer.get("version"));
        work.advance(id);
        return 1;
    }
}
