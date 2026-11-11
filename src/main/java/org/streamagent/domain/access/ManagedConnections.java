package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

/**
 * App-owned read-only connection authority; credentials remain in deployment secret configuration.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ManagedConnections {
    public record Connection(
            String clientId,
            String id,
            String name,
            boolean enabled,
            long revision,
            String connectorRef,
            String credentialRef,
            Set<String> operations,
            Set<String> resources) {
        public Connection {
            reference(id);
            reference(connectorRef);
            reference(credentialRef);
            if (clientId == null
                    || !clientId.matches("[a-zA-Z0-9_-]{1,64}")
                    || name == null
                    || name.isBlank()
                    || name.length() > 100
                    || revision < 0
                    || revision > 9007199254740991L)
                throw new IllegalArgumentException("invalid connection");
            operations = ManagedConnections.operations(operations);
            resources = ManagedConnections.resources(resources);
            if (operations.isEmpty())
                throw new IllegalArgumentException("connection requires operations");
        }
    }

    static void reference(String value) {
        if (value == null || !value.matches("[a-z][a-z0-9_.-]{0,63}"))
            throw new IllegalArgumentException("invalid connection reference");
    }

    static Set<String> operations(Set<String> values) {
        if (values == null || values.size() > 32)
            throw new IllegalArgumentException("invalid connection operations");
        for (String value : values)
            if (value == null || !value.matches("[a-z][a-z0-9_.-]{0,31}:(read|list|search)"))
                throw new IllegalArgumentException("invalid read-only operation");
        return Set.copyOf(values);
    }

    public static Set<String> resources(Set<String> values) {
        if (values == null || values.size() > 64)
            throw new IllegalArgumentException("invalid resource references");
        for (String value : values)
            if (value == null
                    || !value.matches("[a-z][a-z0-9_.-]{0,31}:[A-Za-z0-9][A-Za-z0-9_.:/-]{0,127}"))
                throw new IllegalArgumentException("invalid resource reference");
        return Set.copyOf(values);
    }

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final TenantGovernance governance;
    private final AdminAudit audit;
    private final ConnectionCatalog catalog;

    @org.springframework.beans.factory.annotation.Autowired
    private ApplicationDelegationFencing fencing;

    public ManagedConnections(
            JdbcTemplate db,
            ApiAccess access,
            TenantGovernance governance,
            AdminAudit audit,
            ConnectionCatalog catalog) {
        this.db = db;
        this.access = access;
        this.governance = governance;
        this.audit = audit;
        this.catalog = catalog;
    }

    public List<Map<String, Object>> catalog() {
        return catalog.publicCatalog();
    }

    public List<Connection> list(String clientId) {
        String canonical = access.client(clientId).id();
        return db.query(
                "SELECT definition_json FROM agent_managed_connection WHERE client_id=? ORDER BY"
                        + " connection_id LIMIT 64",
                (r, n) -> access.decode(r.getString(1), Connection.class),
                canonical);
    }

    public Connection get(String clientId, String id) {
        return decoded(clientId, id, row(clientId, id));
    }

    private Map<String, Object> row(String clientId, String id) {
        reference(id);
        var rows =
                db.queryForList(
                        "SELECT definition_json,catalog_hash FROM agent_managed_connection WHERE"
                                + " client_id=? AND connection_id=?",
                        clientId,
                        id);
        if (rows.isEmpty()) throw new ApiProblem(404, "CONNECTION_NOT_FOUND");
        return rows.getFirst();
    }

    private Connection decoded(String clientId, String id, Map<String, Object> row) {
        var value = access.decode((String) row.get("definition_json"), Connection.class);
        if (!clientId.equals(value.clientId()) || !id.equals(value.id()))
            throw new ApiProblem(404, "CONNECTION_NOT_FOUND");
        return value;
    }

    public Connection save(Connection value, String actor) {
        String clientId = access.client(value.clientId()).id();
        return governance.tenant(
                ApiAccess.tenant(clientId),
                () -> {
                    access.lockedClient(clientId);
                    String catalogHash =
                            value.enabled()
                                    ? catalog.authorityHash(
                                            value.connectorRef(),
                                            value.credentialRef(),
                                            value.operations())
                                    : null;
                    var existing =
                            db.queryForList(
                                    "SELECT revision FROM agent_managed_connection WHERE"
                                            + " client_id=? AND connection_id=? FOR UPDATE",
                                    clientId,
                                    value.id());
                    long revision =
                            existing.isEmpty()
                                    ? 0
                                    : ((Number) existing.getFirst().get("revision")).longValue();
                    if (value.revision() != revision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (existing.isEmpty()
                            && db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_managed_connection WHERE"
                                                    + " client_id=?",
                                            Integer.class,
                                            clientId)
                                    >= 64) throw new ApiProblem(429, "CONNECTION_LIMITED");
                    var saved =
                            new Connection(
                                    clientId,
                                    value.id(),
                                    value.name(),
                                    value.enabled(),
                                    revision + 1,
                                    value.connectorRef(),
                                    value.credentialRef(),
                                    value.operations(),
                                    value.resources());
                    long at = now();
                    if (existing.isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_managed_connection(client_id,connection_id,revision,enabled,definition_json,catalog_hash,created_at,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                                clientId,
                                value.id(),
                                saved.revision(),
                                saved.enabled(),
                                access.encode(saved),
                                catalogHash,
                                at,
                                at);
                    else
                        db.update(
                                "UPDATE agent_managed_connection SET"
                                    + " revision=?,enabled=?,definition_json=?,catalog_hash=?,updated_at=?"
                                    + " WHERE client_id=? AND connection_id=?",
                                saved.revision(),
                                saved.enabled(),
                                access.encode(saved),
                                catalogHash,
                                at,
                                clientId,
                                value.id());
                    ApplicationDelegationFencing.available(fencing, db)
                            .connection(clientId, saved.id());
                    audit.record(
                            actor,
                            ApiAccess.tenant(clientId),
                            "",
                            "managed_connection_saved",
                            Map.of(
                                    "connection_id",
                                    saved.id(),
                                    "revision",
                                    saved.revision(),
                                    "enabled",
                                    saved.enabled()));
                    return saved;
                });
    }

    /**
     * No parent/client locks here: Worker validation runs under its existing authorization fence.
     */
    public Connection requireActive(String clientId, String id, long expectedRevision) {
        return requireActive(clientId, Map.of(id, expectedRevision)).get(id);
    }

    /**
     * One durable read for a bounded frozen set; per-output authorization must not perform N
     * queries.
     */
    public Map<String, Connection> requireActive(String clientId, Map<String, Long> expected) {
        if (expected == null || expected.size() > 64)
            throw new IllegalArgumentException("invalid connection references");
        if (expected.isEmpty()) return Map.of();
        expected.keySet().forEach(ManagedConnections::reference);
        var args = new ArrayList<Object>();
        args.add(clientId);
        args.addAll(new TreeSet<>(expected.keySet()));
        var rows =
                db.queryForList(
                        "SELECT connection_id,definition_json,catalog_hash FROM"
                            + " agent_managed_connection WHERE client_id=? AND connection_id IN ("
                                + String.join(",", Collections.nCopies(expected.size(), "?"))
                                + ")",
                        args.toArray());
        if (rows.size() != expected.size()) throw new ApiProblem(404, "CONNECTION_NOT_FOUND");
        var result = new LinkedHashMap<String, Connection>();
        for (var row : rows) {
            String id = (String) row.get("connection_id");
            var value = decoded(clientId, id, row);
            if (!value.enabled() || !Objects.equals(expected.get(id), value.revision()))
                throw new ApiProblem(403, "CONNECTION_REVOKED");
            if (!Objects.equals(
                    row.get("catalog_hash"),
                    catalog.authorityHash(
                            value.connectorRef(), value.credentialRef(), value.operations())))
                throw new ApiProblem(403, "CONNECTION_CATALOG_CHANGED");
            result.put(id, value);
        }
        return Map.copyOf(result);
    }

    private long now() {
        return org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
    }
}
