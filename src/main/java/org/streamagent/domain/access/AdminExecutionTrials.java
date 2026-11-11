package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;
import java.util.function.Supplier;

/**
 * Console-only adapter. The controller authenticates the administrator; every operation also checks
 * an application Key ID.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
public class AdminExecutionTrials {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExecutionInteractions interactions;

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ExecutionDefinitions definitions;
    private final ExecutionTasks tasks;
    private final TenantGovernance governance;
    private final AdminAudit audit;

    public AdminExecutionTrials(
            JdbcTemplate db,
            ApiAccess access,
            ExecutionDefinitions definitions,
            ExecutionTasks tasks,
            TenantGovernance governance,
            AdminAudit audit) {
        this.db = db;
        this.access = access;
        this.definitions = definitions;
        this.tasks = tasks;
        this.governance = governance;
        this.audit = audit;
    }

    public CatalogPage<Map<String, Object>> capabilities(
            String client, String keyId, int limit, String cursor) {
        var caller = access.authenticateAdminTrial(client, keyId, "capabilities:read");
        return scoped(
                caller,
                "capabilities:read",
                () -> definitions.publicPage(access.client(caller.clientId()), limit, cursor));
    }

    public CatalogPage<Map<String, Object>> recent(
            String client, String keyId, int limit, String cursor) {
        var caller = access.authenticateAdminTrial(client, keyId, "tasks:read");
        return scoped(
                caller,
                "tasks:read",
                () -> {
                    CatalogPage.requireLimit(limit);
                    String scope = "admin-trials:" + caller.clientId();
                    var position = CatalogPage.position(cursor, scope, 2);
                    var args = new ArrayList<Object>();
                    args.add(caller.clientId());
                    if (position != null) {
                        long created;
                        try {
                            created = Long.parseLong(position[0]);
                            if (created < 0
                                    || !Long.toString(created).equals(position[0])
                                    || !uuid(position[1])) throw new IllegalArgumentException();
                        } catch (IllegalArgumentException invalid) {
                            throw new ApiProblem(400, "INVALID_PAGE_CURSOR");
                        }
                        args.add(created);
                        args.add(created);
                        args.add(position[1]);
                    }
                    args.add(limit + 1);
                    // Never materialize definition/input/result JSON for a metadata page.
                    var rows =
                            db.query(
                                    "SELECT"
                                        + " t.task_id,t.client_id,t.actor_id,t.created_at,w.execution_mode,w.status,w.revision,w.deadline,w.finished_at"
                                        + " FROM agent_admin_execution_trial t JOIN"
                                        + " agent_api_workflow w ON w.workflow_id=t.task_id AND"
                                        + " w.client_id=t.client_id WHERE t.client_id=?"
                                            + (position == null
                                                    ? ""
                                                    : " AND (t.created_at<? OR (t.created_at=? AND"
                                                            + " t.task_id<?))")
                                            + " ORDER BY t.created_at DESC,t.task_id DESC LIMIT ?",
                                    (r, n) -> {
                                        var value = new LinkedHashMap<String, Object>();
                                        value.put("id", r.getString("task_id"));
                                        value.put("client_id", r.getString("client_id"));
                                        value.put("actor_id", r.getString("actor_id"));
                                        value.put("created_at", r.getLong("created_at"));
                                        value.put("mode", r.getString("execution_mode"));
                                        value.put("status", r.getString("status"));
                                        value.put("revision", r.getLong("revision"));
                                        value.put("deadline", r.getLong("deadline"));
                                        value.put("finished_at", r.getLong("finished_at"));
                                        return (Map<String, Object>) value;
                                    },
                                    args.toArray());
                    return CatalogPage.of(
                            rows,
                            limit,
                            row ->
                                    CatalogPage.cursor(
                                            scope,
                                            Long.toString(
                                                    ((Number) row.get("created_at")).longValue()),
                                            (String) row.get("id")));
                });
    }

    public Map<String, Object> submit(
            String client,
            String keyId,
            String idempotency,
            ExecutionTasks.Request request,
            String traceParent,
            String actor) {
        actor(actor);
        var caller =
                access.authenticateAdminTrial(client, keyId, "tasks:create", Set.of("tasks:read"));
        return scoped(
                caller,
                "tasks:create",
                () -> {
                    access.requireKey(caller, "tasks:read");
                    var task = tasks.submitTrial(caller, idempotency, request, traceParent);
                    String id = (String) task.get("id");
                    var existing =
                            db.queryForList(
                                    "SELECT client_id FROM agent_admin_execution_trial WHERE"
                                            + " task_id=?",
                                    String.class,
                                    id);
                    if (existing.isEmpty()) {
                        db.update(
                                "INSERT INTO"
                                    + " agent_admin_execution_trial(task_id,client_id,actor_id,created_at)"
                                    + " VALUES(?,?,?,?)",
                                id,
                                caller.clientId(),
                                actor,
                                DatabaseClock.now(db));
                        audit.record(
                                actor,
                                ApiAccess.tenant(caller.clientId()),
                                "",
                                "execution_trial_created",
                                Map.of(
                                        "task_id",
                                        id,
                                        "client_id",
                                        caller.clientId(),
                                        "key_id",
                                        caller.keyId(),
                                        "capability_id",
                                        task.get("capability_id"),
                                        "capability_version",
                                        task.get("capability_version"),
                                        "mode",
                                        task.get("mode")));
                    } else if (!existing.getFirst().equals(caller.clientId()))
                        throw new ApiProblem(404, "TRIAL_NOT_FOUND");
                    return task;
                });
    }

    public ApiAccess.Principal eventCaller(String client, String keyId, String task, String node) {
        var caller = access.authenticateAdminTrial(client, keyId, "tasks:read");
        return scoped(
                caller,
                "tasks:read",
                () -> {
                    owned(caller, task);
                    if (node != null
                            && db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_api_workflow_node WHERE"
                                                + " workflow_id=? AND node_id=? AND task_id IS NOT"
                                                + " NULL",
                                            Integer.class,
                                            task,
                                            node)
                                    != 1) throw new ApiProblem(404, "TRIAL_NODE_NOT_FOUND");
                    return caller;
                });
    }

    public Map<String, Object> eventNode(String task, String node) {
        var rows =
                db.queryForList(
                        "SELECT task_id,definition_json FROM agent_api_workflow_node WHERE"
                                + " workflow_id=? AND node_id=? AND task_id IS NOT NULL",
                        task,
                        node);
        if (rows.isEmpty()) throw new ApiProblem(404, "TRIAL_NODE_NOT_FOUND");
        var row = rows.getFirst();
        return Map.of(
                "task_id",
                row.get("task_id"),
                "protocol",
                access.decode((String) row.get("definition_json"), ApiAccess.Definition.class)
                        .protocolVersion());
    }

    public Map<String, Object> view(String client, String keyId, String task) {
        var caller = access.authenticateAdminTrial(client, keyId, "tasks:read");
        return scoped(
                caller,
                "tasks:read",
                () -> {
                    owned(caller, task);
                    return tasks.view(caller, task);
                });
    }

    public Map<String, Object> result(String client, String keyId, String task) {
        var caller = access.authenticateAdminTrial(client, keyId, "tasks:read");
        return scoped(
                caller,
                "tasks:read",
                () -> {
                    owned(caller, task);
                    return tasks.result(caller, task);
                });
    }

    public Map<String, Object> interactions(String client, String keyId, String task) {
        var caller = access.authenticateAdminTrial(client, keyId, "tasks:read");
        return scoped(
                caller,
                "tasks:read",
                () -> {
                    owned(caller, task);
                    return interactions.list(caller, task);
                });
    }

    public Map<String, Object> interaction(
            String client, String keyId, String task, String interaction) {
        var caller = access.authenticateAdminTrial(client, keyId, "tasks:read");
        return scoped(
                caller,
                "tasks:read",
                () -> {
                    owned(caller, task);
                    return interactions.view(caller, task, interaction);
                });
    }

    public Map<String, Object> respond(
            String client,
            String keyId,
            String task,
            String interaction,
            long revision,
            String requestHash,
            com.fasterxml.jackson.databind.JsonNode response,
            String idempotency,
            String actor) {
        actor(actor);
        var caller =
                access.authenticateAdminTrial(client, keyId, "tasks:respond", Set.of("tasks:read"));
        return scoped(
                caller,
                "tasks:respond",
                () -> {
                    access.requireKey(caller, "tasks:read");
                    owned(caller, task);
                    if (idempotency == null || !idempotency.matches("[A-Za-z0-9_.:-]{1,128}"))
                        throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                    boolean replay =
                            db.queryForObject(
                                            "SELECT COUNT(*) FROM"
                                                    + " agent_execution_interaction_command WHERE"
                                                    + " interaction_id=? AND idempotency_hash=?",
                                            Integer.class,
                                            interaction,
                                            ApiAccess.hash(idempotency))
                                    > 0;
                    var receipt =
                            interactions.respond(
                                    caller,
                                    task,
                                    interaction,
                                    revision,
                                    requestHash,
                                    response,
                                    idempotency);
                    if (!replay)
                        audit.record(
                                actor,
                                ApiAccess.tenant(caller.clientId()),
                                "",
                                "execution_trial_responded",
                                Map.of(
                                        "task_id",
                                        task,
                                        "interaction_id",
                                        interaction,
                                        "client_id",
                                        caller.clientId(),
                                        "key_id",
                                        caller.keyId(),
                                        "command_id",
                                        receipt.get("command_id")));
                    return receipt;
                });
    }

    public Map<String, Object> cancel(
            String client,
            String keyId,
            String task,
            long revision,
            String idempotency,
            String actor) {
        actor(actor);
        var caller = access.authenticateAdminTrial(client, keyId, "tasks:cancel");
        return scoped(
                caller,
                "tasks:cancel",
                () -> {
                    owned(caller, task);
                    if (idempotency == null || !idempotency.matches("[A-Za-z0-9_.:-]{1,128}"))
                        throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                    boolean replay =
                            db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_api_workflow_command WHERE"
                                                    + " workflow_id=? AND idempotency_hash=?",
                                            Integer.class,
                                            task,
                                            ApiAccess.hash(idempotency))
                                    > 0;
                    var receipt = tasks.cancel(caller, task, revision, idempotency);
                    if (!replay)
                        audit.record(
                                actor,
                                ApiAccess.tenant(caller.clientId()),
                                "",
                                "execution_trial_cancelled",
                                Map.of(
                                        "task_id",
                                        task,
                                        "client_id",
                                        caller.clientId(),
                                        "key_id",
                                        caller.keyId(),
                                        "command_id",
                                        receipt.get("command_id"),
                                        "accepted_revision",
                                        receipt.get("accepted_revision")));
                    return receipt;
                });
    }

    private void owned(ApiAccess.Principal caller, String task) {
        if (!uuid(task)
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_admin_execution_trial t JOIN"
                                        + " agent_api_workflow w ON w.workflow_id=t.task_id AND"
                                        + " w.client_id=t.client_id WHERE t.task_id=? AND"
                                        + " t.client_id=?",
                                Integer.class,
                                task,
                                caller.clientId())
                        != 1) throw new ApiProblem(404, "TRIAL_NOT_FOUND");
    }

    private <T> T scoped(ApiAccess.Principal caller, String scope, Supplier<T> work) {
        try {
            return governance.tenant(
                    ApiAccess.tenant(caller.clientId()),
                    () -> {
                        access.requireKey(caller, scope);
                        return work.get();
                    });
        } catch (ApiProblem failure) {
            // A Key may be revoked between authentication and mutation; API 401
            // must not be mistaken for expiration of the independent admin cookie.
            if (failure.status == 401)
                throw new ApiProblem(
                        403,
                        "CLIENT_DISABLED".equals(failure.code)
                                ? "TRIAL_CLIENT_DISABLED"
                                : "TRIAL_KEY_UNAVAILABLE");
            throw failure;
        }
    }

    private static boolean uuid(String value) {
        return value != null && value.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}");
    }

    private static void actor(String value) {
        if (value == null || value.isBlank() || value.length() > 128)
            throw new ApiProblem(400, "INVALID_ADMIN_ACTOR");
    }
}
