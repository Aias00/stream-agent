package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnExpression;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.execution.WorkflowNotifications;
import org.streamagent.infrastructure.observability.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;

/**
 * Durable, bounded DAGs of already-published capabilities. No model/HTTP calls in coordination
 * transactions.
 */
@Component
@ConditionalOnExpression(
        "${agent.api.enabled:false} && (${agent.api.workflows-enabled:false} ||"
                + " ${agent.api.executions-enabled:false})")
public class ApiWorkflows {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgetPolicy;

    private static final Set<String> ACTIVE = Set.of("QUEUED", "RUNNING");
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(ApiWorkflows.class);

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final ObjectMapper json;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.api.batch-workflows-enabled:false}")
    private boolean batchesEnabled;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.api.workflow-max-parallel-retries:1}")
    private int maxParallelRetries = 1;

    @jakarta.annotation.PostConstruct
    void validateRetryCapacity() {
        if (maxParallelRetries < 1 || maxParallelRetries > 4)
            throw new IllegalArgumentException("invalid workflow retry concurrency");
    }

    boolean tokenBudgetEnforced(String client) {
        return tokenBudgetPolicy == null || !tokenBudgetPolicy.observeOnlyClient(client);
    }

    static boolean isBatch(Map<String, Object> row) {
        return Boolean.TRUE.equals(row.get("batch_mode"))
                || row.get("batch_mode") instanceof Number n && n.intValue() == 1;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WorkflowNotifications notifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExecutionDefinitions executions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DynamicWorkflowEngine dynamic;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExecutionEventJournal eventJournal;

    public ApiWorkflows(
            JdbcTemplate db,
            ApiAccess access,
            ApiTasks tasks,
            DurableStore store,
            TenantGovernance governance,
            ObjectMapper json) {
        this.db = db;
        this.access = access;
        this.tasks = tasks;
        this.store = store;
        this.governance = governance;
        this.json = json;
    }

    public WorkflowPlan request(JsonNode body) {
        return WorkflowPlan.parse(body);
    }

    public WorkflowPlan batchRequest(JsonNode body) {
        if (!batchesEnabled) throw new ApiProblem(404, "BATCH_WORKFLOWS_DISABLED");
        return WorkflowBatch.compile(body);
    }

    private long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private static void commandKey(String key) {
        if (key == null || !key.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
    }

    private static void uuid(String id) {
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "WORKFLOW_NOT_FOUND");
    }

    private Map<String, Object> owned(ApiAccess.Principal caller, String id, boolean lock) {
        var row = ownedApplication(caller.clientId(), id, lock);
        access.requireWorkflowScope(caller, row, "WORKFLOW_NOT_FOUND");
        return row;
    }

    /**
     * Internal coordination starts from the durable parent, never from a public unscoped principal.
     */
    private Map<String, Object> ownedApplication(String client, String id, boolean lock) {
        uuid(id);
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_api_workflow WHERE workflow_id=? AND client_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        id,
                        client);
        if (rows.isEmpty()) throw new ApiProblem(404, "WORKFLOW_NOT_FOUND");
        return rows.getFirst();
    }

    /**
     * All callers hold the parent lock; current reads also see dispatches newer than an outer RR
     * snapshot.
     */
    List<Map<String, Object>> nodes(String id) {
        return db.queryForList(
                "SELECT * FROM agent_api_workflow_node WHERE workflow_id=? ORDER BY ordinal FOR"
                        + " UPDATE",
                id);
    }

    public Map<String, Object> submit(
            ApiAccess.Principal caller, String key, WorkflowPlan plan, String parent) {
        commandKey(key);
        Objects.requireNonNull(plan);
        if (plan.batch() != null && !batchesEnabled)
            throw new ApiProblem(404, "BATCH_WORKFLOWS_DISABLED");
        String fingerprint = plan.fingerprint(json),
                idempotency = ApiAccess.hash(access.scopeKey(caller, "workflow.create\n" + key));
        if (plan.nodes().stream()
                .anyMatch(
                        node ->
                                node.subflow() != null
                                        || node.when() != null
                                        || node.skippedResult() != null
                                        || node.humanInput() != null))
            throw new ApiProblem(400, "WORKFLOW_EXTENSIONS_UNSUPPORTED");
        var observation =
                telemetry == null
                        ? null
                        : telemetry.start(
                                "agent.workflow.submit",
                                TaskTelemetry.emptyLink(parent),
                                Map.of("api.client_id", caller.clientId()));
        try {
            return governance.tenant(
                    ApiAccess.tenant(caller.clientId()),
                    () -> {
                        access.requireKey(caller, "tasks:create");
                        var client = access.lockedClient(caller.clientId());
                        var previous =
                                db.queryForList(
                                        "SELECT workflow_id,request_hash FROM agent_api_workflow"
                                                + " WHERE client_id=? AND idempotency_hash=?",
                                        client.id(),
                                        idempotency);
                        if (!previous.isEmpty()) {
                            if (!fingerprint.equals(previous.getFirst().get("request_hash")))
                                throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                            if (observation != null)
                                observation.tag("api.idempotent_replay", "true");
                            return view(caller, (String) previous.getFirst().get("workflow_id"));
                        }
                        access.admitBusinessWorkflow(caller);
                        if (plan.batch() != null) {
                            access.requireKey(caller, "context:read");
                            access.requireKey(caller, "context:write");
                        }
                        if (plan.batch() == null
                                && plan.deadlineSeconds() > client.maxTaskSeconds())
                            throw new ApiProblem(422, "WORKFLOW_DEADLINE_TOO_LARGE");
                        new ExecutionAdmission(db)
                                .requireExecutions(client, "WORKFLOW_QUEUE_LIMITED");
                        var definitions = new LinkedHashMap<String, ApiAccess.Definition>();
                        long tokens = 0;
                        for (var node : plan.nodes()) {
                            access.requireGrant(
                                    client, node.capabilityId(), node.capabilityVersion());
                            var definition =
                                    access.definition(
                                            node.capabilityId(), node.capabilityVersion(), true);
                            access.requireProtocol(definition, definition.protocolVersion());
                            access.requireRetrieval(caller, definition);
                            definitions.put(node.id(), definition);
                            tokens = Math.addExact(tokens, definition.agent().maxRunTokens());
                            // Inputs depending on validated upstream results are checked once
                            // resolved.
                            if (node.bindings().isEmpty()) validateInput(definition, node.input());
                        }
                        if ((tokenBudgetPolicy == null
                                        || !tokenBudgetPolicy.observeOnlyClient(client.id()))
                                && tokens > plan.maxTokens())
                            throw new ApiProblem(422, "WORKFLOW_TOKEN_BUDGET_TOO_SMALL");
                        String id = UUID.randomUUID().toString();
                        long now = store.now(), deadline = now + 1000L * plan.deadlineSeconds();
                        String persisted = observation == null ? parent : observation.parent();
                        if (!ExecutionTelemetry.validParent(persisted)) persisted = "";
                        db.update(
                                "INSERT INTO"
                                    + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,result_node,max_parallel,max_tokens,allocated_tokens,deadline,trace_parent,created_at,updated_at,business_tenant,business_subject)"
                                    + " VALUES(?,?,?,?,?,?,?,'QUEUED',?,?,?,?,?,?,?,?,?,?)",
                                id,
                                client.id(),
                                caller.keyId(),
                                idempotency,
                                fingerprint,
                                access.encode(plan),
                                access.encode(plan.businessReference()),
                                plan.resultNode(),
                                plan.maxParallel(),
                                tokenBudgetEnforced(client.id())
                                        ? plan.maxTokens()
                                        : Math.max(plan.maxTokens(), tokens),
                                tokens,
                                deadline,
                                persisted,
                                now,
                                now,
                                caller.businessTenant(),
                                caller.businessSubject());
                        int ordinal = 0;
                        for (var node : plan.nodes()) {
                            var definition = definitions.get(node.id());
                            db.update(
                                    "INSERT INTO"
                                        + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens)"
                                        + " VALUES(?,?,?,?,?,?)",
                                    id,
                                    node.id(),
                                    ordinal++,
                                    access.encode(node),
                                    access.encode(definition),
                                    definition.agent().maxRunTokens());
                        }
                        if (agentAcl != null)
                            agentAcl.freezeWorkflow(
                                    id,
                                    caller.clientId(),
                                    caller.businessTenant(),
                                    definitions.values().stream()
                                            .map(d -> d.agent().id())
                                            .distinct()
                                            .toList());
                        if (plan.batch() != null) {
                            db.update(
                                    "UPDATE agent_api_workflow SET batch_mode=TRUE WHERE"
                                            + " workflow_id=?",
                                    id);
                            tasks.bindBatchContexts(caller, id, plan);
                            createdEventsLocked(id);
                        }
                        if (observation != null) {
                            observation.tag("workflow.id", id);
                            observation.tag("langfuse.trace.metadata.workflow_id", id);
                            observation.tag("langfuse.observation.metadata.workflow_id", id);
                        }
                        afterCommit(
                                () -> {
                                    if (notifications != null) notifications.committed();
                                });
                        return view(caller, id);
                    });
        } catch (RuntimeException | Error failure) {
            if (observation != null) observation.error(failure);
            throw failure;
        } finally {
            finishAfterTransaction(observation);
        }
    }

    void finishAfterTransaction(TaskTelemetry.Observation observation) {
        if (observation == null) return;
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            if (status != STATUS_COMMITTED)
                                observation.error(new IllegalStateException());
                            observation.close();
                        }
                    });
        } else observation.close();
    }

    static void afterCommit(Runnable action) {
        TransactionSynchronizationManager.registerSynchronization(
                new TransactionSynchronization() {
                    @Override
                    public void afterCommit() {
                        try {
                            action.run();
                        } catch (RuntimeException ignored) {
                        }
                    }
                });
    }

    void wakeAfterCommit() {
        afterCommit(
                () -> {
                    if (notifications != null) notifications.committed();
                });
    }

    void createdEventsLocked(String id) {
        if (eventJournal != null) eventJournal.createdLocked(id);
    }

    void captureEventsLocked(String id) {
        if (eventJournal != null) eventJournal.captureLocked(id);
    }

    private void validateInput(ApiAccess.Definition definition, JsonNode input) {
        String encoded = requireInputSize(input);
        try {
            new BoundedJsonSchema(definition.capability().inputSchema()).parse(encoded, 16000);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(422, "INPUT_SCHEMA_INVALID");
        }
    }

    private String requireInputSize(JsonNode input) {
        String encoded = access.encode(input);
        if (encoded.length() > 4000
                || encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 16000)
            throw new ApiProblem(422, "WORKFLOW_INPUT_TOO_LARGE");
        return encoded;
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String id) {
        return scopedView(caller, id, false);
    }

    Map<String, Object> executionView(ApiAccess.Principal caller, String id) {
        return scopedView(caller, id, true);
    }

    private void requireKind(Map<String, Object> row, boolean execution) {
        if ((row.get("execution_definition_json") != null) != execution)
            throw new ApiProblem(404, "WORKFLOW_NOT_FOUND");
    }

    private Map<String, Object> scopedView(
            ApiAccess.Principal caller, String id, boolean execution) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.lockedClient(caller.clientId());
                    var row = owned(caller, id, true);
                    requireKind(row, execution);
                    return viewRow(row);
                });
    }

    Map<String, Object> viewRow(Map<String, Object> row) {
        String id = (String) row.get("workflow_id");
        var value = new LinkedHashMap<String, Object>();
        value.put("id", id);
        for (String field :
                List.of(
                        "status",
                        "revision",
                        "result_node",
                        "max_parallel",
                        "max_tokens",
                        "allocated_tokens",
                        "deadline",
                        "created_at",
                        "updated_at",
                        "finished_at")) value.put(field, row.get(field));
        value.put(
                "context_history_expired",
                row.get("context_history_expired_at") instanceof Number expiredAt
                        && expiredAt.longValue() > 0);
        value.put("error", row.get("error_code"));
        value.put(
                "business_reference",
                access.decode((String) row.get("business_reference_json"), JsonNode.class));
        if (row.get("delegation_id") != null) value.put("delegation_id", row.get("delegation_id"));
        if (number(row, "execution_deadline") > 0) {
            long waiting = number(row, "waiting_since");
            value.put("waiting_since", waiting);
            value.put("execution_deadline", waiting > 0 ? null : number(row, "execution_deadline"));
        }
        var items = new ArrayList<Map<String, Object>>();
        for (var node : nodes(id)) {
            if (row.get("execution_definition_json") != null)
                items.add(ExecutionEventJournal.nodeProjection(id, node, access));
            else {
                var definition =
                        access.decode(
                                (String) node.get("definition_json"), ApiAccess.Definition.class);
                int protocol = definition.protocolVersion();
                String task = (String) node.get("task_id"),
                        path = "/api/v" + protocol + "/tasks/" + task;
                var item = new LinkedHashMap<String, Object>();
                item.put("id", node.get("node_id"));
                item.put("status", node.get("status"));
                item.put("task_id", task);
                item.put("protocol_version", protocol);
                for (String field : List.of("source_path", "skip_reason"))
                    if (node.get(field) != null) item.put(field, node.get(field));
                if (isBatch(row)) {
                    item.put("attempt", node.get("attempt_no"));
                    item.put("next_attempt_at", node.get("next_attempt_at"));
                    item.put("error", node.get("error_code"));
                }
                item.put(
                        "links",
                        task == null
                                ? Map.of()
                                : Map.of(
                                        "self",
                                        path,
                                        "result",
                                        path + "/result",
                                        "events",
                                        path + "/events",
                                        "websocket_events",
                                        path + "/events/ws"));
                items.add(item);
            }
        }
        if (isBatch(row)) {
            value.put("event_sequence", Long.toString(number(row, "event_seq")));
            value.put("mode", "BATCH");
            var usage =
                    db.queryForMap(
                            "SELECT COUNT(*) AS model_calls,COALESCE(SUM(u.actual_input_tokens),0)"
                                + " AS known_input_tokens,COALESCE(SUM(u.actual_output_tokens),0)"
                                + " AS known_output_tokens,COALESCE(SUM(CASE WHEN"
                                + " u.actual_input_tokens IS NULL OR u.actual_output_tokens IS NULL"
                                + " THEN 1 ELSE 0 END),0) AS missing_usage_calls FROM"
                                + " agent_api_workflow_node_attempt a JOIN agent_api_task t ON"
                                + " t.task_id=a.task_id JOIN agent_model_usage u ON"
                                + " u.run_id=t.run_id WHERE a.workflow_id=?",
                            id);
            usage.put(
                    "lower_bound",
                    ACTIVE.contains(row.get("status")) || number(usage, "missing_usage_calls") > 0);
            value.put("usage", usage);
            value.put(
                    "attempts",
                    db
                            .queryForList(
                                    "SELECT"
                                        + " node_id,attempt_no,task_id,status,error_code,created_at,finished_at"
                                        + " FROM agent_api_workflow_node_attempt WHERE"
                                        + " workflow_id=? ORDER BY node_id,attempt_no",
                                    id)
                            .stream()
                            .map(
                                    attempt -> {
                                        var projected = new LinkedHashMap<String, Object>();
                                        for (String field :
                                                List.of(
                                                        "node_id",
                                                        "attempt_no",
                                                        "task_id",
                                                        "status",
                                                        "error_code",
                                                        "created_at",
                                                        "finished_at"))
                                            projected.put(field, attempt.get(field));
                                        return projected;
                                    })
                            .toList());
        }
        value.put("nodes", List.copyOf(items));
        String path = "/api/v2/workflows/" + id;
        if (row.get("execution_definition_json") != null) {
            var published =
                    access.decode(
                                    (String) row.get("execution_definition_json"),
                                    ExecutionDefinitions.Definition.class)
                            .publication();
            value.put("mode", published.mode().name());
            value.put("capability_id", published.id());
            value.put("capability_version", published.version());
            long sequence = number(row, "event_seq");
            value.put("event_sequence", Long.toString(sequence));
            value.put("last_event_id", sequence == 0 ? null : id + ":" + sequence);
            value.put(
                    "min_retained_sequence",
                    Long.toString(Math.addExact(number(row, "event_floor"), 1)));
            value.put("events_expires_at", row.get("events_expires_at"));
            path = "/api/v3/tasks/" + id;
        }
        value.put(
                "links",
                row.get("execution_definition_json") != null || isBatch(row)
                        ? ExecutionEventJournal.links(id, isBatch(row))
                        : Map.of("self", path, "result", path + "/result"));
        return value;
    }

    public Map<String, Object> result(ApiAccess.Principal caller, String id) {
        var row = owned(caller, id, false);
        requireKind(row, false);
        if (!"COMPLETED".equals(row.get("status")))
            throw new ApiProblem(
                    409,
                    ACTIVE.contains(row.get("status"))
                            ? "RESULT_NOT_READY"
                            : "WORKFLOW_HAS_NO_RESULT");
        String task =
                db.queryForObject(
                        "SELECT task_id FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                + " node_id=?",
                        String.class,
                        id,
                        row.get("result_node"));
        return Map.of(
                "workflow_id",
                id,
                "result_node",
                row.get("result_node"),
                "task_id",
                task,
                "data",
                access.decode((String) row.get("result_json"), JsonNode.class));
    }

    /** Internal read boundary for business reconciliation of an already accepted batch. */
    public WorkflowPlan frozenBatchPlan(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:read");
                    access.lockedClient(caller.clientId());
                    var row = owned(caller, id, true);
                    requireKind(row, false);
                    if (!isBatch(row)) throw new ApiProblem(409, "WORKFLOW_NOT_BATCH");
                    return access.decode((String) row.get("plan_json"), WorkflowPlan.class);
                });
    }

    public Map<String, Object> cancel(
            ApiAccess.Principal caller, String id, long revision, String key) {
        return scopedCancel(caller, id, revision, key, false);
    }

    Map<String, Object> executionCancel(
            ApiAccess.Principal caller, String id, long revision, String key) {
        return scopedCancel(caller, id, revision, key, true);
    }

    private Map<String, Object> scopedCancel(
            ApiAccess.Principal caller, String id, long revision, String key, boolean execution) {
        uuid(id);
        commandKey(key);
        if (revision < 0 || revision > 9007199254740991L)
            throw new ApiProblem(400, "INVALID_REQUEST");
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:cancel");
                    var row = owned(caller, id, true);
                    requireKind(row, execution);
                    String hash = ApiAccess.hash(key),
                            fingerprint = ApiAccess.hash(Long.toString(revision));
                    var old =
                            db.queryForList(
                                    "SELECT request_hash,receipt_json FROM"
                                            + " agent_api_workflow_command WHERE workflow_id=? AND"
                                            + " idempotency_hash=?",
                                    id,
                                    hash);
                    if (!old.isEmpty()) {
                        if (!fingerprint.equals(old.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> receipt =
                                access.decode(
                                        (String) old.getFirst().get("receipt_json"), Map.class);
                        return receipt;
                    }
                    if (number(row, "revision") != revision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_api_workflow_command WHERE"
                                            + " workflow_id=?",
                                    Integer.class,
                                    id)
                            >= 128) throw new ApiProblem(429, "COMMAND_LIMITED");
                    if (ACTIVE.contains(row.get("status"))) {
                        refreshAndRecoverWaitingLocked(row);
                        if (!completeIfReady(row))
                            terminate(
                                    row,
                                    expiredLocked(row, store.now()) ? "EXPIRED" : "CANCELLED",
                                    null);
                    }
                    var current = viewRow(owned(caller, id, true));
                    String command = UUID.randomUUID().toString();
                    var receipt =
                            Map.<String, Object>of(
                                    "command_id",
                                    command,
                                    "accepted_revision",
                                    current.get("revision"),
                                    "workflow",
                                    current);
                    db.update(
                            "INSERT INTO"
                                + " agent_api_workflow_command(workflow_id,idempotency_hash,request_hash,command_id,receipt_json,created_at)"
                                + " VALUES(?,?,?,?,?,?)",
                            id,
                            hash,
                            fingerprint,
                            command,
                            access.encode(receipt),
                            store.now());
                    return receipt;
                });
    }

    /**
     * Fair bounded scans are also used after notifications; duplicates and dropped hints are
     * harmless.
     */
    public void scan() {
        var candidates =
                db.queryForList(
                        "SELECT workflow_id,client_id FROM agent_api_workflow WHERE status IN"
                            + " ('QUEUED','RUNNING')"
                            + (store.executionFloor()>0?" AND created_at>"+store.executionFloor():"")
                            + " ORDER BY next_scan_at,created_at,workflow_id"
                            + " LIMIT 32");
        for (var row : candidates) {
            String id = (String) row.get("workflow_id"), client = (String) row.get("client_id");
            try {
                advance(client, id);
            } catch (
                    org.streamagent.domain.execution.ExecutionCapabilities.Unavailable
                            unavailable) {
                defer(client, id);
            } catch (ApiProblem rejected) {
                if (rejected.status == 429) defer(client, id);
                else fail(client, id, rejected.code);
            } catch (TenantGovernance.Limited limited) {
                defer(client, id);
            } catch (org.streamagent.domain.security.AgentAcl.Denied denied) {
                fail(client, id, "AGENT_PERMISSION_DENIED");
            } catch (RuntimeException failure) {
                LOG.warn(
                        "Workflow scan deferred workflow_id={} error_type={}",
                        id,
                        failure.getClass().getSimpleName());
                try {
                    defer(client, id);
                } catch (RuntimeException ignored) {
                }
            }
        }
    }

    private void advance(String client, String id) {
        governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    var current = access.lockedClient(client);
                    var row = ownedApplication(client, id, true);
                    if (!ACTIVE.contains(row.get("status"))) return null;
                    long now = store.now();
                    db.update(
                            "UPDATE agent_api_workflow SET next_scan_at=? WHERE workflow_id=?",
                            now,
                            id);
                    boolean changed = refreshAndRecoverWaitingLocked(row);
                    // Recovery projects durable completion; scheduler downtime must not turn
                    // work finished before its deadline into an expired workflow.
                    if (completeIfReady(row)) return null;
                    now = store.now(); // Child session locks may have waited across the deadline.
                    if (expiredLocked(row, now)) {
                        terminate(row, "EXPIRED", "WORKFLOW_DEADLINE_EXCEEDED");
                        return null;
                    }
                    if (!current.enabled() || !current.scopes().contains("tasks:create")) {
                        terminate(row, "FAILED", "AUTHORIZATION_REVOKED");
                        return null;
                    }
                    if (row.get("execution_definition_json") != null) {
                        if (executions == null)
                            throw new org.streamagent.domain.execution.ExecutionCapabilities
                                    .Unavailable();
                        executions.requireActive(
                                current,
                                access.decode(
                                        (String) row.get("execution_definition_json"),
                                        ExecutionDefinitions.Definition.class));
                        access.requireDelegation(client, row, "tasks:create");
                    }
                    if ("MULTI_AGENT".equals(row.get("execution_mode"))) {
                        if (dynamic == null)
                            throw new org.streamagent.domain.execution.ExecutionCapabilities
                                    .Unavailable();
                        if (changed)
                            db.update(
                                    "UPDATE agent_api_workflow SET revision=revision+1,updated_at=?"
                                            + " WHERE workflow_id=?",
                                    now,
                                    id);
                        // The engine may terminate this parent; never overwrite its terminal
                        // timestamp with the earlier time sampled for the child refresh.
                        dynamic.advanceLocked(this, row, current);
                        captureEventsLocked(id);
                        return null;
                    }
                    var plan = access.decode((String) row.get("plan_json"), WorkflowPlan.class);
                    // Revalidate the fixed grants before any next dispatch, including waiting
                    // nodes.
                    for (var node : plan.nodes())
                        if (node.humanInput() == null) {
                            access.requireGrant(
                                    current, node.capabilityId(), node.capabilityVersion());
                        }
                    var state = nodes(id);
                    if (state.stream()
                            .anyMatch(
                                    n ->
                                            Set.of("FAILED", "CANCELLED", "EXPIRED")
                                                    .contains(n.get("status")))) {
                        terminate(row, "FAILED", "CHILD_TASK_FAILED");
                        return null;
                    }
                    if ("QUEUED".equals(row.get("status"))) {
                        db.update(
                                "UPDATE agent_api_workflow SET status='RUNNING' WHERE"
                                        + " workflow_id=?",
                                id);
                        row.put("status", "RUNNING");
                        changed = true;
                    }
                    var byId = new HashMap<String, Map<String, Object>>();
                    state.forEach(n -> byId.put((String) n.get("node_id"), n));
                    int active =
                            (int)
                                    state.stream()
                                            .filter(n -> "DISPATCHED".equals(n.get("status")))
                                            .count();
                    int retryActive =
                            (int)
                                    state.stream()
                                            .filter(
                                                    n ->
                                                            "DISPATCHED".equals(n.get("status"))
                                                                    && number(n, "attempt_no") > 0)
                                            .count();
                    int capacity = new ExecutionAdmission(db).tasks(current).active();
                    for (var node : plan.nodes()) {
                        if (!"WAITING".equals(byId.get(node.id()).get("status"))
                                || plan.dependencies(node).stream()
                                        .anyMatch(
                                                dep ->
                                                        !ApiTasks.successfulWorkflowNode(
                                                                byId.get(dep)))) continue;
                        var resolved = tasks.resolveWorkflowInputLocked(row, plan, node);
                        if (node.humanInput() != null) {
                            openInteractionLocked(row, node, resolved);
                            changed = true;
                            continue;
                        }
                        if (number(row, "waiting_since") > 0) {
                            resumeWaitingLocked(row, store.now());
                            changed = true;
                        }
                        var definition =
                                access.decode(
                                        (String) byId.get(node.id()).get("definition_json"),
                                        ApiAccess.Definition.class);
                        validateInput(definition, resolved);
                        if (!node.shouldRun(resolved)) {
                            JsonNode fallback = node.skippedResult();
                            validateResult(definition.capability().resultSchema(), fallback);
                            long finished = store.now();
                            if (finished >= executionDeadline(row))
                                throw new ApiProblem(409, "WORKFLOW_EXPIRED");
                            if (db.update(
                                            "UPDATE agent_api_workflow_node SET"
                                                + " status='SKIPPED',skip_reason='CONDITION_FALSE',result_json=?,finished_at=?"
                                                + " WHERE workflow_id=? AND node_id=? AND"
                                                + " status='WAITING' AND task_id IS NULL",
                                            access.encode(fallback),
                                            finished,
                                            id,
                                            node.id())
                                    != 1)
                                throw new IllegalStateException(
                                        "workflow skip lost its locked node");
                            var skipped = byId.get(node.id());
                            skipped.put("status", "SKIPPED");
                            skipped.put("skip_reason", "CONDITION_FALSE");
                            skipped.put("result_json", access.encode(fallback));
                            skipped.put("finished_at", finished);
                            changed = true;
                            continue;
                        }
                        if (active >= plan.maxParallel()
                                || capacity >= current.maxPending()
                                || number(byId.get(node.id()), "next_attempt_at") > now) continue;
                        boolean retry = number(byId.get(node.id()), "attempt_no") > 0;
                        if (retry && retryActive >= maxParallelRetries) continue;
                        tasks.submitWorkflowNode(id, node.id(), resolved);
                        changed = true;
                        active++;
                        capacity++;
                        if (retry) retryActive++;
                    }
                    changed |= pauseWaitingLocked(row, plan);
                    if (changed)
                        db.update(
                                "UPDATE agent_api_workflow SET revision=revision+1,updated_at=?"
                                        + " WHERE workflow_id=?",
                                store.now(),
                                id);
                    if (completeIfReady(row)) return null;
                    captureEventsLocked(id);
                    return null;
                });
    }

    private boolean completeIfReady(Map<String, Object> workflow) {
        if ("MULTI_AGENT".equals(workflow.get("execution_mode"))) {
            boolean completed = dynamic != null && dynamic.completeIfReadyLocked(this, workflow);
            if (completed) captureEventsLocked((String) workflow.get("workflow_id"));
            return completed;
        }
        String id = (String) workflow.get("workflow_id");
        var state = nodes(id);
        if (state.isEmpty() || state.stream().anyMatch(n -> !ApiTasks.successfulWorkflowNode(n)))
            return false;
        // refresh copies validated child facts under the child session lock. Node
        // current reads include these facts even under an older MySQL RR snapshot.
        long finished =
                state.stream().mapToLong(child -> number(child, "finished_at")).max().orElse(0);
        if (finished <= 0 || finished > number(workflow, "deadline")) return false;
        var resultNode =
                state.stream()
                        .filter(child -> child.get("node_id").equals(workflow.get("result_node")))
                        .findFirst()
                        .orElseThrow();
        String result = (String) resultNode.get("result_json");
        JsonNode schema =
                workflow.get("execution_definition_json") == null
                        ? access.decode(
                                        (String) resultNode.get("definition_json"),
                                        ApiAccess.Definition.class)
                                .capability()
                                .resultSchema()
                        : access.decode(
                                        (String) workflow.get("execution_definition_json"),
                                        ExecutionDefinitions.Definition.class)
                                .publication()
                                .resultSchema();
        validateResult(schema, access.decode(result, JsonNode.class));
        db.update(
                "UPDATE agent_api_workflow SET"
                    + " status='COMPLETED',result_json=?,revision=revision+1,updated_at=?,finished_at=?"
                    + " WHERE workflow_id=?",
                result,
                store.now(),
                finished,
                id);
        captureEventsLocked(id);
        terminalObservation(workflow, "COMPLETED", null);
        return true;
    }

    private void validateResult(JsonNode schema, JsonNode result) {
        try {
            new BoundedJsonSchema(schema).parse(result == null ? null : result.toString(), 65536);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(422, "WORKFLOW_RESULT_SCHEMA_INVALID");
        }
    }

    boolean refresh(String id, List<Map<String, Object>> nodes) {
        boolean changed = false;
        var parent = db.queryForMap("SELECT * FROM agent_api_workflow WHERE workflow_id=?", id);
        var policy =
                isBatch(parent)
                        ? access.decode((String) parent.get("plan_json"), WorkflowPlan.class)
                                .batch()
                        : null;
        for (var node : nodes)
            if (node.get("task_id") != null) {
                String session =
                        db.queryForObject(
                                "SELECT session_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                node.get("task_id"));
                var child =
                        store.sessionTransaction(
                                session,
                                () ->
                                        db.queryForMap(
                                                "SELECT"
                                                    + " r.run_id,r.status,r.finished_at,t.deadline,t.result_status,t.result_json,t.error_code"
                                                    + " FROM agent_api_task t JOIN agent_run r ON"
                                                    + " r.run_id=t.run_id WHERE t.task_id=? FOR"
                                                    + " UPDATE",
                                                node.get("task_id")));
                String run = (String) child.get("status"),
                        status =
                                switch (run) {
                                    case "COMPLETED" ->
                                            "VALIDATED".equals(child.get("result_status"))
                                                    ? "COMPLETED"
                                                    : "FAILED";
                                    case "FAILED", "RECOVERY_REQUIRED" -> "FAILED";
                                    case "CANCELLED" ->
                                            "TASK_DEADLINE_EXCEEDED".equals(child.get("error_code"))
                                                    ? "EXPIRED"
                                                    : "CANCELLED";
                                    default -> "DISPATCHED";
                                };
                long finished = number(child, "finished_at");
                if ("COMPLETED".equals(status) && finished > number(child, "deadline"))
                    status = "EXPIRED";
                String result =
                        "COMPLETED".equals(status) ? (String) child.get("result_json") : null;
                if (!status.equals(node.get("status"))
                        || !Objects.equals(result, node.get("result_json"))
                        || finished != number(node, "finished_at")) {
                    db.update(
                            "UPDATE agent_api_workflow_node SET"
                                + " status=?,result_json=?,finished_at=?,error_code=?,skip_reason=NULL"
                                + " WHERE workflow_id=? AND node_id=?",
                            status,
                            result,
                            finished,
                            child.get("error_code"),
                            id,
                            node.get("node_id"));
                    changed = true;
                    db.update(
                            "UPDATE agent_api_workflow_node_attempt SET"
                                    + " status=?,error_code=?,finished_at=? WHERE task_id=?",
                            status,
                            child.get("error_code"),
                            finished,
                            node.get("task_id"));
                }
                if (WorkflowNodeRecovery.schedule(
                        db,
                        parent,
                        node,
                        child,
                        policy,
                        store.now(),
                        executionDeadline(parent),
                        tokenBudgetEnforced((String) parent.get("client_id")))) changed = true;
            }
        return changed;
    }

    /**
     * Parent lock is held; only original session transactions mutate child runs or output
     * sequences.
     */
    void terminate(Map<String, Object> row, String status, String error) {
        String id = (String) row.get("workflow_id");
        long now = store.now();
        db.update(
                "UPDATE agent_api_workflow SET"
                    + " status=?,error_code=?,revision=revision+1,updated_at=?,finished_at=? WHERE"
                    + " workflow_id=?",
                status,
                error == null && status.equals("EXPIRED") ? "WORKFLOW_DEADLINE_EXCEEDED" : error,
                now,
                now,
                id);
        var entries = nodes(id);
        for (var node : entries)
            if ("DISPATCHED".equals(node.get("status"))) {
                var child =
                        db.queryForMap(
                                "SELECT session_id,run_id FROM agent_api_task WHERE task_id=?",
                                node.get("task_id"));
                if (status.equals("EXPIRED"))
                    store.expireApiTask(
                            (String) child.get("session_id"), (String) child.get("run_id"));
                else
                    store.cancelApiTask(
                            (String) child.get("session_id"), (String) child.get("run_id"));
            }
        refresh(id, entries);
        db.update(
                "UPDATE agent_execution_interaction SET state=?,revision=revision+1,updated_at=?"
                        + " WHERE workflow_id=? AND state='PENDING'",
                status.equals("EXPIRED") ? "EXPIRED" : "CANCELLED",
                now,
                id);
        db.update(
                "UPDATE agent_api_workflow_node SET"
                        + " status='SKIPPED',skip_reason=NULL,result_json=NULL,finished_at=? WHERE"
                        + " workflow_id=? AND status IN ('WAITING','AWAITING_INPUT')",
                now,
                id);
        db.update("UPDATE agent_api_workflow SET waiting_since=0 WHERE workflow_id=?", id);
        captureEventsLocked(id);
        terminalObservation(row, status, error);
    }

    /** A zero execution deadline preserves every legacy workflow's original wall-clock limit. */
    static long executionDeadline(Map<String, Object> row) {
        long total = ((Number) row.get("deadline")).longValue();
        Object value = row.get("execution_deadline");
        return value instanceof Number active && active.longValue() > 0
                ? Math.min(total, active.longValue())
                : total;
    }

    boolean expiredLocked(Map<String, Object> row, long now) {
        if (number(row, "deadline") <= now
                || number(row, "waiting_since") == 0 && executionDeadline(row) <= now) return true;
        // Current reads are required under MySQL RR: a caller may have established
        // its snapshot before the preceding coordinator committed a new request.
        return db
                .queryForList(
                        "SELECT expires_at FROM agent_execution_interaction WHERE workflow_id=? AND"
                                + " state='PENDING' FOR UPDATE",
                        Long.class,
                        row.get("workflow_id"))
                .stream()
                .anyMatch(expiry -> expiry <= now);
    }

    void resumeWaitingLocked(Map<String, Object> row, long now) {
        long since = number(row, "waiting_since");
        if (since == 0) return;
        long next =
                Math.min(
                        number(row, "deadline"),
                        Math.addExact(executionDeadline(row), Math.max(0, now - since)));
        db.update(
                "UPDATE agent_api_workflow SET execution_deadline=?,waiting_since=0 WHERE"
                        + " workflow_id=?",
                next,
                row.get("workflow_id"));
        row.put("execution_deadline", next);
        row.put("waiting_since", 0L);
    }

    /** Answer commit leaves a complete durable checkpoint even if coordination stops next. */
    void afterAnswerLocked(Map<String, Object> row) {
        var plan = access.decode((String) row.get("plan_json"), WorkflowPlan.class);
        try {
            var state = nodes((String) row.get("workflow_id"));
            var indexed = new HashMap<String, Map<String, Object>>();
            state.forEach(n -> indexed.put((String) n.get("node_id"), n));
            for (var node : plan.nodes())
                if (node.humanInput() != null
                        && "WAITING".equals(indexed.get(node.id()).get("status"))
                        && plan.dependencies(node).stream()
                                .allMatch(
                                        dep -> ApiTasks.successfulWorkflowNode(indexed.get(dep)))) {
                    openInteractionLocked(
                            row, node, tasks.resolveWorkflowInputLocked(row, plan, node));
                }
            pauseWaitingLocked(row, plan);
        } catch (ApiProblem invalid) {
            // The accepted answer remains authoritative. Failure to assemble the next
            // request fails that continuation instead of asking the caller to answer again.
            terminate(
                    row,
                    "WORKFLOW_EXPIRED".equals(invalid.code) ? "EXPIRED" : "FAILED",
                    invalid.code);
        }
    }

    /** Rebuild pause from committed child facts before testing an elapsed active deadline. */
    boolean refreshAndRecoverWaitingLocked(Map<String, Object> row) {
        boolean changed =
                refresh((String) row.get("workflow_id"), nodes((String) row.get("workflow_id")));
        if (number(row, "execution_deadline") > 0
                && !"MULTI_AGENT".equals(row.get("execution_mode")))
            changed |=
                    pauseWaitingLocked(
                            row, access.decode((String) row.get("plan_json"), WorkflowPlan.class));
        return changed;
    }

    private boolean pauseWaitingLocked(Map<String, Object> row, WorkflowPlan plan) {
        if (number(row, "execution_deadline") == 0 || number(row, "waiting_since") > 0)
            return false;
        var state = nodes((String) row.get("workflow_id"));
        if (state.stream()
                        .anyMatch(
                                n ->
                                        Set.of("DISPATCHED", "FAILED", "CANCELLED", "EXPIRED")
                                                .contains(n.get("status")))
                || state.stream().noneMatch(n -> "AWAITING_INPUT".equals(n.get("status"))))
            return false;
        var indexed = new HashMap<String, Map<String, Object>>();
        state.forEach(n -> indexed.put((String) n.get("node_id"), n));
        for (var node : plan.nodes())
            if (node.humanInput() == null
                    && "WAITING".equals(indexed.get(node.id()).get("status"))
                    && plan.dependencies(node).stream()
                            .allMatch(dep -> ApiTasks.successfulWorkflowNode(indexed.get(dep))))
                return false;
        long since = number(row, "created_at");
        for (var node : state)
            if (ApiTasks.successfulWorkflowNode(node))
                since = Math.max(since, number(node, "finished_at"));
        for (long created :
                db.queryForList(
                        "SELECT created_at FROM agent_execution_interaction WHERE workflow_id=? AND"
                                + " state='PENDING' FOR UPDATE",
                        Long.class,
                        row.get("workflow_id"))) since = Math.max(since, created);
        // A late/failed child can never turn exhausted execution time into human wait.
        if (since <= 0 || since >= executionDeadline(row) || since > store.now()) return false;
        db.update(
                "UPDATE agent_api_workflow SET waiting_since=? WHERE workflow_id=?",
                since,
                row.get("workflow_id"));
        row.put("waiting_since", since);
        return true;
    }

    private void openInteractionLocked(
            Map<String, Object> row, WorkflowPlan.Node node, JsonNode request) {
        requireInputSize(request);
        long now = store.now();
        if (number(row, "deadline") <= now
                || number(row, "waiting_since") == 0 && executionDeadline(row) <= now)
            throw new ApiProblem(409, "WORKFLOW_EXPIRED");
        var specification = node.humanInput();
        String id = UUID.randomUUID().toString(), workflow = (String) row.get("workflow_id");
        long expires =
                Math.min(
                        number(row, "deadline"),
                        Math.addExact(now, 1000L * specification.timeoutSeconds()));
        String hash =
                ExecutionInteractions.requestHash(
                        workflow, node.id(), request, specification, access);
        db.update(
                "INSERT INTO"
                    + " agent_execution_interaction(interaction_id,workflow_id,node_id,state,revision,title,request_json,request_hash,response_schema_json,expires_at,created_at,updated_at)"
                    + " VALUES(?,?,?,'PENDING',1,?,?,?,?,?,?,?)",
                id,
                workflow,
                node.id(),
                specification.title(),
                access.encode(request),
                hash,
                access.encode(specification.responseSchema()),
                expires,
                now,
                now);
        if (db.update(
                        "UPDATE agent_api_workflow_node SET"
                            + " status='AWAITING_INPUT',interaction_id=?,interaction_expires_at=?"
                            + " WHERE workflow_id=? AND node_id=? AND status='WAITING' AND task_id"
                            + " IS NULL",
                        id,
                        expires,
                        workflow,
                        node.id())
                != 1) throw new IllegalStateException("human node lost its locked state");
    }

    void terminalObservation(Map<String, Object> workflow, String status, String error) {
        if (telemetry == null) return;
        String id = (String) workflow.get("workflow_id");
        var tags =
                Map.of(
                        "workflow.id",
                        id,
                        "api.client_id",
                        (String) workflow.get("client_id"),
                        "workflow.status",
                        status,
                        "langfuse.trace.metadata.workflow_id",
                        id,
                        "langfuse.observation.metadata.workflow_id",
                        id);
        var observation =
                telemetry.start(
                        "agent.workflow.finish",
                        new TaskTelemetry.Link((String) workflow.get("trace_parent"), tags, 0, 0));
        if (error != null) observation.tag("workflow.error_code", error);
        if (status.equals("FAILED")) observation.error(new IllegalStateException());
        else if (status.equals("CANCELLED") || status.equals("EXPIRED")) observation.cancelled();
        finishAfterTransaction(observation);
    }

    private void defer(String client, String id) {
        governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    access.lockedClient(client);
                    ownedApplication(client, id, true);
                    db.update(
                            "UPDATE agent_api_workflow SET next_scan_at=? WHERE workflow_id=? AND"
                                    + " status IN ('QUEUED','RUNNING')",
                            store.now(),
                            id);
                    return null;
                });
    }

    private void fail(String client, String id, String error) {
        governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    access.lockedClient(client);
                    var row = ownedApplication(client, id, true);
                    if (ACTIVE.contains(row.get("status"))) {
                        boolean expired = error.equals("WORKFLOW_EXPIRED");
                        terminate(
                                row,
                                expired ? "EXPIRED" : "FAILED",
                                expired ? "WORKFLOW_DEADLINE_EXCEEDED" : error);
                    }
                    return null;
                });
    }
}
