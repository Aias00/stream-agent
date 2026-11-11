package org.streamagent.domain.access;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;

/**
 * Explicit trust in an application's authenticated backend, not independent proof of an end-user
 * login.
 */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApplicationDelegations {
    private static final Set<String> TASK_SCOPES = Set.of("tasks:create", "tasks:respond");

    public record Policy(
            String clientId,
            boolean enabled,
            long revision,
            int maxTtlSeconds,
            Set<String> capabilities,
            Set<String> scopes,
            Set<String> connectionIds,
            Set<String> resources) {
        public Policy(
                String clientId,
                boolean enabled,
                long revision,
                int maxTtlSeconds,
                Set<String> capabilities,
                Set<String> scopes,
                Set<String> connectionIds) {
            this(
                    clientId,
                    enabled,
                    revision,
                    maxTtlSeconds,
                    capabilities,
                    scopes,
                    connectionIds,
                    Set.of());
        }

        public Policy {
            client(clientId);
            if (revision < 0
                    || revision > 9007199254740991L
                    || maxTtlSeconds < 1
                    || maxTtlSeconds > 604800)
                throw new IllegalArgumentException("invalid delegation policy");
            capabilities = ApplicationDelegations.capabilities(capabilities);
            scopes = ApplicationDelegations.scopes(scopes);
            connectionIds = ApplicationDelegations.connections(connectionIds);
            resources = ManagedConnections.resources(resources);
            if (enabled && (capabilities.isEmpty() || !scopes.contains("tasks:create")))
                throw new IllegalArgumentException(
                        "enabled delegation policy requires capabilities and tasks:create");
        }
    }

    public record IssueRequest(
            String subject,
            Set<String> capabilities,
            Set<String> scopes,
            Set<String> resources,
            Set<String> connectionIds,
            long expiresAt) {
        public IssueRequest {
            ApplicationDelegations.subject(subject);
            capabilities = ApplicationDelegations.capabilities(capabilities);
            scopes = ApplicationDelegations.scopes(scopes);
            connectionIds = ApplicationDelegations.connections(connectionIds);
            resources = ManagedConnections.resources(resources);
            if (capabilities.isEmpty()
                    || !scopes.contains("tasks:create")
                    || expiresAt < 1
                    || expiresAt > 9007199254740991L)
                throw new IllegalArgumentException("invalid delegation request");
        }
    }

    public record Snapshot(
            String id,
            String clientId,
            String subject,
            Set<String> capabilities,
            Set<String> scopes,
            Set<String> resources,
            Map<String, Long> connections,
            long policyRevision,
            long expiresAt,
            boolean revoked,
            long createdAt) {
        public Snapshot {
            uuid(id);
            client(clientId);
            ApplicationDelegations.subject(subject);
            capabilities = ApplicationDelegations.capabilities(capabilities);
            scopes = ApplicationDelegations.scopes(scopes);
            resources = ManagedConnections.resources(resources);
            if (connections == null
                    || connections.size() > 64
                    || policyRevision < 1
                    || expiresAt < 1
                    || createdAt < 1)
                throw new IllegalArgumentException("invalid delegation snapshot");
            connections = Map.copyOf(connections);
            connections.forEach(
                    (key, revision) -> {
                        ManagedConnections.reference(key);
                        if (revision == null || revision < 1)
                            throw new IllegalArgumentException("invalid connection revision");
                    });
        }
    }

    private static void client(String value) {
        if (value == null || !value.matches("[a-zA-Z0-9_-]{1,64}"))
            throw new IllegalArgumentException("invalid client identity");
    }

    private static void subject(String value) {
        if (value == null || !value.matches("[A-Za-z0-9][A-Za-z0-9._:@/-]{0,127}"))
            throw new IllegalArgumentException("invalid external subject");
    }

    private static void uuid(String value) {
        if (value == null || !value.matches("[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}"))
            throw new ApiProblem(404, "DELEGATION_NOT_FOUND");
    }

    private static Set<String> capabilities(Set<String> values) {
        if (values == null || values.size() > 64)
            throw new IllegalArgumentException("invalid delegated capabilities");
        for (String value : values)
            if (value == null || !value.matches("[a-zA-Z0-9_.-]{1,100}@[a-zA-Z0-9_.-]{1,32}"))
                throw new IllegalArgumentException("invalid delegated capability");
        return Set.copyOf(values);
    }

    private static Set<String> scopes(Set<String> values) {
        if (values == null || !TASK_SCOPES.containsAll(values))
            throw new IllegalArgumentException("invalid delegation scopes");
        return Set.copyOf(values);
    }

    private static Set<String> connections(Set<String> values) {
        if (values == null || values.size() > 64)
            throw new IllegalArgumentException("invalid connection references");
        values.forEach(ManagedConnections::reference);
        return Set.copyOf(values);
    }

    private final JdbcTemplate db;
    private final ApiAccess access;
    private final TenantGovernance governance;
    private final AdminAudit audit;
    private final ManagedConnections managed;

    @org.springframework.beans.factory.annotation.Autowired
    private ApplicationDelegationFencing fencing;

    public ApplicationDelegations(
            JdbcTemplate db,
            ApiAccess access,
            TenantGovernance governance,
            AdminAudit audit,
            ManagedConnections managed) {
        this.db = db;
        this.access = access;
        this.governance = governance;
        this.audit = audit;
        this.managed = managed;
    }

    public Policy policy(String clientId) {
        String canonical = access.client(clientId).id();
        var rows =
                db.query(
                        "SELECT definition_json FROM agent_application_delegation_policy WHERE"
                                + " client_id=?",
                        (r, n) -> access.decode(r.getString(1), Policy.class),
                        canonical);
        return rows.isEmpty()
                ? new Policy(canonical, false, 0, 300, Set.of(), Set.of(), Set.of(), Set.of())
                : rows.getFirst();
    }

    public Policy savePolicy(Policy value, String actor) {
        String clientId = access.client(value.clientId()).id();
        return governance.tenant(
                ApiAccess.tenant(clientId),
                () -> {
                    var client = access.lockedClient(clientId);
                    var rows =
                            db.queryForList(
                                    "SELECT revision FROM agent_application_delegation_policy WHERE"
                                            + " client_id=? FOR UPDATE",
                                    clientId);
                    long revision =
                            rows.isEmpty()
                                    ? 0
                                    : ((Number) rows.getFirst().get("revision")).longValue();
                    if (value.revision() != revision)
                        throw new ApiProblem(409, "REVISION_CONFLICT");
                    if (value.enabled()) {
                        if (!client.scopes().containsAll(value.scopes()))
                            throw new ApiProblem(403, "SCOPE_DENIED");
                        requireCapabilities(clientId, value.capabilities());
                        for (String id : value.connectionIds()) managed.get(clientId, id);
                    }
                    var saved =
                            new Policy(
                                    clientId,
                                    value.enabled(),
                                    revision + 1,
                                    value.maxTtlSeconds(),
                                    value.capabilities(),
                                    value.scopes(),
                                    value.connectionIds(),
                                    value.resources());
                    long at = now();
                    if (rows.isEmpty())
                        db.update(
                                "INSERT INTO"
                                    + " agent_application_delegation_policy(client_id,revision,definition_json,updated_at)"
                                    + " VALUES(?,?,?,?)",
                                clientId,
                                saved.revision(),
                                access.encode(saved),
                                at);
                    else
                        db.update(
                                "UPDATE agent_application_delegation_policy SET"
                                        + " revision=?,definition_json=?,updated_at=? WHERE"
                                        + " client_id=?",
                                saved.revision(),
                                access.encode(saved),
                                at,
                                clientId);
                    ApplicationDelegationFencing.available(fencing, db).policy(clientId);
                    audit.record(
                            actor,
                            ApiAccess.tenant(clientId),
                            "",
                            "delegation_policy_saved",
                            Map.of(
                                    "revision",
                                    saved.revision(),
                                    "enabled",
                                    saved.enabled(),
                                    "issuer_mode",
                                    "TRUSTED_APPLICATION_BACKEND"));
                    return saved;
                });
    }

    public Map<String, Object> issue(
            ApiAccess.Principal caller, String idempotencyKey, IssueRequest request) {
        if (idempotencyKey == null || !idempotencyKey.matches("[a-zA-Z0-9_.:-]{1,128}"))
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        Objects.requireNonNull(request);
        if (!caller.businessSubject().isEmpty()
                && !caller.businessSubject().equals(request.subject()))
            throw new ApiProblem(403, "DELEGATION_SUBJECT_DENIED");
        String idempotency = ApiAccess.hash(access.scopeKey(caller, idempotencyKey)),
                fingerprint = fingerprint(request);
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "delegations:create");
                    var client = access.lockedClient(caller.clientId());
                    var previous =
                            db.queryForList(
                                    "SELECT delegation_id,request_hash,receipt_json FROM"
                                            + " agent_application_delegation WHERE client_id=? AND"
                                            + " idempotency_hash=?",
                                    client.id(),
                                    idempotency);
                    if (!previous.isEmpty()) {
                        requireScope(caller, (String) previous.getFirst().get("delegation_id"));
                        if (!fingerprint.equals(previous.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        @SuppressWarnings("unchecked")
                        Map<String, Object> receipt =
                                access.decode(
                                        (String) previous.getFirst().get("receipt_json"),
                                        Map.class);
                        return receipt;
                    }
                    for (String scope : request.scopes()) access.requireKey(caller, scope);
                    var policy = policy(client.id());
                    long at = now();
                    if (!policy.enabled()) throw new ApiProblem(403, "DELEGATION_DISABLED");
                    if (request.expiresAt() <= at
                            || request.expiresAt() > at + 1000L * policy.maxTtlSeconds())
                        throw new ApiProblem(422, "DELEGATION_EXPIRY_INVALID");
                    if (!policy.capabilities().containsAll(request.capabilities())
                            || !policy.scopes().containsAll(request.scopes())
                            || !policy.resources().containsAll(request.resources())
                            || !policy.connectionIds().containsAll(request.connectionIds()))
                        throw new ApiProblem(403, "DELEGATION_POLICY_DENIED");
                    requireCapabilities(client.id(), request.capabilities());
                    var connectionVersions = new TreeMap<String, Long>();
                    for (String id : request.connectionIds()) {
                        var connection = managed.get(client.id(), id);
                        managed.requireActive(client.id(), id, connection.revision());
                        if (!connection.resources().containsAll(request.resources()))
                            throw new ApiProblem(403, "CONNECTION_RESOURCE_DENIED");
                        connectionVersions.put(id, connection.revision());
                    }
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_application_delegation WHERE"
                                            + " client_id=? AND revoked=FALSE AND expires_at>?",
                                    Integer.class,
                                    client.id(),
                                    at)
                            >= 256) throw new ApiProblem(429, "DELEGATION_LIMITED");
                    String id = UUID.randomUUID().toString();
                    var snapshot =
                            new Snapshot(
                                    id,
                                    client.id(),
                                    request.subject(),
                                    request.capabilities(),
                                    request.scopes(),
                                    request.resources(),
                                    connectionVersions,
                                    policy.revision(),
                                    request.expiresAt(),
                                    false,
                                    at);
                    var receipt = Map.<String, Object>of("id", id, "delegation", snapshot);
                    db.update(
                            "INSERT INTO"
                                + " agent_application_delegation(delegation_id,client_id,key_id,idempotency_hash,request_hash,definition_json,receipt_json,policy_revision,expires_at,revoked,created_at,updated_at,business_tenant,business_subject)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,FALSE,?,?,?,?)",
                            id,
                            client.id(),
                            caller.keyId(),
                            idempotency,
                            fingerprint,
                            access.encode(snapshot),
                            access.encode(receipt),
                            policy.revision(),
                            snapshot.expiresAt(),
                            at,
                            at,
                            caller.businessTenant(),
                            caller.businessSubject());
                    audit.record(
                            "api:" + caller.keyId(),
                            ApiAccess.tenant(client.id()),
                            "",
                            "application_delegation_issued",
                            Map.of(
                                    "delegation_id",
                                    id,
                                    "policy_revision",
                                    policy.revision(),
                                    "expires_at",
                                    snapshot.expiresAt()));
                    return receipt;
                });
    }

    public Snapshot view(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "delegations:read");
                    requireScope(caller, id);
                    return read(caller.clientId(), id);
                });
    }

    public Snapshot revoke(ApiAccess.Principal caller, String id) {
        return governance.tenant(
                ApiAccess.tenant(caller.clientId()),
                () -> {
                    access.requireKey(caller, "delegations:revoke");
                    requireScope(caller, id);
                    var snapshot = read(caller.clientId(), id);
                    if (!snapshot.revoked()) {
                        db.update(
                                "UPDATE agent_application_delegation SET revoked=TRUE,updated_at=?"
                                        + " WHERE delegation_id=? AND client_id=?",
                                now(),
                                id,
                                caller.clientId());
                        ApplicationDelegationFencing.available(fencing, db)
                                .delegation(caller.clientId(), id);
                        audit.record(
                                "api:" + caller.keyId(),
                                ApiAccess.tenant(caller.clientId()),
                                "",
                                "application_delegation_revoked",
                                Map.of("delegation_id", id));
                    }
                    return read(caller.clientId(), id);
                });
    }

    /** Scope is durable and immutable; legacy callers never act as a cross-tenant wildcard. */
    public void requireScope(ApiAccess.Principal caller, String id) {
        uuid(id);
        var rows =
                db.queryForList(
                        "SELECT business_tenant,business_subject FROM agent_application_delegation"
                                + " WHERE delegation_id=? AND client_id=?",
                        id,
                        caller.clientId());
        if (rows.isEmpty()) throw new ApiProblem(404, "DELEGATION_NOT_FOUND");
        var row = rows.getFirst();
        access.requireBusinessScope(
                caller,
                (String) row.get("business_tenant"),
                (String) row.get("business_subject"),
                "DELEGATION_NOT_FOUND");
    }

    public Snapshot requireActive(
            String clientId, String id, String capabilityId, String version, String scope) {
        var snapshot = requireActive(clientId, id, scope);
        if (!snapshot.capabilities().contains(capabilityId + "@" + version))
            throw new ApiProblem(403, "DELEGATION_CAPABILITY_DENIED");
        return snapshot;
    }

    /** Non-locking validation only: callers retain their normal tenant/session fencing order. */
    public Snapshot requireActive(String clientId, String id, String scope) {
        var snapshot = read(clientId, id);
        var client = access.client(clientId);
        var policy = policy(clientId);
        if (!clientId.equals(client.id())
                || !client.enabled()
                || !client.scopes().containsAll(snapshot.scopes())
                || !snapshot.scopes().contains(scope)
                || snapshot.revoked()
                || snapshot.expiresAt() <= now()
                || !policy.enabled()
                || policy.revision() != snapshot.policyRevision())
            throw new ApiProblem(403, "DELEGATION_REVOKED");
        if (!policy.capabilities().containsAll(snapshot.capabilities())
                || !policy.scopes().containsAll(snapshot.scopes())
                || !policy.resources().containsAll(snapshot.resources())
                || !policy.connectionIds().containsAll(snapshot.connections().keySet()))
            throw new ApiProblem(403, "DELEGATION_POLICY_DENIED");
        requireCapabilities(clientId, snapshot.capabilities());
        for (var value : managed.requireActive(clientId, snapshot.connections()).values())
            if (!value.resources().containsAll(snapshot.resources()))
                throw new ApiProblem(403, "CONNECTION_RESOURCE_DENIED");
        return snapshot;
    }

    private Snapshot read(String clientId, String id) {
        uuid(id);
        var rows =
                db.queryForList(
                        "SELECT definition_json,revoked FROM agent_application_delegation WHERE"
                                + " delegation_id=? AND client_id=?",
                        id,
                        clientId);
        if (rows.isEmpty()) throw new ApiProblem(404, "DELEGATION_NOT_FOUND");
        var row = rows.getFirst();
        var value = access.decode((String) row.get("definition_json"), Snapshot.class);
        if (!clientId.equals(value.clientId()) || !id.equals(value.id()))
            throw new ApiProblem(404, "DELEGATION_NOT_FOUND");
        return new Snapshot(
                value.id(),
                value.clientId(),
                value.subject(),
                value.capabilities(),
                value.scopes(),
                value.resources(),
                value.connections(),
                value.policyRevision(),
                value.expiresAt(),
                Boolean.TRUE.equals(row.get("revoked")),
                value.createdAt());
    }

    private void requireCapabilities(String clientId, Set<String> capabilities) {
        if (capabilities.isEmpty()) return;
        var args = new ArrayList<Object>();
        args.add(clientId);
        var conditions = new ArrayList<String>();
        for (String ref : new TreeSet<>(capabilities)) {
            String[] parts = ref.split("@", 2);
            conditions.add("(g.definition_id=? AND g.definition_version=?)");
            args.add(parts[0]);
            args.add(parts[1]);
        }
        var rows =
                db.query(
                        "SELECT g.definition_id,g.definition_version FROM agent_execution_grant g"
                            + " JOIN agent_execution_definition d ON"
                            + " d.definition_id=g.definition_id AND d.version=g.definition_version"
                            + " WHERE g.client_id=? AND d.enabled=TRUE AND ("
                                + String.join(" OR ", conditions)
                                + ")",
                        (r, n) -> r.getString(1) + "@" + r.getString(2),
                        args.toArray());
        if (!new HashSet<>(rows).containsAll(capabilities))
            throw new ApiProblem(403, "DELEGATION_CAPABILITY_DENIED");
    }

    public static boolean sameSubjectAuthority(Snapshot first, Snapshot second) {
        return first != null
                && second != null
                && first.clientId().equals(second.clientId())
                && first.subject().equals(second.subject())
                && first.resources().equals(second.resources())
                && first.connections().equals(second.connections());
    }

    private String fingerprint(IssueRequest request) {
        var value = new LinkedHashMap<String, Object>();
        value.put("subject", request.subject());
        value.put("capabilities", new TreeSet<>(request.capabilities()));
        value.put("scopes", new TreeSet<>(request.scopes()));
        value.put("resources", new TreeSet<>(request.resources()));
        value.put("connectionIds", new TreeSet<>(request.connectionIds()));
        value.put("expiresAt", request.expiresAt());
        return ApiAccess.hash(access.encode(value));
    }

    private long now() {
        return org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
    }
}
