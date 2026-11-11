package org.streamagent.domain.access;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DatabaseClock;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.*;

/** Application-local selectors for immutable publications; a binding never grants authority. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ExecutionBindings {
    private static final long MAX_REVISION = 9007199254740991L;

    public record Binding(
            String clientId,
            String name,
            long revision,
            String capabilityId,
            String capabilityVersion,
            boolean enabled,
            long createdAt,
            long updatedAt) {}

    public record History(
            String clientId,
            String name,
            long revision,
            String capabilityId,
            String capabilityVersion,
            boolean enabled,
            long createdAt) {}

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final ExecutionDefinitions definitions;
    private final TenantGovernance governance;
    private final AdminAudit audit;

    @Value("${agent.api.multi-agent-enabled:false}")
    private boolean multiAgentEnabled;

    public ExecutionBindings(
            JdbcTemplate db,
            ApiAccess access,
            ExecutionDefinitions definitions,
            TenantGovernance governance,
            AdminAudit audit) {
        this.db = db;
        this.access = access;
        this.definitions = definitions;
        this.governance = governance;
        this.audit = audit;
    }

    public static void requireName(String name) {
        if (name == null || !name.matches("[a-z0-9][a-z0-9_.-]{0,63}"))
            throw new ApiProblem(400, "INVALID_EXECUTION_BINDING");
    }

    private Binding binding(ResultSet row, int index) throws SQLException {
        return new Binding(
                row.getString("client_id"),
                row.getString("binding_name"),
                row.getLong("revision"),
                row.getString("definition_id"),
                row.getString("definition_version"),
                row.getBoolean("enabled"),
                row.getLong("created_at"),
                row.getLong("updated_at"));
    }

    private Binding find(String client, String name, boolean lock) {
        var rows =
                db.query(
                        "SELECT * FROM agent_execution_binding WHERE client_id=? AND binding_name=?"
                                + (lock ? " FOR UPDATE" : ""),
                        this::binding,
                        client,
                        name);
        if (rows.isEmpty()) throw new ApiProblem(404, "EXECUTION_BINDING_NOT_FOUND");
        return rows.getFirst();
    }

    public Binding save(
            String clientId,
            String name,
            long expectedRevision,
            String capabilityId,
            String capabilityVersion,
            boolean enabled,
            String actor) {
        requireName(name);
        if (expectedRevision < 0 || expectedRevision >= MAX_REVISION)
            throw new ApiProblem(400, "INVALID_REVISION");
        new ExecutionDefinitions.CapabilityRef(capabilityId, capabilityVersion);
        String canonical = access.client(clientId).id();
        return governance.tenant(
                ApiAccess.tenant(canonical),
                () -> {
                    var client = access.lockedClient(canonical);
                    var rows =
                            db.query(
                                    "SELECT * FROM agent_execution_binding WHERE client_id=? AND"
                                            + " binding_name=? FOR UPDATE",
                                    this::binding,
                                    canonical,
                                    name);
                    long revision = rows.isEmpty() ? 0 : rows.getFirst().revision();
                    if (revision != expectedRevision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    // Locking reads also see commits newer than an enclosing MySQL RR snapshot.
                    if (rows.isEmpty()
                            && db.queryForList(
                                                    "SELECT binding_name FROM"
                                                            + " agent_execution_binding WHERE"
                                                            + " client_id=? FOR UPDATE",
                                                    String.class,
                                                    canonical)
                                            .size()
                                    >= 64) throw new ApiProblem(409, "EXECUTION_BINDING_LIMIT");
                    // Revoked or disabled publications must remain possible to unbind. Validation
                    // of
                    // the immutable identity still applies, but disabling cannot restore authority.
                    if (enabled)
                        definitions.requireAuthorized(client, capabilityId, capabilityVersion);
                    else definitions.definition(capabilityId, capabilityVersion, false);
                    long now = DatabaseClock.now(db), next = revision + 1;
                    if (rows.isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_execution_binding(client_id,binding_name,revision,definition_id,definition_version,enabled,created_at,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                                canonical,
                                name,
                                next,
                                capabilityId,
                                capabilityVersion,
                                enabled,
                                now,
                                now);
                    else
                        db.update(
                                "UPDATE agent_execution_binding SET"
                                    + " revision=?,definition_id=?,definition_version=?,enabled=?,updated_at=?"
                                    + " WHERE client_id=? AND binding_name=?",
                                next,
                                capabilityId,
                                capabilityVersion,
                                enabled,
                                now,
                                canonical,
                                name);
                    db.update(
                            "INSERT INTO"
                                + " agent_execution_binding_history(client_id,binding_name,revision,definition_id,definition_version,enabled,created_at)"
                                + " VALUES(?,?,?,?,?,?,?)",
                            canonical,
                            name,
                            next,
                            capabilityId,
                            capabilityVersion,
                            enabled,
                            now);
                    audit.record(
                            actor,
                            ApiAccess.tenant(canonical),
                            "",
                            "execution_binding_saved",
                            Map.of(
                                    "client_id",
                                    canonical,
                                    "binding",
                                    name,
                                    "revision",
                                    next,
                                    "capability_id",
                                    capabilityId,
                                    "capability_version",
                                    capabilityVersion,
                                    "enabled",
                                    enabled));
                    return new Binding(
                            canonical,
                            name,
                            next,
                            capabilityId,
                            capabilityVersion,
                            enabled,
                            rows.isEmpty() ? now : rows.getFirst().createdAt(),
                            now);
                });
    }

    public Binding view(String clientId, String name) {
        requireName(name);
        return find(access.client(clientId).id(), name, false);
    }

    public CatalogPage<Binding> adminPage(String clientId, int limit, String cursor) {
        CatalogPage.requireLimit(limit);
        String client = access.client(clientId).id(), scope = "execution-bindings:" + client;
        var position = CatalogPage.position(cursor, scope, 1);
        var args = new ArrayList<Object>();
        args.add(client);
        if (position != null) {
            requireName(position[0]);
            args.add(position[0]);
        }
        args.add(limit + 1);
        var rows =
                db.query(
                        "SELECT * FROM agent_execution_binding WHERE client_id=?"
                                + (position == null ? "" : " AND binding_name>?")
                                + " ORDER BY binding_name LIMIT ?",
                        this::binding,
                        args.toArray());
        return CatalogPage.of(rows, limit, value -> CatalogPage.cursor(scope, value.name()));
    }

    public CatalogPage<History> history(String clientId, String name, int limit, String cursor) {
        requireName(name);
        CatalogPage.requireLimit(limit);
        String client = access.client(clientId).id();
        find(client, name, false);
        String scope = "execution-binding-history:" + client + ":" + name;
        var position = CatalogPage.position(cursor, scope, 1);
        var args = new ArrayList<Object>();
        args.add(client);
        args.add(name);
        if (position != null) {
            try {
                if (!position[0].matches("[1-9][0-9]{0,15}")) throw new IllegalArgumentException();
                long revision = Long.parseLong(position[0]);
                if (revision > MAX_REVISION) throw new IllegalArgumentException();
                args.add(revision);
            } catch (IllegalArgumentException invalid) {
                throw new ApiProblem(400, "INVALID_PAGE_CURSOR");
            }
        }
        args.add(limit + 1);
        var rows =
                db.query(
                        "SELECT * FROM agent_execution_binding_history WHERE client_id=? AND"
                                + " binding_name=?"
                                + (position == null ? "" : " AND revision<?")
                                + " ORDER BY revision DESC LIMIT ?",
                        (r, n) ->
                                new History(
                                        r.getString("client_id"),
                                        r.getString("binding_name"),
                                        r.getLong("revision"),
                                        r.getString("definition_id"),
                                        r.getString("definition_version"),
                                        r.getBoolean("enabled"),
                                        r.getLong("created_at")),
                        args.toArray());
        return CatalogPage.of(
                rows, limit, value -> CatalogPage.cursor(scope, Long.toString(value.revision())));
    }

    public CatalogPage<Map<String, Object>> publicPage(
            ApiAccess.Client client, int limit, String cursor) {
        CatalogPage.requireLimit(limit);
        String canonical = access.client(client.id()).id(),
                scope = "execution-public-bindings:" + canonical;
        var position = CatalogPage.position(cursor, scope, 1);
        if (position != null) requireName(position[0]);
        return governance.tenant(
                ApiAccess.tenant(canonical),
                () -> {
                    var current = access.lockedClient(canonical);
                    if (!current.enabled()) throw new ApiProblem(403, "EXECUTION_DENIED");
                    var args = new ArrayList<Object>();
                    args.add(canonical);
                    if (position != null) args.add(position[0]);
                    // At most 64 selections exist per application. Filter authority before
                    // pagination.
                    var rows =
                            db.query(
                                    "SELECT * FROM agent_execution_binding WHERE client_id=? AND"
                                            + " enabled=TRUE"
                                            + (position == null ? "" : " AND binding_name>?")
                                            + " ORDER BY binding_name",
                                    this::binding,
                                    args.toArray());
                    var visible = new ArrayList<Map<String, Object>>();
                    for (var binding : rows) {
                        try {
                            var definition =
                                    definitions.requireAuthorized(
                                            current,
                                            binding.capabilityId(),
                                            binding.capabilityVersion());
                            if (definition.publication().mode()
                                            == ExecutionDefinitions.Mode.MULTI_AGENT
                                    && !multiAgentEnabled) continue;
                            visible.add(
                                    Map.of(
                                            "name",
                                            binding.name(),
                                            "revision",
                                            binding.revision(),
                                            "capability_id",
                                            binding.capabilityId(),
                                            "capability_version",
                                            binding.capabilityVersion(),
                                            "mode",
                                            definition.publication().mode().name()));
                        } catch (ApiProblem unavailable) {
                            /* A selector cannot advertise a revoked target. */
                        }
                    }
                    return CatalogPage.of(
                            visible,
                            limit,
                            value -> CatalogPage.cursor(scope, (String) value.get("name")));
                });
    }

    public ExecutionDefinitions.Definition resolve(ApiAccess.Client client, String name) {
        requireName(name);
        String canonical = access.client(client.id()).id();
        return governance.tenant(
                ApiAccess.tenant(canonical),
                () -> {
                    var current = access.lockedClient(canonical);
                    var binding = find(canonical, name, true);
                    if (!binding.enabled()) throw new ApiProblem(409, "EXECUTION_BINDING_DISABLED");
                    return definitions.requireAuthorized(
                            current, binding.capabilityId(), binding.capabilityVersion());
                });
    }
}
