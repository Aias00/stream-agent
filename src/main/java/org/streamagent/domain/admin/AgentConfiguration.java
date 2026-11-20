package org.streamagent.domain.admin;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.execution.ExecutionProcessors;
import org.streamagent.domain.execution.ProcessorPlan;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.tools.AgentToolBinding;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Persisted policy is copied once when execution starts; deployment secrets remain immutable. */
@Service
public class AgentConfiguration {
    public record Configuration(
            String id,
            long revision,
            String name,
            String systemPrompt,
            boolean enabled,
            int contextMaxCharacters,
            int historyTurns,
            int ragTopK,
            int maxInputTokens,
            int maxOutputTokens,
            int maxRunTokens,
            List<String> allowedTools,
            int maxToolCalls,
            int maxToolRetries,
            long updatedAt,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    ProcessorPlan processors,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    List<AgentToolBinding> tools,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    String modelBindingId,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    String providerBindingId) {
        /**
         * Legacy model binding references already identify a provider/model pair. Preserve their
         * serialized field.
         */
        public Configuration(
                String id,
                long revision,
                String name,
                String systemPrompt,
                boolean enabled,
                int contextMaxCharacters,
                int historyTurns,
                int ragTopK,
                int maxInputTokens,
                int maxOutputTokens,
                int maxRunTokens,
                List<String> allowedTools,
                int maxToolCalls,
                int maxToolRetries,
                long updatedAt,
                ProcessorPlan processors,
                List<AgentToolBinding> tools,
                String modelBindingId) {
            this(
                    id,
                    revision,
                    name,
                    systemPrompt,
                    enabled,
                    contextMaxCharacters,
                    historyTurns,
                    ragTopK,
                    maxInputTokens,
                    maxOutputTokens,
                    maxRunTokens,
                    allowedTools,
                    maxToolCalls,
                    maxToolRetries,
                    updatedAt,
                    processors,
                    tools,
                    modelBindingId,
                    null);
        }

        public Configuration(
                String id,
                long revision,
                String name,
                String systemPrompt,
                boolean enabled,
                int contextMaxCharacters,
                int historyTurns,
                int ragTopK,
                int maxInputTokens,
                int maxOutputTokens,
                int maxRunTokens,
                List<String> allowedTools,
                int maxToolCalls,
                int maxToolRetries,
                long updatedAt,
                ProcessorPlan processors,
                List<AgentToolBinding> tools) {
            this(
                    id,
                    revision,
                    name,
                    systemPrompt,
                    enabled,
                    contextMaxCharacters,
                    historyTurns,
                    ragTopK,
                    maxInputTokens,
                    maxOutputTokens,
                    maxRunTokens,
                    allowedTools,
                    maxToolCalls,
                    maxToolRetries,
                    updatedAt,
                    processors,
                    tools,
                    null);
        }

        public Configuration(
                String id,
                long revision,
                String name,
                String systemPrompt,
                boolean enabled,
                int contextMaxCharacters,
                int historyTurns,
                int ragTopK,
                int maxInputTokens,
                int maxOutputTokens,
                int maxRunTokens,
                List<String> allowedTools,
                int maxToolCalls,
                int maxToolRetries,
                long updatedAt,
                ProcessorPlan processors) {
            this(
                    id,
                    revision,
                    name,
                    systemPrompt,
                    enabled,
                    contextMaxCharacters,
                    historyTurns,
                    ragTopK,
                    maxInputTokens,
                    maxOutputTokens,
                    maxRunTokens,
                    allowedTools,
                    maxToolCalls,
                    maxToolRetries,
                    updatedAt,
                    processors,
                    null);
        }

        public Configuration(
                String id,
                long revision,
                String name,
                String systemPrompt,
                boolean enabled,
                int contextMaxCharacters,
                int historyTurns,
                int ragTopK,
                int maxInputTokens,
                int maxOutputTokens,
                int maxRunTokens,
                List<String> allowedTools,
                int maxToolCalls,
                int maxToolRetries,
                long updatedAt) {
            this(
                    id,
                    revision,
                    name,
                    systemPrompt,
                    enabled,
                    contextMaxCharacters,
                    historyTurns,
                    ragTopK,
                    maxInputTokens,
                    maxOutputTokens,
                    maxRunTokens,
                    allowedTools,
                    maxToolCalls,
                    maxToolRetries,
                    updatedAt,
                    null);
        }

        public Configuration {
            if (name == null || name.isBlank()) name = id;
            if (modelBindingId != null) validateId(modelBindingId);
            if (providerBindingId != null) validateId(providerBindingId);
            if (modelBindingId != null && providerBindingId != null)
                throw new IllegalArgumentException(
                        "use providerBindingId or legacy modelBindingId, not both");
            if (tools != null) {
                tools = List.copyOf(tools);
                if (tools.size() > 80
                        || tools.stream().map(AgentToolBinding::name).distinct().count()
                                != tools.size())
                    throw new IllegalArgumentException("duplicate or excessive tools");
                var projection =
                        tools.stream()
                                .filter(t -> t.enabled() && t.modelAuthority())
                                .map(AgentToolBinding::name)
                                .toList();
                if (allowedTools != null
                        && !new HashSet<>(allowedTools).equals(new HashSet<>(projection)))
                    throw new IllegalArgumentException("legacy tool list conflicts with tools");
                allowedTools = projection;
            }
            if (id == null
                    || !id.matches("[A-Za-z0-9_-]{1,64}")
                    || revision < 0
                    || revision == Long.MAX_VALUE
                    || name == null
                    || name.isBlank()
                    || name.length() > 100
                    || name.codePoints().anyMatch(Character::isISOControl)
                    || systemPrompt == null
                    || TextTerms.characters(systemPrompt) > 8000
                    || contextMaxCharacters < 4000
                    || contextMaxCharacters > 64000
                    || TextTerms.characters(systemPrompt) > contextMaxCharacters - 1000
                    || historyTurns < 0
                    || historyTurns > 10
                    || ragTopK < 1
                    || ragTopK > 10
                    || maxInputTokens < 64
                    || maxInputTokens > 1000000
                    || maxOutputTokens < 1
                    || maxOutputTokens > 128000
                    || maxRunTokens < maxOutputTokens
                    || maxRunTokens > 10000000
                    || allowedTools == null
                    || allowedTools.size() > 64
                    || allowedTools.stream()
                            .anyMatch(t -> t == null || !t.matches("[A-Za-z0-9_-]{1,64}"))
                    || new HashSet<>(allowedTools).size() != allowedTools.size()
                    || maxToolCalls < 1
                    || maxToolCalls > 256
                    || maxToolRetries < 0
                    || maxToolRetries > 5
                    || updatedAt < 0)
                throw new IllegalArgumentException("invalid agent configuration");
            name = name.strip();
            allowedTools = List.copyOf(allowedTools);
        }

        Configuration version(long revision, long now) {
            return new Configuration(
                    id,
                    revision,
                    name,
                    systemPrompt,
                    enabled,
                    contextMaxCharacters,
                    historyTurns,
                    ragTopK,
                    maxInputTokens,
                    maxOutputTokens,
                    maxRunTokens,
                    allowedTools,
                    maxToolCalls,
                    maxToolRetries,
                    now,
                    processors,
                    tools,
                    modelBindingId,
                    providerBindingId);
        }
    }

    public static final class Conflict extends RuntimeException {
        public Conflict() {
            super("agent configuration changed; reload before saving");
        }
    }

    public static final class Missing extends RuntimeException {
        public Missing() {
            super("agent configuration not found");
        }
    }

    public record Validation(
            String agentId, long revision, String processorPlanSha256, int processorCount) {}

    private static final String ID = "default";
    private static final ThreadLocal<Configuration> CURRENT = new ThreadLocal<>();
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final ObjectMapper json;
    private final ModelSettings models;
    private final ToolSettings tools;
    private final Configuration defaults;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private AdminAudit audit;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExecutionProcessors executionProcessors;

    public AgentConfiguration(
            JdbcTemplate db,
            TransactionTemplate tx,
            ObjectMapper json,
            ModelSettings models,
            ToolSettings tools,
            @Value("${agent.context.max-characters:16000}") int contextCharacters,
            @Value("${agent.context.rag-top-k:4}") int topK,
            @Value("${agent.tools.max-retries:2}") int retries) {
        this.db = db;
        this.tx = tx;
        this.json = json;
        this.models = models;
        this.tools = tools;
        defaults =
                new Configuration(
                        ID,
                        0,
                        "Stream Agent",
                        "",
                        true,
                        contextCharacters,
                        10,
                        topK,
                        models.getMaxInputTokens(),
                        models.getMaxOutputTokens(),
                        models.getMaxRunTokens(),
                        tools.allowed(),
                        tools.maxCalls(),
                        retries,
                        0);
    }

    public Configuration get() {
        return get(ID);
    }

    public Map<String, Integer> limits() {
        return Map.of(
                "contextMaxCharacters",
                defaults.contextMaxCharacters(),
                "ragTopK",
                defaults.ragTopK(),
                "maxInputTokens",
                defaults.maxInputTokens(),
                "maxOutputTokens",
                defaults.maxOutputTokens(),
                "maxRunTokens",
                defaults.maxRunTokens(),
                "maxToolCalls",
                defaults.maxToolCalls(),
                "maxToolRetries",
                defaults.maxToolRetries());
    }

    /** Publication uses the same deployment ceiling as runtime context construction. */
    public int contextBudget(Configuration configuration) {
        return Math.min(defaults.contextMaxCharacters(), configuration.contextMaxCharacters());
    }

    public Configuration get(String id) {
        validateId(id);
        var found =
                db.query(
                        "SELECT config_json FROM agent_runtime_config WHERE config_id=?",
                        (r, i) -> parse(r.getString(1)),
                        id);
        if (!found.isEmpty()) return hydrate(found.getFirst());
        if (ID.equals(id)) return hydrate(defaults);
        throw new Missing();
    }

    public List<Configuration> list() {
        var result =
                new ArrayList<>(
                        db.query(
                                "SELECT config_json FROM agent_runtime_config ORDER BY config_id",
                                (r, i) -> parse(r.getString(1))));
        if (result.stream().noneMatch(config -> ID.equals(config.id()))) result.add(defaults);
        result.sort(
                Comparator.comparing((Configuration config) -> !ID.equals(config.id()))
                        .thenComparing(Configuration::id));
        return result.stream().map(this::hydrate).toList();
    }

    public Configuration create(Configuration input, String actor) {
        Objects.requireNonNull(input, "configuration required");
        input = normalize(input, null);
        validateAllowed(input);
        if (ID.equals(input.id())) throw new Conflict();
        if (input.revision() != 0)
            throw new IllegalArgumentException("new agent revision must be zero");
        final var creation = input;
        return tx.execute(
                status -> {
                    long now = org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
                    var created = creation.version(1, now);
                    insert(created);
                    syncAdapterProjection(created, actor);
                    if (audit != null)
                        audit.record(
                                actor,
                                "",
                                "",
                                "agent_config_created",
                                Map.of("agent_id", created.id(), "revision", created.revision()));
                    return created;
                });
    }

    public Configuration update(Configuration input, String actor) {
        Objects.requireNonNull(input, "configuration required");
        return tx.execute(
                status -> {
                    var current = stored(input.id(), true);
                    if (current == null) {
                        if (!ID.equals(input.id())) throw new Missing();
                        current = hydrate(defaults);
                    }
                    if (current.revision() != input.revision()) throw new Conflict();
                    var normalized = normalize(input, current);
                    // Revocation must remain possible after this node loses a plugin or tool.
                    // Only the exact enabled -> disabled transition bypasses local availability.
                    if (!onlyDisabling(current, normalized)) validateAllowed(normalized);
                    long now = org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
                    var updated = normalized.version(Math.addExact(input.revision(), 1), now);
                    if (input.revision() == 0 && ID.equals(input.id())) insert(updated);
                    else if (db.update(
                                    "UPDATE agent_runtime_config SET"
                                        + " revision=?,config_json=?,updated_at=? WHERE config_id=?"
                                        + " AND revision=?",
                                    updated.revision(),
                                    write(updated),
                                    now,
                                    input.id(),
                                    input.revision())
                            != 1) {
                        get(input.id());
                        throw new Conflict();
                    }
                    syncAdapterProjection(updated, actor);
                    if (audit != null)
                        audit.record(
                                actor,
                                "",
                                "",
                                "agent_config_updated",
                                Map.of("agent_id", updated.id(), "revision", updated.revision()));
                    return updated;
                });
    }

    public List<ExecutionProcessors.CatalogEntry> processorCatalog() {
        return executionProcessors == null ? List.of() : executionProcessors.catalog();
    }

    /** Read-only preview. Saving repeats all checks against the current locked revision. */
    public Validation validate(Configuration input) {
        Objects.requireNonNull(input, "configuration required");
        var current = stored(input.id(), false);
        if (current == null && ID.equals(input.id())) current = hydrate(defaults);
        if (current == null) {
            if (input.revision() != 0) throw new Missing();
            validateAllowed(normalize(input, null));
        } else {
            if (current.revision() != input.revision()) throw new Conflict();
            var normalized = normalize(input, current);
            if (!onlyDisabling(current, normalized)) validateAllowed(normalized);
        }
        var plan = input.processors();
        return new Validation(
                input.id(),
                input.revision(),
                plan == null ? null : plan.fingerprint(),
                plan == null ? 0 : plan.bindings().size());
    }

    private Configuration stored(String id, boolean lock) {
        var rows =
                db.query(
                        "SELECT config_json FROM agent_runtime_config WHERE config_id=?"
                                + (lock ? " FOR UPDATE" : ""),
                        (r, n) -> parse(r.getString(1)),
                        id);
        return rows.isEmpty() ? null : hydrate(rows.getFirst());
    }

    private boolean onlyDisabling(Configuration current, Configuration input) {
        return current.enabled()
                && !input.enabled()
                && input.equals(
                        new Configuration(
                                current.id(),
                                current.revision(),
                                current.name(),
                                current.systemPrompt(),
                                false,
                                current.contextMaxCharacters(),
                                current.historyTurns(),
                                current.ragTopK(),
                                current.maxInputTokens(),
                                current.maxOutputTokens(),
                                current.maxRunTokens(),
                                current.allowedTools(),
                                current.maxToolCalls(),
                                current.maxToolRetries(),
                                input.updatedAt(),
                                current.processors(),
                                current.tools(),
                                current.modelBindingId(),
                                current.providerBindingId()));
    }

    private void insert(Configuration value) {
        try {
            db.update(
                    "INSERT INTO agent_runtime_config(config_id,revision,config_json,updated_at)"
                            + " VALUES(?,?,?,?)",
                    value.id(),
                    value.revision(),
                    write(value),
                    value.updatedAt());
        } catch (org.springframework.dao.DuplicateKeyException ex) {
            throw new Conflict();
        }
    }

    private Configuration withTools(Configuration a, List<AgentToolBinding> bindings) {
        return new Configuration(
                a.id(),
                a.revision(),
                a.name(),
                a.systemPrompt(),
                a.enabled(),
                a.contextMaxCharacters(),
                a.historyTurns(),
                a.ragTopK(),
                a.maxInputTokens(),
                a.maxOutputTokens(),
                a.maxRunTokens(),
                null,
                a.maxToolCalls(),
                a.maxToolRetries(),
                a.updatedAt(),
                a.processors(),
                bindings,
                a.modelBindingId(),
                a.providerBindingId());
    }

    private Configuration hydrate(Configuration a) {
        if (a.tools() != null) return a;
        var bindings = new ArrayList<AgentToolBinding>();
        a.allowedTools().forEach(n -> bindings.add(AgentToolBinding.model(n)));
        // One-time lazy import of the legacy projection; subsequent saves persist tools in the
        // Agent JSON.
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_delivery_tool_policy WHERE agent_id=?",
                        String.class,
                        a.id());
        if (!rows.isEmpty())
            try {
                var p =
                        json.readValue(
                                rows.getFirst(),
                                org.streamagent.domain.access.TaskDeliveryTools.Policy.class);
                p.tools()
                        .forEach(
                                g ->
                                        bindings.add(
                                                new AgentToolBinding(
                                                        g.tool(),
                                                        g.version(),
                                                        p.enabled(),
                                                        g.operations(),
                                                        g.resources(),
                                                        g.clients())));
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException("invalid legacy tool configuration", invalid);
            }
        return withTools(a, bindings);
    }

    private Configuration normalize(Configuration input, Configuration previous) {
        if (input.tools() != null) return input;
        var bindings = new ArrayList<AgentToolBinding>();
        input.allowedTools().forEach(n -> bindings.add(AgentToolBinding.model(n)));
        if (previous != null && previous.tools() != null)
            previous.tools().stream().filter(t -> !t.modelAuthority()).forEach(bindings::add);
        return withTools(input, bindings);
    }

    private void syncAdapterProjection(Configuration a, String actor) {
        var grants =
                a.tools().stream()
                        .filter(
                                t ->
                                        t.enabled()
                                                && !t.modelAuthority()
                                                && !t.operations().isEmpty()
                                                && !t.resources().isEmpty()
                                                && !t.clients().isEmpty())
                        .map(
                                t ->
                                        new org.streamagent.domain.access.TaskDeliveryTools.Grant(
                                                t.name(),
                                                t.version(),
                                                t.operations(),
                                                t.resources(),
                                                t.clients()))
                        .toList();
        var rows =
                db.queryForList(
                        "SELECT revision,definition_json FROM agent_delivery_tool_policy WHERE"
                                + " agent_id=? FOR UPDATE",
                        a.id());
        org.streamagent.domain.access.TaskDeliveryTools.Policy previous = null;
        if (!rows.isEmpty())
            try {
                previous =
                        json.readValue(
                                (String) rows.getFirst().get("definition_json"),
                                org.streamagent.domain.access.TaskDeliveryTools.Policy.class);
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException(invalid);
            }
        boolean enabled = !grants.isEmpty();
        if (previous != null && previous.enabled() == enabled && previous.tools().equals(grants)
                || previous == null && grants.isEmpty()) return;
        var policy =
                new org.streamagent.domain.access.TaskDeliveryTools.Policy(
                        a.id(), previous == null ? 1 : previous.revision() + 1, enabled, grants);
        if (previous == null)
            db.update(
                    "INSERT INTO agent_delivery_tool_policy VALUES(?,?,?)",
                    a.id(),
                    policy.revision(),
                    writePolicy(policy));
        else
            db.update(
                    "UPDATE agent_delivery_tool_policy SET revision=?,definition_json=? WHERE"
                            + " agent_id=?",
                    policy.revision(),
                    writePolicy(policy),
                    a.id());
        if (audit != null)
            audit.record(
                    actor,
                    "",
                    "",
                    "delivery_tools_updated",
                    Map.of(
                            "agent_id",
                            a.id(),
                            "revision",
                            policy.revision(),
                            "enabled",
                            policy.enabled()));
    }

    private String writePolicy(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new IllegalStateException(invalid);
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.access.DeliveryToolCatalog adapterCatalog;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExecutionCatalog modelCatalog;

    /**
     * Resolve once at native execution or immutable publication. An invalid explicit reference
     * never falls back.
     */
    public org.streamagent.domain.model.ExecutionSelection.ModelBinding model(
            Configuration configuration) {
        String reference =
                configuration.providerBindingId() == null
                        ? configuration.modelBindingId()
                        : configuration.providerBindingId();
        if (reference == null) return null;
        if (modelCatalog == null) throw new IllegalArgumentException("model catalog unavailable");
        var binding = modelCatalog.model(reference);
        modelCatalog.requireEnabled(binding, null);
        return binding;
    }

    public void preflight(Configuration input) {
        if (!input.enabled()) throw new IllegalArgumentException("agent disabled");
        validateAllowed(input);
        if (model(input) == null && "compatible".equals(models.getMode()))
            models.validateStreaming();
    }

    /** Read-only recovery check against the same deployment ceilings as execution. */
    public void validateCapabilityRequirements(Configuration input, List<String> requiredTools) {
        preflight(input);
        if (!input.allowedTools().containsAll(requiredTools)
                || !requiredTools.isEmpty() && !tools.enabled())
            throw new IllegalArgumentException("required tools unavailable");
    }

    private void validateAllowed(Configuration input) {
        if (input.enabled()) model(input);
        if (input.tools() != null)
            for (var binding : input.tools()) {
                if (!binding.enabled()) continue;
                var installed =
                        adapterCatalog == null
                                ? null
                                : adapterCatalog.list().stream()
                                        .filter(
                                                t ->
                                                        t.name().equals(binding.name())
                                                                && t.version()
                                                                        .equals(binding.version()))
                                        .findFirst()
                                        .orElse(null);
                if (installed != null) {
                    if (tools.allowed().contains(binding.name())
                            || binding.modelAuthority()
                            || !installed.operations().containsAll(binding.operations()))
                        throw new IllegalArgumentException("invalid adapter authority");
                } else if (!binding.modelAuthority()
                        || !"1".equals(binding.version())
                        || !tools.allowed().contains(binding.name()))
                    throw new IllegalArgumentException(
                            "tool contract is not installed or unsupported authority");
            }

        if (!tools.allowed().containsAll(input.allowedTools()))
            throw new IllegalArgumentException(
                    "tool must be permitted by deployment configuration");
        validateProcessors(input.processors());
    }

    /**
     * Validate admin-authored plans again at publication, before freezing a new capability version.
     */
    public void validateProcessors(ProcessorPlan plan) {
        if (plan == null) return;
        if (executionProcessors == null)
            throw new IllegalArgumentException("processor registry unavailable");
        executionProcessors.validate(plan);
    }

    public void validateProcessors(
            ProcessorPlan plan, org.streamagent.domain.execution.ProcessorPublication publication) {
        Objects.requireNonNull(publication, "processor publication required");
        if (plan == null) {
            publication.requireRuntime();
            return;
        }
        if (executionProcessors == null)
            throw new IllegalArgumentException("processor registry unavailable");
        executionProcessors.validatePublication(plan, publication);
    }

    public static void validateId(String id) {
        if (id == null || !id.matches("[A-Za-z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid agent id");
    }

    public void requireEnabled() {
        requireEnabled(ID);
    }

    public void requireEnabled(String id) {
        if (!get(id).enabled()) throw new DurableStore.ProtocolException("agent_disabled", 0);
    }

    public Scope open() {
        return open(ID);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.access.ApiAccess>
            apiClients;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.conversation.Conversations>
            conversations;

    public Scope openForSession(String session) {
        var service = conversations == null ? null : conversations.getIfAvailable();
        var conversation = service == null ? null : service.forSession(session);
        if (conversation != null) {
            if (CURRENT.get() != null)
                throw new IllegalStateException("nested agent configuration scope");
            org.streamagent.domain.model.ExecutionSelection.enter(
                    new org.streamagent.domain.model.ExecutionSelection(
                            conversation.model(), conversation.profile()));
            org.streamagent.domain.conversation.SpeechPolicy.enter(conversation.speech());
            CURRENT.set(conversation.agent());
            return new Scope();
        }
        var api = apiClients == null ? null : apiClients.getIfAvailable();
        var definition = api == null ? null : api.published(session);
        var snapshot = definition == null ? null : definition.agent();
        if (snapshot != null) {
            if (CURRENT.get() != null)
                throw new IllegalStateException("nested agent configuration scope");
            org.streamagent.domain.model.ExecutionSelection.enter(
                    new org.streamagent.domain.model.ExecutionSelection(
                            definition.modelBinding(),
                            definition.executionProfile(),
                            definition.protocolInstructions()));
            CURRENT.set(snapshot);
            return new Scope();
        }
        String id =
                db.queryForObject(
                        "SELECT agent_id FROM agent_session WHERE session_id=?",
                        String.class,
                        session);
        return open(id);
    }

    public Scope open(String id) {
        if (CURRENT.get() != null)
            throw new IllegalStateException("nested agent configuration scope");
        var configuration = get(id);
        var binding = model(configuration);
        if (binding != null)
            org.streamagent.domain.model.ExecutionSelection.enter(
                    org.streamagent.domain.model.ExecutionSelection.nativeChat(binding));
        CURRENT.set(configuration);
        return new Scope();
    }

    public static Configuration current() {
        return CURRENT.get();
    }

    public static final class Scope implements AutoCloseable {
        private boolean closed;

        @Override
        public void close() {
            if (!closed) {
                closed = true;
                CURRENT.remove();
                org.streamagent.domain.model.ExecutionSelection.clear();
                org.streamagent.domain.conversation.SpeechPolicy.clear();
            }
        }
    }

    public Map<String, Object> providerOverview() {
        var result = new LinkedHashMap<String, Object>();
        result.put("mode", models.getMode());
        result.put("chatModel", models.getChatModel());
        result.put("asrModel", models.getAsrModel());
        result.put("ttsModel", models.getTtsModel());
        result.put("ttsEnabled", models.isTtsEnabled());
        result.put("apiKeyConfigured", models.getApiKey() != null && !models.getApiKey().isBlank());
        result.put("toolsEnabled", tools.enabled());
        result.put("toolWritesEnabled", tools.allowWrites());
        result.put("deploymentAllowedTools", tools.allowed());
        return Collections.unmodifiableMap(result);
    }

    private Configuration parse(String value) {
        try {
            return json.readValue(value, Configuration.class);
        } catch (Exception ex) {
            throw new IllegalStateException("invalid stored agent configuration", ex);
        }
    }

    private String write(Configuration value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception ex) {
            throw new IllegalStateException("invalid agent configuration", ex);
        }
    }
}
