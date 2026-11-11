package org.streamagent.domain.conversation;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.function.Supplier;

/**
 * Application-owned facade over the native durable Session/Run kernel; no native credentials leave
 * it.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class Conversations {
    public record Features(boolean userMemory, boolean reminders, Set<String> businessConnections) {
        public Features {
            businessConnections =
                    businessConnections == null ? Set.of() : Set.copyOf(businessConnections);
            if (businessConnections.size() > 16)
                throw new IllegalArgumentException("too many business connections");
            businessConnections.forEach(v -> identifier(v, 64));
        }

        public static Features none() {
            return new Features(false, false, Set.of());
        }
    }

    public record Publication(
            String id,
            String version,
            String agentId,
            String modelBindingId,
            String executionProfileId,
            String speechPolicyId,
            String speechPolicyVersion,
            int lifetimeSeconds,
            Features features) {
        public Publication(
                String id,
                String version,
                String agentId,
                String modelBindingId,
                String executionProfileId,
                String speechPolicyId,
                String speechPolicyVersion,
                int lifetimeSeconds) {
            this(
                    id,
                    version,
                    agentId,
                    modelBindingId,
                    executionProfileId,
                    speechPolicyId,
                    speechPolicyVersion,
                    lifetimeSeconds,
                    Features.none());
        }

        public Publication {
            if (features == null) features = Features.none();
            identifier(id, 100);
            identifier(version, 32);
            AgentConfiguration.validateId(agentId);
            if ((speechPolicyId == null) != (speechPolicyVersion == null)
                    || lifetimeSeconds < 60
                    || lifetimeSeconds > 86400)
                throw new IllegalArgumentException("invalid conversation publication");
        }
    }

    public record Definition(
            Publication publication,
            AgentConfiguration.Configuration agent,
            ExecutionSelection.ModelBinding model,
            ExecutionSelection.ExecutionProfile profile,
            SpeechPolicy speech,
            Map<String, String> businessAuthorities) {
        public Definition {
            businessAuthorities =
                    businessAuthorities == null ? Map.of() : Map.copyOf(businessAuthorities);
        }

        public Definition(
                Publication publication,
                AgentConfiguration.Configuration agent,
                ExecutionSelection.ModelBinding model,
                ExecutionSelection.ExecutionProfile profile,
                SpeechPolicy speech) {
            this(publication, agent, model, profile, speech, Map.of());
        }
    }

    public record Turn(
            @com.fasterxml.jackson.annotation.JsonProperty("turn_id") String id,
            @com.fasterxml.jackson.annotation.JsonProperty("run_id") String runId,
            String status,
            boolean replayed) {}

    public record Connection(
            String conversationId, ApiAccess.Principal caller, DurableStore.Binding binding) {}

    private static final Set<String> RUNS = Set.of("runs:read", "runs:execute", "runs:cancel");
    private static final Set<String> TOOLS =
            Set.of(
                    "clock_now",
                    "math_calculate",
                    "memory_search",
                    "memory_put",
                    "user_memory_search",
                    "user_memory_put",
                    "business_read",
                    "business_apply",
                    "business_receipt");
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ApiAccess access;
    private final AgentConfiguration agents;
    private final ExecutionCatalog catalog;
    private final TenantGovernance governance;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.api.conversations.max-open-per-subject:8}")
    private int maxOpenPerSubject = 8;

    @jakarta.annotation.PostConstruct
    void validateLimits() {
        if (maxOpenPerSubject < 1 || maxOpenPerSubject > 128)
            throw new IllegalArgumentException("invalid conversation limits");
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BusinessConnectionSettings businessConnections;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private BusinessConnectionGrants businessGrants;

    private final ModelSettings models;
    private final ObjectMapper json;
    private final AdminAudit audit;

    public Conversations(
            JdbcTemplate db,
            DurableStore store,
            ApiAccess access,
            AgentConfiguration agents,
            ExecutionCatalog catalog,
            TenantGovernance governance,
            ModelSettings models,
            ObjectMapper json,
            AdminAudit audit) {
        this.db = db;
        this.store = store;
        this.access = access;
        this.agents = agents;
        this.catalog = catalog;
        this.governance = governance;
        this.models = models;
        this.json = json;
        this.audit = audit;
    }

    public static boolean identity(SessionSecurity.Identity value) {
        return value != null
                && value.profile() != null
                && value.profile().containsKey("api_conversation_id");
    }

    public static void identifier(String value, int max) {
        if (value == null || value.length() > max || !value.matches("[A-Za-z0-9][A-Za-z0-9_.-]*"))
            throw new IllegalArgumentException("invalid conversation identifier");
    }

    private String encode(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException("conversation encoding failed", e);
        }
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (Exception e) {
            throw new IllegalStateException("invalid stored conversation configuration", e);
        }
    }

    private String key(ApiAccess.Principal caller, String value) {
        if (value == null || !value.matches("[A-Za-z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        return ApiAccess.hash(access.scopeKey(caller, value));
    }

    public <T> T command(ApiAccess.Principal caller, String scope, Supplier<T> work) {
        if (caller.businessTenant().isEmpty()) throw new ApiProblem(400, "BUSINESS_SCOPE_REQUIRED");
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, scope);
                    return work.get();
                });
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.speech.StreamingAsr streamingAsr;

    private void media(SpeechPolicy speech) {
        if (speech == null) return;
        if (speech.recognition() == SpeechPolicy.Recognition.STREAMING
                && (streamingAsr == null || !streamingAsr.supports(speech.asr().route())))
            throw new ApiProblem(422, "STREAMING_ASR_UNAVAILABLE");
        if (speech.audio() && !models.isTtsEnabled())
            throw new ApiProblem(422, "SPEECH_OUTPUT_DISABLED");
        if (speech.asr() != null) media(speech.asr());
        if (speech.tts() != null) media(speech.tts());
        var rows =
                db.queryForList(
                        "SELECT enabled FROM agent_conversation_speech WHERE policy_id=? AND"
                                + " version=?",
                        Boolean.class,
                        speech.id(),
                        speech.version());
        if (!rows.isEmpty() && !rows.getFirst())
            throw new ApiProblem(403, "SPEECH_POLICY_DISABLED");
    }

    private void media(ExecutionSelection.ModelBinding binding) {
        catalog.requireEnabled(binding, null);
        if (!models.routeNames().contains(binding.route())
                || binding.route().equals("default") && !models.getMode().equals("compatible"))
            throw new ApiProblem(422, "SPEECH_ROUTE_UNAVAILABLE");
        String protocol =
                binding.route().equals("default")
                        ? models.getProtocol()
                        : models.getRoutes().get(binding.route()).getProtocol();
        if (!protocol.equals("openai-chat")) throw new ApiProblem(422, "SPEECH_ROUTE_UNSUPPORTED");
    }

    public SpeechPolicy publishSpeech(SpeechPolicy speech, String actor) {
        return store.transaction(
                () -> {
                    media(speech);
                    if (speech.asr() != null
                                    && !speech.asr().equals(catalog.model(speech.asr().id()))
                            || speech.tts() != null
                                    && !speech.tts().equals(catalog.model(speech.tts().id())))
                        throw new ApiProblem(409, "SPEECH_BINDING_REVISION_CONFLICT");
                    if (!db.queryForList(
                                    "SELECT version FROM agent_conversation_speech WHERE"
                                            + " policy_id=? AND version=?",
                                    String.class,
                                    speech.id(),
                                    speech.version())
                            .isEmpty()) throw new ApiProblem(409, "SPEECH_VERSION_EXISTS");
                    db.update(
                            "INSERT INTO"
                                + " agent_conversation_speech(policy_id,version,definition_json,created_at)"
                                + " VALUES(?,?,?,?)",
                            speech.id(),
                            speech.version(),
                            encode(speech),
                            store.now());
                    audit.record(
                            actor,
                            "",
                            "",
                            "conversation_speech_publish",
                            Map.of("id", speech.id(), "version", speech.version()));
                    return speech;
                });
    }

    public Definition publish(Publication request, Long expectedRevision, String actor) {
        return store.transaction(
                () -> {
                    if (!db.queryForList(
                                    "SELECT version FROM agent_conversation_capability WHERE"
                                            + " capability_id=? AND version=?",
                                    String.class,
                                    request.id(),
                                    request.version())
                            .isEmpty()) throw new ApiProblem(409, "CONVERSATION_VERSION_EXISTS");
                    var agent = agents.get(request.agentId());
                    if (expectedRevision == null || agent.revision() != expectedRevision)
                        throw new ApiProblem(409, "AGENT_REVISION_CONFLICT");
                    if (!agent.enabled()
                            || !TOOLS.containsAll(agent.allowedTools())
                            || agent.processors() != null)
                        throw new ApiProblem(422, "CONVERSATION_AGENT_UNSUPPORTED");
                    if (agent.allowedTools().stream().anyMatch(t -> t.startsWith("user_memory_"))
                            && !request.features().userMemory())
                        throw new ApiProblem(422, "USER_MEMORY_NOT_PUBLISHED");
                    var model =
                            request.modelBindingId() == null
                                    ? agents.model(agent)
                                    : catalog.model(request.modelBindingId());
                    var profile =
                            request.executionProfileId() == null
                                    ? new ExecutionSelection.ExecutionProfile(
                                            "conversation-default",
                                            0,
                                            "Conversation defaults",
                                            true,
                                            120,
                                            90,
                                            15,
                                            15,
                                            agent.maxInputTokens(),
                                            agent.maxOutputTokens(),
                                            agent.maxRunTokens())
                                    : catalog.profile(request.executionProfileId());
                    catalog.requireEnabled(
                            model, request.executionProfileId() == null ? null : profile);
                    if (model != null
                            && (!models.routeNames().contains(model.route())
                                    || model.route().equals("default")
                                            && !models.getMode().equals("compatible")))
                        throw new ApiProblem(422, "CONVERSATION_MODEL_ROUTE_UNAVAILABLE");
                    SpeechPolicy speech = null;
                    if (request.speechPolicyId() != null) {
                        var rows =
                                db.queryForList(
                                        "SELECT definition_json FROM agent_conversation_speech"
                                            + " WHERE policy_id=? AND version=? AND enabled=TRUE",
                                        String.class,
                                        request.speechPolicyId(),
                                        request.speechPolicyVersion());
                        if (rows.isEmpty()) throw new ApiProblem(404, "SPEECH_POLICY_NOT_FOUND");
                        speech = decode(rows.getFirst(), SpeechPolicy.class);
                        media(speech);
                    }
                    if (agent.allowedTools().contains("business_apply")
                            && !agent.allowedTools().contains("business_receipt"))
                        throw new ApiProblem(422, "BUSINESS_RECEIPT_TOOL_REQUIRED");
                    var authorities = new TreeMap<String, String>();
                    for (String connection : request.features().businessConnections()) {
                        if (businessConnections == null)
                            throw new ApiProblem(422, "BUSINESS_CONNECTION_UNAVAILABLE");
                        authorities.put(connection, businessConnections.authority(connection));
                    }
                    if (agent.allowedTools().stream().anyMatch(t -> t.startsWith("business_"))
                            && authorities.isEmpty())
                        throw new ApiProblem(422, "BUSINESS_CONNECTION_REQUIRED");
                    var definition =
                            new Definition(request, agent, model, profile, speech, authorities);
                    db.update(
                            "INSERT INTO"
                                + " agent_conversation_capability(capability_id,version,definition_json,created_at)"
                                + " VALUES(?,?,?,?)",
                            request.id(),
                            request.version(),
                            encode(definition),
                            store.now());
                    audit.record(
                            actor,
                            "",
                            "",
                            "conversation_publish",
                            Map.of("id", request.id(), "version", request.version()));
                    return definition;
                });
    }

    public List<Map<String, Object>> publications() {
        return db.query(
                "SELECT definition_json,enabled FROM agent_conversation_capability ORDER BY"
                        + " capability_id,version LIMIT 100",
                (r, n) ->
                        Map.of(
                                "definition",
                                decode(r.getString(1), Definition.class),
                                "enabled",
                                r.getBoolean(2)));
    }

    public void grant(String client, String id, String version, boolean enabled, String actor) {
        if (!client.equals(access.client(client).id()))
            throw new ApiProblem(400, "CONFIG_ID_MISMATCH");
        governance.tenant(
                ApiAccess.tenant(client),
                () -> {
                    access.lockedClient(client);
                    definition(id, version, false);
                    db.update(
                            "DELETE FROM agent_conversation_grant WHERE client_id=? AND"
                                    + " capability_id=? AND version=?",
                            client,
                            id,
                            version);
                    if (enabled)
                        db.update(
                                "INSERT INTO"
                                    + " agent_conversation_grant(client_id,capability_id,version)"
                                    + " VALUES(?,?,?)",
                                client,
                                id,
                                version);
                    if (!enabled) fence(client, id, version, "conversation_grant_revoked");
                    audit.record(
                            actor,
                            ApiAccess.tenant(client),
                            "",
                            "conversation_grant",
                            Map.of("id", id, "version", version, "enabled", enabled));
                    return null;
                });
    }

    public void enable(String id, String version, boolean enabled, String actor) {
        definition(id, version, false);
        store.transaction(
                () -> {
                    if (db.update(
                                    "UPDATE agent_conversation_capability SET enabled=? WHERE"
                                            + " capability_id=? AND version=?",
                                    enabled,
                                    id,
                                    version)
                            != 1) throw new ApiProblem(404, "CONVERSATION_CAPABILITY_NOT_FOUND");
                    audit.record(
                            actor,
                            "",
                            "",
                            "conversation_state",
                            Map.of("version", version, "enabled", enabled));
                    return null;
                });
        if (!enabled)
            for (String client :
                    db.queryForList(
                            "SELECT DISTINCT client_id FROM agent_conversation WHERE"
                                    + " capability_id=? AND capability_version=?",
                            String.class,
                            id,
                            version))
                governance.tenant(
                        ApiAccess.tenant(client),
                        () -> {
                            fence(client, id, version, "conversation_capability_disabled");
                            return null;
                        });
    }

    private void fence(String client, String id, String version, String reason) {
        for (String session :
                db.queryForList(
                        "SELECT session_id FROM agent_conversation WHERE client_id=? AND"
                                + " capability_id=? AND capability_version=? ORDER BY session_id",
                        String.class,
                        client,
                        id,
                        version))
            store.sessionTransaction(
                    session,
                    () -> {
                        store.cancelForAuthorization(session, reason);
                        db.update(
                                "UPDATE agent_session SET"
                                    + " connection_epoch=connection_epoch+1,connection_lease_until=0"
                                    + " WHERE session_id=?",
                                session);
                        return null;
                    });
    }

    public Definition definition(String id, String version, boolean enabled) {
        var rows =
                db.queryForList(
                        "SELECT capability_id,version,definition_json,enabled FROM"
                            + " agent_conversation_capability WHERE capability_id=? AND version=?",
                        id,
                        version);
        if (rows.isEmpty()
                || !id.equals(rows.getFirst().get("capability_id"))
                || !version.equals(rows.getFirst().get("version")))
            throw new ApiProblem(404, "CONVERSATION_CAPABILITY_NOT_FOUND");
        if (enabled && !Boolean.TRUE.equals(rows.getFirst().get("enabled")))
            throw new ApiProblem(403, "CONVERSATION_CAPABILITY_DISABLED");
        return decode((String) rows.getFirst().get("definition_json"), Definition.class);
    }

    private Definition require(String client, String id, String version) {
        var owner = access.client(client);
        if (!owner.enabled()
                || !owner.scopes().contains("conversations:create")
                || db.queryForObject(
                                "SELECT COUNT(*) FROM agent_conversation_grant WHERE client_id=?"
                                        + " AND capability_id=? AND version=?",
                                Integer.class,
                                client,
                                id,
                                version)
                        != 1) throw new ApiProblem(403, "CONVERSATION_DENIED");
        var definition = definition(id, version, true);
        agents.requireEnabled(definition.agent().id());
        if (!agents.get(definition.agent().id())
                .allowedTools()
                .containsAll(definition.agent().allowedTools()))
            throw new ApiProblem(403, "CONVERSATION_TOOL_REVOKED");
        catalog.requireEnabled(
                definition.model(),
                definition.publication().executionProfileId() == null
                        ? null
                        : definition.profile());
        media(definition.speech());
        if (!definition.businessAuthorities().isEmpty()) {
            if (businessGrants == null) throw new ApiProblem(403, "BUSINESS_CONNECTION_DENIED");
            businessGrants.require(client, definition.businessAuthorities());
        }
        for (var entry : definition.businessAuthorities().entrySet()) {
            if (businessConnections == null
                    || !entry.getValue().equals(businessConnections.authority(entry.getKey())))
                throw new ApiProblem(403, "BUSINESS_CONNECTION_CHANGED");
            businessConnections.require(entry.getKey(), client);
        }
        return definition;
    }

    private Set<String> permissions(Definition definition) {
        var permissions = new HashSet<>(RUNS);
        for (String tool : definition.agent().allowedTools()) {
            permissions.add("tool:" + tool);
            if ((tool.equals("memory_search") || tool.equals("user_memory_search")))
                permissions.add("memory:read");
            if ((tool.equals("memory_put") || tool.equals("user_memory_put"))) {
                permissions.add("memory:write");
                permissions.add("tools:write");
            }
        }
        if (definition.agent().allowedTools().contains("business_apply"))
            permissions.add("tools:write");
        return Set.copyOf(permissions);
    }

    private SessionSecurity.Identity identity(
            String client, String conversation, Definition definition, long expiry) {
        return new SessionSecurity.Identity(
                ApiAccess.tenant(client),
                "service",
                permissions(definition),
                Map.of(
                        "api_client_id",
                        client,
                        "api_conversation_id",
                        conversation,
                        "conversation_capability_id",
                        definition.publication().id(),
                        "conversation_capability_version",
                        definition.publication().version()),
                expiry);
    }

    public void requireAgent(SessionSecurity.Identity identity, String agent) {
        try {
            String client = identity.profile().get("api_client_id");
            var definition =
                    require(
                            client,
                            identity.profile().get("conversation_capability_id"),
                            identity.profile().get("conversation_capability_version"));
            if (!identity.tenant().equals(ApiAccess.tenant(client))
                    || !identity.user().equals("service")
                    || identity.loginSession() != null
                    || !definition.agent().id().equals(agent)
                    || !identity.permissions().equals(permissions(definition)))
                throw SessionSecurity.denied();
        } catch (ApiProblem denied) {
            throw SessionSecurity.denied();
        }
    }

    public void requireSession(String session, SessionSecurity.Identity identity, String agent) {
        requireAgent(identity, agent);
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_conversation WHERE conversation_id=? AND session_id=?",
                        identity.profile().get("api_conversation_id"),
                        session);
        if (rows.isEmpty()) throw SessionSecurity.denied();
        var row = rows.getFirst();
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_conversation_turn t JOIN agent_run r ON"
                                + " r.run_id=t.run_id WHERE t.conversation_id=? AND r.status IN"
                                + " ('CREATED','RUNNING') AND t.deadline<=?",
                        Integer.class,
                        row.get("conversation_id"),
                        store.now())
                > 0) throw SessionSecurity.denied();
        if (!identity.profile().get("api_client_id").equals(row.get("client_id"))
                || !"OPEN".equals(row.get("status"))
                || ((Number) row.get("expires_at")).longValue() != identity.expiresAt()
                || identity.expiresAt() <= store.now()) throw SessionSecurity.denied();
    }

    public boolean serviceSession(String session) {
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_conversation WHERE session_id=?",
                        Integer.class,
                        session)
                == 1;
    }

    public Definition forSession(String session) {
        var rows =
                db.queryForList(
                        "SELECT definition_json FROM agent_conversation WHERE session_id=?",
                        String.class,
                        session);
        return rows.isEmpty() ? null : decode(rows.getFirst(), Definition.class);
    }

    public boolean executable(String session) {
        var definition = forSession(session);
        if (definition == null) return false;
        try {
            if (definition.model() != null) models.forBinding(definition.model());
            media(definition.speech());
            if (definition.speech() != null) {
                if (definition.speech().asr() != null
                        && definition.speech().recognition() != SpeechPolicy.Recognition.STREAMING)
                    models.forBinding(definition.speech().asr());
                if (definition.speech().tts() != null) models.forBinding(definition.speech().tts());
            }
            return true;
        } catch (RuntimeException unavailable) {
            return false;
        }
    }

    public Map<String, Object> create(
            ApiAccess.Principal caller, String idem, String id, String version) {
        return command(
                caller,
                "conversations:create",
                () -> {
                    String key = key(caller, idem),
                            fingerprint = ApiAccess.hash(id + "\n" + version);
                    var previous =
                            db.queryForList(
                                    "SELECT conversation_id,request_hash FROM agent_conversation"
                                            + " WHERE client_id=? AND idempotency_hash=?",
                                    caller.clientId(),
                                    key);
                    if (!previous.isEmpty()) {
                        if (!fingerprint.equals(previous.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return viewOwned(
                                caller, (String) previous.getFirst().get("conversation_id"));
                    }
                    var definition = require(caller.clientId(), id, version);
                    access.requireBusinessCreation(caller);
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_conversation WHERE client_id=? AND"
                                            + " status='OPEN' AND expires_at>?",
                                    Integer.class,
                                    caller.clientId(),
                                    store.now())
                            >= 128) throw new ApiProblem(429, "CONVERSATION_LIMITED");
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_conversation c JOIN"
                                        + " agent_api_session_scope s ON s.session_id=c.session_id"
                                        + " WHERE c.client_id=? AND s.tenant_hash=? AND"
                                        + " s.subject_hash=? AND c.status='OPEN' AND"
                                        + " c.expires_at>?",
                                    Integer.class,
                                    caller.clientId(),
                                    ApiAccess.hash(caller.businessTenant()),
                                    ApiAccess.hash(caller.businessSubject()),
                                    store.now())
                            >= maxOpenPerSubject)
                        throw new ApiProblem(429, "CONVERSATION_SUBJECT_LIMITED");
                    String conversation = UUID.randomUUID().toString();
                    long at = store.now(),
                            expiry = at + definition.publication().lifetimeSeconds() * 1000L;
                    var credentials =
                            store.create(
                                    UUID.randomUUID().toString(),
                                    identity(caller.clientId(), conversation, definition, expiry),
                                    definition.agent().id());
                    db.update(
                            "UPDATE agent_session SET execution_kind='CONVERSATION' WHERE"
                                    + " session_id=?",
                            credentials.session_id());
                    access.bindBusinessSession(caller, credentials.session_id());
                    db.update(
                            "INSERT INTO"
                                + " agent_conversation(conversation_id,client_id,business_tenant,business_subject,capability_id,capability_version,session_id,definition_json,idempotency_hash,request_hash,created_at,expires_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
                            conversation,
                            caller.clientId(),
                            caller.businessTenant(),
                            caller.businessSubject(),
                            id,
                            version,
                            credentials.session_id(),
                            encode(definition),
                            key,
                            fingerprint,
                            at,
                            expiry);
                    return viewOwned(caller, conversation);
                });
    }

    public Map<String, Object> owned(ApiAccess.Principal caller, String id) {
        var rows = db.queryForList("SELECT * FROM agent_conversation WHERE conversation_id=?", id);
        if (rows.isEmpty()) throw new ApiProblem(404, "CONVERSATION_NOT_FOUND");
        var row = rows.getFirst();
        if (!id.equals(row.get("conversation_id"))
                || !caller.clientId().equals(row.get("client_id")))
            throw new ApiProblem(404, "CONVERSATION_NOT_FOUND");
        access.requireBusinessScope(
                caller,
                (String) row.get("business_tenant"),
                (String) row.get("business_subject"),
                "CONVERSATION_NOT_FOUND");
        require(
                caller.clientId(),
                (String) row.get("capability_id"),
                (String) row.get("capability_version"));
        return row;
    }

    private Map<String, Object> viewOwned(ApiAccess.Principal caller, String id) {
        var row = owned(caller, id);
        String session = (String) row.get("session_id");
        return Map.of(
                "id",
                id,
                "status",
                row.get("status"),
                "expires_at",
                row.get("expires_at"),
                "capability_id",
                row.get("capability_id"),
                "capability_version",
                row.get("capability_version"),
                "event_cursor",
                db.queryForObject(
                        "SELECT server_seq FROM agent_session WHERE session_id=?",
                        Long.class,
                        session),
                "turns",
                wireRows(
                        db.queryForList(
                                "SELECT t.turn_id,t.run_id,r.status FROM agent_conversation_turn t"
                                    + " JOIN agent_run r ON r.run_id=t.run_id WHERE"
                                    + " t.conversation_id=? ORDER BY t.created_at DESC,t.turn_id"
                                    + " LIMIT 20",
                                id)));
    }

    public Map<String, Object> view(ApiAccess.Principal caller, String id) {
        return command(caller, "conversations:read", () -> viewOwned(caller, id));
    }

    private static List<Map<String, Object>> wireRows(List<Map<String, Object>> rows) {
        return rows.stream()
                .map(
                        row -> {
                            var result = new LinkedHashMap<String, Object>();
                            row.forEach((k, v) -> result.put(k.toLowerCase(Locale.ROOT), v));
                            return (Map<String, Object>) result;
                        })
                .toList();
    }

    private void open(Map<String, Object> row) {
        if (!"OPEN".equals(row.get("status"))
                || ((Number) row.get("expires_at")).longValue() <= store.now())
            throw new ApiProblem(409, "CONVERSATION_CLOSED");
    }

    public Connection connect(ApiAccess.Principal caller, String id) {
        return command(
                caller,
                "conversations:write",
                () -> {
                    var row = owned(caller, id);
                    open(row);
                    String session = (String) row.get("session_id");
                    return new Connection(id, caller, store.attachApplicationSession(session));
                });
    }

    public void disconnect(Connection connection) {
        store.detach(connection.binding());
    }

    public void renew(Connection connection) {
        command(
                connection.caller(),
                "conversations:write",
                () -> {
                    owned(connection.caller(), connection.conversationId());
                    if (!store.renewConnection(connection.binding()))
                        throw new ApiProblem(409, "STALE_CONNECTION");
                    return null;
                });
    }

    public Turn turn(
            ApiAccess.Principal caller,
            String id,
            String idem,
            String text,
            byte[] audio,
            String parent,
            Connection connection) {
        return command(
                caller,
                "conversations:write",
                () -> {
                    var row = owned(caller, id);
                    String session = (String) row.get("session_id"), key = key(caller, idem);
                    if (text == null
                            || text.length() > 4000
                            || audio != null && audio.length > 960000
                            || audio != null && !text.isEmpty()
                            || (audio == null || audio.length == 0) && text.isBlank())
                        throw new ApiProblem(400, "INVALID_INPUT");
                    String fingerprint =
                            ApiAccess.hash(
                                    text
                                            + "\n"
                                            + (audio == null
                                                    ? ""
                                                    : Base64.getEncoder().encodeToString(audio)));
                    return store.sessionTransaction(
                            session,
                            () -> {
                                var previous =
                                        db.queryForList(
                                                "SELECT * FROM agent_conversation_turn WHERE"
                                                    + " conversation_id=? AND idempotency_hash=?",
                                                id,
                                                key);
                                if (!previous.isEmpty()) {
                                    var old = previous.getFirst();
                                    if (!fingerprint.equals(old.get("request_hash")))
                                        throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                                    var run = store.run((String) old.get("run_id"));
                                    return new Turn(
                                            (String) old.get("turn_id"),
                                            run.id(),
                                            run.status(),
                                            true);
                                }
                                open(row);
                                if (db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_conversation_turn WHERE"
                                                        + " conversation_id=?",
                                                Integer.class,
                                                id)
                                        >= 512)
                                    throw new ApiProblem(429, "CONVERSATION_TURN_LIMITED");
                                expireActive(session);
                                access.admitBusinessReplacement(caller, session);
                                var definition =
                                        decode(
                                                (String) row.get("definition_json"),
                                                Definition.class);
                                if (definition.profile().maxTaskSeconds()
                                        > access.client(caller.clientId()).maxTaskSeconds())
                                    throw new ApiProblem(403, "CONVERSATION_DEADLINE_DENIED");
                                if (connection != null) access.admitSocketCommand(caller);
                                if (audio != null
                                        && (definition.speech() == null
                                                || definition.speech().asr() == null
                                                || audio.length
                                                        > definition.speech().maxInputSeconds()
                                                                * 32000
                                                || audio.length % 2 != 0))
                                    throw new ApiProblem(422, "AUDIO_INPUT_NOT_PUBLISHED");
                                var binding =
                                        connection == null
                                                ? store.attachApplicationSession(session)
                                                : connection.binding();
                                if (connection != null
                                        && (!id.equals(connection.conversationId())
                                                || !session.equals(binding.sessionId())))
                                    throw new ApiProblem(403, "CONVERSATION_DENIED");
                                try {
                                    String turn = UUID.randomUUID().toString();
                                    long sequence =
                                            db.queryForObject(
                                                            "SELECT client_seq FROM agent_session"
                                                                    + " WHERE session_id=?",
                                                            Long.class,
                                                            session)
                                                    + 1;
                                    var accepted =
                                            store.accept(
                                                    binding,
                                                    new DurableStore.Command(
                                                            turn,
                                                            sequence,
                                                            audio == null
                                                                    ? "text.submit"
                                                                    : "audio.end",
                                                            text,
                                                            "",
                                                            audio,
                                                            parent));
                                    db.update(
                                            "INSERT INTO"
                                                + " agent_conversation_turn(turn_id,conversation_id,idempotency_hash,request_hash,run_id,created_at,deadline)"
                                                + " VALUES(?,?,?,?,?,?,?)",
                                            turn,
                                            id,
                                            key,
                                            fingerprint,
                                            accepted.runId(),
                                            store.now(),
                                            store.now()
                                                    + definition.profile().maxTaskSeconds()
                                                            * 1000L);
                                    return new Turn(turn, accepted.runId(), "CREATED", false);
                                } finally {
                                    if (connection == null) store.detach(binding);
                                }
                            });
                });
    }

    private void expireActive(String session) {
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_conversation_turn t JOIN agent_run r ON"
                                + " r.run_id=t.run_id WHERE r.session_id=? AND r.status IN"
                                + " ('CREATED','RUNNING') AND t.deadline<=?",
                        Integer.class,
                        session,
                        store.now())
                > 0) store.cancelForAuthorization(session, "conversation_turn_expired");
    }

    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${agent.api.conversations-expiry-ms:1000}")
    public void expire() {
        var rows =
                db.queryForList(
                        "SELECT DISTINCT c.conversation_id,c.client_id,c.session_id,c.expires_at"
                            + " FROM agent_conversation c LEFT JOIN agent_conversation_turn t ON"
                            + " t.conversation_id=c.conversation_id LEFT JOIN agent_run r ON"
                            + " r.run_id=t.run_id WHERE c.status='OPEN' AND (c.expires_at<=? OR"
                            + " (t.deadline<=? AND r.status IN ('CREATED','RUNNING'))) LIMIT 32",
                        store.now(),
                        store.now());
        for (var row : rows)
            governance.tenant(
                    ApiAccess.tenant((String) row.get("client_id")),
                    () ->
                            store.sessionTransaction(
                                    (String) row.get("session_id"),
                                    () -> {
                                        if (((Number) row.get("expires_at")).longValue()
                                                <= store.now()) {
                                            store.revoke((String) row.get("session_id"));
                                            db.update(
                                                    "UPDATE agent_conversation SET status='EXPIRED'"
                                                            + " WHERE conversation_id=? AND"
                                                            + " status='OPEN'",
                                                    row.get("conversation_id"));
                                        } else expireActive((String) row.get("session_id"));
                                        return null;
                                    }));
    }

    public Turn audioReceipt(ApiAccess.Principal caller, String id, String idem) {
        return command(
                caller,
                "conversations:write",
                () -> {
                    owned(caller, id);
                    var rows =
                            db.queryForList(
                                    "SELECT t.turn_id,r.run_id,r.status FROM"
                                            + " agent_conversation_turn t JOIN agent_run r ON"
                                            + " r.run_id=t.run_id WHERE t.conversation_id=? AND"
                                            + " t.idempotency_hash=? AND r.input_audio IS NOT NULL",
                                    id,
                                    key(caller, idem));
                    if (rows.isEmpty())
                        rows =
                                db.queryForList(
                                        "SELECT i.turn_id,r.run_id,r.status FROM"
                                                + " agent_conversation_input i JOIN agent_run r ON"
                                                + " r.run_id=i.run_id WHERE i.conversation_id=? AND"
                                                + " i.final_idempotency_hash=? AND"
                                                + " i.status='SUBMITTED'",
                                        id,
                                        key(caller, idem));
                    if (rows.isEmpty()) throw new ApiProblem(409, "AUDIO_INPUT_NOT_ACTIVE");
                    var row = rows.getFirst();
                    return new Turn(
                            (String) row.get("turn_id"),
                            (String) row.get("run_id"),
                            (String) row.get("status"),
                            true);
                });
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.context.MemoryService memory;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.tools.ToolSettings toolSettings;

    private void requireMemoryWrite() {
        if (toolSettings == null
                || !toolSettings.enabled()
                || !toolSettings.allowWrites()
                || !toolSettings.allowed().contains("memory_put"))
            throw new ApiProblem(403, "CONVERSATION_MEMORY_DENIED");
    }

    public List<org.streamagent.domain.context.MemoryService.Memory> memories(
            ApiAccess.Principal caller, String id) {
        return command(
                caller,
                "conversations:read",
                () -> {
                    var row = owned(caller, id);
                    var definition = decode((String) row.get("definition_json"), Definition.class);
                    if (memory == null
                            || !definition.agent().allowedTools().contains("memory_search"))
                        throw new ApiProblem(403, "CONVERSATION_MEMORY_DENIED");
                    return memory.list((String) row.get("session_id"));
                });
    }

    public org.streamagent.domain.context.MemoryService.Memory putMemory(
            ApiAccess.Principal caller, String id, String key, String text, Long ttl) {
        return command(
                caller,
                "conversations:write",
                () -> {
                    var row = owned(caller, id);
                    open(row);
                    var definition = decode((String) row.get("definition_json"), Definition.class);
                    if (memory == null || !definition.agent().allowedTools().contains("memory_put"))
                        throw new ApiProblem(403, "CONVERSATION_MEMORY_DENIED");
                    requireMemoryWrite();
                    return memory.put((String) row.get("session_id"), key, text, null, ttl);
                });
    }

    public boolean deleteMemory(ApiAccess.Principal caller, String id, String key) {
        return command(
                caller,
                "conversations:write",
                () -> {
                    var row = owned(caller, id);
                    var definition = decode((String) row.get("definition_json"), Definition.class);
                    if (memory == null || !definition.agent().allowedTools().contains("memory_put"))
                        throw new ApiProblem(403, "CONVERSATION_MEMORY_DENIED");
                    requireMemoryWrite();
                    return memory.delete((String) row.get("session_id"), key);
                });
    }

    public Map<String, Object> getTurn(ApiAccess.Principal caller, String id, String turn) {
        return command(
                caller,
                "conversations:read",
                () -> {
                    owned(caller, id);
                    var rows =
                            db.queryForList(
                                    "SELECT t.turn_id,t.run_id,r.status,r.output_text FROM"
                                            + " agent_conversation_turn t JOIN agent_run r ON"
                                            + " r.run_id=t.run_id WHERE t.conversation_id=? AND"
                                            + " t.turn_id=?",
                                    id,
                                    turn);
                    if (rows.isEmpty()) throw new ApiProblem(404, "TURN_NOT_FOUND");
                    var result = new LinkedHashMap<String, Object>(wireRows(rows).getFirst());
                    var definition =
                            decode(
                                    (String) owned(caller, id).get("definition_json"),
                                    Definition.class);
                    if (definition.speech() != null && !definition.speech().text())
                        result.remove("output_text");
                    String run = (String) result.get("run_id");
                    result.put(
                            "steps",
                            wireRows(
                                    db.queryForList(
                                            "SELECT step_key,status,started_at,finished_at FROM"
                                                    + " agent_step WHERE run_id=? ORDER BY"
                                                    + " started_at,step_key",
                                            run)));
                    result.put(
                            "model_usage",
                            wireRows(
                                    db.queryForList(
                                            "SELECT"
                                                + " call_id,kind,created_at,estimated_input_tokens,actual_input_tokens,actual_output_tokens"
                                                + " FROM agent_model_usage WHERE run_id=? ORDER BY"
                                                + " created_at,call_id LIMIT 64",
                                            run)));
                    result.put(
                            "model_usage_calls",
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                    Integer.class,
                                    run));
                    result.put("media_usage_included", false);
                    return result;
                });
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.output.ApiEventNotifications eventNotifications;

    /** Advisory wakeup only, published after the native event transaction commits. */
    public void committedEvent(String session, long sequence) {
        if (eventNotifications == null) return;
        var ids =
                db.queryForList(
                        "SELECT conversation_id FROM agent_conversation WHERE session_id=?",
                        String.class,
                        session);
        if (ids.isEmpty()) return;
        String id = ids.getFirst();
        org.springframework.transaction.support.TransactionSynchronizationManager
                .registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                try {
                                    eventNotifications.committed(id, sequence);
                                } catch (RuntimeException ignored) {
                                    /* SQL replay and periodic read remain authoritative. */
                                }
                            }
                        });
    }

    public List<Map<String, Object>> speechPolicies() {
        return db.query(
                "SELECT definition_json,enabled FROM agent_conversation_speech ORDER BY"
                        + " policy_id,version LIMIT 100",
                (r, n) ->
                        Map.of(
                                "policy",
                                decode(r.getString(1), SpeechPolicy.class),
                                "enabled",
                                r.getBoolean(2)));
    }

    public void enableSpeech(String id, String version, boolean enabled, String actor) {
        store.transaction(
                () -> {
                    if (db.update(
                                    "UPDATE agent_conversation_speech SET enabled=? WHERE"
                                            + " policy_id=? AND version=?",
                                    enabled,
                                    id,
                                    version)
                            != 1) throw new ApiProblem(404, "SPEECH_POLICY_NOT_FOUND");
                    audit.record(
                            actor,
                            "",
                            "",
                            "conversation_speech_state",
                            Map.of("id", id, "version", version, "enabled", enabled));
                    return null;
                });
        if (!enabled)
            for (var row :
                    db.queryForList(
                            "SELECT conversation_id,client_id,session_id,definition_json FROM"
                                    + " agent_conversation WHERE status='OPEN'")) {
                var speech = decode((String) row.get("definition_json"), Definition.class).speech();
                if (speech != null && speech.id().equals(id) && speech.version().equals(version))
                    governance.tenant(
                            ApiAccess.tenant((String) row.get("client_id")),
                            () ->
                                    store.sessionTransaction(
                                            (String) row.get("session_id"),
                                            () -> {
                                                store.cancelForAuthorization(
                                                        (String) row.get("session_id"),
                                                        "speech_policy_disabled");
                                                db.update(
                                                        "UPDATE agent_session SET"
                                                            + " connection_epoch=connection_epoch+1,connection_lease_until=0"
                                                            + " WHERE session_id=?",
                                                        row.get("session_id"));
                                                return null;
                                            }));
            }
    }

    public Map<String, Object> cancel(ApiAccess.Principal caller, String id, String turn) {
        return command(
                caller,
                "conversations:write",
                () -> {
                    var row = owned(caller, id);
                    String session = (String) row.get("session_id");
                    return store.sessionTransaction(
                            session,
                            () -> {
                                var runs =
                                        db.queryForList(
                                                "SELECT run_id FROM agent_conversation_turn WHERE"
                                                        + " conversation_id=? AND turn_id=?",
                                                String.class,
                                                id,
                                                turn);
                                if (runs.isEmpty()) throw new ApiProblem(404, "TURN_NOT_FOUND");
                                store.cancelApplicationTurn(session, runs.getFirst());
                                return Map.of(
                                        "turn_id",
                                        turn,
                                        "status",
                                        store.run(runs.getFirst()).status());
                            });
                });
    }

    public Map<String, Object> close(ApiAccess.Principal caller, String id) {
        return command(
                caller,
                "conversations:write",
                () -> {
                    var row = owned(caller, id);
                    String session = (String) row.get("session_id");
                    return store.sessionTransaction(
                            session,
                            () -> {
                                if ("OPEN".equals(row.get("status"))) {
                                    store.revoke(session);
                                    db.update(
                                            "UPDATE agent_conversation SET status='CLOSED' WHERE"
                                                    + " conversation_id=?",
                                            id);
                                }
                                return viewOwned(caller, id);
                            });
                });
    }
}
