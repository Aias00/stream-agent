package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.observability.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * One public invocation contract; execution strategy and authority come only from a published
 * version.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
public class ExecutionTasks {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgetPolicy;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    public record Request(
            String capabilityId,
            String capabilityVersion,
            JsonNode input,
            JsonNode businessReference,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    String capabilityBinding,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    String delegationId,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_EMPTY)
                    List<ContextResources.Ref> contextRefs) {
        public Request(
                String capabilityId,
                String capabilityVersion,
                JsonNode input,
                JsonNode businessReference) {
            this(capabilityId, capabilityVersion, input, businessReference, null, null);
        }

        public Request(
                String capabilityId,
                String capabilityVersion,
                JsonNode input,
                JsonNode businessReference,
                String capabilityBinding) {
            this(
                    capabilityId,
                    capabilityVersion,
                    input,
                    businessReference,
                    capabilityBinding,
                    null);
        }

        public Request(
                String capabilityId,
                String capabilityVersion,
                JsonNode input,
                JsonNode businessReference,
                String capabilityBinding,
                String delegationId) {
            this(
                    capabilityId,
                    capabilityVersion,
                    input,
                    businessReference,
                    capabilityBinding,
                    delegationId,
                    List.of());
        }

        public Request {
            if (delegationId != null
                    && !delegationId.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
                throw new ApiProblem(400, "INVALID_DELEGATION_ID");
            if (capabilityBinding == null) {
                try {
                    new ExecutionDefinitions.CapabilityRef(capabilityId, capabilityVersion);
                } catch (ApiProblem invalid) {
                    throw new ApiProblem(400, "INVALID_REQUEST");
                }
            } else {
                if (capabilityId != null || capabilityVersion != null)
                    throw new ApiProblem(400, "INVALID_REQUEST");
                ExecutionBindings.requireName(capabilityBinding);
            }
            input = boundedInput(input);
            businessReference = reference(businessReference);
            contextRefs = ContextResources.refs(contextRefs);
        }

        @Override
        public JsonNode input() {
            return input.deepCopy();
        }

        @Override
        public JsonNode businessReference() {
            return businessReference.deepCopy();
        }
    }

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ExecutionDefinitions definitions;
    private final ApiWorkflows workflows;
    private final DynamicWorkflowEngine dynamic;
    private final DurableStore store;
    private final TenantGovernance governance;
    private final ObjectMapper json;
    private final ExecutionBindings bindings;

    @org.springframework.beans.factory.annotation.Value("${agent.api.multi-agent-enabled:false}")
    private boolean multiAgentEnabled;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private TaskTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ApplicationDelegations delegations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ContextResources contextResources;

    private ContextResources resources() {
        if (contextResources == null) throw new ApiProblem(503, "CONTEXT_RESOURCES_UNAVAILABLE");
        return contextResources;
    }

    public ExecutionTasks(
            JdbcTemplate db,
            ApiAccess access,
            ExecutionDefinitions definitions,
            ApiWorkflows workflows,
            DynamicWorkflowEngine dynamic,
            DurableStore store,
            TenantGovernance governance,
            ObjectMapper json) {
        this(db, access, definitions, workflows, dynamic, store, governance, json, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public ExecutionTasks(
            JdbcTemplate db,
            ApiAccess access,
            ExecutionDefinitions definitions,
            ApiWorkflows workflows,
            DynamicWorkflowEngine dynamic,
            DurableStore store,
            TenantGovernance governance,
            ObjectMapper json,
            ExecutionBindings bindings) {
        this.db = db;
        this.access = access;
        this.definitions = definitions;
        this.workflows = workflows;
        this.dynamic = dynamic;
        this.store = store;
        this.governance = governance;
        this.json = json;
        this.bindings = bindings;
    }

    public Request request(JsonNode body) {
        if (body == null || !body.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
        body.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!Set.of(
                                            "capability_id",
                                            "capability_version",
                                            "capability_binding",
                                            "input",
                                            "business_reference",
                                            "delegation_id",
                                            "context_refs")
                                    .contains(name)) throw new ApiProblem(400, "UNKNOWN_FIELD");
                        });
        if (body.has("delegation_id") && !body.get("delegation_id").isTextual())
            throw new ApiProblem(400, "INVALID_DELEGATION_ID");
        String delegation =
                body.has("delegation_id") ? body.get("delegation_id").textValue() : null;
        if (body.has("capability_binding")) {
            if (!body.path("capability_binding").isTextual()
                    || body.has("capability_id")
                    || body.has("capability_version")) throw new ApiProblem(400, "INVALID_REQUEST");
            return new Request(
                    null,
                    null,
                    body.get("input"),
                    body.get("business_reference"),
                    body.get("capability_binding").textValue(),
                    delegation,
                    ContextResources.parseRefs(body));
        }
        if (!body.path("capability_id").isTextual() || !body.path("capability_version").isTextual())
            throw new ApiProblem(400, "INVALID_REQUEST");
        return new Request(
                body.get("capability_id").textValue(),
                body.get("capability_version").textValue(),
                body.get("input"),
                body.get("business_reference"),
                null,
                delegation,
                ContextResources.parseRefs(body));
    }

    private static JsonNode boundedInput(JsonNode input) {
        if (input == null || !input.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
        String text = input.toString();
        if (text.length() > 4000 || text.getBytes(StandardCharsets.UTF_8).length > 16000)
            throw new ApiProblem(413, "INPUT_TOO_LARGE");
        try {
            return BoundedJsonSchema.parseObject(text, 16000);
        } catch (IllegalArgumentException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    private static JsonNode reference(JsonNode value) {
        if (value == null)
            return com.fasterxml.jackson.databind.node.JsonNodeFactory.instance.objectNode();
        if (!value.isObject()
                || value.size() > 8
                || value.toString().getBytes(StandardCharsets.UTF_8).length > 1024)
            throw new ApiProblem(400, "INVALID_BUSINESS_REFERENCE");
        value.fields()
                .forEachRemaining(
                        entry -> {
                            if (!entry.getKey().matches("[a-zA-Z0-9_.-]{1,64}")
                                    || !entry.getValue().isTextual()
                                    || entry.getValue().textValue().length() > 256)
                                throw new ApiProblem(400, "INVALID_BUSINESS_REFERENCE");
                        });
        return value.deepCopy();
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var result = json.createObjectNode();
            var fields = new TreeSet<String>();
            value.fieldNames().forEachRemaining(fields::add);
            for (String field : fields) result.set(field, canonical(value.get(field)));
            return result;
        }
        if (value.isArray()) {
            var result = json.createArrayNode();
            value.forEach(child -> result.add(canonical(child)));
            return result;
        }
        return value;
    }

    public Map<String, Object> submit(
            ApiAccess.Principal caller, String key, Request request, String parent) {
        return submit(caller, key, request, parent, false);
    }

    /**
     * Trusted administrator entry; its command namespace cannot collide with public v3 requests.
     */
    Map<String, Object> submitTrial(
            ApiAccess.Principal caller, String key, Request request, String parent) {
        return submit(caller, key, request, parent, true);
    }

    /** Router command IDs use a separate namespace from direct application submissions. */
    public Map<String, Object> submitRouted(
            ApiAccess.Principal caller, String decisionId, Request request, String parent) {
        return submit(caller, decisionId, request, parent, false, "router.create\n");
    }

    private Map<String, Object> submit(
            ApiAccess.Principal caller, String key, Request request, String parent, boolean trial) {
        return submit(
                caller,
                key,
                request,
                parent,
                trial,
                trial ? "admin-trial.create\n" : "v3.create\n");
    }

    private Map<String, Object> submit(
            ApiAccess.Principal caller,
            String key,
            Request request,
            String parent,
            boolean trial,
            String namespace) {
        if (key == null || !key.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        Objects.requireNonNull(request);
        String fingerprint = ApiAccess.hash(canonical(json.valueToTree(request)).toString()),
                idempotency = ApiAccess.hash(access.scopeKey(caller, namespace + key));
        var observation =
                telemetry == null
                        ? null
                        : telemetry.start(
                                "agent.execution.submit",
                                TaskTelemetry.emptyLink(parent),
                                Map.of(
                                        "api.client_id",
                                        caller.clientId(),
                                        "api.protocol_version",
                                        "3",
                                        "execution.source",
                                        trial
                                                ? "ADMIN_TRIAL"
                                                : namespace.startsWith("router.")
                                                        ? "ROUTER"
                                                        : "APPLICATION"));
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
                            return workflows.executionView(
                                    caller, (String) previous.getFirst().get("workflow_id"));
                        }
                        if (!trial) access.admitBusinessWorkflow(caller);
                        // Replay precedes resolution: version changes and revocation must not
                        // change the result of an already accepted idempotent command.
                        var definition =
                                request.capabilityBinding() == null
                                        ? definitions.requireAuthorized(
                                                client,
                                                request.capabilityId(),
                                                request.capabilityVersion())
                                        : Objects.requireNonNull(
                                                        bindings, "execution bindings unavailable")
                                                .resolve(client, request.capabilityBinding());
                        definitions.requireRetrieval(caller, definition);
                        var published = definition.publication();
                        var limits = published.limits();
                        // The backend attests its user only within administrator-approved app
                        // authority.
                        // This envelope never replaces the service identity or enters model
                        // context.
                        ApplicationDelegations.Snapshot delegation = null;
                        if (request.delegationId() != null) {
                            if (trial) throw new ApiProblem(400, "TRIAL_DELEGATION_UNSUPPORTED");
                            if (delegations == null) throw new ApiProblem(403, "DELEGATION_DENIED");
                            delegations.requireScope(caller, request.delegationId());
                            delegation =
                                    delegations.requireActive(
                                            client.id(),
                                            request.delegationId(),
                                            published.id(),
                                            published.version(),
                                            "tasks:create");
                        }
                        if (published.mode() == ExecutionDefinitions.Mode.MULTI_AGENT
                                && !multiAgentEnabled)
                            throw new ApiProblem(409, "MULTI_AGENT_DISABLED");
                        try {
                            new BoundedJsonSchema(published.inputSchema())
                                    .parse(request.input().toString(), 16000);
                        } catch (IllegalArgumentException invalid) {
                            throw new ApiProblem(422, "INPUT_SCHEMA_INVALID");
                        }
                        if (limits.deadlineSeconds() > client.maxTaskSeconds())
                            throw new ApiProblem(422, "EXECUTION_DEADLINE_TOO_LARGE");
                        new ExecutionAdmission(db)
                                .requireExecutions(client, "EXECUTION_QUEUE_LIMITED");
                        WorkflowPlan plan =
                                published.mode() == ExecutionDefinitions.Mode.MULTI_AGENT
                                        ? null
                                        : definitions.resolve(
                                                definition,
                                                request.input(),
                                                request.businessReference());
                        long tokens =
                                plan == null
                                        ? definition
                                                .leaf(published.multiAgent().planner())
                                                .agent()
                                                .maxRunTokens()
                                        : 0;
                        if (plan != null)
                            for (var node : plan.nodes())
                                if (node.humanInput() == null)
                                    tokens =
                                            Math.addExact(
                                                    tokens,
                                                    definition
                                                            .leaf(
                                                                    new ExecutionDefinitions
                                                                            .CapabilityRef(
                                                                            node.capabilityId(),
                                                                            node
                                                                                    .capabilityVersion()))
                                                            .agent()
                                                            .maxRunTokens());
                        if ((tokenBudgetPolicy == null
                                        || !tokenBudgetPolicy.observeOnlyClient(client.id()))
                                && tokens > limits.maxTokens())
                            throw new ApiProblem(422, "EXECUTION_TOKEN_BUDGET_TOO_SMALL");
                        var contextRefs =
                                request.contextRefs().isEmpty()
                                        ? List.<ContextResources.Ref>of()
                                        : resources().freeze(caller, request.contextRefs());
                        String id = UUID.randomUUID().toString();
                        long now = store.now();
                        long executionDeadline = now + 1000L * limits.deadlineSeconds();
                        long deadline =
                                executionDeadline
                                        + 1000L
                                                * (limits.maxWaitSeconds() == null
                                                        ? 0
                                                        : limits.maxWaitSeconds());
                        String trace = observation == null ? parent : observation.parent();
                        if (!ExecutionTelemetry.validParent(trace)) trace = "";
                        db.update(
                                "INSERT INTO"
                                    + " agent_api_workflow(workflow_id,client_id,key_id,idempotency_hash,request_hash,plan_json,business_reference_json,status,result_node,max_parallel,max_tokens,allocated_tokens,deadline,trace_parent,created_at,updated_at,execution_mode,execution_definition_json,execution_input_json,execution_deadline,waiting_since,business_tenant,business_subject)"
                                    + " VALUES(?,?,?,?,?,?,?,'QUEUED',?,?,?,?,?,?,?,?,?,?,?,?,0,?,?)",
                                id,
                                client.id(),
                                caller.keyId(),
                                idempotency,
                                fingerprint,
                                plan == null ? "{}" : access.encode(plan),
                                access.encode(request.businessReference()),
                                plan == null ? "p1" : plan.resultNode(),
                                limits.maxParallel(),
                                tokenBudgetPolicy == null
                                                || !tokenBudgetPolicy.observeOnlyClient(client.id())
                                        ? limits.maxTokens()
                                        : Math.max(limits.maxTokens(), tokens),
                                tokens,
                                deadline,
                                trace,
                                now,
                                now,
                                published.mode().name(),
                                access.encode(definition),
                                access.encode(request.input()),
                                limits.maxWaitSeconds() == null ? 0 : executionDeadline,
                                caller.businessTenant(),
                                caller.businessSubject());
                        if (delegation != null)
                            db.update(
                                    "UPDATE agent_api_workflow SET"
                                        + " delegation_id=?,delegation_json=? WHERE workflow_id=?",
                                    delegation.id(),
                                    access.encode(delegation),
                                    id);
                        if (!contextRefs.isEmpty())
                            resources().bindWorkflow(caller, id, contextRefs);
                        if (plan == null) dynamic.initializeLocked(id, definition, request.input());
                        else {
                            int ordinal = 0;
                            for (var node : plan.nodes()) {
                                var leaf =
                                        node.humanInput() == null
                                                ? definition.leaf(
                                                        new ExecutionDefinitions.CapabilityRef(
                                                                node.capabilityId(),
                                                                node.capabilityVersion()))
                                                : null;
                                db.update(
                                        "INSERT INTO"
                                            + " agent_api_workflow_node(workflow_id,node_id,ordinal,plan_json,definition_json,max_tokens,source_path,node_kind)"
                                            + " VALUES(?,?,?,?,?,?,?,?)",
                                        id,
                                        node.id(),
                                        ordinal++,
                                        access.encode(node),
                                        leaf == null ? "{}" : access.encode(leaf),
                                        leaf == null ? 0 : leaf.agent().maxRunTokens(),
                                        definition.compiled() == null
                                                ? null
                                                : definition.compiled().sourcePath(node.id()),
                                        leaf == null ? "HUMAN_INPUT" : "TASK");
                            }
                        }
                        if (observation != null) {
                            observation.tag("workflow.id", id);
                            observation.tag("execution.mode", published.mode().name());
                            observation.tag("api.capability_id", published.id());
                            observation.tag("api.capability_version", published.version());
                            observation.tag("langfuse.trace.metadata.workflow_id", id);
                            observation.tag("langfuse.observation.metadata.workflow_id", id);
                        }
                        if (agentAcl != null)
                            agentAcl.freezeWorkflow(
                                    id,
                                    caller.clientId(),
                                    caller.businessTenant(),
                                    aclMembers(definition));
                        workflows.createdEventsLocked(id);
                        workflows.wakeAfterCommit();
                        return workflows.executionView(caller, id);
                    });
        } catch (RuntimeException | Error failure) {
            if (observation != null) observation.error(failure);
            throw failure;
        } finally {
            workflows.finishAfterTransaction(observation);
        }
    }

    private static Set<String> aclMembers(ExecutionDefinitions.Definition definition) {
        var members = new TreeSet<String>();
        collectAclMembers(definition, members, new HashSet<>());
        return members;
    }

    private static void collectAclMembers(
            ExecutionDefinitions.Definition definition, Set<String> members, Set<String> visited) {
        if (!visited.add(definition.publication().id() + "@" + definition.publication().version()))
            return;
        definition.leaves().forEach(leaf -> members.add(leaf.definition().agent().id()));
        if (definition.compiled() != null)
            definition
                    .compiled()
                    .frozenSubflows()
                    .forEach(child -> collectAclMembers(child.definition(), members, visited));
    }

    private void requireOwned(ApiAccess.Principal caller, String id) {
        if (id == null || !id.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "TASK_NOT_FOUND");
        var rows =
                db.queryForList(
                        "SELECT client_id,business_tenant,business_subject FROM agent_api_workflow"
                            + " WHERE workflow_id=? AND client_id=? AND execution_definition_json"
                            + " IS NOT NULL",
                        id,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "TASK_NOT_FOUND");
        access.requireWorkflowScope(caller, rows.getFirst(), "TASK_NOT_FOUND");
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:read");
                    requireOwned(caller, id);
                    return workflows.executionView(caller, id);
                });
    }

    public Map<String, Object> result(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:read");
                    requireOwned(caller, id);
                    var view = workflows.executionView(caller, id);
                    if (!"COMPLETED".equals(view.get("status")))
                        throw new ApiProblem(
                                409,
                                Set.of("QUEUED", "RUNNING").contains(view.get("status"))
                                        ? "RESULT_NOT_READY"
                                        : "TASK_HAS_NO_RESULT");
                    String result =
                            db.queryForObject(
                                    "SELECT result_json FROM agent_api_workflow WHERE workflow_id=?"
                                            + " FOR UPDATE",
                                    String.class,
                                    id);
                    return Map.of(
                            "task_id",
                            id,
                            "mode",
                            view.get("mode"),
                            "capability_id",
                            view.get("capability_id"),
                            "capability_version",
                            view.get("capability_version"),
                            "data",
                            access.decode(result, JsonNode.class));
                });
    }

    public Map<String, Object> cancel(
            ApiAccess.Principal caller, String id, long revision, String key) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:cancel");
                    requireOwned(caller, id);
                    var original = workflows.executionCancel(caller, id, revision, key);
                    return Map.of(
                            "command_id",
                            original.get("command_id"),
                            "accepted_revision",
                            original.get("accepted_revision"),
                            "task",
                            original.get("workflow"));
                });
    }
}
