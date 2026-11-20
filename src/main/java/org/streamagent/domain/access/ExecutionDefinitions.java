package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * Immutable, explicitly granted execution publications. Existing v1/v2 capabilities remain leaves.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ExecutionDefinitions {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgetPolicy;

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final ObjectMapper STRICT =
            JSON.copy()
                    .disable(MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .enable(
                            DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                            DeserializationFeature.FAIL_ON_NULL_FOR_PRIMITIVES,
                            DeserializationFeature.FAIL_ON_NUMBERS_FOR_ENUMS)
                    .disable(DeserializationFeature.ACCEPT_FLOAT_AS_INT);
    private static final int MAX_PUBLICATION_BYTES = 131072;

    public enum Mode {
        SINGLE_AGENT,
        WORKFLOW,
        MULTI_AGENT
    }

    public record CapabilityRef(String id, String version) {
        public CapabilityRef {
            identity(id, version);
        }

        public String key() {
            return id + "@" + version;
        }
    }

    public record Limits(
            long maxTokens,
            int deadlineSeconds,
            int maxParallel,
            int maxSteps,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    Integer maxWaitSeconds) {
        public Limits(long maxTokens, int deadlineSeconds, int maxParallel, int maxSteps) {
            this(maxTokens, deadlineSeconds, maxParallel, maxSteps, null);
        }

        public Limits {
            if (maxTokens < 1
                    || maxTokens > 10000000
                    || deadlineSeconds < 1
                    || deadlineSeconds > 300
                    || maxParallel < 1
                    || maxParallel > 4
                    || maxSteps < 1
                    || maxSteps > 32
                    || maxWaitSeconds != null && (maxWaitSeconds < 1 || maxWaitSeconds > 604800))
                throw invalid();
        }
    }

    public record Single(CapabilityRef capability) {
        public Single {
            if (capability == null) throw invalid();
        }
    }

    public record InputBinding(String nodeId, String inputKey, String inputPointer) {
        public InputBinding {
            ExecutionDefinitions.nodeId(nodeId);
            ExecutionDefinitions.inputKey(inputKey);
            inputPointer = pointer(inputPointer);
        }
    }

    public record Workflow(WorkflowPlan template, List<InputBinding> inputBindings) {
        public Workflow {
            if (template == null || !template.businessReference().isEmpty()) throw invalid();
            inputBindings = inputBindings == null ? List.of() : List.copyOf(inputBindings);
            if (inputBindings.size() > 128) throw invalid();
            var targets = new HashSet<String>();
            var counts = new HashMap<String, Integer>();
            var nodes = new HashMap<String, WorkflowPlan.Node>();
            for (var node : template.nodes()) nodes.put(node.id(), node);
            for (var binding : inputBindings) {
                if (binding == null) throw invalid();
                var node = nodes.get(binding.nodeId());
                if (node == null
                        || node.input().has(binding.inputKey())
                        || node.bindings().stream()
                                .anyMatch(b -> b.inputKey().equals(binding.inputKey()))
                        || !targets.add(binding.nodeId() + "/" + binding.inputKey())
                        || counts.merge(binding.nodeId(), 1, Integer::sum) + node.bindings().size()
                                > 16) throw invalid();
            }
        }
    }

    public record Member(
            String name, String description, CapabilityRef capability, String resultPointer) {
        public Member {
            nodeId(name);
            if (description == null || description.length() > 256 || capability == null)
                throw invalid();
            resultPointer = pointer(resultPointer);
        }
    }

    public record MultiAgent(CapabilityRef planner, List<Member> members, int maxRounds) {
        public MultiAgent {
            if (planner == null
                    || members == null
                    || members.isEmpty()
                    || members.size() > 8
                    || maxRounds < 1
                    || maxRounds > 8) throw invalid();
            members = List.copyOf(members);
            var names = new HashSet<String>();
            for (var member : members)
                if (member == null || !names.add(member.name())) throw invalid();
        }
    }

    public record Publication(
            String id,
            String version,
            Mode mode,
            JsonNode inputSchema,
            JsonNode resultSchema,
            Limits limits,
            Single single,
            Workflow workflow,
            MultiAgent multiAgent) {
        public Publication {
            identity(id, version);
            if (mode == null || limits == null) throw invalid();
            if (limits.maxWaitSeconds() != null && mode != Mode.WORKFLOW) throw invalid();
            if ((single == null ? 0 : 1) + (workflow == null ? 0 : 1) + (multiAgent == null ? 0 : 1)
                            != 1
                    || (mode == Mode.SINGLE_AGENT) != (single != null)
                    || (mode == Mode.WORKFLOW) != (workflow != null)
                    || (mode == Mode.MULTI_AGENT) != (multiAgent != null)) throw invalid();
            schema(inputSchema);
            schema(resultSchema);
            inputSchema = inputSchema.deepCopy();
            resultSchema = resultSchema.deepCopy();
            if (workflow != null) {
                var plan = workflow.template();
                if (plan.maxTokens() != limits.maxTokens()
                        || plan.deadlineSeconds() != limits.deadlineSeconds()
                        || plan.maxParallel() != limits.maxParallel()
                        || plan.nodes().size() > limits.maxSteps()) throw invalid();
            }
        }

        @Override
        public JsonNode inputSchema() {
            return inputSchema.deepCopy();
        }

        @Override
        public JsonNode resultSchema() {
            return resultSchema.deepCopy();
        }
    }

    public record FrozenLeaf(CapabilityRef ref, ApiAccess.Definition definition) {
        public FrozenLeaf {
            if (ref == null
                    || definition == null
                    || !ref.id().equals(definition.capability().id())
                    || !ref.version().equals(definition.capability().version())) throw invalid();
            definition = copy(definition);
        }

        @Override
        public ApiAccess.Definition definition() {
            return copy(definition);
        }
    }

    public record Definition(
            Publication publication,
            List<FrozenLeaf> leaves,
            String definitionHash,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    CompiledWorkflow compiled) {
        public Definition(Publication publication, List<FrozenLeaf> leaves, String definitionHash) {
            this(publication, leaves, definitionHash, null);
        }

        public Definition {
            if (publication == null || leaves == null || leaves.isEmpty() || leaves.size() > 9)
                throw invalid();
            if (leaves.stream().anyMatch(Objects::isNull)) throw invalid();
            leaves = leaves.stream().sorted(Comparator.comparing(l -> l.ref().key())).toList();
            var refs = new HashSet<CapabilityRef>();
            for (var leaf : leaves) if (leaf == null || !refs.add(leaf.ref())) throw invalid();
            boolean extended =
                    publication.workflow() != null && publication.workflow().template().extended();
            if (extended != (compiled != null)
                    || !refs.equals(references(publication, compiled))
                    || definitionHash == null
                    || !definitionHash.equals(hash(publication, leaves, compiled))) throw invalid();
        }

        public ApiAccess.Definition leaf(CapabilityRef ref) {
            return leaves.stream()
                    .filter(leaf -> leaf.ref().equals(ref))
                    .findFirst()
                    .orElseThrow(ExecutionDefinitions::invalid)
                    .definition();
        }
    }

    public record Grants(String clientId, long revision, Set<String> grants) {
        public Grants {
            grants = Set.copyOf(grants);
        }
    }

    @org.springframework.beans.factory.annotation.Value("${agent.api.multi-agent-enabled:false}")
    private boolean multiAgentEnabled;

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final TenantGovernance governance;
    private final ObjectMapper json;
    private final AdminAudit audit;

    public ExecutionDefinitions(
            JdbcTemplate db,
            ApiAccess access,
            TenantGovernance governance,
            ObjectMapper json,
            AdminAudit audit) {
        this.db = db;
        this.access = access;
        this.governance = governance;
        this.json = json;
        this.audit = audit;
    }

    public Publication request(JsonNode body) {
        bounded(body, MAX_PUBLICATION_BYTES, 24);
        if (!body.isObject()) throw invalid();
        // Drafts preserve arbitrary decimal values. Re-enter the wire decoder before freezing so
        // JsonNode numeric types/formatting match legacy publications and their stored hash on
        // reload.
        try {
            return STRICT.readValue(body.toString(), Publication.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException
                | IllegalArgumentException failure) {
            throw invalid();
        }
    }

    public Definition register(Publication value) {
        return register(value, "system");
    }

    public Definition register(Publication value, String actor) {
        return registerPrepared(prepare(value), actor);
    }

    /**
     * Resolve immutable leaves and validate the complete publication without storing or auditing
     * it.
     */
    public Definition prepare(Publication value) {
        if (value == null) throw invalid();
        bounded(JSON.valueToTree(value), MAX_PUBLICATION_BYTES, 24);
        var compiled =
                value.workflow() != null && value.workflow().template().extended()
                        ? CompiledWorkflow.compile(
                                value, ref -> definition(ref.id(), ref.version(), true))
                        : null;
        var refs = references(value, compiled);
        if (value.mode() == Mode.WORKFLOW && refs.isEmpty())
            throw new ApiProblem(422, "WORKFLOW_TASK_REQUIRED");
        var leaves = new ArrayList<FrozenLeaf>();
        for (var ref : refs) {
            var leaf = access.definition(ref.id(), ref.version(), true);
            access.requireProtocol(leaf, leaf.protocolVersion());
            leaves.add(new FrozenLeaf(ref, leaf));
        }
        var definition = new Definition(value, leaves, hash(value, leaves, compiled), compiled);
        validateContract(definition);
        // Frozen prompts/tool contracts also count toward a separate bounded storage envelope.
        bounded(JSON.valueToTree(definition), 1048576, compiled == null ? 32 : 64);
        return definition;
    }

    /** Trusted governance caller has just prepared this exact immutable snapshot. */
    Definition registerPrepared(Definition definition, String actor) {
        var value = definition.publication();
        return governance.tenant(
                "api-control:executions",
                () -> {
                    try {
                        db.update(
                                "INSERT INTO"
                                    + " agent_execution_definition(definition_id,version,mode,definition_json,definition_hash,enabled,created_at)"
                                    + " VALUES(?,?,?,?,?,TRUE,?)",
                                value.id(),
                                value.version(),
                                value.mode().name(),
                                access.encode(definition),
                                definition.definitionHash(),
                                DatabaseClock.now(db));
                    } catch (org.springframework.dao.DuplicateKeyException conflict) {
                        throw new ApiProblem(409, "EXECUTION_VERSION_EXISTS");
                    }
                    audit.record(
                            actor,
                            "",
                            "",
                            "execution_definition_created",
                            Map.of(
                                    "id",
                                    value.id(),
                                    "version",
                                    value.version(),
                                    "mode",
                                    value.mode().name(),
                                    "definition_hash",
                                    definition.definitionHash()));
                    return definition;
                });
    }

    public Definition definition(String id, String version, boolean enabled) {
        identity(id, version);
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_execution_definition WHERE"
                                + " definition_id=? AND version=?"
                                + (enabled ? " AND enabled=TRUE" : ""),
                        String.class,
                        id,
                        version);
        if (rows.isEmpty()) throw new ApiProblem(404, "EXECUTION_DEFINITION_NOT_FOUND");
        var value = access.decode(rows.getFirst(), Definition.class);
        if (!value.publication().id().equals(id) || !value.publication().version().equals(version))
            throw new ApiProblem(404, "EXECUTION_DEFINITION_NOT_FOUND");
        return value;
    }

    public void enable(String id, String version, boolean enabled) {
        enable(id, version, enabled, "system");
    }

    public void enable(String id, String version, boolean enabled, String actor) {
        governance.tenant(
                "api-control:executions",
                () -> {
                    definition(id, version, false);
                    db.update(
                            "UPDATE agent_execution_definition SET enabled=? WHERE definition_id=?"
                                    + " AND version=?",
                            enabled,
                            id,
                            version);
                    audit.record(
                            actor,
                            "",
                            "",
                            "execution_definition_state",
                            Map.of("id", id, "version", version, "enabled", enabled));
                    return null;
                });
    }

    public CatalogPage<Map<String, Object>> adminPage(int limit, String cursor) {
        CatalogPage.requireLimit(limit);
        var position = CatalogPage.position(cursor, "execution-definitions", 2);
        var args = new ArrayList<Object>();
        if (position != null) {
            args.add(position[0]);
            args.add(position[0]);
            args.add(position[1]);
        }
        args.add(limit + 1);
        var rows =
                db.query(
                        "SELECT definition_json,enabled FROM agent_execution_definition"
                                + (position == null
                                        ? ""
                                        : " WHERE (definition_id>? OR (definition_id=? AND"
                                                + " version>?))")
                                + " ORDER BY definition_id,version LIMIT ?",
                        (r, n) ->
                                Map.<String, Object>of(
                                        "definition",
                                        access.decode(r.getString(1), Definition.class),
                                        "enabled",
                                        r.getBoolean(2)),
                        args.toArray());
        return CatalogPage.of(
                rows,
                limit,
                row -> {
                    var p = ((Definition) row.get("definition")).publication();
                    return CatalogPage.cursor("execution-definitions", p.id(), p.version());
                });
    }

    public CatalogPage<Map<String, Object>> publicPage(
            ApiAccess.Client client, int limit, String cursor) {
        CatalogPage.requireLimit(limit);
        var current = access.client(client.id());
        if (!current.enabled()) throw new ApiProblem(403, "EXECUTION_DENIED");
        String scope = "execution-public:" + current.id();
        var position = CatalogPage.position(cursor, scope, 2);
        var args = new ArrayList<Object>();
        args.add(current.id());
        if (position != null) {
            args.add(position[0]);
            args.add(position[0]);
            args.add(position[1]);
        }
        // The grant collection is capped at 64; filter leaf authorization before pagination.
        var rows =
                db.queryForList(
                        "SELECT d.definition_json FROM agent_execution_definition d JOIN"
                                + " agent_execution_grant g ON g.definition_id=d.definition_id AND"
                                + " g.definition_version=d.version WHERE g.client_id=? AND"
                                + " d.enabled=TRUE"
                                + (position == null
                                        ? ""
                                        : " AND (d.definition_id>? OR (d.definition_id=? AND"
                                                + " d.version>?))")
                                + " ORDER BY d.definition_id,d.version",
                        String.class,
                        args.toArray());
        var visible = new ArrayList<Map<String, Object>>();
        for (String body : rows) {
            var definition = access.decode(body, Definition.class);
            if (definition.publication().mode() == Mode.MULTI_AGENT && !multiAgentEnabled) continue;
            try {
                requireActive(current, definition);
                visible.add(describe(definition));
            } catch (ApiProblem denied) {
                /* unavailable publications are not advertised */
            }
        }
        return CatalogPage.of(
                visible,
                limit,
                row ->
                        CatalogPage.cursor(
                                scope, (String) row.get("id"), (String) row.get("version")));
    }

    public Map<String, Object> describe(Definition definition) {
        var value = definition.publication();
        return Map.of(
                "id",
                value.id(),
                "version",
                value.version(),
                "mode",
                value.mode().name(),
                "inputSchema",
                value.inputSchema(),
                "resultSchema",
                value.resultSchema(),
                "limits",
                value.limits(),
                "definitionHash",
                definition.definitionHash());
    }

    public Grants grants(String clientId) {
        String id = access.client(clientId).id();
        var revision =
                db.queryForList(
                        "SELECT revision FROM agent_execution_grant_revision WHERE client_id=?",
                        Long.class,
                        id);
        var values =
                db.query(
                        "SELECT definition_id,definition_version FROM agent_execution_grant WHERE"
                                + " client_id=? ORDER BY definition_id,definition_version",
                        (r, n) -> r.getString(1) + "@" + r.getString(2),
                        id);
        return new Grants(
                id, revision.isEmpty() ? 0 : revision.getFirst(), new LinkedHashSet<>(values));
    }

    public Grants saveGrants(String clientId, long expectedRevision, Set<String> grants) {
        return saveGrants(clientId, expectedRevision, grants, "system");
    }

    public Grants saveGrants(
            String clientId, long expectedRevision, Set<String> values, String actor) {
        if (expectedRevision < 0
                || expectedRevision > 9007199254740991L
                || values == null
                || values.size() > 64) throw new ApiProblem(400, "INVALID_EXECUTION_GRANTS");
        var refs = new TreeMap<String, CapabilityRef>();
        for (String value : values) {
            if (value == null || !value.matches("[A-Za-z0-9_.-]{1,100}@[A-Za-z0-9_.-]{1,32}"))
                throw new ApiProblem(400, "INVALID_EXECUTION_GRANTS");
            var parts = value.split("@", 2);
            refs.put(value, new CapabilityRef(parts[0], parts[1]));
        }
        String id = access.client(clientId).id();
        return governance.tenant(
                ApiAccess.tenant(id),
                () -> {
                    access.lockedClient(id);
                    var rows =
                            db.queryForList(
                                    "SELECT revision FROM agent_execution_grant_revision WHERE"
                                            + " client_id=? FOR UPDATE",
                                    Long.class,
                                    id);
                    long revision = rows.isEmpty() ? 0 : rows.getFirst();
                    if (revision != expectedRevision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    for (var ref : refs.values()) definition(ref.id(), ref.version(), false);
                    db.update("DELETE FROM agent_execution_grant WHERE client_id=?", id);
                    for (var ref : refs.values())
                        db.update(
                                "INSERT INTO"
                                    + " agent_execution_grant(client_id,definition_id,definition_version)"
                                    + " VALUES(?,?,?)",
                                id,
                                ref.id(),
                                ref.version());
                    long now = DatabaseClock.now(db);
                    if (rows.isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_execution_grant_revision(client_id,revision,updated_at)"
                                    + " VALUES(?,?,?)",
                                id,
                                revision + 1,
                                now);
                    else
                        db.update(
                                "UPDATE agent_execution_grant_revision SET revision=?,updated_at=?"
                                        + " WHERE client_id=?",
                                revision + 1,
                                now,
                                id);
                    audit.record(
                            actor,
                            ApiAccess.tenant(id),
                            "",
                            "execution_grants_saved",
                            Map.of(
                                    "client_id",
                                    id,
                                    "revision",
                                    revision + 1,
                                    "grants",
                                    refs.keySet()));
                    return new Grants(id, revision + 1, refs.keySet());
                });
    }

    public Definition requireAuthorized(ApiAccess.Client client, String id, String version) {
        var value = definition(id, version, true);
        requireActive(client, value);
        return value;
    }

    /**
     * All possible leaves are authorized for the accepted business identity before creating a
     * parent.
     */
    public void requireRetrieval(ApiAccess.Principal caller, Definition frozen) {
        requireRetrieval(caller, frozen, new HashSet<>());
    }

    private void requireRetrieval(
            ApiAccess.Principal caller, Definition frozen, Set<String> checked) {
        var publication = frozen.publication();
        if (!checked.add(publication.id() + "@" + publication.version())) return;
        for (var leaf : frozen.leaves()) access.requireRetrieval(caller, leaf.definition());
        if (frozen.compiled() != null)
            for (var child : frozen.compiled().frozenSubflows())
                requireRetrieval(caller, child.definition(), checked);
    }

    /**
     * Durable authority only: no local dispatch switches, parent/session locks, or original-Key
     * dependency.
     */
    public void requireActive(ApiAccess.Client client, Definition frozen) {
        requireActive(client, frozen, new HashSet<>());
    }

    private void requireActive(ApiAccess.Client client, Definition frozen, Set<String> checked) {
        if (client == null || frozen == null) throw new ApiProblem(403, "EXECUTION_DENIED");
        var current = access.client(client.id());
        if (!current.enabled() || !current.scopes().contains("tasks:create"))
            throw new ApiProblem(403, "EXECUTION_DENIED");
        var p = frozen.publication();
        var grants =
                db.queryForList(
                        "SELECT definition_id,definition_version FROM agent_execution_grant WHERE"
                                + " client_id=? AND definition_id=? AND definition_version=?",
                        current.id(),
                        p.id(),
                        p.version());
        if (grants.isEmpty()
                || !p.id().equals(grants.getFirst().get("definition_id"))
                || !p.version().equals(grants.getFirst().get("definition_version")))
            throw new ApiProblem(403, "EXECUTION_DENIED");
        var published = definition(p.id(), p.version(), true);
        if (!published.definitionHash().equals(frozen.definitionHash()))
            throw new ApiProblem(409, "EXECUTION_SNAPSHOT_MISMATCH");
        if (!checked.add(p.id() + "@" + p.version())) return;
        if (frozen.compiled() != null)
            for (var child : frozen.compiled().frozenSubflows())
                requireActive(current, child.definition(), checked);
        for (var leaf : frozen.leaves()) {
            access.requireGrant(current, leaf.ref().id(), leaf.ref().version());
            var active = access.definition(leaf.ref().id(), leaf.ref().version(), true);
            if (!canonical(JSON.valueToTree(active))
                    .equals(canonical(JSON.valueToTree(leaf.definition()))))
                throw new ApiProblem(409, "EXECUTION_SNAPSHOT_MISMATCH");
        }
    }

    public WorkflowPlan resolve(Definition definition, JsonNode input, JsonNode businessReference) {
        if (definition == null) throw invalid();
        validateInput(definition.publication().inputSchema(), input);
        var p = definition.publication();
        var limits = p.limits();
        if (definition.compiled() != null) {
            var flat = definition.compiled().flatPlan();
            return new WorkflowPlan(
                    flat.nodes(),
                    flat.resultNode(),
                    flat.maxParallel(),
                    flat.maxTokens(),
                    flat.deadlineSeconds(),
                    businessReference);
        }
        if (p.mode() == Mode.SINGLE_AGENT) {
            var ref = p.single().capability();
            return new WorkflowPlan(
                    List.of(
                            new WorkflowPlan.Node(
                                    "result",
                                    ref.id(),
                                    ref.version(),
                                    input,
                                    List.of(),
                                    List.of())),
                    "result",
                    limits.maxParallel(),
                    limits.maxTokens(),
                    limits.deadlineSeconds(),
                    businessReference);
        }
        if (p.mode() != Mode.WORKFLOW) throw new ApiProblem(409, "EXECUTION_MODE_MISMATCH");
        var inputs = new HashMap<String, JsonNode>();
        for (var node : p.workflow().template().nodes()) inputs.put(node.id(), node.input());
        for (var binding : p.workflow().inputBindings()) {
            var value = input.at(binding.inputPointer());
            if (value.isMissingNode()) throw new ApiProblem(422, "EXECUTION_BINDING_NOT_FOUND");
            ((com.fasterxml.jackson.databind.node.ObjectNode) inputs.get(binding.nodeId()))
                    .set(binding.inputKey(), value.deepCopy());
            inputSize(inputs.get(binding.nodeId()));
        }
        var nodes = new ArrayList<WorkflowPlan.Node>();
        for (var node : p.workflow().template().nodes()) {
            var resolved = inputs.get(node.id());
            if (node.bindings().isEmpty())
                validateInput(
                        definition
                                .leaf(
                                        new CapabilityRef(
                                                node.capabilityId(), node.capabilityVersion()))
                                .capability()
                                .inputSchema(),
                        resolved);
            nodes.add(
                    new WorkflowPlan.Node(
                            node.id(),
                            node.capabilityId(),
                            node.capabilityVersion(),
                            resolved,
                            node.dependsOn(),
                            node.bindings()));
        }
        return new WorkflowPlan(
                nodes,
                p.workflow().template().resultNode(),
                limits.maxParallel(),
                limits.maxTokens(),
                limits.deadlineSeconds(),
                businessReference);
    }

    private void validateContract(Definition value) {
        var p = value.publication();
        long required;
        if (p.mode() == Mode.SINGLE_AGENT) {
            var leaf = value.leaf(p.single().capability());
            if (!canonical(p.inputSchema()).equals(canonical(leaf.capability().inputSchema()))
                    || !canonical(p.resultSchema())
                            .equals(canonical(leaf.capability().resultSchema())))
                throw new ApiProblem(422, "EXECUTION_SCHEMA_MISMATCH");
            required = leaf.agent().maxRunTokens();
        } else if (p.mode() == Mode.WORKFLOW) {
            var plan =
                    value.compiled() == null
                            ? p.workflow().template()
                            : value.compiled().flatPlan();
            var result =
                    plan.nodes().stream()
                            .filter(n -> n.id().equals(plan.resultNode()))
                            .findFirst()
                            .orElseThrow();
            var resultSchema =
                    result.humanInput() == null
                            ? value.leaf(
                                            new CapabilityRef(
                                                    result.capabilityId(),
                                                    result.capabilityVersion()))
                                    .capability()
                                    .resultSchema()
                            : result.humanInput().responseSchema();
            if (!canonical(p.resultSchema()).equals(canonical(resultSchema)))
                throw new ApiProblem(422, "EXECUTION_SCHEMA_MISMATCH");
            required = 0;
            var bound = new HashSet<String>();
            p.workflow().inputBindings().forEach(b -> bound.add(b.nodeId()));
            long waiting = 0;
            for (var node : plan.nodes()) {
                if (node.humanInput() != null) {
                    waiting = Math.addExact(waiting, node.humanInput().timeoutSeconds());
                    continue;
                }
                var leaf =
                        value.leaf(
                                new CapabilityRef(node.capabilityId(), node.capabilityVersion()));
                required = Math.addExact(required, leaf.agent().maxRunTokens());
                if (value.compiled() == null
                        && !bound.contains(node.id())
                        && node.bindings().isEmpty())
                    validateInput(leaf.capability().inputSchema(), node.input());
                if (node.when() != null)
                    try {
                        new BoundedJsonSchema(leaf.capability().resultSchema())
                                .parse(node.skippedResult().toString(), 65536);
                    } catch (IllegalArgumentException invalid) {
                        throw new ApiProblem(422, "WORKFLOW_SKIPPED_RESULT_INVALID");
                    }
            }
            if (waiting > 0
                    && (p.limits().maxWaitSeconds() == null
                            || waiting > p.limits().maxWaitSeconds()))
                throw new ApiProblem(422, "WORKFLOW_WAIT_BUDGET_TOO_SMALL");
            if (value.compiled() != null) {
                var schemas = new HashMap<String, JsonNode>();
                for (var node : plan.nodes())
                    if (node.humanInput() == null)
                        schemas.put(
                                node.id(),
                                value.leaf(
                                                new CapabilityRef(
                                                        node.capabilityId(),
                                                        node.capabilityVersion()))
                                        .capability()
                                        .inputSchema());
                value.compiled().validateStaticInputs(schemas);
            }
        } else {
            var planner = value.leaf(p.multiAgent().planner());
            if (planner.protocolVersion() != 1
                    || !planner.agent().allowedTools().isEmpty()
                    || !canonical(planner.capability().inputSchema())
                            .equals(canonical(DynamicProtocol.inputSchema()))
                    || !canonical(planner.capability().resultSchema())
                            .equals(canonical(DynamicProtocol.decisionSchema())))
                throw new ApiProblem(422, "EXECUTION_PLANNER_INVALID");
            var context = JSON.createObjectNode();
            context.set("input", JSON.createObjectNode());
            context.set("result_schema", p.resultSchema());
            context.putArray("observations");
            context.put("round", 1)
                    .put("max_rounds", p.multiAgent().maxRounds())
                    .put("remaining_steps", p.limits().maxSteps())
                    .put("remaining_tokens", p.limits().maxTokens())
                    .put("max_parallel", p.limits().maxParallel());
            var members = context.putArray("members");
            for (var member : p.multiAgent().members()) {
                var leaf = value.leaf(member.capability());
                var item =
                        members.addObject()
                                .put("name", member.name())
                                .put("description", member.description());
                item.set("input_schema", leaf.capability().inputSchema());
                item.put("max_tokens", leaf.agent().maxRunTokens());
            }
            DynamicProtocol.requireContextBudget(context);
            // Dynamic dispatch reserves each child before creation. At least the first planning
            // step must fit.
            required = planner.agent().maxRunTokens();
        }
        if ((tokenBudgetPolicy == null || !tokenBudgetPolicy.observeAll())
                && required > p.limits().maxTokens())
            throw new ApiProblem(422, "EXECUTION_TOKEN_BUDGET_TOO_SMALL");
    }

    private static Set<CapabilityRef> references(Publication p, CompiledWorkflow compiled) {
        var refs = new TreeSet<CapabilityRef>(Comparator.comparing(CapabilityRef::key));
        switch (p.mode()) {
            case SINGLE_AGENT -> refs.add(p.single().capability());
            case WORKFLOW ->
                    (compiled == null ? p.workflow().template() : compiled.flatPlan())
                            .nodes().stream()
                                    .filter(n -> n.humanInput() == null)
                                    .forEach(
                                            n ->
                                                    refs.add(
                                                            new CapabilityRef(
                                                                    n.capabilityId(),
                                                                    n.capabilityVersion())));
            case MULTI_AGENT -> {
                refs.add(p.multiAgent().planner());
                p.multiAgent().members().forEach(m -> refs.add(m.capability()));
            }
        }
        return Collections.unmodifiableSet(refs);
    }

    private static String hash(
            Publication publication, List<FrozenLeaf> leaves, CompiledWorkflow compiled) {
        var body = JSON.createObjectNode();
        body.set("publication", JSON.valueToTree(publication));
        body.set(
                "leaves",
                JSON.valueToTree(
                        leaves.stream().sorted(Comparator.comparing(l -> l.ref().key())).toList()));
        if (compiled != null) body.set("compiled", JSON.valueToTree(compiled));
        return ApiAccess.hash(canonical(body).toString());
    }

    private static ApiAccess.Definition copy(ApiAccess.Definition definition) {
        var c = definition.capability();
        return new ApiAccess.Definition(
                new ApiAccess.Capability(
                        c.id(),
                        c.version(),
                        c.agentId(),
                        c.inputSchema().deepCopy(),
                        c.resultSchema().deepCopy(),
                        c.deadlineSeconds(),
                        c.modelBindingId(),
                        c.executionProfileId(),
                        c.retrievalProfile(),
                        c.engine()),
                definition.agent(),
                definition.schemaHash(),
                definition.modelBinding(),
                definition.executionProfile(),
                definition.agentTaskPolicy(),
                definition.protocolInstructions(),
                definition.retrievalProfile(),
                definition.engine());
    }

    private static JsonNode canonical(JsonNode node) {
        if (node.isObject()) {
            var copy = JSON.createObjectNode();
            var names = new TreeSet<String>();
            node.fieldNames().forEachRemaining(names::add);
            for (String name : names) copy.set(name, canonical(node.get(name)));
            return copy;
        }
        if (node.isArray()) {
            var copy = JSON.createArrayNode();
            node.forEach(value -> copy.add(canonical(value)));
            return copy;
        }
        return node.deepCopy();
    }

    private static void identity(String id, String version) {
        if (id == null
                || !id.matches("[A-Za-z0-9_.-]{1,100}")
                || version == null
                || !version.matches("[A-Za-z0-9_.-]{1,32}")) throw invalid();
    }

    private static void nodeId(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_-]{0,31}")) throw invalid();
    }

    private static void inputKey(String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.-]{1,64}")) throw invalid();
    }

    private static String pointer(String value) {
        if (value == null) value = "";
        if (value.length() > 256 || !value.isEmpty() && !value.startsWith("/")) throw invalid();
        for (int i = 0; i < value.length(); i++)
            if (value.charAt(i) == '~'
                    && (++i >= value.length() || value.charAt(i) != '0' && value.charAt(i) != '1'))
                throw invalid();
        return value;
    }

    private static void schema(JsonNode value) {
        try {
            new BoundedJsonSchema(value);
        } catch (IllegalArgumentException failure) {
            throw invalid();
        }
    }

    private static void bounded(JsonNode value, int maximumBytes, int depth) {
        if (value == null) throw invalid();
        depth(value, 0, depth);
        if (value.toString().getBytes(StandardCharsets.UTF_8).length > maximumBytes)
            throw invalid();
    }

    private static void depth(JsonNode value, int depth, int limit) {
        if (depth > limit
                || value.isMissingNode()
                || value.isPojo()
                || value.isBinary()
                || value.isFloatingPointNumber() && !Double.isFinite(value.doubleValue()))
            throw invalid();
        for (var child : value) depth(child, depth + 1, limit);
    }

    private static void inputSize(JsonNode value) {
        if (value == null
                || !value.isObject()
                || value.toString().length() > 4000
                || value.toString().getBytes(StandardCharsets.UTF_8).length > 16000)
            throw new ApiProblem(422, "EXECUTION_INPUT_TOO_LARGE");
        depth(value, 0, 24);
    }

    private static void validateInput(JsonNode schema, JsonNode input) {
        inputSize(input);
        try {
            new BoundedJsonSchema(schema).parse(input.toString(), 16000);
        } catch (IllegalArgumentException failure) {
            throw new ApiProblem(422, "INPUT_SCHEMA_INVALID");
        }
    }

    private static ApiProblem invalid() {
        return new ApiProblem(400, "INVALID_EXECUTION_DEFINITION");
    }
}
