package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.function.Supplier;

/**
 * Persistent work control, owned inputs and backend reports. Task/Run remain execution authority.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.work-items-enabled"},
        havingValue = "true")
public final class WorkItems {
    public static final int MAX_LINEAGE_DEPTH = 8;
    public static final int MAX_WORKS = 1024,
            MAX_SCOPE_WORKS = 128,
            MAX_INPUTS = 256,
            MAX_ATTEMPTS = 32,
            MAX_REPORTS = 256,
            MAX_COMMANDS = 2048;

    @org.springframework.beans.factory.annotation.Value("${agent.api.work-items.max-open:1024}")
    private int maxOpen = 1024;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.api.work-items.max-scope-open:128}")
    private int maxScopeOpen = 128;

    @org.springframework.beans.factory.annotation.Value("${agent.api.work-items.max-retained:8192}")
    private int maxRetained = 8192;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.api.work-items.max-scope-retained:1024}")
    private int maxScopeRetained = 1024;

    @jakarta.annotation.PostConstruct
    void validateLimits() {
        if (maxOpen < 1
                || maxScopeOpen < 1
                || maxScopeOpen > maxOpen
                || maxRetained < maxOpen
                || maxScopeRetained < maxScopeOpen
                || maxScopeRetained > maxRetained
                || maxRetained > 1000000)
            throw new IllegalArgumentException("invalid work item capacity limits");
    }

    private static final String ALLOCATED =
            "(EXISTS(SELECT 1 FROM agent_work_input i WHERE i.work_id=w.work_id AND i.state IN"
                + " ('PENDING','RETURNED')) OR EXISTS(SELECT 1 FROM agent_work_attempt a JOIN"
                + " agent_api_task t ON t.task_id=a.task_id JOIN agent_run r ON r.run_id=t.run_id"
                + " WHERE a.work_id=w.work_id AND r.status IN ('CREATED','RUNNING')))";

    private void requireOpenCapacity(ApiAccess.Principal caller) {
        int all =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_work_item w WHERE w.client_id=? AND"
                                + " w.status='OPEN' AND w.deadline>? AND "
                                + ALLOCATED,
                        Integer.class,
                        caller.clientId(),
                        store.now());
        int scope =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_work_item w WHERE w.client_id=? AND"
                                + " w.tenant_hash=? AND w.subject_hash=? AND w.status='OPEN' AND"
                                + " w.deadline>? AND "
                                + ALLOCATED,
                        Integer.class,
                        caller.clientId(),
                        ApiAccess.hash(caller.businessTenant()),
                        ApiAccess.hash(caller.businessSubject()),
                        store.now());
        if (all >= maxOpen || scope >= maxScopeOpen)
            throw new ApiProblem(429, "WORK_CAPACITY_LIMITED");
    }

    private static final long MAX_REVISION = 9007199254740991L;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final JdbcTemplate db;
    private final TenantGovernance governance;
    private final DurableStore store;

    public WorkItems(
            ApiAccess access,
            ApiTasks tasks,
            JdbcTemplate db,
            TenantGovernance governance,
            DurableStore store) {
        this.access = access;
        this.tasks = tasks;
        this.db = db;
        this.governance = governance;
        this.store = store;
    }

    private List<Map<String, Object>> rows(String sql, Object... args) {
        return db.queryForList(sql, args).stream()
                .map(
                        row -> {
                            Map<String, Object> normalized = new LinkedHashMap<>();
                            row.forEach(
                                    (key, value) ->
                                            normalized.put(key.toLowerCase(Locale.ROOT), value));
                            return normalized;
                        })
                .toList();
    }

    <T> T command(ApiAccess.Principal caller, String scope, Supplier<T> action) {
        if (!access.client(caller.clientId()).id().equals(caller.clientId()))
            throw new ApiProblem(403, "WORK_IDENTITY_MISMATCH");
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, scope);
                    return action.get();
                });
    }

    static void text(String value, int maximum) {
        if (value == null
                || value.isBlank()
                || value.length() > maximum
                || value.codePoints().anyMatch(c -> c == 0 || c >= 0xD800 && c <= 0xDFFF))
            throw new ApiProblem(400, "INVALID_WORK_INPUT");
    }

    private static String key(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        return value;
    }

    private static void id(String value) {
        if (value == null || !value.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "WORK_NOT_FOUND");
    }

    private static long number(Map<String, Object> row, String name) {
        return ((Number) row.get(name)).longValue();
    }

    Map<String, Object> owned(ApiAccess.Principal caller, String work) {
        id(work);
        var rows =
                rows(
                        "SELECT * FROM agent_work_item WHERE work_id=? AND client_id=? FOR UPDATE",
                        work,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "WORK_NOT_FOUND");
        var row = rows.getFirst();
        access.requireBusinessScope(
                caller,
                (String) row.get("business_tenant"),
                (String) row.get("business_subject"),
                "WORK_NOT_FOUND");
        return row;
    }

    void revision(Map<String, Object> work, long expected) {
        if (expected < 1 || expected > MAX_REVISION || number(work, "revision") != expected)
            throw new ApiProblem(409, "WORK_REVISION_CONFLICT");
    }

    void advance(String work) {
        if (db.update(
                        "UPDATE agent_work_item SET revision=revision+1 WHERE work_id=? AND"
                                + " revision<?",
                        work,
                        MAX_REVISION)
                != 1) throw new ApiProblem(409, "WORK_REVISION_EXHAUSTED");
    }

    void open(Map<String, Object> work) {
        if (!"OPEN".equals(work.get("status"))) throw new ApiProblem(409, "WORK_NOT_OPEN");
        if (number(work, "deadline") <= store.now())
            throw new ApiProblem(409, "WORK_DEADLINE_EXCEEDED");
    }

    void inputQuota(String work) {
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_work_input WHERE origin_work_id=? OR work_id=?",
                        Integer.class,
                        work,
                        work)
                >= MAX_INPUTS) throw new ApiProblem(429, "WORK_INPUT_LIMITED");
        var owners =
                rows("SELECT w.* FROM agent_work_item w WHERE w.work_id=? AND " + ALLOCATED, work);
        if (owners.isEmpty()) {
            var owner =
                    db.queryForMap(
                            "SELECT client_id,business_tenant,business_subject FROM agent_work_item"
                                    + " WHERE work_id=?",
                            work);
            requireOpenCapacity(access.workflowPrincipal(owner, Set.of()));
        }
    }

    private List<Map<String, Object>> executions(String work) {
        return rows(
                "SELECT a.attempt_id,a.input_id,a.task_id,a.attempt_no,a.created_at,r.status AS"
                    + " run_status,t.error_code,t.protocol_version FROM agent_work_attempt a JOIN"
                    + " agent_api_task t ON t.task_id=a.task_id JOIN agent_run r ON"
                    + " r.run_id=t.run_id WHERE a.work_id=? ORDER BY a.attempt_no",
                work);
    }

    private boolean active(String work) {
        return executions(work).stream()
                .anyMatch(row -> Set.of("CREATED", "RUNNING").contains(row.get("run_status")));
    }

    private Map<String, Object> viewLocked(ApiAccess.Principal caller, String id) {
        var work = owned(caller, id);
        var result = new LinkedHashMap<String, Object>();
        for (String field : List.of("goal", "status", "revision", "created_at", "deadline"))
            result.put(field, work.get(field));
        result.put("id", id);
        var attempts = executions(id);
        var inputs =
                rows(
                        "SELECT"
                            + " input_id,origin_work_id,state,task_id,route_count,lineage_root,parent_input_id,lineage_depth,created_at"
                            + " FROM agent_work_input WHERE work_id=? ORDER BY created_at,input_id",
                        id);
        var attentions =
                rows(
                        "SELECT attention_id,report_id,question,state,response_input_id,created_at"
                                + " FROM agent_work_attention WHERE work_id=? ORDER BY"
                                + " created_at,attention_id",
                        id);
        var recovery =
                rows(
                        "SELECT status,error_code,retry_at,attempt_count,updated_at FROM"
                                + " agent_work_recovery WHERE work_id=?",
                        id);
        result.put("recovery", recovery.isEmpty() ? null : recovery.getFirst());
        String stage = (String) work.get("status");
        if (stage.equals("OPEN")) {
            if (attentions.stream().anyMatch(a -> a.get("state").equals("OPEN")))
                stage = "WAITING_INPUT";
            else if (active(id)) stage = "WORKING";
            else if (!recovery.isEmpty() && recovery.getFirst().get("status").equals("BLOCKED"))
                stage = "BLOCKED";
            else if (!recovery.isEmpty() && recovery.getFirst().get("status").equals("RECOVERING"))
                stage = "RECOVERING";
            else if (inputs.stream().anyMatch(i -> i.get("state").equals("RETURNED")))
                stage = "ROUTING";
            else if (inputs.stream().anyMatch(i -> i.get("state").equals("PENDING")))
                stage = "IDLE";
            else if (db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_wakeup WHERE work_id=? AND"
                                    + " status='SCHEDULED'",
                            Integer.class,
                            id)
                    > 0) stage = "WAITING_EVENT";
            else if (db.queryForObject(
                            "SELECT COUNT(*) FROM agent_work_wakeup t WHERE work_id=? AND"
                                + " status='BLOCKED' AND NOT EXISTS(SELECT 1 FROM agent_work_wakeup"
                                + " newer WHERE newer.work_id=t.work_id AND"
                                + " newer.wakeup_hash=t.wakeup_hash AND newer.version>t.version)",
                            Integer.class,
                            id)
                    > 0) stage = "BLOCKED";
            else stage = "IDLE";
            if (number(work, "deadline") <= store.now()) stage = "EXPIRED";
        }
        result.put(
                "wakeups",
                rows(
                        "SELECT"
                            + " wakeup_id,wakeup_key,version,source_input_id,about,due_at,next_check_at,status,input_id,last_error,created_at,finished_at"
                            + " FROM agent_work_wakeup WHERE work_id=? ORDER BY"
                            + " created_at,wakeup_id",
                        id));
        result.put("stage", stage);
        result.put("lifecycle", TaskLifecycle.of(stage));
        result.put("inputs", inputs);
        result.put("executions", attempts);
        result.put("attention", attentions);
        result.put(
                "history",
                rows(
                        "SELECT event_id,input_id,action,target_work_id,reason,created_at FROM"
                            + " agent_work_history WHERE work_id=? ORDER BY created_at,event_id",
                        id));
        result.put(
                "reports",
                rows(
                        "SELECT report_id,attempt_id,kind,summary,created_at FROM agent_work_report"
                                + " WHERE work_id=? ORDER BY created_at,report_id",
                        id));
        return result;
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var result = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) result.set(name, canonical(value.get(name)));
            return result;
        }
        if (value.isArray()) {
            var array = com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.arrayNode();
            value.forEach(child -> array.add(canonical(child)));
            return array;
        }
        return value;
    }

    private String hash(Object value) {
        return ApiAccess.hash(
                canonical(access.decode(access.encode(value), JsonNode.class)).toString());
    }

    Map<String, Object> journal(
            String work, String idem, Object request, Supplier<Map<String, Object>> action) {
        String identity = ApiAccess.hash(key(idem)), fingerprint = hash(request);
        var rows =
                rows(
                        "SELECT request_hash,receipt_json FROM agent_work_command WHERE work_id=?"
                                + " AND command_hash=?",
                        work,
                        identity);
        if (!rows.isEmpty()) {
            if (!fingerprint.equals(rows.getFirst().get("request_hash")))
                throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
            return access.decode((String) rows.getFirst().get("receipt_json"), Map.class);
        }
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_work_command WHERE work_id=?",
                        Integer.class,
                        work)
                >= MAX_COMMANDS) throw new ApiProblem(429, "WORK_COMMAND_LIMITED");
        var result = action.get();
        db.update(
                "INSERT INTO"
                    + " agent_work_command(work_id,command_hash,request_hash,receipt_json,created_at)"
                    + " VALUES(?,?,?,?,?)",
                work,
                identity,
                fingerprint,
                access.encode(result),
                store.now());
        return result;
    }

    public Map<String, Object> create(ApiAccess.Principal caller, String idem, String goal) {
        return create(caller, idem, goal, 86400);
    }

    public Map<String, Object> create(
            ApiAccess.Principal caller, String idem, String goal, int seconds) {
        text(goal, 2000);
        if (seconds < 60 || seconds > 2592000) throw new ApiProblem(400, "INVALID_WORK_DEADLINE");
        String fingerprint = hash(List.of(goal, seconds)),
                identity = ApiAccess.hash(access.scopeKey(caller, "work.create\n" + key(idem)));
        return command(
                caller,
                "work:write",
                () -> {
                    var old =
                            rows(
                                    "SELECT work_id,request_hash FROM agent_work_item WHERE"
                                            + " client_id=? AND idempotency_hash=?",
                                    caller.clientId(),
                                    identity);
                    if (!old.isEmpty()) {
                        if (!fingerprint.equals(old.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return viewLocked(caller, (String) old.getFirst().get("work_id"));
                    }
                    access.requireBusinessCreation(caller);
                    int all =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_work_item WHERE client_id=?",
                                    Integer.class,
                                    caller.clientId());
                    int scope =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_work_item WHERE client_id=? AND"
                                            + " tenant_hash=? AND subject_hash=?",
                                    Integer.class,
                                    caller.clientId(),
                                    ApiAccess.hash(caller.businessTenant()),
                                    ApiAccess.hash(caller.businessSubject()));
                    if (all >= maxRetained || scope >= maxScopeRetained)
                        throw new ApiProblem(429, "WORK_STORAGE_LIMITED");
                    String work = UUID.randomUUID().toString();
                    long at = store.now();
                    db.update(
                            "INSERT INTO"
                                + " agent_work_item(work_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,goal,created_at,deadline,idempotency_hash,request_hash)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                            work,
                            caller.clientId(),
                            caller.businessTenant(),
                            caller.businessSubject(),
                            ApiAccess.hash(caller.businessTenant()),
                            ApiAccess.hash(caller.businessSubject()),
                            goal,
                            at,
                            at + 1000L * seconds,
                            identity,
                            fingerprint);
                    return viewLocked(caller, work);
                });
    }

    /**
     * Administrator-only projections: controller authenticates separately, no model or mutation
     * authority.
     */
    public Map<String, Object> adminList(String clientId, String cursor, int limit) {
        if (limit < 1 || limit > 100) throw new ApiProblem(400, "INVALID_LIMIT");
        if (cursor != null) id(cursor);
        String client = access.client(clientId).id();
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    var args = new ArrayList<Object>();
                    args.add(client);
                    if (cursor != null) args.add(cursor);
                    args.add(limit + 1);
                    var found =
                            rows(
                                    "SELECT"
                                        + " work_id,business_tenant,business_subject,goal,status,revision,created_at,deadline,"
                                        + "                 (SELECT COUNT(*) FROM"
                                        + " agent_work_attention a WHERE"
                                        + " a.work_id=agent_work_item.work_id AND a.state='OPEN')"
                                        + " AS attention_count,                 (SELECT COUNT(*)"
                                        + " FROM agent_work_attempt a JOIN agent_api_task t ON"
                                        + " t.task_id=a.task_id JOIN agent_run r ON"
                                        + " r.run_id=t.run_id WHERE"
                                        + " a.work_id=agent_work_item.work_id AND r.status IN"
                                        + " ('CREATED','RUNNING')) AS active_count,                "
                                        + " (SELECT MAX(r.status) FROM agent_work_recovery r WHERE"
                                        + " r.work_id=agent_work_item.work_id) AS recovery_status,"
                                        + " (SELECT COUNT(*) FROM agent_work_input i WHERE"
                                        + " i.work_id=agent_work_item.work_id AND"
                                        + " i.state='RETURNED') AS returned_count, (SELECT COUNT(*)"
                                        + " FROM agent_work_input i WHERE"
                                        + " i.work_id=agent_work_item.work_id AND"
                                        + " i.state='PENDING') AS pending_count, (SELECT COUNT(*)"
                                        + " FROM agent_work_wakeup w WHERE"
                                        + " w.work_id=agent_work_item.work_id AND"
                                        + " w.status='SCHEDULED') AS scheduled_count, (SELECT"
                                        + " COUNT(*) FROM agent_work_wakeup w WHERE"
                                        + " w.work_id=agent_work_item.work_id AND"
                                        + " w.status='BLOCKED' AND NOT EXISTS(SELECT 1 FROM"
                                        + " agent_work_wakeup n WHERE n.work_id=w.work_id AND"
                                        + " n.wakeup_hash=w.wakeup_hash AND n.version>w.version))"
                                        + " AS blocked_wakeup_count FROM agent_work_item WHERE"
                                        + " client_id=?"
                                            + (cursor == null ? "" : " AND work_id>?")
                                            + " ORDER BY work_id LIMIT ?",
                                    args.toArray());
                    for (var row : found) {
                        String stage = (String) row.get("status");
                        if ("OPEN".equals(stage)) {
                            stage =
                                    number(row, "attention_count") > 0
                                            ? "WAITING_INPUT"
                                            : number(row, "active_count") > 0
                                                    ? "WORKING"
                                                    : "BLOCKED".equals(row.get("recovery_status"))
                                                            ? "BLOCKED"
                                                            : "RECOVERING"
                                                                            .equals(
                                                                                    row.get(
                                                                                            "recovery_status"))
                                                                    ? "RECOVERING"
                                                                    : number(row, "returned_count")
                                                                                    > 0
                                                                            ? "ROUTING"
                                                                            : number(
                                                                                                    row,
                                                                                                    "pending_count")
                                                                                            > 0
                                                                                    ? "IDLE"
                                                                                    : number(
                                                                                                            row,
                                                                                                            "scheduled_count")
                                                                                                    > 0
                                                                                            ? "WAITING_EVENT"
                                                                                            : number(
                                                                                                                    row,
                                                                                                                    "blocked_wakeup_count")
                                                                                                            > 0
                                                                                                    ? "BLOCKED"
                                                                                                    : "IDLE";
                            if (number(row, "deadline") <= store.now()) stage = "EXPIRED";
                        }
                        row.put("stage", stage);
                        row.put("lifecycle", TaskLifecycle.of(stage));
                    }
                    boolean more = found.size() > limit;
                    var items = found.subList(0, Math.min(limit, found.size()));
                    var result = new LinkedHashMap<String, Object>();
                    result.put("items", List.copyOf(items));
                    result.put("nextCursor", more ? items.getLast().get("work_id") : null);
                    return result;
                });
    }

    public Map<String, Object> adminView(String clientId, String work) {
        String client = access.client(clientId).id();
        id(work);
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    var found =
                            rows(
                                    "SELECT business_tenant,business_subject FROM agent_work_item"
                                            + " WHERE client_id=? AND work_id=?",
                                    client,
                                    work);
                    if (found.isEmpty()) throw new ApiProblem(404, "WORK_NOT_FOUND");
                    var row = found.getFirst();
                    return viewLocked(
                            new ApiAccess.Principal(
                                    client,
                                    "",
                                    Set.of(),
                                    (String) row.get("business_tenant"),
                                    (String) row.get("business_subject")),
                            work);
                });
    }

    /** Read-only console projection; task must belong to the exact selected work and client. */
    public Map<String, Object> adminExecution(String clientId, String work, String task) {
        String client = access.client(clientId).id();
        id(work);
        id(task);
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    var workRows =
                            rows(
                                    "SELECT business_tenant,business_subject FROM agent_work_item"
                                            + " WHERE client_id=? AND work_id=?",
                                    client,
                                    work);
                    if (workRows.isEmpty()) throw new ApiProblem(404, "WORK_NOT_FOUND");
                    var found =
                            rows(
                                    "SELECT t.*,r.status AS run_status,r.updated_at,r.finished_at"
                                        + " FROM agent_work_attempt a JOIN agent_api_task t ON"
                                        + " t.task_id=a.task_id JOIN agent_run r ON"
                                        + " r.run_id=t.run_id WHERE a.work_id=? AND a.task_id=? AND"
                                        + " t.client_id=?",
                                    work,
                                    task,
                                    client);
                    if (found.size() != 1) throw new ApiProblem(404, "TASK_NOT_FOUND");
                    var row = found.getFirst();
                    var scope = workRows.getFirst();
                    access.requireTaskScope(
                            new ApiAccess.Principal(
                                    client,
                                    "",
                                    Set.of(),
                                    (String) scope.get("business_tenant"),
                                    (String) scope.get("business_subject")),
                            (String) row.get("session_id"),
                            "TASK_NOT_FOUND");
                    var view = tasks.viewRow(row);
                    var result = new LinkedHashMap<String, Object>();
                    result.put("execution", TaskExecutionReport.read(db, row, view, store.now()));
                    String body = (String) row.get("result_json");
                    boolean valid = "VALIDATED".equals(row.get("result_status"));
                    result.put("result_available", valid && body != null);
                    result.put("result_omitted", valid && body != null && body.length() > 64000);
                    if (valid && body != null && body.length() <= 64000)
                        result.put("result", access.decode(body, JsonNode.class));
                    return result;
                });
    }

    public Map<String, Object> list(ApiAccess.Principal caller, String cursor, int limit) {
        if (limit < 1 || limit > 100) throw new ApiProblem(400, "INVALID_LIMIT");
        if (cursor != null) id(cursor);
        return command(
                caller,
                "work:read",
                () -> {
                    var args =
                            new ArrayList<Object>(
                                    List.of(
                                            caller.clientId(),
                                            ApiAccess.hash(caller.businessTenant()),
                                            ApiAccess.hash(caller.businessSubject())));
                    if (cursor != null) args.add(cursor);
                    args.add(limit + 1);
                    var rows =
                            rows(
                                    "SELECT"
                                        + " work_id,business_tenant,business_subject,goal,status,revision,created_at,deadline"
                                        + " FROM agent_work_item WHERE client_id=? AND"
                                        + " tenant_hash=? AND subject_hash=?"
                                            + (cursor == null ? "" : " AND work_id>?")
                                            + " ORDER BY work_id LIMIT ?",
                                    args.toArray());
                    for (var row : rows)
                        access.requireBusinessScope(
                                caller,
                                (String) row.remove("business_tenant"),
                                (String) row.remove("business_subject"),
                                "WORK_NOT_FOUND");
                    boolean more = rows.size() > limit;
                    var items = rows.subList(0, Math.min(limit, rows.size()));
                    var response = new LinkedHashMap<String, Object>();
                    response.put("items", List.copyOf(items));
                    response.put("next_cursor", more ? items.getLast().get("work_id") : null);
                    return response;
                });
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String work) {
        return command(caller, "work:read", () -> viewLocked(caller, work));
    }

    public Map<String, Object> append(
            ApiAccess.Principal caller, String work, String event, long expected, String body) {
        text(body, 4000);
        String eventHash = ApiAccess.hash(key(event)), fingerprint = ApiAccess.hash(body);
        return command(
                caller,
                "work:write",
                () -> {
                    var parent = owned(caller, work);
                    var rows =
                            rows(
                                    "SELECT input_id,request_hash,work_id FROM agent_work_input"
                                            + " WHERE origin_work_id=? AND event_hash=?",
                                    work,
                                    eventHash);
                    if (!rows.isEmpty()) {
                        if (!fingerprint.equals(rows.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return Map.of(
                                "input_id",
                                rows.getFirst().get("input_id"),
                                "owner_work_id",
                                rows.getFirst().get("work_id"));
                    }
                    revision(parent, expected);
                    open(parent);
                    inputQuota(work);
                    String input = insertInput(work, eventHash, fingerprint, body);
                    advance(work);
                    return Map.of("input_id", input, "owner_work_id", work);
                });
    }

    private String insertInput(String work, String eventHash, String fingerprint, String body) {
        return insertLinkedInput(work, eventHash, fingerprint, body, null, false);
    }

    String insertLinkedInput(
            String work,
            String eventHash,
            String fingerprint,
            String body,
            String source,
            boolean automatic) {
        String input = UUID.randomUUID().toString(), root = input;
        int depth = 0;
        if (source != null) {
            var parent = inputLocked(work, source);
            root = Objects.toString(parent.get("lineage_root"), source);
            depth = ((Number) parent.get("lineage_depth")).intValue() + (automatic ? 1 : 0);
            if (depth > MAX_LINEAGE_DEPTH) throw new ApiProblem(409, "WORK_LINEAGE_LIMITED");
        }
        db.update(
                "INSERT INTO"
                    + " agent_work_input(input_id,origin_work_id,work_id,event_hash,request_hash,body,created_at,lineage_root,parent_input_id,lineage_depth)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                input,
                work,
                work,
                eventHash,
                fingerprint,
                body,
                store.now(),
                root,
                source,
                depth);
        return input;
    }

    Map<String, Object> inputLocked(String work, String input) {
        id(input);
        var rows =
                rows(
                        "SELECT * FROM agent_work_input WHERE work_id=? AND input_id=? FOR UPDATE",
                        work,
                        input);
        if (rows.isEmpty()) throw new ApiProblem(404, "WORK_INPUT_NOT_FOUND");
        return rows.getFirst();
    }

    public Map<String, Object> input(ApiAccess.Principal caller, String work, String input) {
        return command(
                caller,
                "work:read",
                () -> {
                    owned(caller, work);
                    var result = new LinkedHashMap<>(inputLocked(work, input));
                    result.remove("event_hash");
                    result.remove("request_hash");
                    return result;
                });
    }

    public Map<String, Object> dispatch(
            ApiAccess.Principal caller,
            String work,
            String input,
            long expected,
            ApiTasks.Request request) {
        return dispatch(caller, work, input, expected, request, "");
    }

    public Map<String, Object> dispatch(
            ApiAccess.Principal caller,
            String work,
            String input,
            long expected,
            ApiTasks.Request request,
            String traceParent) {
        Objects.requireNonNull(request);
        return command(
                caller,
                "work:execute",
                () -> {
                    var parent = owned(caller, work);
                    var item = inputLocked(work, input);
                    String fingerprint = hash(request);
                    var prior =
                            rows(
                                    "SELECT attempt_id,task_id,request_hash FROM agent_work_attempt"
                                            + " WHERE input_id=?",
                                    input);
                    if (!prior.isEmpty()) {
                        if (!fingerprint.equals(prior.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return Map.of(
                                "attempt_id",
                                prior.getFirst().get("attempt_id"),
                                "task",
                                tasks.viewWorkInput(
                                        caller, (String) prior.getFirst().get("task_id")));
                    }
                    if (store.executionFloor() > 0
                            && number(item, "created_at") <= store.executionFloor())
                        throw new ApiProblem(409, "HISTORICAL_INPUT_HELD");
                    revision(parent, expected);
                    open(parent);
                    if (!"PENDING".equals(item.get("state")))
                        throw new ApiProblem(409, "WORK_INPUT_NOT_PENDING");
                    if (active(work)) throw new ApiProblem(409, "WORK_EXECUTION_ACTIVE");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_work_input WHERE work_id=? AND"
                                            + " state='DISPATCHED'",
                                    Integer.class,
                                    work)
                            > 0) throw new ApiProblem(409, "WORK_REPORT_REQUIRED");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_work_attention WHERE work_id=? AND"
                                            + " state='OPEN'",
                                    Integer.class,
                                    work)
                            > 0) throw new ApiProblem(409, "WORK_AWAITING_INPUT");
                    if (executions(work).size() >= MAX_ATTEMPTS)
                        throw new ApiProblem(429, "WORK_ATTEMPT_LIMITED");
                    var task =
                            tasks.submitWorkInput(
                                    caller,
                                    input,
                                    request,
                                    number(parent, "deadline"),
                                    traceParent,
                                    work);
                    String attempt = UUID.randomUUID().toString();
                    db.update(
                            "INSERT INTO"
                                + " agent_work_attempt(attempt_id,attempt_no,work_id,input_id,task_id,request_hash,created_at)"
                                + " VALUES(?,?,?,?,?,?,?)",
                            attempt,
                            executions(work).size() + 1,
                            work,
                            input,
                            task.get("id"),
                            fingerprint,
                            store.now());
                    db.update(
                            "UPDATE agent_work_input SET state='DISPATCHED',task_id=? WHERE"
                                    + " input_id=?",
                            task.get("id"),
                            input);
                    advance(work);
                    return Map.of("attempt_id", attempt, "task", task);
                });
    }

    /**
     * A routing hand-back is not execution or new authority; transfer requires the same exact
     * business scope.
     */
    /**
     * Backend orchestration metadata; never grants model or tool authority or answers attention.
     */
    public Map<String, Object> recovery(
            ApiAccess.Principal caller,
            String work,
            String idem,
            long expected,
            String status,
            String code,
            long retryAt,
            int attempts) {
        if (!Set.of("RECOVERING", "BLOCKED", "RESOLVED").contains(status)
                || code == null
                || !code.matches("[A-Z][A-Z0-9_]{0,63}")
                || attempts < 0
                || attempts > 32
                || retryAt < 0
                || status.equals("RESOLVED") != code.equals("NONE")
                || !status.equals("RECOVERING") && retryAt != 0)
            throw new ApiProblem(400, "INVALID_WORK_RECOVERY");
        return command(
                caller,
                "work:write",
                () -> {
                    var parent = owned(caller, work);
                    return journal(
                            work,
                            idem,
                            List.of("recovery", expected, status, code, retryAt, attempts),
                            () -> {
                                revision(parent, expected);
                                open(parent);
                                boolean knownCode =
                                        Set.of(
                                                        "NONE",
                                                        "EXECUTION_FAILED",
                                                        "MODEL_UPSTREAM_ERROR",
                                                        "MODEL_RATE_LIMITED",
                                                        "MODEL_UPSTREAM_UNAVAILABLE",
                                                        "MODEL_OUTPUT_LIMIT",
                                                        "MODEL_AUTH_REJECTED",
                                                        "MODEL_REQUEST_REJECTED",
                                                        "MODEL_CONTENT_FILTERED",
                                                        "RESULT_SCHEMA_INVALID",
                                                        "TASK_DEADLINE_EXCEEDED",
                                                        "CONTEXT_RESOURCE_DELETED",
                                                        "MODEL_FIRST_RESPONSE_TIMEOUT",
                                                        "MODEL_IDLE_TIMEOUT",
                                                        "MODEL_GENERATION_TIMEOUT")
                                                .contains(code);

                                // An unfamiliar adapter code must be the exact durable root of
                                // this Work's latest owned failed Task, never free-form metadata.
                                if (!knownCode) {
                                    var prior = executions(work);
                                    if (prior.isEmpty())
                                        throw new ApiProblem(400, "INVALID_WORK_RECOVERY");
                                    var task =
                                            tasks.viewWorkInput(
                                                    caller,
                                                    (String) prior.getLast().get("task_id"));
                                    if (!Set.of("FAILED", "EXPIRED").contains(task.get("status"))
                                            || !code.equals(task.get("error")))
                                        throw new ApiProblem(400, "INVALID_WORK_RECOVERY");
                                }
                                if (status.equals("RECOVERING")
                                        && (retryAt <= store.now()
                                                || retryAt >= number(parent, "deadline")))
                                    throw new ApiProblem(400, "INVALID_WORK_RECOVERY_TIME");
                                db.update("DELETE FROM agent_work_recovery WHERE work_id=?", work);
                                db.update(
                                        "INSERT INTO"
                                            + " agent_work_recovery(work_id,status,error_code,retry_at,attempt_count,updated_at)"
                                            + " VALUES(?,?,?,?,?,?)",
                                        work,
                                        status,
                                        code,
                                        retryAt,
                                        attempts,
                                        store.now());
                                history(work, null, "RECOVERY_SET", null, status + ": " + code);
                                advance(work);
                                return Map.of(
                                        "status",
                                        status,
                                        "error_code",
                                        code,
                                        "retry_at",
                                        retryAt,
                                        "attempt_count",
                                        attempts);
                            });
                });
    }

    /** Explicit successor input: preserve immutable failed Task and input ownership/lineage. */
    public Map<String, Object> retry(
            ApiAccess.Principal caller, String work, String input, String idem, long expected) {
        return command(
                caller,
                "work:write",
                () -> {
                    var parent = owned(caller, work);
                    return journal(
                            work,
                            idem,
                            List.of("retry-input", expected, input),
                            () -> {
                                revision(parent, expected);
                                open(parent);
                                var source = inputLocked(work, input);
                                if (!Set.of("DISPATCHED", "PROCESSED")
                                        .contains(source.get("state")))
                                    throw new ApiProblem(409, "WORK_RETRY_STATE_MISMATCH");
                                var attempts = executions(work);
                                if (attempts.isEmpty()
                                        || !attempts.getLast().get("input_id").equals(input))
                                    throw new ApiProblem(409, "WORK_STALE_ATTEMPT");
                                var last = attempts.getLast();
                                var task =
                                        tasks.viewWorkInput(caller, (String) last.get("task_id"));
                                boolean technicalFailure =
                                        "FAILED".equals(task.get("status"))
                                                || "EXPIRED".equals(task.get("status"))
                                                        && "TASK_DEADLINE_EXCEEDED"
                                                                .equals(task.get("error"));
                                if (!technicalFailure || active(work))
                                    throw new ApiProblem(409, "WORK_RETRY_STATE_MISMATCH");
                                String failedRun =
                                        db.queryForObject(
                                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                                String.class,
                                                last.get("task_id"));
                                if (org.streamagent.infrastructure.persistence.RunRecoveryDecisions
                                        .requiresReconciliation(db, failedRun))
                                    throw new ApiProblem(409, "WORK_RETRY_OUTCOME_UNKNOWN");
                                if (db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_tool_call c JOIN"
                                                    + " agent_api_task t ON c.run_id=t.run_id WHERE"
                                                    + " t.task_id=? AND (c.status='UNKNOWN' OR"
                                                    + " c.is_write=1 AND c.status IN"
                                                    + " ('STARTED','COMPLETED'))",
                                                Integer.class,
                                                last.get("task_id"))
                                        > 0)
                                    throw new ApiProblem(409, "WORK_RETRY_OUTCOME_UNKNOWN");
                                if (db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_work_input WHERE"
                                                        + " work_id=? AND parent_input_id=?",
                                                Integer.class,
                                                work,
                                                input)
                                        > 0)
                                    throw new ApiProblem(409, "WORK_RETRY_ALREADY_CREATED");
                                if (db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_work_attention WHERE"
                                                        + " work_id=? AND state='OPEN'",
                                                Integer.class,
                                                work)
                                        > 0) throw new ApiProblem(409, "WORK_AWAITING_INPUT");
                                inputQuota(work);
                                String body = (String) source.get("body");
                                String next =
                                        insertLinkedInput(
                                                work,
                                                ApiAccess.hash("retry:" + key(idem)),
                                                ApiAccess.hash(body),
                                                body,
                                                input,
                                                true);
                                db.update(
                                        "UPDATE agent_work_input SET state='PROCESSED' WHERE"
                                                + " input_id=?",
                                        input);
                                history(
                                        work,
                                        next,
                                        "RETRY_INPUT",
                                        null,
                                        "Technical retry of failed attempt");
                                advance(work);
                                return Map.of(
                                        "input_id",
                                        next,
                                        "owner_work_id",
                                        work,
                                        "parent_input_id",
                                        input);
                            });
                });
    }

    public Map<String, Object> disposition(
            ApiAccess.Principal caller,
            String work,
            String input,
            String idem,
            long expected,
            String action,
            String target,
            long targetRevision,
            String reason) {
        text(reason, 1000);
        if (!Set.of("RETURN", "ROUTE", "IGNORE").contains(action))
            throw new ApiProblem(400, "INVALID_WORK_DISPOSITION");
        return command(
                caller,
                "work:write",
                () -> {
                    var parent = owned(caller, work);
                    if (action.equals("ROUTE")) owned(caller, target);
                    return journal(
                            work,
                            idem,
                            Arrays.asList(
                                    "disposition",
                                    input,
                                    expected,
                                    action,
                                    target,
                                    targetRevision,
                                    reason),
                            () -> {
                                revision(parent, expected);
                                open(parent);
                                var item = inputLocked(work, input);
                                String state = (String) item.get("state");
                                if (action.equals("RETURN")) {
                                    if (!state.equals("PENDING"))
                                        throw new ApiProblem(409, "WORK_INPUT_NOT_PENDING");
                                    db.update(
                                            "UPDATE agent_work_input SET state='RETURNED' WHERE"
                                                    + " input_id=?",
                                            input);
                                } else if (action.equals("IGNORE")) {
                                    if (!Set.of("PENDING", "RETURNED").contains(state))
                                        throw new ApiProblem(409, "WORK_INPUT_OWNED_BY_EXECUTION");
                                    db.update(
                                            "UPDATE agent_work_input SET state='IGNORED' WHERE"
                                                    + " input_id=?",
                                            input);
                                } else {
                                    if (!state.equals("RETURNED") || work.equals(target))
                                        throw new ApiProblem(409, "WORK_INPUT_NOT_RETURNED");
                                    var destination = owned(caller, target);
                                    revision(destination, targetRevision);
                                    open(destination);
                                    // Transfer the reservation atomically; rollback restores the
                                    // source on refusal.
                                    db.update(
                                            "UPDATE agent_work_input SET state='IGNORED' WHERE"
                                                    + " input_id=?",
                                            input);
                                    inputQuota(target);
                                    if (number(item, "route_count") >= 8)
                                        throw new ApiProblem(409, "WORK_ROUTE_LIMITED");
                                    if (number(item, "lineage_depth") >= MAX_LINEAGE_DEPTH)
                                        throw new ApiProblem(409, "WORK_LINEAGE_LIMITED");
                                    db.update(
                                            "UPDATE agent_work_input SET"
                                                + " work_id=?,state='PENDING',route_count=route_count+1,lineage_depth=lineage_depth+1"
                                                + " WHERE input_id=?",
                                            target,
                                            input);
                                    advance(target);
                                }
                                db.update(
                                        "UPDATE agent_work_wakeup SET"
                                            + " status='CANCELLED',last_error='WORK_INPUT_DISPOSITION',finished_at=?"
                                            + " WHERE work_id=? AND source_input_id=? AND"
                                            + " status='SCHEDULED'",
                                        store.now(),
                                        work,
                                        input);
                                history(work, input, action, target, reason);
                                advance(work);
                                return Map.of(
                                        "input_id",
                                        input,
                                        "action",
                                        action,
                                        "owner_work_id",
                                        action.equals("ROUTE") ? target : work);
                            });
                });
    }

    public Map<String, Object> report(
            ApiAccess.Principal caller,
            String work,
            String idem,
            long expected,
            String attempt,
            String kind,
            String summary) {
        text(summary, 65536);
        if (!Set.of("PROGRESS", "WAITING_INPUT", "READY", "BLOCKED", "FAILED", "DROPPED")
                .contains(kind)) throw new ApiProblem(400, "INVALID_WORK_REPORT");
        return command(
                caller,
                "work:report",
                () -> {
                    var parent = owned(caller, work);
                    return journal(
                            work,
                            idem,
                            List.of("report", expected, attempt, kind, summary),
                            () -> {
                                revision(parent, expected);
                                open(parent);
                                var attempts =
                                        executions(work).stream()
                                                .filter(a -> a.get("attempt_id").equals(attempt))
                                                .toList();
                                if (attempts.isEmpty())
                                    throw new ApiProblem(404, "WORK_ATTEMPT_NOT_FOUND");
                                var selected = attempts.getFirst();
                                if (!executions(work).getLast().get("attempt_id").equals(attempt))
                                    throw new ApiProblem(409, "WORK_STALE_ATTEMPT");
                                if (!"DISPATCHED"
                                        .equals(
                                                inputLocked(work, (String) selected.get("input_id"))
                                                        .get("state")))
                                    throw new ApiProblem(409, "WORK_REPORT_ALREADY_FINAL");
                                boolean running =
                                        Set.of("CREATED", "RUNNING")
                                                .contains(selected.get("run_status"));
                                if (kind.equals("PROGRESS") ? !running : running)
                                    throw new ApiProblem(409, "WORK_REPORT_STATE_MISMATCH");
                                if (kind.equals("READY")
                                        && !selected.get("run_status").equals("COMPLETED"))
                                    throw new ApiProblem(409, "WORK_RESULT_NOT_VALIDATED");
                                if (db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_work_report WHERE"
                                                        + " work_id=?",
                                                Integer.class,
                                                work)
                                        >= MAX_REPORTS)
                                    throw new ApiProblem(429, "WORK_REPORT_LIMITED");
                                String report = UUID.randomUUID().toString();
                                db.update(
                                        "INSERT INTO"
                                            + " agent_work_report(report_id,work_id,attempt_id,kind,summary,created_at)"
                                            + " VALUES(?,?,?,?,?,?)",
                                        report,
                                        work,
                                        attempt,
                                        kind,
                                        summary,
                                        store.now());
                                if (!kind.equals("PROGRESS"))
                                    db.update(
                                            "UPDATE agent_work_input SET state='PROCESSED' WHERE"
                                                    + " input_id=?",
                                            selected.get("input_id"));
                                if (kind.equals("WAITING_INPUT")) {
                                    if (db.queryForObject(
                                                    "SELECT COUNT(*) FROM agent_work_attention"
                                                            + " WHERE work_id=? AND state='OPEN'",
                                                    Integer.class,
                                                    work)
                                            > 0) throw new ApiProblem(409, "WORK_AWAITING_INPUT");
                                    db.update(
                                            "INSERT INTO"
                                                + " agent_work_attention(attention_id,work_id,report_id,question,created_at)"
                                                + " VALUES(?,?,?,?,?)",
                                            report,
                                            work,
                                            report,
                                            summary,
                                            store.now());
                                }
                                advance(work);
                                return Map.of(
                                        "report_id",
                                        report,
                                        "kind",
                                        kind,
                                        "attention_id",
                                        kind.equals("WAITING_INPUT") ? report : "");
                            });
                });
    }

    public Map<String, Object> answer(
            ApiAccess.Principal caller,
            String work,
            String attention,
            String idem,
            long expected,
            String response) {
        text(response, 4000);
        return command(
                caller,
                "work:write",
                () -> {
                    var parent = owned(caller, work);
                    return journal(
                            work,
                            idem,
                            List.of("answer", attention, expected, response),
                            () -> {
                                revision(parent, expected);
                                open(parent);
                                var rows =
                                        rows(
                                                "SELECT state FROM agent_work_attention WHERE"
                                                    + " work_id=? AND attention_id=? FOR UPDATE",
                                                work,
                                                attention);
                                if (rows.isEmpty())
                                    throw new ApiProblem(404, "WORK_ATTENTION_NOT_FOUND");
                                if (!rows.getFirst().get("state").equals("OPEN"))
                                    throw new ApiProblem(409, "WORK_ATTENTION_RESOLVED");
                                inputQuota(work);
                                String source =
                                        db.queryForObject(
                                                "SELECT a.input_id FROM agent_work_attention q JOIN"
                                                        + " agent_work_report r ON"
                                                        + " r.report_id=q.report_id JOIN"
                                                        + " agent_work_attempt a ON"
                                                        + " a.attempt_id=r.attempt_id WHERE"
                                                        + " q.attention_id=? AND q.work_id=?",
                                                String.class,
                                                attention,
                                                work);
                                String input =
                                        insertLinkedInput(
                                                work,
                                                ApiAccess.hash("attention\n" + attention),
                                                ApiAccess.hash(response),
                                                response,
                                                source,
                                                false);
                                db.update(
                                        "UPDATE agent_work_attention SET"
                                                + " state='RESOLVED',response_input_id=? WHERE"
                                                + " attention_id=?",
                                        input,
                                        attention);
                                advance(work);
                                return Map.of("attention_id", attention, "input_id", input);
                            });
                });
    }

    public Map<String, Object> transition(
            ApiAccess.Principal caller,
            String work,
            String idem,
            long expected,
            String action,
            String reason) {
        boolean archive = "ARCHIVE".equals(action);
        text(reason, 1000);
        if (!Set.of("END", "RESUME", "STOP", "ARCHIVE").contains(action))
            throw new ApiProblem(400, "INVALID_WORK_TRANSITION");
        return command(
                caller,
                "work:write",
                () -> {
                    var parent = owned(caller, work);
                    return journal(
                            work,
                            idem,
                            List.of("transition", expected, action, reason),
                            () -> {
                                revision(parent, expected);
                                if (!action.equals("STOP")
                                        && !archive
                                        && number(parent, "deadline") <= store.now())
                                    throw new ApiProblem(409, "WORK_DEADLINE_EXCEEDED");
                                if (action.equals("RESUME")) {
                                    if (!parent.get("status").equals("ENDED"))
                                        throw new ApiProblem(409, "WORK_NOT_RESUMABLE");
                                } else {
                                    if (action.equals("STOP") || archive) {
                                        if (!parent.get("status").equals("OPEN"))
                                            throw new ApiProblem(409, "WORK_NOT_OPEN");
                                    } else open(parent);
                                    if (action.equals("STOP") || archive) {
                                        access.requireKey(caller, "tasks:cancel");
                                        for (var execution : executions(work))
                                            if (Set.of("CREATED", "RUNNING")
                                                    .contains(execution.get("run_status")))
                                                tasks.cancelWorkInput(
                                                        caller, (String) execution.get("task_id"));
                                        db.update(
                                                "UPDATE agent_work_input SET state='IGNORED' WHERE"
                                                        + " work_id=? AND state IN"
                                                        + " ('PENDING','RETURNED')",
                                                work);
                                        db.update(
                                                "UPDATE agent_work_wakeup SET"
                                                    + " status='CANCELLED',last_error='WORK_STOPPED',finished_at=?"
                                                    + " WHERE work_id=? AND status='SCHEDULED'",
                                                store.now(),
                                                work);
                                        db.update(
                                                "UPDATE agent_work_attention SET state='CANCELLED'"
                                                        + " WHERE work_id=? AND state='OPEN'",
                                                work);
                                        db.update(
                                                "UPDATE agent_work_recovery SET"
                                                    + " status='RESOLVED',error_code='NONE',retry_at=0,updated_at=?"
                                                    + " WHERE work_id=?",
                                                store.now(),
                                                work);
                                    } else if (db.queryForObject(
                                                            "SELECT COUNT(*) FROM"
                                                                    + " agent_work_recovery WHERE"
                                                                    + " work_id=? AND status IN"
                                                                    + " ('RECOVERING','BLOCKED')",
                                                            Integer.class,
                                                            work)
                                                    > 0
                                            || db.queryForObject(
                                                            "SELECT COUNT(*) FROM agent_work_wakeup"
                                                                    + " WHERE work_id=? AND"
                                                                    + " status='SCHEDULED'",
                                                            Integer.class,
                                                            work)
                                                    > 0
                                            || active(work)
                                            || db.queryForObject(
                                                            "SELECT COUNT(*) FROM agent_work_input"
                                                                + " WHERE work_id=? AND state IN"
                                                                + " ('PENDING','RETURNED','DISPATCHED')",
                                                            Integer.class,
                                                            work)
                                                    > 0
                                            || db.queryForObject(
                                                            "SELECT COUNT(*) FROM"
                                                                    + " agent_work_attention WHERE"
                                                                    + " work_id=? AND state='OPEN'",
                                                            Integer.class,
                                                            work)
                                                    > 0)
                                        throw new ApiProblem(409, "WORK_UNFINISHED");
                                }
                                String status =
                                        action.equals("RESUME")
                                                ? "OPEN"
                                                : action.equals("STOP") ? "STOPPED" : "ENDED";
                                db.update(
                                        "UPDATE agent_work_item SET status=? WHERE work_id=?",
                                        status,
                                        work);
                                history(work, null, action, null, reason);
                                advance(work);
                                return Map.of("id", work, "status", status);
                            });
                });
    }

    void history(String work, String input, String action, String target, String reason) {
        db.update(
                "INSERT INTO"
                    + " agent_work_history(event_id,work_id,input_id,action,target_work_id,reason,created_at)"
                    + " VALUES(?,?,?,?,?,?,?)",
                UUID.randomUUID().toString(),
                work,
                input,
                action,
                target,
                reason,
                store.now());
    }
}
