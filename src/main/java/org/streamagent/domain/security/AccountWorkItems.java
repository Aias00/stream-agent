package org.streamagent.domain.security;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Native account owner for the shared WorkItem resource. Run remains the sole execution authority.
 */
@Service
public class AccountWorkItems {
    private final JdbcTemplate db;
    private final DurableStore store;
    private final AccountConversations accounts;
    private final SessionSecurity security;

    public AccountWorkItems(
            JdbcTemplate db,
            DurableStore store,
            AccountConversations accounts,
            SessionSecurity security) {
        this.db = db;
        this.store = store;
        this.accounts = accounts;
        this.security = security;
    }

    public boolean acceptsInput(String session) {
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_account_work a JOIN agent_work_item w ON"
                            + " w.work_id=a.work_id WHERE a.session_id=? AND (w.status<>'OPEN' OR"
                            + " w.deadline<=?)",
                        Integer.class,
                        session,
                        store.now())
                == 0;
    }

    private void history(String work, String action, String reason) {
        db.update(
                "INSERT INTO agent_work_history(event_id,work_id,action,reason,created_at)"
                        + " VALUES(?,?,?,?,?)",
                UUID.randomUUID().toString(),
                work,
                action,
                reason,
                store.now());
    }

    /**
     * Called in Session acceptance transaction: no models, tools, credentials or new application
     * identity.
     */
    public void accepted(String session, String run, String text, String kind) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("work link requires acceptance transaction");
        var owner =
                db.queryForMap(
                        "SELECT tenant_id,user_id,execution_kind FROM agent_session WHERE"
                                + " session_id=?",
                        session);
        if (!"CHAT".equals(owner.get("execution_kind"))
                || owner.get("tenant_id") == null
                || owner.get("user_id") == null
                || owner.get("tenant_id").toString().isBlank()
                || owner.get("user_id").toString().isBlank()) return;
        var existing =
                db.queryForList(
                        "SELECT work_id FROM agent_account_work WHERE session_id=?",
                        String.class,
                        session);
        String work;
        if (existing.isEmpty()) {
            String ownerKey = ApiAccess.hash(owner.get("tenant_id") + "\n" + owner.get("user_id"));
            db.update(
                    "INSERT INTO agent_account_work_gate(owner_hash) VALUES(?) ON DUPLICATE KEY"
                            + " UPDATE owner_hash=owner_hash",
                    ownerKey);
            db.queryForList(
                    "SELECT owner_hash FROM agent_account_work_gate WHERE owner_hash=? FOR UPDATE",
                    ownerKey);
            if (db.queryForObject(
                            "SELECT COUNT(*) FROM agent_account_work WHERE tenant_id=? AND"
                                    + " user_id=?",
                            Integer.class,
                            owner.get("tenant_id"),
                            owner.get("user_id"))
                    >= 1024) throw new DurableStore.ProtocolException("work_capacity_limit", 0);
            work = UUID.randomUUID().toString();
            String goal = text == null || text.isBlank() ? "语音对话目标" : shorten(text, 2000);
            long now = store.now();
            db.update(
                    "INSERT INTO"
                        + " agent_work_item(work_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,goal,created_at,deadline,idempotency_hash,request_hash)"
                        + " VALUES(?,NULL,?,?,?,?,?,?,?,?,?)",
                    work,
                    owner.get("tenant_id"),
                    owner.get("user_id"),
                    ApiAccess.hash(owner.get("tenant_id").toString()),
                    ApiAccess.hash(owner.get("user_id").toString()),
                    goal,
                    now,
                    now + 30L * 86400000,
                    ApiAccess.hash("account-work:" + session),
                    ApiAccess.hash(goal));
            db.update(
                    "INSERT INTO agent_account_work(work_id,tenant_id,user_id,session_id)"
                            + " VALUES(?,?,?,?)",
                    work,
                    owner.get("tenant_id"),
                    owner.get("user_id"),
                    session);
            history(work, "CREATE", "原生账号对话目标");
        } else work = existing.getFirst();
        var parent =
                db.queryForMap(
                        "SELECT status,deadline FROM agent_work_item WHERE work_id=? FOR UPDATE",
                        work);
        if (!"OPEN".equals(parent.get("status"))
                || ((Number) parent.get("deadline")).longValue() <= store.now())
            throw new DurableStore.ProtocolException("work_not_open", 0);
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_account_work_run WHERE run_id=?",
                        Integer.class,
                        run)
                > 0) return;
        int attempts =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_account_work_run WHERE work_id=?",
                        Integer.class,
                        work);
        if (attempts >= 256) throw new DurableStore.ProtocolException("work_attempt_limit", 0);
        db.update(
                "INSERT INTO agent_account_work_run(run_id,work_id,attempt_no,input_kind)"
                        + " VALUES(?,?,?,?)",
                run,
                work,
                attempts + 1,
                kind.equals("run.retry") ? "RETRY" : "TURN");
        db.update("UPDATE agent_work_item SET revision=revision+1 WHERE work_id=?", work);
        history(work, kind.equals("run.retry") ? "RETRY" : "INPUT", "关联一次原生执行");
    }

    private Map<String, Object> owned(
            String bearer,
            String id,
            java.util.function.Function<Map<String, Object>, Map<String, Object>> work) {
        var caller = security.accountIdentity(bearer);
        var rows =
                db.queryForList(
                        "SELECT session_id FROM agent_account_work WHERE work_id=? AND tenant_id=?"
                                + " AND user_id=?",
                        String.class,
                        id,
                        caller.tenant(),
                        caller.user());
        if (rows.isEmpty()) throw SessionSecurity.denied();
        return accounts.read(
                bearer,
                rows.getFirst(),
                () -> {
                    var parent =
                            db.queryForMap(
                                    "SELECT * FROM agent_work_item WHERE work_id=? AND client_id IS"
                                            + " NULL FOR UPDATE",
                                    id);
                    parent.put("session_id", rows.getFirst());
                    return work.apply(parent);
                });
    }

    public Map<String, Object> view(String bearer, String id) {
        return owned(bearer, id, this::projection);
    }

    private Map<String, Object> projection(Map<String, Object> parent) {
        String id = (String) parent.get("work_id");
        var runs =
                db.queryForList(
                        "SELECT"
                            + " a.attempt_no,a.input_kind,r.run_id,r.retry_of_run,r.status,r.created_at,r.started_at,r.finished_at"
                            + " FROM agent_account_work_run a JOIN agent_run r ON r.run_id=a.run_id"
                            + " WHERE a.work_id=? ORDER BY a.attempt_no",
                        id);
        var usage =
                db.queryForMap(
                        "SELECT COUNT(*) AS calls,COALESCE(SUM(u.actual_input_tokens),0) AS"
                            + " known_input_tokens,COALESCE(SUM(u.actual_output_tokens),0) AS"
                            + " known_output_tokens,COALESCE(SUM(CASE WHEN u.actual_input_tokens IS"
                            + " NULL OR u.actual_output_tokens IS NULL THEN 1 ELSE 0 END),0) AS"
                            + " missing_calls FROM agent_model_usage u JOIN agent_account_work_run"
                            + " a ON a.run_id=u.run_id WHERE a.work_id=?",
                        id);
        var normalized = new LinkedHashMap<String, Object>();
        usage.forEach((k, v) -> normalized.put(k.toLowerCase(Locale.ROOT), v));
        String status = (String) parent.get("status");
        long active =
                runs.stream()
                        .filter(r -> Set.of("CREATED", "RUNNING").contains(r.get("status")))
                        .count();
        String stage =
                !"OPEN".equals(status)
                        ? status
                        : ((Number) parent.get("deadline")).longValue() <= store.now()
                                ? "EXPIRED"
                                : active > 0 ? "WORKING" : "IDLE";
        return Map.of(
                "id",
                id,
                "goal",
                parent.get("goal"),
                "status",
                status,
                "stage",
                stage,
                "revision",
                parent.get("revision"),
                "session_id",
                parent.get("session_id"),
                "deadline",
                parent.get("deadline"),
                "attempts",
                runs,
                "usage",
                normalized,
                "history",
                db.queryForList(
                        "SELECT action,reason,created_at FROM agent_work_history WHERE work_id=?"
                                + " ORDER BY created_at,event_id LIMIT 512",
                        id));
    }

    public Map<String, Object> list(String bearer, int limit, String after) {
        if (limit < 1
                || limit > 100
                || after == null
                || !after.isEmpty() && !after.matches("[a-f0-9-]{36}"))
            throw new IllegalArgumentException("invalid goal page");
        var caller = security.accountIdentity(bearer);
        var rows =
                db.queryForList(
                        "SELECT w.work_id FROM agent_account_work w WHERE w.tenant_id=? AND"
                                + " w.user_id=? AND w.work_id>? ORDER BY w.work_id LIMIT ?",
                        String.class,
                        caller.tenant(),
                        caller.user(),
                        after,
                        limit + 1);
        boolean more = rows.size() > limit;
        var page = rows.subList(0, Math.min(rows.size(), limit));
        var items = new ArrayList<Map<String, Object>>();
        for (var id : page)
            try {
                items.add(view(bearer, id));
            } catch (DurableStore.ProtocolException ignored) {
            }
        return Map.of("items", items, "next_cursor", more ? page.getLast() : "");
    }

    public Map<String, Object> transition(String bearer, String id, long revision, String action) {
        if (!Set.of("END", "STOP", "REOPEN").contains(action))
            throw new IllegalArgumentException("invalid goal action");
        return owned(
                bearer,
                id,
                parent -> {
                    security.require((String) parent.get("session_id"), "runs:execute");
                    long current = ((Number) parent.get("revision")).longValue();
                    if (revision != current)
                        throw new DurableStore.ProtocolException("work_revision_conflict", 0);
                    String old = (String) parent.get("status"),
                            next =
                                    action.equals("END")
                                            ? "ENDED"
                                            : action.equals("STOP") ? "STOPPED" : "OPEN";
                    if (action.equals("REOPEN") ? "OPEN".equals(old) : !"OPEN".equals(old))
                        throw new DurableStore.ProtocolException("invalid_work_transition", 0);
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_account_work_run a JOIN agent_run r"
                                        + " ON r.run_id=a.run_id WHERE a.work_id=? AND r.status IN"
                                        + " ('CREATED','RUNNING')",
                                    Integer.class,
                                    id)
                            > 0)
                        throw new DurableStore.ProtocolException("work_has_active_runs", 0);
                    if (action.equals("END")
                            && db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_tool_call t JOIN"
                                                + " agent_account_work_run a ON a.run_id=t.run_id"
                                                + " WHERE a.work_id=? AND (t.status='UNKNOWN' OR"
                                                + " (t.is_write=1 AND t.status='STARTED'))",
                                            Integer.class,
                                            id)
                                    > 0)
                        throw new DurableStore.ProtocolException("work_outcome_unknown", 0);
                    if (action.equals("END")) {
                        var last =
                                db.queryForList(
                                        "SELECT r.status FROM agent_account_work_run a JOIN"
                                            + " agent_run r ON r.run_id=a.run_id WHERE a.work_id=?"
                                            + " ORDER BY a.attempt_no DESC LIMIT 1",
                                        String.class,
                                        id);
                        if (last.isEmpty() || !"COMPLETED".equals(last.getFirst()))
                            throw new DurableStore.ProtocolException("work_no_completed_result", 0);
                    }
                    db.update(
                            "UPDATE agent_work_item SET status=?,revision=revision+1"
                                    + (action.equals("REOPEN") ? ",deadline=?" : "")
                                    + " WHERE work_id=?",
                            action.equals("REOPEN")
                                    ? new Object[] {next, store.now() + 30L * 86400000, id}
                                    : new Object[] {next, id});
                    history(id, action, "账号显式确认目标状态");
                    parent.put("status", next);
                    parent.put("revision", current + 1);
                    if (action.equals("REOPEN"))
                        parent.put("deadline", store.now() + 30L * 86400000);
                    return projection(parent);
                });
    }

    private static String shorten(String value, int max) {
        int end = Math.min(max, value.length());
        if (end > 0 && end < value.length() && Character.isHighSurrogate(value.charAt(end - 1)))
            end--;
        return value.substring(0, end);
    }
}
