package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionSynchronization;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.observability.TaskTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;
import java.util.function.Supplier;

/** Thin authenticated facade over the existing durable execution engine. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApiTasks {
    public record Request(
            String capabilityId,
            String capabilityVersion,
            JsonNode input,
            JsonNode businessReference,
            Set<String> requiredFeatures,
            Integer deadlineSeconds,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                    List<ContextResources.Ref> contextRefs) {
        public Request(
                String capabilityId,
                String capabilityVersion,
                JsonNode input,
                JsonNode businessReference) {
            this(capabilityId, capabilityVersion, input, businessReference, Set.of(), null);
        }

        public Request(
                String capabilityId,
                String capabilityVersion,
                JsonNode input,
                JsonNode businessReference,
                Set<String> requiredFeatures,
                Integer deadlineSeconds) {
            this(
                    capabilityId,
                    capabilityVersion,
                    input,
                    businessReference,
                    requiredFeatures,
                    deadlineSeconds,
                    List.of());
        }

        public Request {
            requiredFeatures = requiredFeatures == null ? Set.of() : Set.copyOf(requiredFeatures);
            contextRefs = ContextResources.refs(contextRefs);
        }
    }

    private static final Set<String> AGENT_FEATURES =
            Set.of("read_only_tools", "sandbox_execution", "tool_progress");

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private DeliveryToolCatalog deliveryToolCatalog;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    private final ApiAccess access;
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final DurableStore store;
    private final TenantGovernance governance;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContextResources contextResources;

    private ContextResources resources() {
        if (contextResources == null) throw new ApiProblem(503, "CONTEXT_RESOURCES_UNAVAILABLE");
        return contextResources;
    }

    public ApiTasks(
            ApiAccess access,
            JdbcTemplate db,
            ObjectMapper json,
            DurableStore store,
            TenantGovernance governance) {
        this.access = access;
        this.db = db;
        this.json = json;
        this.store = store;
        this.governance = governance;
    }

    public Request request(JsonNode body) {
        return request(body, 1);
    }

    public Request request(JsonNode body, int protocol) {
        requireSupportedProtocol(protocol);
        if (body == null || !body.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
        var allowed =
                new HashSet<>(
                        Set.of(
                                "capability_id",
                                "capability_version",
                                "input",
                                "business_reference",
                                "context_refs"));
        if (protocol == 2)
            allowed.addAll(Set.of("required_features", "accepts_interactions", "deadline_seconds"));
        body.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!allowed.contains(name)) throw new ApiProblem(400, "UNKNOWN_FIELD");
                        });
        if (!body.path("capability_id").isTextual()
                || !body.path("capability_version").isTextual()
                || !body.path("input").isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
        JsonNode reference =
                body.has("business_reference")
                        ? body.get("business_reference")
                        : json.createObjectNode();
        if (!reference.isObject()
                || reference.size() > 8
                || reference.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 1024) throw new ApiProblem(400, "INVALID_BUSINESS_REFERENCE");
        reference
                .fields()
                .forEachRemaining(
                        entry -> {
                            if (!entry.getKey().matches("[a-zA-Z0-9_.-]{1,64}")
                                    || !entry.getValue().isTextual()
                                    || entry.getValue().asText().length() > 256)
                                throw new ApiProblem(400, "INVALID_BUSINESS_REFERENCE");
                        });
        Set<String> features = Set.of();
        Integer deadline = null;
        if (protocol == 2) {
            features = strings(body, "required_features");
            if (!AGENT_FEATURES.containsAll(features))
                throw new ApiProblem(422, "FEATURE_UNSUPPORTED");
            if (!strings(body, "accepts_interactions").isEmpty())
                throw new ApiProblem(422, "INTERACTION_UNSUPPORTED");
            if (body.has("deadline_seconds")) {
                var value = body.get("deadline_seconds");
                if (!value.isIntegralNumber()
                        || !value.canConvertToInt()
                        || value.intValue() < 1
                        || value.intValue() > 3600) throw new ApiProblem(400, "INVALID_REQUEST");
                deadline = value.intValue();
            }
        }
        return new Request(
                body.path("capability_id").asText(),
                body.path("capability_version").asText(),
                body.get("input"),
                reference,
                features,
                deadline,
                ContextResources.parseRefs(body));
    }

    private Set<String> strings(JsonNode body, String field) {
        if (!body.has(field)) return Set.of();
        var values = body.get(field);
        if (!values.isArray() || values.size() > 16) throw new ApiProblem(400, "INVALID_REQUEST");
        var result = new HashSet<String>();
        for (var value : values)
            if (!value.isTextual() || value.asText().length() > 64 || !result.add(value.asText()))
                throw new ApiProblem(400, "INVALID_REQUEST");
        return result;
    }

    private void requireSupportedProtocol(int protocol) {
        if (protocol != 1 && protocol != 2) throw new ApiProblem(400, "PROTOCOL_UNSUPPORTED");
        if (protocol == 2 && !access.agentTasksEnabled())
            throw new ApiProblem(404, "PROTOCOL_UNSUPPORTED");
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var result = json.createObjectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) result.set(name, canonical(value.get(name)));
            return result;
        }
        if (value.isArray()) {
            var result = json.createArrayNode();
            value.forEach(child -> result.add(canonical(child)));
            return result;
        }
        return value;
    }

    public Map<String, Object> submit(ApiAccess.Principal caller, String key, Request request) {
        return submit(caller, key, request, 1);
    }

    public Map<String, Object> submit(
            ApiAccess.Principal caller, String key, Request request, int protocol) {
        return submit(caller, key, () -> request, protocol, "");
    }

    /**
     * The HTTP parent is captured before switching threads; request parsing belongs to admission.
     */
    public Map<String, Object> submit(
            ApiAccess.Principal caller,
            String key,
            Supplier<Request> request,
            int protocol,
            String parent) {
        var observations = new ArrayList<TaskTelemetry.Observation>();
        var span =
                telemetry == null
                        ? null
                        : telemetry.start(
                                "agent.api.submit",
                                TaskTelemetry.emptyLink(parent),
                                Map.of(
                                        "api.client_id",
                                        caller.clientId(),
                                        "api.protocol_version",
                                        Integer.toString(protocol)));
        if (span != null) observations.add(span);
        try {
            var result =
                    submitObserved(
                            caller,
                            key,
                            request.get(),
                            protocol,
                            parent,
                            span,
                            observations,
                            "",
                            0);
            finishAdmission(observations);
            return result;
        } catch (RuntimeException | Error failure) {
            observations.forEach(
                    value -> {
                        value.error(failure);
                        value.close();
                    });
            throw failure;
        }
    }

    /** Internal work dispatch namespace cannot be constructed through public task keys. */
    Map<String, Object> submitWorkInput(
            ApiAccess.Principal caller, String inputId, Request request, long workDeadline) {
        return submitWorkInput(caller, inputId, request, workDeadline, "", "");
    }

    Map<String, Object> submitWorkInput(
            ApiAccess.Principal caller,
            String inputId,
            Request request,
            long workDeadline,
            String parent,
            String workId) {
        if (inputId == null || !inputId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new IllegalArgumentException("invalid input identity");
        var observations = new ArrayList<TaskTelemetry.Observation>();
        var tags = new HashMap<String, String>();
        tags.put("api.client_id", caller.clientId());
        tags.put("work.input_id", inputId);
        tags.put("langfuse.observation.metadata.work_input_id", inputId);
        if (!workId.isEmpty()) {
            tags.put("work.id", workId);
            tags.put("langfuse.observation.metadata.work_id", workId);
            tags.put("langfuse.trace.metadata.work_id", workId);
        }
        var span =
                telemetry == null
                        ? null
                        : telemetry.start(
                                "agent.work.dispatch", TaskTelemetry.emptyLink(parent), tags);
        if (span != null) observations.add(span);
        try {
            var result =
                    submitObserved(
                            caller,
                            inputId,
                            request,
                            access.definition(
                                            request.capabilityId(),
                                            request.capabilityVersion(),
                                            true)
                                    .protocolVersion(),
                            parent,
                            span,
                            observations,
                            "work.input\n",
                            workDeadline);
            finishAdmission(observations);
            return result;
        } catch (RuntimeException | Error failure) {
            observations.forEach(
                    value -> {
                        value.error(failure);
                        value.close();
                    });
            throw failure;
        }
    }

    /** Trusted schedule slot namespace, disjoint from caller-supplied task/work keys. */
    Map<String, Object> submitSchedule(
            ApiAccess.Principal caller, String slot, Request request, int protocol) {
        var observations = new ArrayList<TaskTelemetry.Observation>();
        var span =
                telemetry == null
                        ? null
                        : telemetry.start(
                                "agent.schedule.dispatch",
                                TaskTelemetry.emptyLink(""),
                                Map.of("api.client_id", caller.clientId(), "schedule.slot", slot));
        if (span != null) observations.add(span);
        try {
            var result =
                    submitObserved(
                            caller,
                            slot,
                            request,
                            protocol,
                            "",
                            span,
                            observations,
                            "schedule.slot\n",
                            0);
            finishAdmission(observations);
            return result;
        } catch (RuntimeException | Error failure) {
            observations.forEach(
                    o -> {
                        o.error(failure);
                        o.close();
                    });
            throw failure;
        }
    }

    private void finishAdmission(List<TaskTelemetry.Observation> observations) {
        // Normally tenant() has committed before returning. An enclosing transaction
        // must decide the outcome instead of a successful return from this method.
        if (TransactionSynchronizationManager.isActualTransactionActive()
                && TransactionSynchronizationManager.isSynchronizationActive()) {
            TransactionSynchronizationManager.registerSynchronization(
                    new TransactionSynchronization() {
                        @Override
                        public void afterCompletion(int status) {
                            for (var span : observations) {
                                if (status == STATUS_COMMITTED) span.tag("api.committed", "true");
                                else
                                    span.error(
                                            new IllegalStateException(
                                                    "task admission rolled back"));
                                span.close();
                            }
                        }
                    });
        } else
            for (var span : observations) {
                span.tag("api.committed", "true");
                span.close();
            }
    }

    private static void taskTags(
            TaskTelemetry.Observation span, String task, String run, String session) {
        if (span == null) return;
        span.tag("api.task_id", task);
        span.tag("run.id", run);
        span.tag("session.id", session);
        span.tag("langfuse.observation.metadata.task_id", task);
        span.tag("langfuse.observation.metadata.run_id", run);
        span.tag("langfuse.trace.metadata.task_id", task);
    }

    private Map<String, Object> submitObserved(
            ApiAccess.Principal caller,
            String key,
            Request request,
            int protocol,
            String parent,
            TaskTelemetry.Observation span,
            List<TaskTelemetry.Observation> observations,
            String namespace,
            long workDeadline) {
        requireSupportedProtocol(protocol);
        if (key == null || !key.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        if (protocol == 1
                && (!request.requiredFeatures().isEmpty() || request.deadlineSeconds() != null))
            throw new ApiProblem(400, "UNKNOWN_FIELD");
        if (protocol == 2 && !AGENT_FEATURES.containsAll(request.requiredFeatures()))
            throw new ApiProblem(422, "FEATURE_UNSUPPORTED");
        if (request.deadlineSeconds() != null
                && (request.deadlineSeconds() < 1 || request.deadlineSeconds() > 3600))
            throw new ApiProblem(400, "INVALID_REQUEST");
        JsonNode boundedInput = boundedInput(request.input());
        String input = boundedInput.toString();
        String fingerprint = fingerprint(request, boundedInput, protocol);
        // The separator cannot appear in a valid v1 key, so a crafted legacy
        // key cannot collide with the v2 command namespace before hashing.
        String idempotency =
                ApiAccess.hash(
                        access.scopeKey(
                                caller, namespace + (protocol == 1 ? key : "v2.create\n" + key)));
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    db.queryForList(
                            "SELECT client_id FROM agent_api_client WHERE client_id=? FOR UPDATE",
                            caller.clientId());
                    var client = access.lockedClient(caller.clientId());
                    access.requireKey(caller, "tasks:create");
                    var previous =
                            db.queryForList(
                                    "SELECT task_id,run_id,session_id,request_hash FROM"
                                        + " agent_api_task WHERE client_id=? AND idempotency_hash=?"
                                        + " AND protocol_version=?",
                                    caller.clientId(),
                                    idempotency,
                                    protocol);
                    if (!previous.isEmpty()) {
                        if (!fingerprint.equals(previous.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        var original = previous.getFirst();
                        String task = (String) original.get("task_id"),
                                run = (String) original.get("run_id");
                        taskTags(span, task, run, (String) original.get("session_id"));
                        if (span != null) {
                            span.tag("api.idempotent_replay", "true");
                            var link = telemetry.loadRun(run);
                            if (ExecutionTelemetry.validParent(link.parent()))
                                span.tag("api.original_trace_id", link.parent().substring(3, 35));
                            var replay = telemetry.start("agent.api.submit.replay", link);
                            if (ExecutionTelemetry.validParent(span.parent()))
                                replay.tag("api.request_trace_id", span.parent().substring(3, 35));
                            observations.add(replay);
                        }
                        return view(caller, task, protocol);
                    }
                    if ("schedule.slot\n".equals(namespace)) access.admitScheduleCommand(caller);
                    // A retry observes the original task even if publication or grants
                    // changed. Current capability authorization gates only new execution.
                    access.requireGrant(
                            client, request.capabilityId(), request.capabilityVersion());
                    var definition =
                            access.definition(
                                    request.capabilityId(), request.capabilityVersion(), true);
                    access.requireProtocol(definition, protocol);
                    if (protocol == 2
                            && !definition
                                    .agentTaskPolicy()
                                    .features()
                                    .containsAll(request.requiredFeatures()))
                        throw new ApiProblem(422, "FEATURE_UNSUPPORTED");
                    validateInput(definition, input);
                    requireQueueCapacity(client);
                    access.admitBusiness(caller);
                    var contextRefs =
                            request.contextRefs().isEmpty()
                                    ? List.<ContextResources.Ref>of()
                                    : resources().freeze(caller, request.contextRefs());
                    int taskSeconds = taskSeconds(client, definition);
                    if (request.deadlineSeconds() != null) {
                        if (request.deadlineSeconds() > taskSeconds)
                            throw new ApiProblem(422, "TASK_DEADLINE_TOO_LARGE");
                        taskSeconds = request.deadlineSeconds();
                    }
                    long at = store.now(), deadline = at + 1000L * taskSeconds;
                    if (workDeadline > 0) {
                        deadline = Math.min(deadline, workDeadline);
                        if (deadline <= at) throw new ApiProblem(409, "WORK_DEADLINE_EXCEEDED");
                    }
                    return create(
                            caller,
                            definition,
                            input,
                            request.businessReference(),
                            contextRefs,
                            idempotency,
                            fingerprint,
                            at,
                            deadline,
                            parent,
                            span);
                });
    }

    private JsonNode boundedInput(JsonNode value) {
        JsonNode bounded;
        try {
            bounded =
                    canonical(
                            BoundedJsonSchema.parseObject(
                                    value == null ? null : value.toString(), 16000));
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(422, "INPUT_SCHEMA_INVALID");
        }
        if (bounded.toString().length() > 4000) throw new ApiProblem(413, "INPUT_TOO_LARGE");
        return bounded;
    }

    private String fingerprint(Request request, JsonNode input, int protocol) {
        var facts =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "capability_id",
                                request.capabilityId(),
                                "version",
                                request.capabilityVersion(),
                                "input",
                                input,
                                "reference",
                                canonical(request.businessReference())));
        if (protocol == 2) {
            facts.put("required_features", new TreeSet<>(request.requiredFeatures()));
            facts.put("deadline_seconds", request.deadlineSeconds());
        }
        if (!request.contextRefs().isEmpty()) facts.put("context_refs", request.contextRefs());
        return ApiAccess.hash(canonical(json.valueToTree(facts)).toString());
    }

    private void validateInput(ApiAccess.Definition definition, String input) {
        try {
            new BoundedJsonSchema(definition.capability().inputSchema()).parse(input, 16000);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(422, "INPUT_SCHEMA_INVALID");
        }
    }

    public Map<String, Object> capacity(ApiAccess.Principal caller) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:create");
                    var client = access.lockedClient(caller.clientId());
                    access.requireBusinessCreation(caller);
                    return new ExecutionAdmission(db).snapshot(client);
                });
    }

    private void requireQueueCapacity(ApiAccess.Client client) {
        new ExecutionAdmission(db).requireTasks(client);
    }

    private int taskSeconds(ApiAccess.Client client, ApiAccess.Definition definition) {
        int seconds = Math.min(client.maxTaskSeconds(), definition.capability().deadlineSeconds());
        return definition.executionProfile() == null
                ? seconds
                : Math.min(seconds, definition.executionProfile().maxTaskSeconds());
    }

    /**
     * Shared durable admission; callers have already locked the tenant/client and checked execution
     * authorization.
     */
    private Map<String, Object> create(
            ApiAccess.Principal caller,
            ApiAccess.Definition definition,
            String input,
            JsonNode reference,
            List<ContextResources.Ref> contextRefs,
            String idempotency,
            String fingerprint,
            long at,
            long deadline,
            String parent,
            TaskTelemetry.Observation span) {
        return create(
                caller,
                definition,
                input,
                reference,
                contextRefs,
                idempotency,
                fingerprint,
                at,
                deadline,
                parent,
                span,
                null);
    }

    private Map<String, Object> create(
            ApiAccess.Principal caller,
            ApiAccess.Definition definition,
            String input,
            JsonNode reference,
            List<ContextResources.Ref> contextRefs,
            String idempotency,
            String fingerprint,
            long at,
            long deadline,
            String parent,
            TaskTelemetry.Observation span,
            String workflow) {
        access.requireRetrieval(caller, definition);
        var identity = access.identity(caller.clientId(), deadline, definition);
        var credentials =
                store.create(
                        UUID.randomUUID().toString(), identity, definition.capability().agentId());
        db.update(
                "UPDATE agent_session SET execution_kind='API' WHERE session_id=?",
                credentials.session_id());
        access.bindBusinessSession(caller, credentials.session_id());
        String taskId = UUID.randomUUID().toString();
        db.update(
                "INSERT INTO"
                    + " agent_api_task(task_id,client_id,key_id,idempotency_hash,request_hash,capability_id,capability_version,session_id,definition_json,business_reference_json,deadline,created_at,protocol_version)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?)",
                taskId,
                caller.clientId(),
                caller.keyId(),
                idempotency,
                fingerprint,
                definition.capability().id(),
                definition.capability().version(),
                credentials.session_id(),
                access.encode(definition),
                canonical(reference).toString(),
                deadline,
                at,
                definition.protocolVersion());
        var deliveryPolicies =
                db.queryForList(
                        "SELECT definition_json FROM agent_delivery_tool_policy WHERE agent_id=?",
                        String.class,
                        definition.agent().id());
        if (!deliveryPolicies.isEmpty())
            db.update(
                    "INSERT INTO agent_task_delivery_policy(task_id,catalog_hash,definition_json)"
                            + " VALUES(?,?,?)",
                    taskId,
                    deliveryToolCatalog == null ? "" : deliveryToolCatalog.hash(),
                    deliveryPolicies.getFirst());
        access.bindRetrieval(caller, taskId, credentials.session_id(), definition);
        if (!contextRefs.isEmpty()) resources().bindTask(caller, taskId, contextRefs);
        if (workflow != null && agentAcl != null)
            agentAcl.bindWorkflow(workflow, credentials.session_id());
        var binding =
                store.attach(
                        credentials.session_id(),
                        credentials.resume_token(),
                        credentials.client_stream_id(),
                        0);
        try {
            var accepted =
                    store.accept(
                            binding,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(),
                                    1,
                                    "text.submit",
                                    input,
                                    "",
                                    null,
                                    span == null ? parent : span.parent()),
                            identity);
            db.update(
                    "UPDATE agent_api_task SET run_id=? WHERE task_id=?", accepted.runId(), taskId);
            taskTags(span, taskId, accepted.runId(), credentials.session_id());
            if (span != null) span.tag("api.idempotent_replay", "false");
        } finally {
            store.detach(binding);
        }
        return view(caller, taskId, definition.protocolVersion());
    }

    /**
     * Internal continuation of an accepted, immutable workflow. Never accepts a caller-supplied
     * principal, capability or execution policy. Credential rotation does not revoke the plan;
     * current application permissions and publication still gate every new child.
     */
    Map<String, Object> submitWorkflowNode(
            String workflowId, String nodeId, JsonNode resolvedInput) {
        var owners =
                db.queryForList(
                        "SELECT client_id FROM agent_api_workflow WHERE workflow_id=?",
                        String.class,
                        workflowId);
        if (owners.isEmpty()) throw new ApiProblem(404, "WORKFLOW_NOT_FOUND");
        String clientId = owners.getFirst();
        return governance.tenant(
                ApiAccess.tenant(clientId),
                () -> {
                    var client = access.lockedClient(clientId);
                    var workflows =
                            db.queryForList(
                                    "SELECT * FROM agent_api_workflow WHERE workflow_id=? FOR"
                                            + " UPDATE",
                                    workflowId);
                    if (workflows.isEmpty()
                            || !clientId.equals(workflows.getFirst().get("client_id")))
                        throw new ApiProblem(404, "WORKFLOW_NOT_FOUND");
                    var workflow = workflows.getFirst();
                    var nodes =
                            db.queryForList(
                                    "SELECT * FROM agent_api_workflow_node WHERE workflow_id=? AND"
                                            + " node_id=? FOR UPDATE",
                                    workflowId,
                                    nodeId);
                    if (nodes.isEmpty()) throw new ApiProblem(404, "WORKFLOW_NODE_NOT_FOUND");
                    var node = nodes.getFirst();
                    if ("HUMAN_INPUT".equals(node.get("node_kind")))
                        throw new ApiProblem(409, "WORKFLOW_HUMAN_INPUT_REQUIRED");
                    var definition =
                            access.decode(
                                    (String) node.get("definition_json"),
                                    ApiAccess.Definition.class);
                    var input = boundedInput(resolvedInput);
                    var reference =
                            access.decode(
                                    (String) workflow.get("business_reference_json"),
                                    JsonNode.class);
                    var batchPlan =
                            ApiWorkflows.isBatch(workflow)
                                    ? access.decode(
                                            (String) workflow.get("plan_json"), WorkflowPlan.class)
                                    : null;
                    var caller =
                            access.workflowPrincipal(
                                    workflow,
                                    batchPlan == null
                                            ? Set.of("tasks:create")
                                            : Set.of(
                                                    "tasks:create",
                                                    "context:read",
                                                    "context:write"));
                    var contextRefs =
                            batchPlan != null
                                    ? batchContext(caller, workflowId, nodeId, batchPlan)
                                    : contextResources == null
                                            ? List.<ContextResources.Ref>of()
                                            : contextResources.inherited(caller, workflowId);
                    var request =
                            new Request(
                                    definition.capability().id(),
                                    definition.capability().version(),
                                    input,
                                    reference,
                                    Set.of(),
                                    null,
                                    contextRefs);
                    String fingerprint = fingerprint(request, input, definition.protocolVersion());
                    // The newline-prefixed namespace cannot be constructed through either public
                    // task API, even by an application that knows the workflow and node IDs.
                    int attempt = ((Number) node.get("attempt_no")).intValue();
                    String idempotency =
                            ApiAccess.hash(
                                    "workflow.child\n"
                                            + workflowId
                                            + "\n"
                                            + nodeId
                                            + (attempt == 0 ? "" : "\n" + attempt));
                    if (node.get("task_id") != null) {
                        var original = owned(caller, (String) node.get("task_id"));
                        if (!fingerprint.equals(original.get("request_hash"))
                                || !idempotency.equals(original.get("idempotency_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return viewRow(original);
                    }
                    if (!"RUNNING".equals(workflow.get("status")))
                        throw new ApiProblem(409, "WORKFLOW_NOT_RUNNING");
                    access.requireExecution(
                            client, (String) workflow.get("execution_definition_json"));
                    access.requireDelegation(clientId, workflow, "tasks:create");
                    if (!"WAITING".equals(node.get("status")))
                        throw new ApiProblem(409, "WORKFLOW_NODE_NOT_WAITING");
                    if (((Number) workflow.get("waiting_since")).longValue() > 0)
                        throw new ApiProblem(409, "WORKFLOW_AWAITING_INPUT");
                    long at = store.now(),
                            parentDeadline = ApiWorkflows.executionDeadline(workflow);
                    if (parentDeadline <= at) throw new ApiProblem(409, "WORKFLOW_EXPIRED");
                    if (!client.enabled()) throw new ApiProblem(401, "CLIENT_DISABLED");
                    if (!client.scopes().contains("tasks:create"))
                        throw new ApiProblem(403, "SCOPE_DENIED");
                    access.requireGrant(
                            client,
                            definition.capability().id(),
                            definition.capability().version());
                    var published =
                            access.definition(
                                    definition.capability().id(),
                                    definition.capability().version(),
                                    true);
                    if (!supportsProtocol(definition.protocolVersion()))
                        throw new org.streamagent.domain.execution.ExecutionCapabilities
                                .Unavailable();
                    access.requireProtocol(published, definition.protocolVersion());
                    if (((Number) node.get("max_tokens")).longValue()
                                    != definition.agent().maxRunTokens()
                            || !canonical(json.valueToTree(definition))
                                    .equals(canonical(json.valueToTree(published))))
                        throw new ApiProblem(409, "WORKFLOW_DEFINITION_CHANGED");
                    validateInput(definition, input.toString());
                    if ("MULTI_AGENT".equals(workflow.get("execution_mode"))) {
                        var planned =
                                access.decode((String) node.get("plan_json"), JsonNode.class)
                                        .get("input");
                        if (planned == null || !canonical(planned).equals(input))
                            throw new ApiProblem(409, "WORKFLOW_INPUT_MISMATCH");
                    } else {
                        var plan =
                                access.decode(
                                        (String) workflow.get("plan_json"), WorkflowPlan.class);
                        var planned =
                                plan.nodes().stream()
                                        .filter(value -> value.id().equals(nodeId))
                                        .findFirst()
                                        .orElseThrow(
                                                () ->
                                                        new ApiProblem(
                                                                409, "WORKFLOW_NODE_NOT_IN_PLAN"));
                        if (!planned.capabilityId().equals(definition.capability().id())
                                || !planned.capabilityVersion()
                                        .equals(definition.capability().version()))
                            throw new ApiProblem(409, "WORKFLOW_DEFINITION_CHANGED");
                        var assembled = resolveWorkflowInputLocked(workflow, plan, planned);
                        if (!canonical(assembled).equals(input))
                            throw new ApiProblem(409, "WORKFLOW_INPUT_MISMATCH");
                        if (!planned.shouldRun(assembled))
                            throw new ApiProblem(409, "WORKFLOW_CONDITION_FALSE");
                    }
                    requireQueueCapacity(client);
                    access.admitBusiness(caller, true);
                    // Dependency locks and schema validation can cross the parent deadline.
                    at = store.now();
                    if (parentDeadline <= at) throw new ApiProblem(409, "WORKFLOW_EXPIRED");
                    long deadline =
                            Math.min(parentDeadline, at + 1000L * taskSeconds(client, definition));
                    String parent = Objects.toString(workflow.get("trace_parent"), "");
                    var observations = new ArrayList<TaskTelemetry.Observation>();
                    var span =
                            telemetry == null
                                    ? null
                                    : telemetry.start(
                                            "agent.workflow.dispatch",
                                            TaskTelemetry.emptyLink(parent),
                                            Map.of(
                                                    "api.client_id",
                                                    clientId,
                                                    "workflow.id",
                                                    workflowId,
                                                    "workflow.node_id",
                                                    nodeId,
                                                    "api.protocol_version",
                                                    Integer.toString(
                                                            definition.protocolVersion())));
                    if (span != null) observations.add(span);
                    try {
                        if (span != null) {
                            span.tag("workflow.attempt", Integer.toString(attempt));
                            span.tag("langfuse.trace.metadata.workflow_id", workflowId);
                            span.tag("langfuse.observation.metadata.workflow_id", workflowId);
                            span.tag("langfuse.observation.metadata.workflow_node_id", nodeId);
                        }
                        var child =
                                create(
                                        caller,
                                        definition,
                                        input.toString(),
                                        reference,
                                        contextRefs,
                                        idempotency,
                                        fingerprint,
                                        at,
                                        deadline,
                                        parent,
                                        span,
                                        workflowId);
                        if (db.update(
                                        "UPDATE agent_api_workflow_node SET"
                                            + " task_id=?,status='DISPATCHED' WHERE workflow_id=?"
                                            + " AND node_id=? AND status='WAITING' AND task_id IS"
                                            + " NULL",
                                        child.get("id"),
                                        workflowId,
                                        nodeId)
                                != 1)
                            throw new IllegalStateException(
                                    "workflow dispatch lost its locked node");
                        db.update(
                                "INSERT INTO"
                                    + " agent_api_workflow_node_attempt(workflow_id,node_id,attempt_no,task_id,created_at,status)"
                                    + " VALUES(?,?,?,?,?,'DISPATCHED')",
                                workflowId,
                                nodeId,
                                attempt,
                                child.get("id"),
                                at);
                        finishAdmission(observations);
                        return child;
                    } catch (RuntimeException | Error failure) {
                        observations.forEach(
                                value -> {
                                    value.error(failure);
                                    value.close();
                                });
                        throw failure;
                    }
                });
    }

    void bindBatchContexts(ApiAccess.Principal caller, String workflow, WorkflowPlan plan) {
        if (plan.batch() == null) return;
        access.requireKey(caller, "context:write");
        access.requireKey(caller, "context:read");
        for (var refs : plan.batch().contexts().values()) resources().freeze(caller, refs);
        resources()
                .bindBatchWorkflow(
                        caller,
                        workflow,
                        plan.batch().contexts().values().stream()
                                .flatMap(Collection::stream)
                                .toList());
    }

    private List<ContextResources.Ref> batchContext(
            ApiAccess.Principal caller, String workflow, String nodeId, WorkflowPlan plan) {
        if (!plan.batch().reducers().contains(nodeId))
            return plan.batch().contexts().getOrDefault(nodeId, List.of());
        var node =
                plan.nodes().stream().filter(n -> n.id().equals(nodeId)).findFirst().orElseThrow();
        var results = json.createArrayNode();
        for (String source : node.dependsOn()) {
            var rows =
                    db.queryForList(
                            "SELECT task_id,status,result_json,finished_at FROM"
                                + " agent_api_workflow_node WHERE workflow_id=? AND node_id=? FOR"
                                + " UPDATE",
                            workflow,
                            source);
            if (rows.isEmpty() || !successfulWorkflowNode(rows.getFirst()))
                throw new ApiProblem(409, "WORKFLOW_DEPENDENCY_NOT_READY");
            var row = rows.getFirst();
            var entry =
                    json.createObjectNode()
                            .put("node_id", source)
                            .put("task_id", (String) row.get("task_id"));
            entry.set("data", access.decode((String) row.get("result_json"), JsonNode.class));
            results.add(entry);
        }
        String body = json.createObjectNode().set("results", results).toString();
        var receipt =
                resources()
                        .upload(
                                caller,
                                "workflow-result." + workflow + "." + nodeId,
                                new ContextResources.Upload(
                                        "Workflow validated inputs", "text/plain", body));
        var ref =
                new ContextResources.Ref(
                        (String) receipt.get("resource_id"),
                        ((Number) receipt.get("revision")).longValue(),
                        (String) receipt.get("sha256"));
        resources().bindBatchWorkflow(caller, workflow, List.of(ref));
        var combined =
                new ArrayList<ContextResources.Ref>(
                        plan.batch().contexts().getOrDefault(nodeId, List.of()));
        combined.add(ref);
        return List.copyOf(combined);
    }

    /** A cancelled waiting node has no result and can never satisfy a dependency. */
    static boolean successfulWorkflowNode(Map<String, Object> node) {
        if (node == null
                || node.get("result_json") == null
                || !(node.get("finished_at") instanceof Number finished)
                || finished.longValue() <= 0) return false;
        return "COMPLETED".equals(node.get("status"))
                        && (node.get("task_id") != null
                                || "HUMAN_INPUT".equals(node.get("node_kind"))
                                        && node.get("interaction_id") != null)
                || "SKIPPED".equals(node.get("status"))
                        && "CONDITION_FALSE".equals(node.get("skip_reason"))
                        && node.get("task_id") == null;
    }

    /** Parent lock precedes all node reads; shared by the coordinator and the dispatch fence. */
    JsonNode resolveWorkflowInputLocked(
            Map<String, Object> workflow, WorkflowPlan plan, WorkflowPlan.Node node) {
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_api_workflow_node WHERE workflow_id=? ORDER BY ordinal"
                                + " FOR UPDATE",
                        workflow.get("workflow_id"));
        var byId = new HashMap<String, Map<String, Object>>();
        rows.forEach(row -> byId.put((String) row.get("node_id"), row));
        for (String dependency : plan.dependencies(node))
            if (!successfulWorkflowNode(byId.get(dependency)))
                throw new ApiProblem(409, "WORKFLOW_DEPENDENCY_NOT_READY");
        var outputs = new HashMap<String, JsonNode>();
        for (var row : rows)
            if (successfulWorkflowNode(row))
                outputs.put(
                        (String) row.get("node_id"),
                        access.decode((String) row.get("result_json"), JsonNode.class));
        var frozen =
                workflow.get("execution_definition_json") == null
                        ? null
                        : access.decode(
                                (String) workflow.get("execution_definition_json"),
                                ExecutionDefinitions.Definition.class);
        JsonNode input;
        if (frozen != null && frozen.compiled() != null) {
            input =
                    frozen.compiled()
                            .resolveInput(
                                    node.id(),
                                    access.decode(
                                            (String) workflow.get("execution_input_json"),
                                            JsonNode.class),
                                    outputs);
        } else {
            input = node.input();
            for (var binding : node.bindings()) {
                JsonNode output = outputs.get(binding.fromNode());
                if (output == null) throw new ApiProblem(409, "WORKFLOW_DEPENDENCY_NOT_READY");
                var selected = output.at(binding.resultPointer());
                if (selected.isMissingNode())
                    throw new ApiProblem(422, "WORKFLOW_BINDING_NOT_FOUND");
                ((com.fasterxml.jackson.databind.node.ObjectNode) input)
                        .set(binding.inputKey(), selected.deepCopy());
            }
        }
        return boundedInput(input);
    }

    private Map<String, Object> owned(ApiAccess.Principal caller, String taskId) {
        var rows =
                db.query(
                        "SELECT t.*,r.status AS run_status,r.updated_at,r.finished_at FROM"
                                + " agent_api_task t JOIN agent_run r ON t.run_id=r.run_id WHERE"
                                + " t.task_id=? AND t.client_id=?",
                        (r, n) -> {
                            var row =
                                    new org.springframework.jdbc.core.ColumnMapRowMapper()
                                            .mapRow(r, n);
                            row.put("definition_json", r.getString("definition_json"));
                            row.put("result_json", r.getString("result_json"));
                            return row;
                        },
                        taskId,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "TASK_NOT_FOUND");
        access.requireTaskScope(
                caller, (String) rows.getFirst().get("session_id"), "TASK_NOT_FOUND");
        return rows.getFirst();
    }

    private Map<String, Object> owned(ApiAccess.Principal caller, String taskId, int protocol) {
        requireSupportedProtocol(protocol);
        var row = owned(caller, taskId);
        if (((Number) row.get("protocol_version")).intValue() != protocol)
            throw new ApiProblem(404, "TASK_NOT_FOUND");
        return row;
    }

    public void requireProtocol(ApiAccess.Principal caller, String taskId, int protocol) {
        owned(caller, taskId, protocol);
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String taskId) {
        return view(caller, taskId, 1);
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String taskId, int protocol) {
        return viewRow(owned(caller, taskId, protocol));
    }

    public Map<String, Object> execution(ApiAccess.Principal caller, String taskId, int protocol) {
        var tx =
                new org.springframework.transaction.support.TransactionTemplate(
                        new org.springframework.jdbc.datasource.DataSourceTransactionManager(
                                Objects.requireNonNull(db.getDataSource())));
        tx.setReadOnly(true);
        tx.setIsolationLevel(
                org.springframework.transaction.TransactionDefinition.ISOLATION_REPEATABLE_READ);
        return tx.execute(
                status -> {
                    var row = owned(caller, taskId, protocol);
                    return TaskExecutionReport.read(db, row, viewRow(row), store.now());
                });
    }

    Map<String, Object> viewRow(Map<String, Object> row) {
        String taskId = (String) row.get("task_id");
        String run = (String) row.get("run_status"), validation = (String) row.get("result_status");
        boolean expired = "TASK_DEADLINE_EXCEEDED".equals(row.get("error_code"));
        String state =
                switch (run) {
                    case "CREATED" -> "QUEUED";
                    case "RUNNING" -> "RUNNING";
                    case "COMPLETED" -> validation.equals("VALIDATED") ? "COMPLETED" : "FAILED";
                    case "CANCELLED" -> expired ? "EXPIRED" : "CANCELLED";
                    default -> "FAILED";
                };
        var result = new LinkedHashMap<String, Object>();
        result.put("id", taskId);
        result.put("status", state);
        result.put("lifecycle", TaskLifecycle.of(state));
        result.put("capability_id", row.get("capability_id"));
        result.put("capability_version", row.get("capability_version"));
        var repairs =
                db.queryForList(
                        "SELECT mode,status,error_code,attempt_no,execution_epoch FROM"
                                + " agent_result_repair WHERE run_id=? ORDER BY execution_epoch"
                                + " DESC,attempt_no DESC LIMIT 2",
                        row.get("run_id"));
        if (!repairs.isEmpty()) {
            var repair = new LinkedHashMap<String, Object>();
            repair.put("attempts", repairs.size());
            repair.put(
                    "status",
                    "STARTED".equals(repairs.getFirst().get("status")) && !"RUNNING".equals(run)
                            ? "UNKNOWN"
                            : repairs.getFirst().get("status"));
            repair.put("mode", repairs.getFirst().get("mode"));
            if (repairs.getFirst().get("error_code") != null)
                repair.put("error_code", repairs.getFirst().get("error_code"));
            result.put("result_repair", repair);
        }
        result.put(
                "context_history_expired",
                row.get("context_history_expired_at") instanceof Number expiredAt
                        && expiredAt.longValue() > 0);
        result.put("created_at", row.get("created_at"));
        result.put("deadline", row.get("deadline"));
        result.put(
                "business_reference",
                access.decode((String) row.get("business_reference_json"), JsonNode.class));
        result.put("result_status", validation);
        result.put(
                "recovery_decisions",
                org.streamagent.infrastructure.persistence.RunRecoveryDecisions.read(
                        db, (String) row.get("run_id"), 8));
        result.put(
                "error",
                state.equals("EXPIRED")
                        ? "TASK_DEADLINE_EXCEEDED"
                        : row.get("error_code") != null
                                ? row.get("error_code")
                                : state.equals("FAILED") ? "EXECUTION_FAILED" : null);
        int protocol = ((Number) row.get("protocol_version")).intValue();
        String path = "/api/v" + protocol + "/tasks/" + taskId;
        result.put(
                "links",
                Map.of(
                        "self",
                        path,
                        "result",
                        path + "/result",
                        "events",
                        path + "/events",
                        "websocket_events",
                        path + "/events/ws"));
        if (protocol == 2) {
            long sequence = ((Number) row.get("event_seq")).longValue();
            result.put("protocol_version", "2");
            result.put("revision", row.get("revision"));
            result.put("event_sequence", Long.toString(sequence));
            result.put("last_event_id", taskId + ":" + sequence);
            result.put(
                    "min_retained_sequence",
                    Long.toString(Math.addExact(((Number) row.get("event_floor")).longValue(), 1)));
            result.put("events_expires_at", row.get("events_expires_at"));
            result.put("task_expires_at", null);
            result.put("idempotency_expires_at", null);
        }
        return result;
    }

    /**
     * Trusted consumer policy, evaluated under the same session transaction; never executes a
     * retry.
     */
    public org.streamagent.domain.execution.RecoveryDecisions.Decision recoveryDecision(
            ApiAccess.Principal caller,
            String taskId,
            boolean policyAllows,
            int attempts,
            int ceiling,
            long retryAt) {
        return recoveryDecision(
                caller,
                taskId,
                policyAllows,
                attempts,
                ceiling,
                retryAt,
                org.streamagent.domain.execution.RecoveryDecisions.Effects.NONE);
    }

    public org.streamagent.domain.execution.RecoveryDecisions.Decision recoveryDecision(
            ApiAccess.Principal caller,
            String taskId,
            boolean policyAllows,
            int attempts,
            int ceiling,
            long retryAt,
            org.streamagent.domain.execution.RecoveryDecisions.Effects providerEffects) {
        var row = owned(caller, taskId);
        String id = (String) row.get("run_id");
        return store.sessionTransaction(
                (String) row.get("session_id"),
                () -> {
                    var run = store.run(id);
                    var current = viewRow(owned(caller, taskId));
                    String code = Objects.toString(current.get("error"), "EXECUTION_FAILED");
                    var failure = org.streamagent.domain.execution.RecoveryDecisions.forCode(code);
                    // Preserve the terminal classification, root type and location recorded by the
                    // worker.
                    for (var prior :
                            org.streamagent.infrastructure.persistence.RunRecoveryDecisions.read(
                                    db, id, 8)) {
                        if (Set.of("TERMINAL", "RESULT_SETTLEMENT").contains(prior.get("stage"))) {
                            failure =
                                    new org.streamagent.domain.execution.RecoveryDecisions.Failure(
                                            (String) prior.get("original_code"),
                                            org.streamagent.domain.execution.RecoveryDecisions
                                                    .Category.valueOf(
                                                    (String) prior.get("category")),
                                            "",
                                            (String) prior.get("cause_class"),
                                            (String) prior.get("code_location"));
                            break;
                        }
                    }
                    var decision =
                            org.streamagent.domain.execution.RecoveryDecisions.successor(
                                    failure,
                                    policyAllows
                                            && Set.of("FAILED", "EXPIRED")
                                                    .contains(current.get("status")),
                                    attempts,
                                    ceiling,
                                    providerEffects
                                                    == org.streamagent.domain.execution
                                                            .RecoveryDecisions.Effects.NONE
                                            ? org.streamagent.infrastructure.persistence
                                                    .RunRecoveryDecisions.effects(db, id)
                                            : providerEffects,
                                    retryAt);
                    org.streamagent.infrastructure.persistence.RunRecoveryDecisions.record(
                            db,
                            run,
                            org.streamagent.domain.execution.RecoveryDecisions.Stage
                                    .BUSINESS_RECOVERY,
                            decision,
                            store.now());
                    return decision;
                });
    }

    public List<Map<String, Object>> recent(String clientId) {
        access.client(clientId);
        return db.query(
                "SELECT t.*,r.status AS run_status,r.updated_at,r.finished_at FROM agent_api_task t"
                        + " JOIN agent_run r ON t.run_id=r.run_id WHERE t.client_id=? ORDER BY"
                        + " t.created_at DESC,t.task_id DESC LIMIT 50",
                (r, n) ->
                        viewRow(
                                new org.springframework.jdbc.core.ColumnMapRowMapper()
                                        .mapRow(r, n)),
                clientId);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry observationMeters;

    public Map<String, Object> clientObservation(
            ApiAccess.Principal caller, String taskId, int protocol, byte[] body) {
        var row = owned(caller, taskId, protocol);
        var receipt = ClientObservations.record(db, observationMeters, taskId, body);
        if (telemetry != null)
            try (var span =
                    telemetry.start(
                            "agent.client.observation",
                            telemetry.loadRun((String) row.get("run_id")))) {
                var values =
                        access.decode(
                                new String(body, java.nio.charset.StandardCharsets.UTF_8),
                                JsonNode.class);
                for (String field :
                        List.of(
                                "basis",
                                "mode",
                                "source",
                                "outcome",
                                "first_content_ms",
                                "terminal_received_ms",
                                "business_commit_ms",
                                "elapsed_ms"))
                    if (!values.path(field).isNull())
                        span.tag("client.reported." + field, values.path(field).asText());
            } catch (RuntimeException ignored) {
            }
        return receipt;
    }

    /** Actual reported usage for this task's run, including all recorded epochs and model calls. */
    public Map<String, Object> taskUsage(ApiAccess.Principal caller, String taskId, int protocol) {
        var row = owned(caller, taskId, protocol);
        var totals =
                db.queryForMap(
                        "SELECT COUNT(*) AS calls,COALESCE(SUM(actual_input_tokens),0) AS"
                            + " input_tokens,COALESCE(SUM(actual_output_tokens),0) AS"
                            + " output_tokens,COALESCE(SUM(CASE WHEN actual_input_tokens IS NULL OR"
                            + " actual_output_tokens IS NULL THEN 1 ELSE 0 END),0) AS"
                            + " missing_usage_calls FROM agent_model_usage WHERE run_id=?",
                        row.get("run_id"));
        long calls = ((Number) totals.get("calls")).longValue(),
                missing = ((Number) totals.get("missing_usage_calls")).longValue();
        long input = ((Number) totals.get("input_tokens")).longValue(),
                output = ((Number) totals.get("output_tokens")).longValue();
        boolean terminal =
                Set.of("COMPLETED", "FAILED", "CANCELLED").contains(row.get("run_status"));
        boolean complete = terminal && missing == 0;
        var result = new LinkedHashMap<String, Object>();
        result.put("task_id", taskId);
        result.put("scope", "task_run");
        result.put("observed_at", store.now());
        result.put("model_calls", calls);
        result.put("missing_usage_calls", missing);
        result.put("complete", complete);
        result.put("known_input_tokens", input);
        result.put("known_output_tokens", output);
        result.put("known_total_tokens", Math.addExact(input, output));
        result.put("input_tokens", complete ? input : null);
        result.put("output_tokens", complete ? output : null);
        result.put("total_tokens", complete ? Math.addExact(input, output) : null);
        result.put(
                "client_observations",
                db.query(
                        "SELECT body_json FROM agent_client_observation WHERE task_id=? ORDER BY"
                                + " observed_at,observation_id",
                        (r, i) -> access.decode(r.getString(1), JsonNode.class),
                        taskId));
        result.put(
                "timing",
                org.streamagent.domain.accounting.TaskTiming.summary(
                        db, (String) row.get("run_id")));
        result.put(
                "cost",
                org.streamagent.domain.accounting.TaskAccounting.summary(
                        db, (String) row.get("run_id"), terminal));
        result.put("billing", false);
        return result;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgetPolicy;

    public Map<String, Object> usage(String clientId) {
        access.client(clientId);
        var tasks =
                db.queryForMap(
                        "SELECT COUNT(*) AS tasks FROM agent_api_task WHERE client_id=?", clientId);
        var tokens =
                db.queryForMap(
                        "SELECT COALESCE(SUM(u.reserved_tokens),0) AS"
                            + " reserved_tokens,COALESCE(SUM(u.actual_input_tokens),0) AS"
                            + " actual_input_tokens,COALESCE(SUM(u.actual_output_tokens),0) AS"
                            + " actual_output_tokens,COALESCE(SUM(CASE WHEN u.actual_input_tokens"
                            + " IS NULL THEN 1 ELSE 0 END),0) AS missing_usage_calls FROM"
                            + " agent_model_usage u JOIN agent_api_task t ON t.run_id=u.run_id"
                            + " WHERE t.client_id=?",
                        clientId);
        return Map.of(
                "period",
                "lifetime",
                "tasks",
                tasks,
                "tokens",
                tokens,
                "billing",
                false,
                "token_budget_mode",
                tokenBudgetPolicy != null && tokenBudgetPolicy.observeOnlyClient(clientId)
                        ? "OBSERVE_ONLY"
                        : "ENFORCED");
    }

    public Map<String, Object> result(ApiAccess.Principal caller, String taskId) {
        return result(caller, taskId, 1);
    }

    public Map<String, Object> result(ApiAccess.Principal caller, String taskId, int protocol) {
        var row = owned(caller, taskId, protocol);
        if ("INVALID".equals(row.get("result_status")))
            throw new ApiProblem(
                    protocol == 1 ? 422 : 409,
                    protocol == 1 ? "RESULT_SCHEMA_INVALID" : "TASK_HAS_NO_RESULT");
        if (!"VALIDATED".equals(row.get("result_status")))
            throw new ApiProblem(
                    409,
                    Set.of("CREATED", "RUNNING").contains(row.get("run_status"))
                            ? "RESULT_NOT_READY"
                            : "TASK_HAS_NO_RESULT");
        var definition =
                access.decode((String) row.get("definition_json"), ApiAccess.Definition.class);
        return Map.of(
                "task_id",
                taskId,
                "validation",
                "VALIDATED",
                "schema_hash",
                definition.schemaHash(),
                "capability_version",
                row.get("capability_version"),
                "data",
                access.decode((String) row.get("result_json"), JsonNode.class));
    }

    private int workProtocol(ApiAccess.Principal caller, String id) {
        var rows =
                db.queryForList(
                        "SELECT protocol_version FROM agent_api_task WHERE task_id=? AND"
                                + " client_id=?",
                        id,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "TASK_NOT_FOUND");
        return ((Number) rows.getFirst().get("protocol_version")).intValue();
    }

    Map<String, Object> viewWorkInput(ApiAccess.Principal caller, String id) {
        return view(caller, id, workProtocol(caller, id));
    }

    void cancelWorkInput(ApiAccess.Principal caller, String id) {
        var row = owned(caller, id, workProtocol(caller, id));
        store.cancelApiTask((String) row.get("session_id"), (String) row.get("run_id"));
    }

    public Map<String, Object> cancel(ApiAccess.Principal caller, String taskId) {
        var row = owned(caller, taskId, 1);
        store.cancelApiTask((String) row.get("session_id"), (String) row.get("run_id"));
        return view(caller, taskId);
    }

    public Map<String, Object> cancel(
            ApiAccess.Principal caller,
            String taskId,
            long expectedRevision,
            String key,
            int protocol) {
        if (protocol != 2) throw new ApiProblem(400, "PROTOCOL_UNSUPPORTED");
        if (expectedRevision < 0 || expectedRevision > 9007199254740991L)
            throw new ApiProblem(400, "INVALID_REQUEST");
        if (key == null || !key.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        var initial = owned(caller, taskId, 2);
        String fingerprint = ApiAccess.hash(Long.toString(expectedRevision)),
                idempotency = ApiAccess.hash(key);
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:cancel");
                    return store.sessionTransaction(
                            (String) initial.get("session_id"),
                            () -> {
                                var row = owned(caller, taskId, 2);
                                var previous =
                                        db.queryForList(
                                                "SELECT request_hash,receipt_json FROM"
                                                        + " agent_api_command WHERE task_id=? AND"
                                                        + " command_kind='cancel' AND"
                                                        + " idempotency_hash=?",
                                                taskId,
                                                idempotency);
                                if (!previous.isEmpty()) {
                                    if (!fingerprint.equals(
                                            previous.getFirst().get("request_hash")))
                                        throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                                    @SuppressWarnings("unchecked")
                                    Map<String, Object> receipt =
                                            access.decode(
                                                    (String)
                                                            previous.getFirst().get("receipt_json"),
                                                    Map.class);
                                    return receipt;
                                }
                                if (((Number) row.get("revision")).longValue() != expectedRevision)
                                    throw new ApiProblem(409, "REVISION_CONFLICT");
                                if (db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_api_command WHERE"
                                                        + " task_id=?",
                                                Integer.class,
                                                taskId)
                                        >= 128) throw new ApiProblem(429, "COMMAND_LIMITED");
                                String session = (String) row.get("session_id"),
                                        run = (String) row.get("run_id");
                                // Database time and the session lock arbitrate expiry, completion
                                // and cancellation.
                                if (!store.expireApiTask(session, run))
                                    store.cancelApiTask(session, run);
                                var current = view(caller, taskId, 2);
                                String command = UUID.randomUUID().toString();
                                var receipt = new LinkedHashMap<String, Object>();
                                receipt.put("command_id", command);
                                receipt.put("accepted_revision", current.get("revision"));
                                receipt.put("task", current);
                                db.update(
                                        "INSERT INTO"
                                            + " agent_api_command(task_id,command_kind,idempotency_hash,request_hash,command_id,receipt_json,created_at)"
                                            + " VALUES(?,'cancel',?,?,?,?,?)",
                                        taskId,
                                        idempotency,
                                        fingerprint,
                                        command,
                                        access.encode(receipt),
                                        store.now());
                                return receipt;
                            });
                });
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.execution.ExecutionCapabilities executionCapabilities;

    /** Disabled or incompatible workers leave new tasks for a compatible worker. */
    public boolean supportsProtocol(int protocol) {
        return protocol == 1 || protocol == 2 && access.agentTasksEnabled();
    }

    public boolean supports(ApiAccess.Definition frozen) {
        return frozen != null
                && supportsProtocol(frozen.protocolVersion())
                && (executionCapabilities == null || executionCapabilities.supports(frozen));
    }

    public boolean executable(String session) {
        var rows =
                db.query(
                        "SELECT protocol_version,definition_json FROM agent_api_task WHERE"
                                + " session_id=?",
                        (r, n) ->
                                Map.entry(
                                        r.getInt(1),
                                        access.decode(r.getString(2), ApiAccess.Definition.class)),
                        session);
        return !rows.isEmpty()
                && supportsProtocol(rows.getFirst().getKey())
                && supports(rows.getFirst().getValue());
    }

    /** Worker maintenance persists expiry; queries never mutate tasks or trigger generation. */
    public void expire() {
        var rows =
                db.queryForList(
                        "SELECT t.session_id,t.run_id FROM agent_api_task t JOIN agent_run r ON"
                                + " t.run_id=r.run_id WHERE t.deadline<=?"
                                + (store.executionFloor() > 0
                                        ? " AND r.created_at>" + store.executionFloor()
                                        : "")
                                + " AND r.status IN"
                                + " ('CREATED','RUNNING') ORDER BY t.deadline,t.task_id LIMIT 32",
                        store.now());
        for (var row : rows)
            store.expireApiTask((String) row.get("session_id"), (String) row.get("run_id"));
    }

    /** Called inside the existing fenced completion transaction, never on a GET. */
    public void complete(DurableStore.Run run, String text) {
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_api_task WHERE run_id=?",
                        String.class,
                        run.id());
        if (rows.isEmpty()) return;
        var definition = access.decode(rows.getFirst(), ApiAccess.Definition.class);
        JsonNode value;
        try {
            value =
                    new BoundedJsonSchema(definition.capability().resultSchema())
                            .parse(text, 65536);
        } catch (IllegalArgumentException invalid) {
            db.update(
                    "UPDATE agent_api_task SET"
                            + " result_status='INVALID',error_code='RESULT_SCHEMA_INVALID' WHERE"
                            + " run_id=?",
                    run.id());
            org.streamagent.infrastructure.persistence.RunRecoveryDecisions.record(
                    db,
                    run,
                    org.streamagent.domain.execution.RecoveryDecisions.Stage.RESULT_SETTLEMENT,
                    org.streamagent.domain.execution.RecoveryDecisions.terminal(
                            org.streamagent.domain.execution.RecoveryDecisions.classify(
                                    new ApiProblem(422, "RESULT_SCHEMA_INVALID")),
                            org.streamagent.infrastructure.persistence.RunRecoveryDecisions.effects(
                                    db, run.id())),
                    store.now());
            return;
        }
        db.update(
                "UPDATE agent_api_task SET result_status='VALIDATED',result_json=?,error_code=NULL"
                        + " WHERE run_id=?",
                canonical(value).toString(),
                run.id());
    }
}
