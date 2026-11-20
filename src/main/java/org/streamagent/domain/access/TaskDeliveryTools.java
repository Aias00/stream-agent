package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/**
 * Task-bound delivery tools executed by a trusted business adapter after generation. Distinct from
 * model-loop tools; never grants an arbitrary HTTP destination or secret. Policies are frozen at
 * task acceptance and checked again before the write boundary.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class TaskDeliveryTools {
    public record Grant(
            String tool,
            String version,
            Set<String> operations,
            Set<String> resources,
            Set<String> clients) {
        public Grant {
            if (tool == null
                    || !tool.matches("[a-z][a-z0-9_]{0,63}")
                    || version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}")
                    || operations == null
                    || operations.isEmpty()
                    || operations.size() > 16
                    || resources == null
                    || resources.isEmpty()
                    || resources.size() > 64
                    || clients == null
                    || clients.isEmpty()
                    || clients.size() > 64)
                throw new IllegalArgumentException("invalid delivery tool grant");
            operations = Set.copyOf(operations);
            resources = Set.copyOf(resources);
            clients = Set.copyOf(clients);
            if (operations.stream().anyMatch(v -> !v.matches("[A-Za-z0-9_.-]{1,64}"))
                    || resources.stream()
                            .anyMatch(v -> !v.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,255}"))
                    || clients.stream().anyMatch(v -> !v.matches("[A-Za-z0-9_-]{1,64}")))
                throw new IllegalArgumentException("invalid delivery tool authority");
        }
    }

    public record Policy(String agentId, long revision, boolean enabled, List<Grant> tools) {
        public Policy {
            if (agentId == null
                    || !agentId.matches("[A-Za-z0-9_.-]{1,100}")
                    || revision < 0
                    || tools == null
                    || tools.size() > 16)
                throw new IllegalArgumentException("invalid delivery tool policy");
            tools = List.copyOf(tools);
            if (tools.stream().map(g -> g.tool() + "@" + g.version()).distinct().count()
                    != tools.size()) throw new IllegalArgumentException("duplicate delivery tool");
        }
    }

    public record Request(
            String tool, String version, String operation, String resource, JsonNode parameters) {}

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeliveryReconciliations reconciliations;

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final AgentConfiguration agents;
    private final TenantGovernance governance;
    private final DurableStore store;
    private final AdminAudit audit;
    private final ObjectMapper json;
    private final DeliveryToolCatalog catalog;

    public TaskDeliveryTools(
            JdbcTemplate db,
            ApiAccess access,
            ApiTasks tasks,
            AgentConfiguration agents,
            TenantGovernance governance,
            DurableStore store,
            AdminAudit audit,
            ObjectMapper json,
            DeliveryToolCatalog catalog) {
        this.db = db;
        this.access = access;
        this.tasks = tasks;
        this.agents = agents;
        this.governance = governance;
        this.store = store;
        this.audit = audit;
        this.json = json;
        this.catalog = catalog;
    }

    public Policy policy(String agent) {
        agents.get(agent);
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_delivery_tool_policy WHERE agent_id=?",
                        String.class,
                        agent);
        return rows.isEmpty()
                ? new Policy(agent, 0, false, List.of())
                : access.decode(rows.getFirst(), Policy.class);
    }

    public Policy save(String agent, Policy policy, String actor) {
        return governance.tenant(
                "delivery-tool-config",
                () -> {
                    if (policy == null) throw new ApiProblem(400, "INVALID_DELIVERY_POLICY");
                    db.queryForList(
                            "SELECT config_id FROM agent_runtime_config WHERE config_id=? FOR"
                                    + " UPDATE",
                            agent);
                    agents.get(agent);
                    if (!agent.equals(policy.agentId()))
                        throw new ApiProblem(400, "AGENT_ID_MISMATCH");
                    var rows =
                            db.queryForList(
                                    "SELECT revision FROM agent_delivery_tool_policy WHERE"
                                            + " agent_id=? FOR UPDATE",
                                    Long.class,
                                    agent);
                    long revision = rows.isEmpty() ? 0 : rows.getFirst();
                    if (policy.revision() != revision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    for (var g : policy.tools())
                        if (!catalog.require(g.tool(), g.version())
                                .operations()
                                .containsAll(g.operations()))
                            throw new ApiProblem(400, "DELIVERY_OPERATION_UNREGISTERED");
                    var current = agents.get(agent);
                    var bindings = new ArrayList<org.streamagent.domain.tools.AgentToolBinding>();
                    current.tools().stream()
                            .filter(org.streamagent.domain.tools.AgentToolBinding::modelAuthority)
                            .forEach(bindings::add);
                    policy.tools()
                            .forEach(
                                    g ->
                                            bindings.add(
                                                    new org.streamagent.domain.tools
                                                            .AgentToolBinding(
                                                            g.tool(),
                                                            g.version(),
                                                            policy.enabled(),
                                                            g.operations(),
                                                            g.resources(),
                                                            g.clients())));
                    agents.update(
                            new AgentConfiguration.Configuration(
                                    current.id(),
                                    current.revision(),
                                    current.name(),
                                    current.systemPrompt(),
                                    current.enabled(),
                                    current.contextMaxCharacters(),
                                    current.historyTurns(),
                                    current.ragTopK(),
                                    current.maxInputTokens(),
                                    current.maxOutputTokens(),
                                    current.maxRunTokens(),
                                    null,
                                    current.maxToolCalls(),
                                    current.maxToolRetries(),
                                    current.updatedAt(),
                                    current.processors(),
                                    bindings,
                                    current.modelBindingId(),
                                    current.providerBindingId()),
                            actor);
                    return policy(agent);
                });
    }

    private Map<String, Object> owner(ApiAccess.Principal caller, String task, int protocol) {
        tasks.view(caller, task, protocol);
        return db.queryForMap("SELECT * FROM agent_api_task WHERE task_id=?", task);
    }

    private Policy authority(Map<String, Object> task, Request request) {
        if (agentAcl != null && agentAcl.frozen((String) task.get("run_id"))) {
            if (!catalog.hash().equals(agentAcl.catalogHash((String) task.get("run_id"))))
                throw new ApiProblem(403, "DELIVERY_TOOL_CONTRACT_CHANGED");
            var contract = catalog.require(request.tool(), request.version());
            try {
                new org.streamagent.infrastructure.validation.BoundedJsonSchema(
                                contract.inputSchema())
                        .parse(request.parameters().toString(), 131072);
            } catch (IllegalArgumentException invalid) {
                throw new ApiProblem(400, "DELIVERY_TOOL_ARGUMENTS_INVALID");
            }
            var mapping = contract.authorization();
            if (mapping == null) throw new ApiProblem(403, "DELIVERY_PERMISSION_MAPPING_MISSING");
            String action = mapping.actions().get(request.operation());
            var resource = request.parameters().path(mapping.resourceField());
            if (action == null
                    || !resource.isTextual()
                    || !resource.asText().equals(request.resource())
                    || !mapping.operationField().isEmpty()
                            && !request.operation()
                                    .equals(
                                            request.parameters()
                                                    .path(mapping.operationField())
                                                    .asText()))
                throw new ApiProblem(400, "DELIVERY_TOOL_ARGUMENTS_INVALID");
            var definition =
                    access.decode((String) task.get("definition_json"), ApiAccess.Definition.class);
            var client = access.lockedClient((String) task.get("client_id"));
            access.requireGrant(
                    client, definition.capability().id(), definition.capability().version());
            access.definition(
                    definition.capability().id(), definition.capability().version(), true);
            try {
                agentAcl.require(
                        (String) task.get("run_id"),
                        request.tool() + "@" + request.version(),
                        mapping.resourcePrefix() + resource.asText(),
                        action);
            } catch (org.streamagent.domain.security.AgentAcl.Denied denied) {
                throw new ApiProblem(403, "AGENT_PERMISSION_DENIED");
            }
            return null;
        }
        if (agentAcl != null) throw new ApiProblem(403, "AGENT_PERMISSION_SNAPSHOT_MISSING");

        var rows =
                db.queryForList(
                        "SELECT definition_json,catalog_hash FROM agent_task_delivery_policy WHERE"
                                + " task_id=?",
                        task.get("task_id"));
        if (rows.isEmpty()) throw new ApiProblem(403, "DELIVERY_TOOL_NOT_AUTHORIZED");
        if (!catalog.hash().equals(rows.getFirst().get("catalog_hash")))
            throw new ApiProblem(403, "DELIVERY_TOOL_CONTRACT_CHANGED");
        var frozen = access.decode((String) rows.getFirst().get("definition_json"), Policy.class);
        var current = policy(frozen.agentId());
        if (!frozen.enabled()
                || !current.enabled()
                || current.revision() != frozen.revision()
                || !agents.get(frozen.agentId()).enabled())
            throw new ApiProblem(403, "DELIVERY_TOOL_AUTHORITY_REVOKED");
        var definition =
                access.decode((String) task.get("definition_json"), ApiAccess.Definition.class);
        var client = access.lockedClient((String) task.get("client_id"));
        access.requireGrant(
                client, definition.capability().id(), definition.capability().version());
        access.definition(definition.capability().id(), definition.capability().version(), true);
        boolean allowed =
                frozen.tools().stream()
                        .anyMatch(
                                g ->
                                        g.tool().equals(request.tool())
                                                && g.version().equals(request.version())
                                                && g.operations().contains(request.operation())
                                                && g.resources().contains(request.resource())
                                                && g.clients().contains(client.id()));
        if (!allowed) throw new ApiProblem(403, "DELIVERY_TOOL_NOT_AUTHORIZED");
        try {
            new org.streamagent.infrastructure.validation.BoundedJsonSchema(
                            catalog.require(request.tool(), request.version()).inputSchema())
                    .parse(request.parameters().toString(), 131072);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(400, "DELIVERY_TOOL_ARGUMENTS_INVALID");
        }
        return frozen;
    }

    public Map<String, Object> prepare(
            ApiAccess.Principal caller, String task, int protocol, String key, Request request) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tools:execute");
                    access.requireKey(caller, "tasks:create");
                    var owner = owner(caller, task, protocol);
                    if (!"COMPLETED".equals(tasks.view(caller, task, protocol).get("status"))
                            || !"VALIDATED".equals(owner.get("result_status")))
                        throw new ApiProblem(409, "DELIVERY_RESULT_NOT_VALIDATED");
                    if (key == null
                            || !key.matches("[A-Za-z0-9_.:-]{1,128}")
                            || request == null
                            || request.parameters() == null
                            || !request.parameters().isObject()
                            || request.parameters()
                                            .toString()
                                            .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                            .length
                                    > 131072)
                        throw new ApiProblem(400, "INVALID_DELIVERY_OPERATION");
                    authority(owner, request);
                    String identity = ApiAccess.hash(access.scopeKey(caller, key)),
                            hash = ApiAccess.hash(access.encode(request));
                    var prior =
                            db.queryForList(
                                    "SELECT * FROM agent_delivery_tool_call WHERE task_id=? AND"
                                            + " idempotency_hash=?",
                                    task,
                                    identity);
                    if (!prior.isEmpty()) {
                        if (!hash.equals(prior.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return view(prior.getFirst());
                    }
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_delivery_tool_call WHERE task_id=?",
                                    Integer.class,
                                    task)
                            >= 64) throw new ApiProblem(429, "DELIVERY_TOOL_CALL_LIMITED");
                    String id = UUID.randomUUID().toString();
                    long now = store.now();
                    db.update(
                            "INSERT INTO"
                                + " agent_delivery_tool_call(operation_id,task_id,idempotency_hash,request_hash,request_json,status,created_at,updated_at)"
                                + " VALUES(?,?,?,?,?,'PREPARED',?,?)",
                            id,
                            task,
                            identity,
                            hash,
                            access.encode(request),
                            now,
                            now);
                    return view(
                            db.queryForMap(
                                    "SELECT * FROM agent_delivery_tool_call WHERE operation_id=?",
                                    id));
                });
    }

    public Map<String, Object> start(
            ApiAccess.Principal caller, String task, int protocol, String operation) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tools:execute");
                    access.requireKey(caller, "tasks:create");
                    var owner = owner(caller, task, protocol);
                    var row = call(task, operation);
                    var request = access.decode((String) row.get("request_json"), Request.class);
                    authority(owner, request);
                    if (!"PREPARED".equals(row.get("status")))
                        throw new ApiProblem(409, "DELIVERY_OUTCOME_REQUIRES_RECONCILIATION");
                    db.update(
                            "UPDATE agent_delivery_tool_call SET status='STARTED',updated_at=?"
                                    + " WHERE operation_id=?",
                            store.now(),
                            operation);
                    if (reconciliations != null)
                        reconciliations.enqueue(
                                operation,
                                caller.clientId(),
                                request.tool() + "@" + request.version());
                    return Map.of(
                            "operation_id", operation, "status", "STARTED", "execute_once", true);
                });
    }

    public Map<String, Object> receipt(
            ApiAccess.Principal caller,
            String task,
            int protocol,
            String operation,
            JsonNode receipt) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tools:execute");
                    access.requireKey(caller, "tasks:read");
                    owner(caller, task, protocol);
                    var row = call(task, operation);
                    if (receipt == null
                            || !receipt.isObject()
                            || receipt.toString().length() > 8192
                            || !receipt.path("external_id").isTextual()
                            || !receipt.path("external_id")
                                    .asText()
                                    .matches("[A-Za-z0-9_.:-]{1,128}"))
                        throw new ApiProblem(400, "INVALID_DELIVERY_RECEIPT");
                    String encoded = receipt.toString();
                    if ("COMPLETED".equals(row.get("status"))) {
                        if (!encoded.equals(row.get("receipt_json")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        if (reconciliations != null) reconciliations.markReconciled(operation);
                        return view(row);
                    }
                    if (!"STARTED".equals(row.get("status")))
                        throw new ApiProblem(409, "DELIVERY_NOT_STARTED");
                    db.update(
                            "UPDATE agent_delivery_tool_call SET"
                                    + " status='COMPLETED',receipt_json=?,updated_at=? WHERE"
                                    + " operation_id=?",
                            encoded,
                            store.now(),
                            operation);
                    if (reconciliations != null) reconciliations.markReconciled(operation);
                    return view(call(task, operation));
                });
    }

    public Map<String, Object> get(
            ApiAccess.Principal caller, String task, int protocol, String operation) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:read");
                    owner(caller, task, protocol);
                    return view(call(task, operation));
                });
    }

    private Map<String, Object> call(String task, String id) {
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_delivery_tool_call WHERE task_id=? AND operation_id=?"
                                + " FOR UPDATE",
                        task,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "DELIVERY_OPERATION_NOT_FOUND");
        return rows.getFirst();
    }

    private Map<String, Object> view(Map<String, Object> row) {
        var result = new LinkedHashMap<String, Object>();
        for (String name : List.of("operation_id", "task_id", "status", "created_at", "updated_at"))
            result.put(name, row.get(name));
        if ("STARTED".equals(row.get("status"))) result.put("effect", "UNKNOWN");
        if (row.get("receipt_json") != null)
            result.put("receipt", access.decode((String) row.get("receipt_json"), JsonNode.class));
        return result;
    }
}
