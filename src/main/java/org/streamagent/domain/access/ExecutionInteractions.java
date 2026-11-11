package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.charset.StandardCharsets;
import java.util.*;

/** Application-authorized answers to immutable, durable workflow requests. */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
public final class ExecutionInteractions {
    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ApiWorkflows workflows;
    private final ExecutionDefinitions definitions;
    private final DurableStore store;
    private final TenantGovernance governance;

    public ExecutionInteractions(
            JdbcTemplate db,
            ApiAccess access,
            ApiWorkflows workflows,
            ExecutionDefinitions definitions,
            DurableStore store,
            TenantGovernance governance) {
        this.db = db;
        this.access = access;
        this.workflows = workflows;
        this.definitions = definitions;
        this.store = store;
        this.governance = governance;
    }

    private static void uuid(String value) {
        if (value == null || !value.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "INTERACTION_NOT_FOUND");
    }

    private static long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private Map<String, Object> parent(ApiAccess.Principal caller, String id) {
        uuid(id);
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_api_workflow WHERE workflow_id=? AND client_id=? AND"
                                + " execution_definition_json IS NOT NULL FOR UPDATE",
                        id,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "TASK_NOT_FOUND");
        access.requireWorkflowScope(caller, rows.getFirst(), "TASK_NOT_FOUND");
        return rows.getFirst();
    }

    private Map<String, Object> interaction(String task, String id) {
        uuid(id);
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_execution_interaction WHERE workflow_id=? AND"
                                + " interaction_id=? FOR UPDATE",
                        task,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "INTERACTION_NOT_FOUND");
        return rows.getFirst();
    }

    public Map<String, Object> list(ApiAccess.Principal caller, String taskId) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:read");
                    access.lockedClient(caller.clientId());
                    parent(caller, taskId);
                    return Map.of(
                            "items",
                            db
                                    .queryForList(
                                            "SELECT * FROM agent_execution_interaction WHERE"
                                                    + " workflow_id=? ORDER BY"
                                                    + " created_at,interaction_id FOR UPDATE",
                                            taskId)
                                    .stream()
                                    .map(this::viewRow)
                                    .toList());
                });
    }

    public Map<String, Object> view(
            ApiAccess.Principal caller, String taskId, String interactionId) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:read");
                    access.lockedClient(caller.clientId());
                    parent(caller, taskId);
                    return viewRow(interaction(taskId, interactionId));
                });
    }

    public Map<String, Object> respond(
            ApiAccess.Principal caller,
            String taskId,
            String interactionId,
            long expectedRevision,
            String requestHash,
            JsonNode response,
            String idempotencyKey) {
        return respond(
                caller,
                taskId,
                interactionId,
                expectedRevision,
                requestHash,
                response,
                idempotencyKey,
                null);
    }

    public Map<String, Object> respond(
            ApiAccess.Principal caller,
            String taskId,
            String interactionId,
            long expectedRevision,
            String requestHash,
            JsonNode response,
            String idempotencyKey,
            String delegationId) {
        if (idempotencyKey == null || !idempotencyKey.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        if (expectedRevision < 0
                || expectedRevision > 9007199254740991L
                || requestHash == null
                || !requestHash.matches("[a-f0-9]{64}"))
            throw new ApiProblem(400, "INVALID_REQUEST");
        var checked = boundedResponse(response);
        String hash = ApiAccess.hash(idempotencyKey);
        var command =
                JsonNodeFactory.instance
                        .objectNode()
                        .put("revision", expectedRevision)
                        .put("request_hash", requestHash);
        command.set("response", canonical(checked));
        if (delegationId != null) command.put("delegation_id", delegationId);
        String fingerprint = ApiAccess.hash(command.toString());
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:respond");
                    access.requireKey(caller, "tasks:read");
                    var client = access.lockedClient(caller.clientId());
                    var parent = parent(caller, taskId);
                    if (!Objects.equals(parent.get("delegation_id"), delegationId))
                        throw new ApiProblem(403, "DELEGATION_MISMATCH");
                    // Parent precedes nodes/interactions across coordination, cancellation and
                    // answering.
                    workflows.nodes(taskId);
                    var item = interaction(taskId, interactionId);
                    var previous =
                            db.queryForList(
                                    "SELECT request_hash,receipt_json FROM"
                                            + " agent_execution_interaction_command WHERE"
                                            + " interaction_id=? AND idempotency_hash=?",
                                    interactionId,
                                    hash);
                    if (!previous.isEmpty()) {
                        if (!fingerprint.equals(previous.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> receipt =
                                access.decode(
                                        (String) previous.getFirst().get("receipt_json"),
                                        Map.class);
                        return receipt;
                    }
                    if (!Set.of("QUEUED", "RUNNING").contains(parent.get("status"))
                            || !"PENDING".equals(item.get("state")))
                        throw new ApiProblem(409, "INTERACTION_NOT_PENDING");
                    if (!client.enabled() || !client.scopes().contains("tasks:create"))
                        throw new ApiProblem(403, "SCOPE_DENIED");
                    definitions.requireActive(
                            client,
                            access.decode(
                                    (String) parent.get("execution_definition_json"),
                                    ExecutionDefinitions.Definition.class));
                    access.requireDelegation(client.id(), parent, "tasks:create");
                    access.requireDelegation(client.id(), parent, "tasks:respond");
                    if (number(item, "revision") != expectedRevision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (!requestHash.equals(item.get("request_hash")))
                        throw new ApiProblem(409, "INTERACTION_REQUEST_MISMATCH");
                    try {
                        new BoundedJsonSchema(
                                        access.decode(
                                                (String) item.get("response_schema_json"),
                                                JsonNode.class))
                                .parse(checked.toString(), 16000);
                    } catch (IllegalArgumentException invalid) {
                        throw new ApiProblem(422, "INTERACTION_RESPONSE_INVALID");
                    }
                    workflows.refreshAndRecoverWaitingLocked(parent);
                    if (workflows.nodes(taskId).stream()
                            .anyMatch(
                                    node ->
                                            Set.of("FAILED", "CANCELLED", "EXPIRED")
                                                    .contains(node.get("status"))))
                        throw new ApiProblem(409, "INTERACTION_NOT_PENDING");
                    long now = store.now();
                    // Rejected commands do not rely on a nested transaction committing cleanup.
                    // Periodic coordination closes expired requests atomically with their parent.
                    if (number(item, "expires_at") <= now || workflows.expiredLocked(parent, now))
                        throw new ApiProblem(409, "INTERACTION_EXPIRED");
                    workflows.resumeWaitingLocked(parent, now);
                    if (ApiWorkflows.executionDeadline(parent) <= now)
                        throw new ApiProblem(409, "INTERACTION_EXPIRED");
                    if (db.update(
                                    "UPDATE agent_execution_interaction SET"
                                        + " state='ANSWERED',revision=revision+1,response_json=?,answered_at=?,updated_at=?,answer_key_id=?"
                                        + " WHERE interaction_id=? AND state='PENDING' AND"
                                        + " revision=?",
                                    access.encode(checked),
                                    now,
                                    now,
                                    caller.keyId(),
                                    interactionId,
                                    expectedRevision)
                            != 1) throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (delegationId != null)
                        db.update(
                                "UPDATE agent_execution_interaction SET answer_delegation_id=?"
                                        + " WHERE interaction_id=?",
                                delegationId,
                                interactionId);
                    if (db.update(
                                    "UPDATE agent_api_workflow_node SET"
                                        + " status='COMPLETED',result_json=?,finished_at=? WHERE"
                                        + " workflow_id=? AND node_id=? AND node_kind='HUMAN_INPUT'"
                                        + " AND status='AWAITING_INPUT' AND interaction_id=? AND"
                                        + " task_id IS NULL",
                                    access.encode(checked),
                                    now,
                                    taskId,
                                    item.get("node_id"),
                                    interactionId)
                            != 1)
                        throw new IllegalStateException("interaction lost its locked node");
                    db.update(
                            "UPDATE agent_api_workflow SET revision=revision+1,updated_at=? WHERE"
                                    + " workflow_id=?",
                            now,
                            taskId);
                    workflows.afterAnswerLocked(parent);
                    workflows.captureEventsLocked(taskId);
                    workflows.wakeAfterCommit();
                    var receipt =
                            Map.<String, Object>of(
                                    "command_id",
                                    UUID.randomUUID().toString(),
                                    "accepted_revision",
                                    expectedRevision + 1,
                                    "interaction",
                                    viewRow(interaction(taskId, interactionId)),
                                    "task",
                                    workflows.viewRow(parent(caller, taskId)));
                    db.update(
                            "INSERT INTO"
                                + " agent_execution_interaction_command(interaction_id,idempotency_hash,request_hash,command_id,receipt_json,created_at)"
                                + " VALUES(?,?,?,?,?,?)",
                            interactionId,
                            hash,
                            fingerprint,
                            receipt.get("command_id"),
                            access.encode(receipt),
                            now);
                    return receipt;
                });
    }

    private Map<String, Object> viewRow(Map<String, Object> row) {
        var value = new LinkedHashMap<String, Object>();
        value.put("id", row.get("interaction_id"));
        value.put("task_id", row.get("workflow_id"));
        for (String name :
                List.of(
                        "node_id",
                        "state",
                        "revision",
                        "title",
                        "request_hash",
                        "expires_at",
                        "created_at",
                        "updated_at",
                        "answered_at")) value.put(name, row.get(name));
        value.put("request", access.decode((String) row.get("request_json"), JsonNode.class));
        value.put(
                "response_schema",
                access.decode((String) row.get("response_schema_json"), JsonNode.class));
        if (row.get("response_json") != null)
            value.put("response", access.decode((String) row.get("response_json"), JsonNode.class));
        return value;
    }

    private static JsonNode boundedResponse(JsonNode response) {
        if (response == null || !response.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
        String value = response.toString();
        if (value.length() > 4000 || value.getBytes(StandardCharsets.UTF_8).length > 16000)
            throw new ApiProblem(413, "INPUT_TOO_LARGE");
        try {
            return BoundedJsonSchema.parseObject(value, 16000);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    static String requestHash(
            String task,
            String node,
            JsonNode request,
            WorkflowPlan.HumanInput spec,
            ApiAccess access) {
        var value = JsonNodeFactory.instance.objectNode().put("task_id", task).put("node_id", node);
        value.set("request", canonical(request));
        value.set("specification", canonical(access.decode(access.encode(spec), JsonNode.class)));
        return ApiAccess.hash(value.toString());
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var result = JsonNodeFactory.instance.objectNode();
            var keys = new TreeSet<String>();
            value.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) result.set(key, canonical(value.get(key)));
            return result;
        }
        if (value.isArray()) {
            var result = JsonNodeFactory.instance.arrayNode();
            value.forEach(child -> result.add(canonical(child)));
            return result;
        }
        return value.deepCopy();
    }
}
