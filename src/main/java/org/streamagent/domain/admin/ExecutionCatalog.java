package org.streamagent.domain.admin;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.model.ExecutionSelection.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.util.*;

/** Optimistic control-plane edits; capability publication freezes values, not live references. */
@Component
public class ExecutionCatalog {
    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TenantGovernance governance;
    private final ModelSettings models;
    private final AdminAudit audit;

    public ExecutionCatalog(
            JdbcTemplate db,
            ObjectMapper json,
            TenantGovernance governance,
            ModelSettings models,
            AdminAudit audit) {
        this.db = db;
        this.json = json;
        this.governance = governance;
        this.models = models;
        this.audit = audit;
    }

    /**
     * A Provider binding reuses the existing catalog identity and immutable publication snapshot
     * machinery.
     */
    public record ProviderBinding(
            String id,
            long revision,
            String name,
            boolean enabled,
            String providerId,
            String model) {
        public ProviderBinding {
            AgentConfiguration.validateId(id);
            AgentConfiguration.validateId(providerId);
            if (revision < 0
                    || revision == Long.MAX_VALUE
                    || name == null
                    || name.isBlank()
                    || name.length() > 100
                    || name.codePoints().anyMatch(Character::isISOControl))
                throw new IllegalArgumentException("invalid provider binding");
            if (model != null
                    && !model.isBlank()
                    && !model.matches("[A-Za-z0-9][A-Za-z0-9_./:@+\\-]{0,199}"))
                throw new IllegalArgumentException("invalid provider model");
        }
    }

    public ProviderBinding providerBindingRequest(String raw) {
        var value =
                org.streamagent.infrastructure.validation.BoundedJsonSchema.parseObject(raw, 16384);
        var fields = Set.of("id", "revision", "name", "enabled", "providerId", "model");
        value.fieldNames()
                .forEachRemaining(
                        field -> {
                            if (!fields.contains(field))
                                throw new IllegalArgumentException(
                                        "unknown provider binding field");
                        });
        if (!value.path("id").isTextual()
                || !value.path("name").isTextual()
                || !value.path("providerId").isTextual()
                || !value.path("enabled").isBoolean()
                || !value.path("revision").isIntegralNumber()
                || !value.path("revision").canConvertToLong()
                || value.has("model")
                        && !value.get("model").isNull()
                        && !value.get("model").isTextual())
            throw new IllegalArgumentException("invalid provider binding fields");
        return new ProviderBinding(
                value.get("id").textValue(),
                value.get("revision").longValue(),
                value.get("name").textValue(),
                value.get("enabled").booleanValue(),
                value.get("providerId").textValue(),
                value.path("model").isTextual() ? value.get("model").textValue() : null);
    }

    public List<ModelSettings.Provider> providers() {
        return models.providers();
    }

    private static ProviderBinding providerBinding(ModelBinding value) {
        return new ProviderBinding(
                value.id(),
                value.revision(),
                value.name(),
                value.enabled(),
                value.route(),
                value.model());
    }

    public CatalogPage<ProviderBinding> providerBindings(int limit, String cursor) {
        var page = models(limit, cursor);
        return new CatalogPage<>(
                page.items().stream().map(ExecutionCatalog::providerBinding).toList(),
                page.nextCursor());
    }

    public ProviderBinding save(ProviderBinding value, String actor) {
        String selected = value.model();
        if (value.enabled() || selected == null || selected.isBlank()) {
            var provider = models.requireProvider(value.providerId());
            if (selected == null || selected.isBlank()) selected = provider.defaultModel();
        }
        if (selected == null || selected.isBlank())
            throw new ApiProblem(422, "PROVIDER_DEFAULT_MODEL_REQUIRED");
        return providerBinding(
                save(
                        new ModelBinding(
                                value.id(),
                                value.revision(),
                                value.name(),
                                value.enabled(),
                                value.providerId(),
                                selected),
                        actor));
    }

    public List<String> routes() {
        return models.routeNames();
    }

    public List<ModelBinding> models() {
        return models(100, null).items();
    }

    public List<ExecutionProfile> profiles() {
        return profiles(100, null).items();
    }

    public CatalogPage<ModelBinding> models(int limit, String cursor) {
        return list("MODEL", ModelBinding.class, limit, cursor, ModelBinding::id);
    }

    public CatalogPage<ExecutionProfile> profiles(int limit, String cursor) {
        return list("PROFILE", ExecutionProfile.class, limit, cursor, ExecutionProfile::id);
    }

    public ModelBinding model(String id) {
        return get("MODEL", id, ModelBinding.class);
    }

    public ExecutionProfile profile(String id) {
        return get("PROFILE", id, ExecutionProfile.class);
    }

    private <T> T get(String kind, String id, Class<T> type) {
        var rows =
                db.query(
                        "SELECT config_json FROM agent_execution_catalog WHERE kind=? AND"
                                + " config_id=?",
                        (r, n) -> decode(r.getString(1), type),
                        kind,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "EXECUTION_CONFIG_NOT_FOUND");
        return rows.getFirst();
    }

    private <T> CatalogPage<T> list(
            String kind,
            Class<T> type,
            int limit,
            String cursor,
            java.util.function.Function<T, String> id) {
        CatalogPage.requireLimit(limit);
        String scope = "catalog:" + kind;
        var position = CatalogPage.position(cursor, scope, 1);
        var args = new ArrayList<Object>();
        args.add(kind);
        if (position != null) args.add(position[0]);
        args.add(limit + 1);
        var rows =
                db.query(
                        "SELECT config_json FROM agent_execution_catalog WHERE kind=?"
                                + (position == null ? "" : " AND config_id>?")
                                + " ORDER BY config_id LIMIT ?",
                        (r, n) -> decode(r.getString(1), type),
                        args.toArray());
        return CatalogPage.of(rows, limit, value -> CatalogPage.cursor(scope, id.apply(value)));
    }

    private <T> T decode(String value, Class<T> type) {
        try {
            return json.readValue(value, type);
        } catch (Exception invalid) {
            throw new IllegalStateException("invalid stored execution configuration");
        }
    }

    public ModelBinding save(ModelBinding value, String actor) {
        if (value.enabled() && !models.routeNames().contains(value.route()))
            throw new ApiProblem(400, "MODEL_ROUTE_NOT_CONFIGURED");
        return save(
                "MODEL",
                value.id(),
                value.revision(),
                new ModelBinding(
                        value.id(),
                        value.revision() + 1,
                        value.name(),
                        value.enabled(),
                        value.route(),
                        value.model()),
                actor);
    }

    public ExecutionProfile save(ExecutionProfile value, String actor) {
        return save(
                "PROFILE",
                value.id(),
                value.revision(),
                new ExecutionProfile(
                        value.id(),
                        value.revision() + 1,
                        value.name(),
                        value.enabled(),
                        value.maxTaskSeconds(),
                        value.generationSeconds(),
                        value.firstResponseSeconds(),
                        value.idleSeconds(),
                        value.maxInputTokens(),
                        value.maxOutputTokens(),
                        value.maxRunTokens()),
                actor);
    }

    private <T> T save(String kind, String id, long revision, T value, String actor) {
        return governance.tenant(
                "api-control:catalog",
                () -> {
                    var rows =
                            db.queryForList(
                                    "SELECT revision FROM agent_execution_catalog WHERE kind=? AND"
                                            + " config_id=? FOR UPDATE",
                                    Long.class,
                                    kind,
                                    id);
                    if ((rows.isEmpty() ? 0 : rows.getFirst()) != revision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    String body;
                    try {
                        body = json.writeValueAsString(value);
                    } catch (Exception invalid) {
                        throw new IllegalArgumentException("invalid execution configuration");
                    }
                    if (rows.isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_execution_catalog(kind,config_id,revision,config_json,updated_at)"
                                    + " VALUES(?,?,?,?,?)",
                                kind,
                                id,
                                revision + 1,
                                body,
                                DatabaseClock.now(db));
                    else
                        db.update(
                                "UPDATE agent_execution_catalog SET"
                                        + " revision=?,config_json=?,updated_at=? WHERE kind=? AND"
                                        + " config_id=?",
                                revision + 1,
                                body,
                                DatabaseClock.now(db),
                                kind,
                                id);
                    audit.record(
                            actor,
                            "",
                            "",
                            "execution_config_saved",
                            Map.of("kind", kind, "id", id, "revision", revision + 1));
                    return value;
                });
    }

    public void requireEnabled(ModelBinding model, ExecutionProfile profile) {
        if (model != null && !model(model.id()).enabled()
                || profile != null && !profile(profile.id()).enabled())
            throw new ApiProblem(403, "EXECUTION_CONFIG_DISABLED");
    }
}
