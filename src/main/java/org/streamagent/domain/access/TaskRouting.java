package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.routing.RuleRouter;
import org.streamagent.domain.routing.RuleRouter.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Versioned, application-scoped routing and atomic, durable dispatch into the existing executor.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
public class TaskRouting {
    public enum Mode {
        ACTIVE,
        SHADOW,
        DISABLED
    }

    public record Binding(long revision, String policyId, String policyVersion, Mode mode) {
        public Binding {
            if (revision < 0 || revision >= 9007199254740991L || mode == null)
                throw new ApiProblem(400, "INVALID_ROUTE_BINDING");
            if (policyId == null
                    || !policyId.matches("[A-Za-z0-9_.-]{1,64}")
                    || policyVersion == null
                    || !policyVersion.matches("[A-Za-z0-9_.-]{1,32}"))
                throw new ApiProblem(400, "INVALID_ROUTE_BINDING");
        }
    }

    public record Request(
            String text,
            String taskType,
            String channel,
            Target target,
            JsonNode input,
            JsonNode businessReference,
            String delegationId,
            List<ContextResources.Ref> contextRefs) {
        public Request {
            if (text == null) text = "";
            if (text.length() > 4000
                    || taskType != null && !taskType.matches("[A-Za-z0-9_.-]{1,64}")
                    || channel != null && !channel.matches("[A-Za-z][A-Za-z0-9_-]{0,31}"))
                throw new ApiProblem(400, "INVALID_ROUTE_REQUEST");
            // Text-only callers use the standard text leaf shape; other fields are never invented.
            if (input == null)
                input =
                        com.fasterxml.jackson.databind.node.JsonNodeFactory.instance
                                .objectNode()
                                .put("text", text);
            // Reuse the exact execution input, references and delegation validation contract.
            var validated =
                    new ExecutionTasks.Request(
                            target == null ? "validation" : target.id(),
                            target == null ? "1" : target.version(),
                            input,
                            businessReference,
                            null,
                            delegationId,
                            contextRefs);
            input = validated.input();
            businessReference = validated.businessReference();
            contextRefs = validated.contextRefs();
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

    public record Publication(Policy policy, String hash, boolean enabled, long createdAt) {}

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.observability.TaskTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private io.micrometer.core.instrument.MeterRegistry meters;

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ExecutionDefinitions definitions;
    private final ExecutionTasks tasks;
    private final TenantGovernance governance;
    private final AdminAudit audit;
    private final ObjectMapper json;
    private final ObjectMapper strict;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ApplicationDelegations delegations;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.routing.max-decisions-per-client:100000}")
    private int maxDecisions = 100000;

    @jakarta.annotation.PostConstruct
    void validateLimits() {
        if (maxDecisions < 1 || maxDecisions > 1000000)
            throw new IllegalArgumentException("invalid routing storage limit");
    }

    @org.springframework.beans.factory.annotation.Value("${agent.api.multi-agent-enabled:false}")
    private boolean multiAgentEnabled;

    public TaskRouting(
            JdbcTemplate db,
            ApiAccess access,
            ExecutionDefinitions definitions,
            ExecutionTasks tasks,
            TenantGovernance governance,
            AdminAudit audit,
            ObjectMapper json) {
        this.db = db;
        this.access = access;
        this.definitions = definitions;
        this.tasks = tasks;
        this.governance = governance;
        this.audit = audit;
        this.json = json;
        strict =
                json.copy()
                        .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                        .enable(
                                DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                                DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                                DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                        .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    }

    public Policy policyRequest(JsonNode body) {
        if (body == null
                || !body.isObject()
                || body.toString().getBytes(StandardCharsets.UTF_8).length > 65536)
            throw new ApiProblem(400, "INVALID_ROUTE_POLICY");
        try {
            return strict.treeToValue(body, Policy.class);
        } catch (Exception invalid) {
            throw new ApiProblem(400, "INVALID_ROUTE_POLICY");
        }
    }

    public Request request(JsonNode body) {
        fields(
                body,
                "text",
                "task_type",
                "channel",
                "target",
                "input",
                "business_reference",
                "delegation_id",
                "context_refs");
        Target target = null;
        if (body.has("target")) {
            fields(body.get("target"), "id", "version");
            target =
                    new Target(
                            text(body.get("target"), "id", true),
                            text(body.get("target"), "version", true));
        }
        return new Request(
                text(body, "text", false),
                text(body, "task_type", false),
                text(body, "channel", false),
                target,
                body.get("input"),
                body.get("business_reference"),
                text(body, "delegation_id", false),
                ContextResources.parseRefs(body));
    }

    private static void fields(JsonNode body, String... names) {
        if (body == null || !body.isObject()) throw new ApiProblem(400, "INVALID_ROUTE_REQUEST");
        var allowed = Set.of(names);
        body.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!allowed.contains(name)) throw new ApiProblem(400, "UNKNOWN_FIELD");
                        });
    }

    private static String text(JsonNode body, String field, boolean required) {
        var value = body.get(field);
        if (value == null && !required) return null;
        if (value == null || !value.isTextual()) throw new ApiProblem(400, "INVALID_ROUTE_REQUEST");
        return value.textValue();
    }

    private JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = json.createObjectNode();
            var keys = new TreeSet<String>();
            value.fieldNames().forEachRemaining(keys::add);
            for (String key : keys) sorted.set(key, canonical(value.get(key)));
            return sorted;
        }
        if (value.isArray()) {
            var result = json.createArrayNode();
            value.forEach(child -> result.add(canonical(child)));
            return result;
        }
        return value;
    }

    private String hash(Object value) {
        return ApiAccess.hash(canonical(json.valueToTree(value)).toString());
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (Exception invalid) {
            throw new IllegalStateException("invalid persisted routing data", invalid);
        }
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new IllegalArgumentException("invalid routing value", invalid);
        }
    }

    private Publication publication(String client, String id, String version) {
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_route_policy WHERE client_id=? AND policy_id=? AND"
                                + " policy_version=?",
                        client,
                        id,
                        version);
        if (rows.isEmpty()) throw new ApiProblem(404, "ROUTE_POLICY_NOT_FOUND");
        var row = rows.getFirst();
        return new Publication(
                decode((String) row.get("policy_json"), Policy.class),
                (String) row.get("policy_hash"),
                Boolean.TRUE.equals(row.get("enabled"))
                        || row.get("enabled") instanceof Number n && n.intValue() != 0,
                ((Number) row.get("created_at")).longValue());
    }

    public Publication publish(String clientId, Policy policy, String actor) {
        Objects.requireNonNull(policy);
        String client = access.client(clientId).id();
        if (encode(policy).getBytes(StandardCharsets.UTF_8).length > 65536)
            throw new ApiProblem(413, "ROUTE_POLICY_TOO_LARGE");
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    var app = access.lockedClient(client);
                    String hash = hash(policy);
                    var previous =
                            db.queryForList(
                                    "SELECT policy_hash FROM agent_route_policy WHERE client_id=?"
                                            + " AND policy_id=? AND policy_version=?",
                                    client,
                                    policy.id(),
                                    policy.version());
                    if (!previous.isEmpty()) {
                        if (!hash.equals(previous.getFirst().get("policy_hash")))
                            throw new ApiProblem(409, "ROUTE_POLICY_VERSION_CONFLICT");
                        return publication(client, policy.id(), policy.version());
                    }
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_route_policy WHERE client_id=?",
                                    Integer.class,
                                    client)
                            >= 256) throw new ApiProblem(409, "ROUTE_POLICY_LIMIT");
                    for (var target : policy.targets())
                        definitions.requireAuthorized(app, target.id(), target.version());
                    long now = DatabaseClock.now(db);
                    db.update(
                            "INSERT INTO"
                                + " agent_route_policy(client_id,policy_id,policy_version,policy_hash,policy_json,created_at)"
                                + " VALUES(?,?,?,?,?,?)",
                            client,
                            policy.id(),
                            policy.version(),
                            hash,
                            encode(policy),
                            now);
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "route_policy_published",
                            Map.of(
                                    "client_id",
                                    client,
                                    "policy_id",
                                    policy.id(),
                                    "policy_version",
                                    policy.version(),
                                    "policy_hash",
                                    hash));
                    return new Publication(policy, hash, true, now);
                });
    }

    public Publication viewPolicy(String client, String id, String version) {
        return publication(access.client(client).id(), id, version);
    }

    public Map<String, Object> policies(String clientId) {
        String client = access.client(clientId).id();
        return Map.of(
                "items",
                db.query(
                        "SELECT policy_id,policy_version,policy_hash,enabled,created_at FROM"
                                + " agent_route_policy WHERE client_id=? ORDER BY"
                                + " policy_id,policy_version",
                        (r, n) ->
                                Map.<String, Object>of(
                                        "policy_id",
                                        r.getString("policy_id"),
                                        "policy_version",
                                        r.getString("policy_version"),
                                        "policy_hash",
                                        r.getString("policy_hash"),
                                        "enabled",
                                        r.getBoolean("enabled"),
                                        "created_at",
                                        r.getLong("created_at")),
                        client));
    }

    public Publication enable(
            String clientId, String id, String version, boolean enabled, String actor) {
        String client = access.client(clientId).id();
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    var app = access.lockedClient(client);
                    var published = publication(client, id, version);
                    if (enabled)
                        for (var target : published.policy().targets())
                            definitions.requireAuthorized(app, target.id(), target.version());
                    db.update(
                            "UPDATE agent_route_policy SET enabled=? WHERE client_id=? AND"
                                    + " policy_id=? AND policy_version=?",
                            enabled,
                            client,
                            id,
                            version);
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "route_policy_state_changed",
                            Map.of(
                                    "client_id",
                                    client,
                                    "policy_id",
                                    id,
                                    "policy_version",
                                    version,
                                    "enabled",
                                    enabled));
                    return publication(client, id, version);
                });
    }

    public Binding binding(String clientId) {
        String client = access.client(clientId).id();
        var rows = db.queryForList("SELECT * FROM agent_route_binding WHERE client_id=?", client);
        if (rows.isEmpty()) throw new ApiProblem(404, "ROUTE_BINDING_NOT_FOUND");
        var row = rows.getFirst();
        return new Binding(
                ((Number) row.get("revision")).longValue(),
                (String) row.get("policy_id"),
                (String) row.get("policy_version"),
                Mode.valueOf((String) row.get("mode")));
    }

    public Binding bind(String clientId, Binding requested, String actor) {
        String client = access.client(clientId).id();
        return governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    var app = access.lockedClient(client);
                    var rows =
                            db.queryForList(
                                    "SELECT revision FROM agent_route_binding WHERE client_id=? FOR"
                                            + " UPDATE",
                                    client);
                    long revision =
                            rows.isEmpty()
                                    ? 0
                                    : ((Number) rows.getFirst().get("revision")).longValue();
                    if (revision != requested.revision())
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    var published =
                            publication(client, requested.policyId(), requested.policyVersion());
                    if (requested.mode() != Mode.DISABLED) {
                        if (!published.enabled())
                            throw new ApiProblem(409, "ROUTE_POLICY_DISABLED");
                        for (var target : published.policy().targets())
                            definitions.requireAuthorized(app, target.id(), target.version());
                    }
                    long now = DatabaseClock.now(db);
                    var next =
                            new Binding(
                                    revision + 1,
                                    requested.policyId(),
                                    requested.policyVersion(),
                                    requested.mode());
                    if (rows.isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_route_binding(client_id,revision,policy_id,policy_version,mode,updated_at)"
                                    + " VALUES(?,?,?,?,?,?)",
                                client,
                                next.revision(),
                                next.policyId(),
                                next.policyVersion(),
                                next.mode().name(),
                                now);
                    else
                        db.update(
                                "UPDATE agent_route_binding SET"
                                    + " revision=?,policy_id=?,policy_version=?,mode=?,updated_at=?"
                                    + " WHERE client_id=?",
                                next.revision(),
                                next.policyId(),
                                next.policyVersion(),
                                next.mode().name(),
                                now,
                                client);
                    db.update(
                            "INSERT INTO"
                                + " agent_route_binding_history(client_id,revision,policy_id,policy_version,mode,created_at)"
                                + " VALUES(?,?,?,?,?,?)",
                            client,
                            next.revision(),
                            next.policyId(),
                            next.policyVersion(),
                            next.mode().name(),
                            now);
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "route_binding_saved",
                            Map.of(
                                    "client_id",
                                    client,
                                    "revision",
                                    next.revision(),
                                    "policy_id",
                                    next.policyId(),
                                    "policy_version",
                                    next.policyVersion(),
                                    "mode",
                                    next.mode().name()));
                    return next;
                });
    }

    public List<Map<String, Object>> bindingHistory(String clientId) {
        return db.query(
                "SELECT revision,policy_id,policy_version,mode,created_at FROM"
                    + " agent_route_binding_history WHERE client_id=? ORDER BY revision DESC LIMIT"
                    + " 100",
                (r, n) ->
                        Map.<String, Object>of(
                                "revision",
                                r.getLong("revision"),
                                "policy_id",
                                r.getString("policy_id"),
                                "policy_version",
                                r.getString("policy_version"),
                                "mode",
                                r.getString("mode"),
                                "created_at",
                                r.getLong("created_at")),
                access.client(clientId).id());
    }

    private ObjectNode envelope(Request request) {
        var node = json.createObjectNode();
        node.put("text", request.text());
        if (request.taskType() != null) node.put("task_type", request.taskType());
        if (request.channel() != null) node.put("channel", request.channel());
        node.set("input", request.input());
        return node;
    }

    private Map<Target, ExecutionDefinitions.Definition> candidates(
            ApiAccess.Principal caller,
            ApiAccess.Client client,
            Set<Target> targets,
            Request request) {
        if (request.delegationId() != null) {
            if (delegations == null) throw new ApiProblem(503, "DELEGATIONS_UNAVAILABLE");
            delegations.requireScope(caller, request.delegationId());
        }
        var result = new HashMap<Target, ExecutionDefinitions.Definition>();
        for (var target : targets)
            try {
                var definition =
                        definitions.requireAuthorized(client, target.id(), target.version());
                definitions.requireRetrieval(caller, definition);
                if (request.delegationId() != null)
                    delegations.requireActive(
                            client.id(),
                            request.delegationId(),
                            target.id(),
                            target.version(),
                            "tasks:create");
                if (definition.publication().mode() == ExecutionDefinitions.Mode.MULTI_AGENT
                        && !multiAgentEnabled) continue;
                result.put(target, definition);
            } catch (ApiProblem failure) {
                if (!Set.of(403, 404, 409, 422).contains(failure.status)) throw failure;
            }
        return result;
    }

    private Decision validate(
            Decision decision,
            Map<Target, ExecutionDefinitions.Definition> candidates,
            Request request) {
        if (decision.outcome() != Outcome.SELECTED) return decision;
        var schema = candidates.get(decision.target()).publication().inputSchema();
        try {
            new BoundedJsonSchema(schema).parse(request.input().toString(), 16000);
            return decision;
        } catch (IllegalArgumentException invalid) {
            var missing = new ArrayList<String>();
            for (JsonNode required : schema.path("required"))
                if (!request.input().has(required.asText())) missing.add(required.asText());
            return decision.needsInput(missing);
        }
    }

    private record Evaluation(
            Binding binding, Publication publication, Decision decision, Decision proposal) {}

    private Evaluation evaluate(
            ApiAccess.Principal caller, ApiAccess.Client client, Request request) {
        var binding = binding(client.id());
        if (binding.mode() == Mode.DISABLED) throw new ApiProblem(409, "ROUTING_DISABLED");
        var published = publication(client.id(), binding.policyId(), binding.policyVersion());
        if (!published.enabled()) throw new ApiProblem(409, "ROUTE_POLICY_DISABLED");
        var envelope = envelope(request);
        boolean explicitOnly = binding.mode() == Mode.ACTIVE && request.target() != null;
        var relevant =
                new HashSet<Target>(
                        explicitOnly
                                ? Set.of(request.target())
                                : RuleRouter.candidateTargets(published.policy(), envelope));
        if (request.target() != null) relevant.add(request.target());
        var permitted = candidates(caller, client, relevant, request);
        var chosen =
                binding.mode() == Mode.SHADOW && request.target() == null
                        ? new Decision(
                                Outcome.SHADOW_ONLY,
                                Source.NONE,
                                null,
                                List.of(),
                                "SHADOW_REQUIRES_EXPLICIT_TARGET",
                                List.of("target"))
                        : validate(
                                RuleRouter.decide(
                                        published.policy(),
                                        envelope,
                                        request.target(),
                                        permitted.keySet()),
                                permitted,
                                request);
        var proposal =
                explicitOnly
                        ? chosen
                        : validate(
                                RuleRouter.decide(
                                        published.policy(), envelope, null, permitted.keySet()),
                                permitted,
                                request);
        return new Evaluation(binding, published, chosen, proposal);
    }

    public Map<String, Object> previewAdmin(String client, String keyId, Request request) {
        return preview(access.authenticateAdminTrial(client, keyId, "tasks:create"), request);
    }

    public Map<String, Object> preview(ApiAccess.Principal caller, Request request) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:create");
                    var client = access.lockedClient(caller.clientId());
                    return evaluationView(evaluate(caller, client, request));
                });
    }

    private Map<String, Object> evaluationView(Evaluation result) {
        return Map.of(
                "binding_revision",
                result.binding().revision(),
                "mode",
                result.binding().mode().name(),
                "policy_id",
                result.publication().policy().id(),
                "policy_version",
                result.publication().policy().version(),
                "policy_hash",
                result.publication().hash(),
                "decision",
                result.decision(),
                "proposal",
                result.proposal());
    }

    public Map<String, Object> dispatch(
            ApiAccess.Principal caller, String key, Request request, String parent) {
        long started = System.nanoTime();
        String outcome = "ERROR", source = "NONE";
        org.streamagent.infrastructure.observability.TaskTelemetry.Observation observation = null;
        try {
            if (telemetry != null)
                try {
                    observation =
                            telemetry.start(
                                    "agent.routing",
                                    org.streamagent.infrastructure.observability.TaskTelemetry
                                            .emptyLink(parent),
                                    Map.of("routing.engine", "RULES"));
                } catch (RuntimeException ignored) {
                }
            var result =
                    dispatchInternal(
                            caller,
                            key,
                            request,
                            observation == null ? parent : observation.parent());
            @SuppressWarnings("unchecked")
            var decision = (Map<String, Object>) result.get("decision");
            outcome = (String) decision.get("outcome");
            source = (String) decision.get("source");
            if (observation != null)
                try {
                    observation.tag("routing.decision_id", (String) result.get("id"));
                    observation.tag("routing.policy_id", (String) result.get("policy_id"));
                    observation.tag(
                            "routing.policy_version", (String) result.get("policy_version"));
                    observation.tag("routing.outcome", outcome);
                    observation.tag("routing.source", source);
                    observation.tag("routing.rule_ids", decision.get("ruleIds").toString());
                    if (result.get("task_id") instanceof String task)
                        observation.tag("workflow.id", task);
                } catch (RuntimeException ignored) {
                }
            return result;
        } catch (RuntimeException | Error failure) {
            if (observation != null)
                try {
                    observation.error(failure);
                } catch (RuntimeException ignored) {
                }
            throw failure;
        } finally {
            if (observation != null)
                try {
                    observation.close();
                } catch (RuntimeException ignored) {
                }
            if (meters != null)
                try {
                    meters.timer("agent.routing.duration", "outcome", outcome, "source", source)
                            .record(
                                    System.nanoTime() - started,
                                    java.util.concurrent.TimeUnit.NANOSECONDS);
                } catch (RuntimeException ignored) {
                }
        }
    }

    private Map<String, Object> dispatchInternal(
            ApiAccess.Principal caller, String key, Request request, String parent) {
        if (key == null || !key.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:create");
                    var client = access.lockedClient(caller.clientId());
                    String scoped = ApiAccess.hash(access.scopeKey(caller, "routing.scope")),
                            idem =
                                    ApiAccess.hash(
                                            access.scopeKey(caller, "routing.dispatch\n" + key)),
                            fingerprint = hash(request);
                    var previous =
                            db.queryForList(
                                    "SELECT decision_id,request_hash FROM agent_route_decision"
                                            + " WHERE client_id=? AND idempotency_hash=?",
                                    client.id(),
                                    idem);
                    if (!previous.isEmpty()) {
                        if (!fingerprint.equals(previous.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return viewLocked(
                                caller, (String) previous.getFirst().get("decision_id"), scoped);
                    }
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_route_decision WHERE client_id=?",
                                    Integer.class,
                                    client.id())
                            >= maxDecisions) throw new ApiProblem(429, "ROUTE_STORAGE_LIMITED");
                    long started = System.nanoTime();
                    var result = evaluate(caller, client, request);
                    String id = UUID.randomUUID().toString();
                    String taskId = null;
                    if (result.decision().outcome() == Outcome.SELECTED) {
                        var target = result.decision().target();
                        var execution =
                                tasks.submitRouted(
                                        caller,
                                        id,
                                        new ExecutionTasks.Request(
                                                target.id(),
                                                target.version(),
                                                request.input(),
                                                request.businessReference(),
                                                null,
                                                request.delegationId(),
                                                request.contextRefs()),
                                        parent);
                        taskId = (String) execution.get("id");
                    }
                    var record = evaluationView(result);
                    long now = DatabaseClock.now(db),
                            duration = Math.max(0, (System.nanoTime() - started) / 1000000);
                    db.update(
                            "INSERT INTO"
                                + " agent_route_decision(decision_id,client_id,scope_hash,idempotency_hash,request_hash,policy_id,policy_version,policy_hash,binding_revision,decision_json,task_id,business_tenant,business_subject,duration_ms,created_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            id,
                            client.id(),
                            scoped,
                            idem,
                            fingerprint,
                            result.publication().policy().id(),
                            result.publication().policy().version(),
                            result.publication().hash(),
                            result.binding().revision(),
                            encode(record),
                            taskId,
                            caller.businessTenant(),
                            caller.businessSubject(),
                            duration,
                            now);
                    return viewLocked(caller, id, scoped);
                });
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "tasks:read");
                    access.lockedClient(caller.clientId());
                    return viewLocked(
                            caller, id, ApiAccess.hash(access.scopeKey(caller, "routing.scope")));
                });
    }

    private Map<String, Object> viewLocked(ApiAccess.Principal caller, String id, String scope) {
        var rows =
                db.queryForList(
                        "SELECT decision_json,task_id,duration_ms,created_at FROM"
                                + " agent_route_decision WHERE decision_id=? AND client_id=? AND"
                                + " scope_hash=?",
                        id,
                        caller.clientId(),
                        scope);
        if (rows.isEmpty()) throw new ApiProblem(404, "ROUTE_DECISION_NOT_FOUND");
        var row = rows.getFirst();
        @SuppressWarnings("unchecked")
        var result =
                new LinkedHashMap<String, Object>(
                        decode((String) row.get("decision_json"), Map.class));
        result.put("id", id);
        result.put("duration_ms", row.get("duration_ms"));
        result.put("created_at", row.get("created_at"));
        if (row.get("task_id") instanceof String task) {
            result.put("task_id", task);
            result.put(
                    "links",
                    Map.of(
                            "task",
                            "/api/v3/tasks/" + task,
                            "events",
                            "/api/v3/tasks/" + task + "/events",
                            "result",
                            "/api/v3/tasks/" + task + "/result"));
        }
        return result;
    }
}
