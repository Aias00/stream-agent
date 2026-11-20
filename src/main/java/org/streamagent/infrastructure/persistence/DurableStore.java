package org.streamagent.infrastructure.persistence;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.execution.RecoveryDecisions;
import org.streamagent.domain.execution.RecoveryDecisions.*;
import org.streamagent.domain.model.Models;
import org.streamagent.proto.ServerEvent;

import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.function.Supplier;

@Component
public class DurableStore {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.execution.ExecutionAdmissions businessAdmissions;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.bootstrap.deployment.LocalExecutionGuard localExecutionGuard;

    public long executionFloor() {
        return localExecutionGuard == null ? 0 : localExecutionGuard.floor();
    }

    private String executionBoundary(String alias) {
        return executionFloor() == 0
                ? ""
                : " AND " + alias + "created_at>" + executionFloor() + " ";
    }

    public record Credentials(
            String session_id, String resume_token, String client_stream_id, String agent_id) {
        public Credentials(String session, String token, String stream) {
            this(session, token, stream, "default");
        }
    }

    public record Binding(
            String sessionId, long epoch, long expected, long highWater, long floor) {}

    public record Command(
            String id,
            long seq,
            String type,
            String text,
            String target,
            byte[] audio,
            String traceParent) {
        public Command(String id, long seq, String type, String text, String target, byte[] audio) {
            this(id, seq, type, text, target, audio, "");
        }
    }

    public record Accepted(String runId, long expected, boolean duplicate) {}

    public enum CapacityWaitResult {
        DEFERRED,
        UNSAFE,
        FENCED,
        EXPIRED
    }

    public record Run(
            String id,
            String sessionId,
            String commandId,
            String status,
            String text,
            byte[] audio,
            String output,
            long epoch,
            String owner,
            long lease,
            long createdAt,
            long startedAt) {
        public Run(
                String id,
                String sessionId,
                String commandId,
                String status,
                String text,
                byte[] audio,
                String output,
                long epoch,
                String owner,
                long lease) {
            this(id, sessionId, commandId, status, text, audio, output, epoch, owner, lease, 0, 0);
        }
    }

    public static class ProtocolException extends RuntimeException {
        public final String code;
        public final long expected;

        public ProtocolException(String code, long expected) {
            super(code);
            this.code = code;
            this.expected = expected;
        }
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.SessionSecurity security;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.security.TenantGovernance governance;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.admin.AgentConfiguration agents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.observability.ExecutionTelemetry telemetry;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.observability.WorkerObservations observations;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<org.streamagent.domain.access.ApiTasks>
            apiTasks;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.access.ApiTaskEvents>
            apiEvents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.execution.WorkerNotifications workerNotifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.execution.WorkflowNotifications workflowNotifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.infrastructure.output.ApiEventNotifications>
            nativeChannelHints;

    private final class TransactionSequences
            implements org.springframework.transaction.support.TransactionSynchronization {
        final Map<String, long[]> sessions = new HashMap<>();
        final Set<String> changed = new HashSet<>();

        @Override
        public void afterCommit() {
            var hints = nativeChannelHints == null ? null : nativeChannelHints.getIfAvailable();
            if (hints != null)
                for (String id : changed) {
                    var state = sessions.get(id);
                    if (state != null && state[2] == 0)
                        try {
                            hints.committed(id, state[0]);
                        } catch (RuntimeException ignored) {
                            /* Advisory hints never invalidate a committed input. */
                        }
                }
        }

        DurableStore owner() {
            return DurableStore.this;
        }
    }

    private TransactionSequences sequences() {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isSynchronizationActive()) return null;
        for (var sync :
                org.springframework.transaction.support.TransactionSynchronizationManager
                        .getSynchronizations())
            if (sync instanceof DurableStore.TransactionSequences values && values.owner() == this)
                return values;
        var values = new TransactionSequences();
        org.springframework.transaction.support.TransactionSynchronizationManager
                .registerSynchronization(values);
        return values;
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.routing.ConversationPreflight>
            chatPreflight;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.security.AccountWorkItems>
            accountWorkItems;

    private final JdbcTemplate db;
    private final TransactionTemplate tx;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    private final ObjectMapper json;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.outbox.enabled:${agent.kafka.enabled:false}}")
    private boolean outboxEnabled = true;

    @org.springframework.beans.factory.annotation.Value(
            "${agent.outbox.discard-unpublished-when-disabled:false}")
    private boolean discardUnpublishedWhenDisabled;

    public DurableStore(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json) {
        this.db = db;
        this.tx = tx;
        this.json = json;
    }

    public <T> T transaction(Supplier<T> work) {
        boolean outer =
                !org.springframework.transaction.support.TransactionSynchronizationManager
                        .isActualTransactionActive();
        return org.streamagent.infrastructure.observability.WorkerObservations.measure(
                observations,
                org.streamagent.infrastructure.observability.WorkerObservations.Stage.TRANSACTION,
                () ->
                        tx.execute(
                                status -> {
                                    if (outer && observations != null)
                                        org.springframework.transaction.support
                                                .TransactionSynchronizationManager
                                                .registerSynchronization(
                                                        new org.springframework.transaction.support
                                                                .TransactionSynchronization() {
                                                            long commitStart;

                                                            @Override
                                                            public void beforeCommit(
                                                                    boolean readOnly) {
                                                                commitStart = System.nanoTime();
                                                            }

                                                            @Override
                                                            public void afterCompletion(
                                                                    int completion) {
                                                                if (commitStart != 0)
                                                                    observations.record(
                                                                            org.streamagent
                                                                                    .infrastructure
                                                                                    .observability
                                                                                    .WorkerObservations
                                                                                    .Stage.COMMIT,
                                                                            System.nanoTime()
                                                                                    - commitStart,
                                                                            completion
                                                                                    != STATUS_COMMITTED);
                                                            }
                                                        });
                                    return org.streamagent.infrastructure.observability
                                            .WorkerObservations.measure(
                                            observations,
                                            org.streamagent.infrastructure.observability
                                                    .WorkerObservations.Stage.TRANSACTION_BODY,
                                            work);
                                }));
    }

    public <T> T sessionTransaction(String session, Supplier<T> work) {
        return transaction(
                () -> {
                    lock(session);
                    return work.get();
                });
    }

    public long now() {
        return org.streamagent.infrastructure.persistence.DatabaseClock.now(db);
    }

    public Credentials create(
            String stream, org.streamagent.domain.security.SessionSecurity.Identity identity) {
        return create(stream, identity, null);
    }

    public Credentials create(
            String stream,
            org.streamagent.domain.security.SessionSecurity.Identity identity,
            String agentId) {
        java.util.function.Supplier<Credentials> create =
                () ->
                        transaction(
                                () -> {
                                    if (security != null) security.requireCurrentIdentity(identity);
                                    String selected = selectAgent(identity, agentId);
                                    var credentials = createSession(stream, selected);
                                    if (security != null)
                                        security.bind(credentials.session_id(), identity);
                                    var preflight =
                                            chatPreflight == null
                                                    ? null
                                                    : chatPreflight.getIfAvailable();
                                    if (preflight != null)
                                        preflight.register(
                                                credentials.session_id(),
                                                agentId == null || agentId.isBlank());
                                    return credentials;
                                });
        return governance != null && security != null && security.enabled()
                ? governance.tenant(identity.tenant(), create)
                : create.get();
    }

    public Credentials create(String stream) {
        if (security != null && security.enabled())
            throw org.streamagent.domain.security.SessionSecurity.denied();
        return create(stream, security == null ? null : security.verify(null), null);
    }

    private String selectAgent(
            org.streamagent.domain.security.SessionSecurity.Identity identity, String requested) {
        String selected = requested;
        if (selected == null && agents != null) {
            var allowed =
                    agents.list().stream()
                            .filter(a -> security == null || security.allowsAgent(identity, a.id()))
                            .toList();
            if (allowed.isEmpty()) throw new ProtocolException("agent_forbidden", 0);
            selected =
                    allowed.stream()
                            .filter(a -> a.enabled())
                            .map(a -> a.id())
                            .findFirst()
                            .orElseThrow(() -> new ProtocolException("agent_disabled", 0));
        }
        if (selected == null) selected = "default";
        org.streamagent.domain.admin.AgentConfiguration.validateId(selected);
        if (security != null && !security.allowsAgent(identity, selected))
            throw new ProtocolException("agent_forbidden", 0);
        if (agents != null) agents.requireEnabled(selected);
        return selected;
    }

    private Credentials createSession(String stream, String agentId) {
        if (stream == null || !stream.matches("[A-Za-z0-9_-]{1,64}"))
            throw new ProtocolException("invalid_client_stream", 0);
        String id = UUID.randomUUID().toString(),
                token = UUID.randomUUID() + "-" + UUID.randomUUID();
        db.update(
                "INSERT INTO"
                    + " agent_session(session_id,token_hash,client_stream_id,agent_id,created_at)"
                    + " VALUES(?,?,?,?,?)",
                id,
                hash(token.getBytes(StandardCharsets.UTF_8)),
                stream,
                agentId,
                now());
        return new Credentials(id, token, stream, agentId);
    }

    public void revoke(String session) {
        sessionTransaction(
                session,
                () -> {
                    for (var row :
                            db.queryForList(
                                    "SELECT run_id FROM agent_run WHERE session_id=? AND status IN"
                                            + " ('CREATED','RUNNING')",
                                    session))
                        cancelRun(session, (String) row.get("run_id"), "session_revoked");
                    db.update(
                            "UPDATE agent_session SET"
                                + " identity_expires_at=-1,token_hash='',connection_epoch=connection_epoch+1,connection_lease_until=0"
                                + " WHERE session_id=?",
                            session);
                    return null;
                });
    }

    private Map<String, Object> lock(String session) {
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_session WHERE session_id=? FOR UPDATE", session);
        if (rows.isEmpty()) throw new ProtocolException("session_not_found", 0);
        var row = rows.getFirst();
        var values = sequences();
        if (values != null)
            values.sessions.put(
                    session,
                    new long[] {
                        number(row, "server_seq"),
                        number(row, "business_seq"),
                        "API".equals(row.get("execution_kind"))
                                ? 1
                                : "CONVERSATION".equals(row.get("execution_kind")) ? 2 : 0
                    });
        return row;
    }

    private long number(Map<String, Object> row, String key) {
        return ((Number) row.get(key)).longValue();
    }

    private void requireBinding(Map<String, Object> row, Binding binding, long expected) {
        if (number(row, "connection_epoch") != binding.epoch()
                || governance != null
                        && governance.enabled()
                        && number(row, "connection_lease_until") <= now())
            throw new ProtocolException("stale_connection", expected);
    }

    public void authenticate(String session, String token, String stream) {
        if (security != null) security.identity(session);
        authenticateCapability(session, token, stream);
    }

    private void authenticateCapability(String session, String token, String stream) {
        var rows =
                db.queryForList(
                        "SELECT token_hash,client_stream_id FROM agent_session WHERE session_id=?",
                        session);
        if (rows.isEmpty()
                || !MessageDigest.isEqual(
                        String.valueOf(rows.getFirst().get("token_hash"))
                                .getBytes(StandardCharsets.UTF_8),
                        hash(token.getBytes(StandardCharsets.UTF_8))
                                .getBytes(StandardCharsets.UTF_8))
                || !Objects.equals(stream, rows.getFirst().get("client_stream_id")))
            throw new ProtocolException("unauthorized", 0);
    }

    /** For owner migration only: caller JWT ownership must be checked before this capability. */
    public void authenticateOwnerCapability(String session, String token, String stream) {
        authenticateCapability(session, token, stream);
    }

    public void refreshIdentity(
            String session,
            String token,
            String stream,
            org.streamagent.domain.security.SessionSecurity.Identity identity) {
        java.util.function.Supplier<Void> refresh =
                () ->
                        sessionTransaction(
                                session,
                                () -> {
                                    authenticateCapability(session, token, stream);
                                    var row = lock(session);
                                    if (number(row, "identity_expires_at") < 0
                                            || !identity.tenant().equals(row.get("tenant_id"))
                                            || !identity.user().equals(row.get("user_id")))
                                        throw org.streamagent.domain.security.SessionSecurity
                                                .denied();
                                    try {
                                        var previous =
                                                json.readValue(
                                                        (String) row.get("identity_json"),
                                                        org.streamagent.domain.security
                                                                .SessionSecurity.Identity.class);
                                        if (!identity.permissions()
                                                .containsAll(previous.permissions())) {
                                            for (var active :
                                                    db.queryForList(
                                                            "SELECT run_id FROM agent_run WHERE"
                                                                    + " session_id=? AND status IN"
                                                                    + " ('CREATED','RUNNING')",
                                                            session))
                                                cancelRun(
                                                        session,
                                                        (String) active.get("run_id"),
                                                        "permissions_changed");
                                        }
                                    } catch (java.io.IOException ex) {
                                        throw org.streamagent.domain.security.SessionSecurity
                                                .denied();
                                    }
                                    security.bind(session, identity);
                                    db.update(
                                            "UPDATE agent_session SET"
                                                + " connection_epoch=connection_epoch+1,connection_lease_until=0"
                                                + " WHERE session_id=?",
                                            session);
                                    return null;
                                });
        if (governance == null) refresh.get();
        else governance.session(session, refresh);
    }

    /**
     * Internal application facade only: caller has verified durable application ownership. No
     * restore token is returned.
     */
    public Binding attachApplicationSession(String session) {
        if (security == null || !security.enabled())
            throw new IllegalStateException("application conversation requires authentication");
        return governance.session(
                session,
                () ->
                        sessionTransaction(
                                session,
                                () -> {
                                    if (!"CONVERSATION"
                                            .equals(
                                                    db.queryForObject(
                                                            "SELECT execution_kind FROM"
                                                                    + " agent_session WHERE"
                                                                    + " session_id=?",
                                                            String.class,
                                                            session)))
                                        throw new ProtocolException("unauthorized", 0);
                                    security.require(session, "runs:execute");
                                    long at = now();
                                    governance.checkConnectionAdmission(session, at);
                                    db.update(
                                            "UPDATE agent_session SET"
                                                + " connection_epoch=connection_epoch+1,connection_lease_until=?"
                                                + " WHERE session_id=?",
                                            at + governance.connectionLeaseMs(),
                                            session);
                                    var row = lock(session);
                                    return new Binding(
                                            session,
                                            number(row, "connection_epoch"),
                                            number(row, "client_seq") + 1,
                                            number(row, "server_seq"),
                                            number(row, "event_floor"));
                                }));
    }

    public void cancelApplicationTurn(String session, String run) {
        sessionTransaction(
                session,
                () -> {
                    security.require(session, "runs:cancel");
                    var found = run(run);
                    if (found == null || !session.equals(found.sessionId()))
                        throw new ProtocolException("run_not_found", 0);
                    cancelRun(session, run, "application_cancel");
                    return null;
                });
    }

    public Binding attach(String session, String token, String stream, long cursor) {
        java.util.function.Supplier<Binding> attach =
                () ->
                        transaction(
                                () -> {
                                    var row = lock(session);
                                    authenticate(session, token, stream);
                                    if (security != null) security.require(session, "runs:read");
                                    long high = number(row, "server_seq");
                                    if (cursor < 0 || cursor > high)
                                        throw new ProtocolException("invalid_server_cursor", 0);
                                    long epoch = number(row, "connection_epoch") + 1;
                                    long until = 0;
                                    if (governance != null && governance.enabled()) {
                                        long at = now();
                                        governance.checkConnectionAdmission(session, at);
                                        until = at + governance.connectionLeaseMs();
                                    }
                                    db.update(
                                            "UPDATE agent_session SET"
                                                    + " connection_epoch=?,connection_lease_until=?"
                                                    + " WHERE session_id=?",
                                            epoch,
                                            until,
                                            session);
                                    return new Binding(
                                            session,
                                            epoch,
                                            number(row, "client_seq") + 1,
                                            high,
                                            number(row, "event_floor"));
                                });
        return governance == null ? attach.get() : governance.session(session, attach);
    }

    public boolean owns(Binding binding) {
        if (security != null && security.enabled()) {
            try {
                security.require(binding.sessionId(), "runs:read");
            } catch (ProtocolException ex) {
                return false;
            }
        }
        if (governance != null && governance.enabled())
            return db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE session_id=? AND"
                                    + " connection_epoch=? AND connection_lease_until>?",
                            Integer.class,
                            binding.sessionId(),
                            binding.epoch(),
                            now())
                    == 1;
        return db.queryForObject(
                        "SELECT connection_epoch FROM agent_session WHERE session_id=?",
                        Long.class,
                        binding.sessionId())
                == binding.epoch();
    }

    public long connectionRenewMs() {
        return governance == null || !governance.enabled()
                ? Long.MAX_VALUE
                : governance.connectionLeaseMs() / 3;
    }

    public record ConnectionCheckpoint(
            long highWater, long validUntil, long readStartedAtNanos, boolean renewed) {
        public ConnectionCheckpoint(long highWater, long validUntil) {
            this(highWater, validUntil, 0, false);
        }

        public ConnectionCheckpoint(long highWater, long validUntil, long readStartedAtNanos) {
            this(highWater, validUntil, readStartedAtNanos, false);
        }
    }

    /**
     * Timed replay only: admission already verified the identity; every authorization revocation
     * fences its epoch. Command transactions still perform full identity and policy checks. Never
     * renew an expired or replaced lease.
     */
    public Map<Binding, ConnectionCheckpoint> connectionCheckpoints(
            Collection<Binding> bindings, Collection<Binding> renew) {
        if (bindings.size() > 512 || renew.size() > 512 || !bindings.containsAll(renew))
            throw new IllegalArgumentException("invalid checkpoint batch");
        if (bindings.isEmpty()) return Map.of();
        var ids = new TreeSet<String>();
        for (var binding : bindings) ids.add(binding.sessionId());
        var renewing = new TreeMap<String, Long>();
        for (var binding : renew) renewing.merge(binding.sessionId(), binding.epoch(), Math::max);
        java.util.function.Function<Map<String, Long>, Map<Binding, ConnectionCheckpoint>> read =
                approved -> {
                    boolean leased = connectionRenewMs() != Long.MAX_VALUE;
                    boolean authenticated = security != null && security.enabled();
                    if (leased && !approved.isEmpty())
                        db.queryForList(
                                "SELECT session_id FROM agent_session WHERE session_id IN ("
                                        + String.join(
                                                ",", Collections.nCopies(approved.size(), "?"))
                                        + ") ORDER BY session_id FOR UPDATE",
                                String.class,
                                approved.keySet().toArray());
                    if (leased && !approved.isEmpty()) {
                        long at = now();
                        var args = new ArrayList<Object>();
                        args.add(at + governance.connectionLeaseMs());
                        args.add(at);
                        args.addAll(approved.keySet());
                        for (var entry : approved.entrySet()) {
                            args.add(entry.getKey());
                            args.add(entry.getValue());
                        }
                        if (authenticated) args.add(at);
                        db.update(
                                "UPDATE agent_session SET connection_lease_until=? WHERE"
                                        + " connection_lease_until>? AND session_id IN ("
                                        + String.join(
                                                ",", Collections.nCopies(approved.size(), "?"))
                                        + ") AND connection_epoch=CASE session_id "
                                        + "WHEN ? THEN ? ".repeat(approved.size())
                                        + "ELSE -1 END"
                                        + (authenticated ? " AND identity_expires_at>?" : ""),
                                args.toArray());
                    }
                    // Renewal/quota lock waits precede the authoritative snapshot and do not age
                    // it.
                    long readStartedAtNanos = System.nanoTime();
                    var rows =
                            db.queryForList(
                                    "SELECT"
                                        + " session_id,connection_epoch,connection_lease_until,server_seq,identity_expires_at"
                                        + " FROM agent_session WHERE session_id IN ("
                                            + String.join(",", Collections.nCopies(ids.size(), "?"))
                                            + ")",
                                    ids.toArray());
                    long checkedAt = now();
                    var indexed = new HashMap<String, Map<String, Object>>();
                    for (var row : rows) indexed.put((String) row.get("session_id"), row);
                    var result = new HashMap<Binding, ConnectionCheckpoint>();
                    for (var binding : bindings) {
                        var row = indexed.get(binding.sessionId());
                        if (row == null || number(row, "connection_epoch") != binding.epoch())
                            continue;
                        long until =
                                leased ? number(row, "connection_lease_until") : Long.MAX_VALUE;
                        if (authenticated)
                            until = Math.min(until, number(row, "identity_expires_at"));
                        if (until <= checkedAt) continue;
                        result.put(
                                binding,
                                new ConnectionCheckpoint(
                                        number(row, "server_seq"),
                                        until,
                                        readStartedAtNanos,
                                        leased && approved.containsKey(binding.sessionId())));
                    }
                    return Map.copyOf(result);
                };
        if (renewing.isEmpty() || connectionRenewMs() == Long.MAX_VALUE)
            return read.apply(Map.of());
        var owners =
                db.queryForList(
                        "SELECT session_id,tenant_id FROM agent_session WHERE session_id IN ("
                                + String.join(",", Collections.nCopies(renewing.size(), "?"))
                                + ")",
                        renewing.keySet().toArray());
        var tenants = new TreeSet<String>();
        var sessionTenants = new HashMap<String, String>();
        for (var row : owners) {
            String tenant = (String) row.get("tenant_id");
            tenants.add(tenant);
            sessionTenants.put((String) row.get("session_id"), tenant);
        }
        if (tenants.isEmpty()) return Map.of();
        return governance.withRenewableTenants(
                tenants,
                locked -> {
                    var approved = new TreeMap<>(renewing);
                    approved.keySet()
                            .removeIf(
                                    session -> {
                                        String tenant = sessionTenants.get(session);
                                        return tenant == null || !locked.contains(tenant);
                                    });
                    return read.apply(approved);
                });
    }

    public boolean renewConnection(Binding binding) {
        if (governance == null || !governance.enabled()) return true;
        return governance.session(
                binding.sessionId(),
                () ->
                        sessionTransaction(
                                binding.sessionId(),
                                () -> {
                                    long at = now();
                                    if (!owns(binding)) return false;
                                    return db.update(
                                                    "UPDATE agent_session SET"
                                                        + " connection_lease_until=? WHERE"
                                                        + " session_id=? AND connection_epoch=? AND"
                                                        + " connection_lease_until>?",
                                                    at + governance.connectionLeaseMs(),
                                                    binding.sessionId(),
                                                    binding.epoch(),
                                                    at)
                                            == 1;
                                }));
    }

    public void detach(Binding binding) {
        if (governance != null && governance.enabled())
            db.update(
                    "UPDATE agent_session SET connection_lease_until=0 WHERE session_id=? AND"
                            + " connection_epoch=?",
                    binding.sessionId(),
                    binding.epoch());
    }

    public Accepted accept(Binding b, Command c) {
        return accept(b, c, null);
    }

    public Accepted accept(
            Binding b, Command c, org.streamagent.domain.security.SessionSecurity.Identity caller) {
        return acceptInternal(b, c, caller, false);
    }

    /**
     * Independent producer sequence; session input order is allocated under the same lock as
     * acceptance.
     */
    public Accepted acceptChannel(
            String session,
            String channel,
            String device,
            long deviceEpoch,
            Command input,
            org.streamagent.domain.security.SessionSecurity.Identity caller) {
        if (security == null || !security.enabled() || caller == null)
            throw org.streamagent.domain.security.SessionSecurity.denied();
        try (var scope = security.openAccountCaller(session, caller)) {
            Supplier<Accepted> operation =
                    () ->
                            sessionTransaction(
                                    session,
                                    () -> {
                                        security.requireCaller(
                                                session,
                                                caller,
                                                input.type().equals("interrupt")
                                                        ? "runs:cancel"
                                                        : "runs:execute",
                                                true);
                                        var rows =
                                                db.queryForList(
                                                        "SELECT connection_epoch,input_seq,enabled"
                                                            + " FROM agent_conversation_device"
                                                            + " WHERE session_id=? AND channel_id=?"
                                                            + " AND device_id=? FOR UPDATE",
                                                        session,
                                                        channel,
                                                        device);
                                        if (rows.isEmpty()
                                                || !(Boolean.TRUE.equals(
                                                                rows.getFirst().get("enabled"))
                                                        || rows.getFirst().get("enabled")
                                                                        instanceof Number active
                                                                && active.intValue() != 0)
                                                || ((Number)
                                                                        rows.getFirst()
                                                                                .get(
                                                                                        "connection_epoch"))
                                                                .longValue()
                                                        != deviceEpoch)
                                            throw new ProtocolException(
                                                    "stale_channel_connection", 0);
                                        long next =
                                                ((Number) rows.getFirst().get("input_seq"))
                                                                .longValue()
                                                        + 1;
                                        var replay =
                                                db.queryForList(
                                                        "SELECT client_seq FROM"
                                                            + " agent_conversation_receipt WHERE"
                                                            + " session_id=? AND channel_id=? AND"
                                                            + " device_id=? AND command_id=?",
                                                        session,
                                                        channel,
                                                        device,
                                                        input.id());
                                        if (!replay.isEmpty()) {
                                            if (((Number) replay.getFirst().get("client_seq"))
                                                            .longValue()
                                                    != input.seq())
                                                throw new ProtocolException(
                                                        "command_conflict", next);
                                        } else if (input.seq() != next)
                                            throw new ProtocolException(
                                                    "channel_sequence_conflict", next);
                                        var result =
                                                acceptInternal(
                                                        new Binding(session, 0, 0, 0, 0),
                                                        input,
                                                        caller,
                                                        true);
                                        if (replay.isEmpty()) {
                                            db.update(
                                                    "INSERT INTO"
                                                        + " agent_conversation_receipt(session_id,channel_id,device_id,client_seq,command_id)"
                                                        + " VALUES(?,?,?,?,?)",
                                                    session,
                                                    channel,
                                                    device,
                                                    input.seq(),
                                                    input.id());
                                            db.update(
                                                    "UPDATE agent_conversation_device SET"
                                                            + " input_seq=?,updated_at=? WHERE"
                                                            + " session_id=? AND channel_id=? AND"
                                                            + " device_id=?",
                                                    input.seq(),
                                                    now(),
                                                    session,
                                                    channel,
                                                    device);
                                            next = input.seq() + 1;
                                            if (!result.duplicate())
                                                db.update(
                                                        "INSERT INTO"
                                                            + " agent_conversation_channel_input(command_id,session_id,channel_id,device_id,client_seq,created_at)"
                                                            + " VALUES(?,?,?,?,?,?)",
                                                        input.id(),
                                                        session,
                                                        channel,
                                                        device,
                                                        input.seq(),
                                                        now());
                                        }
                                        return new Accepted(
                                                result.runId(), next, result.duplicate());
                                    });
            return governance == null ? operation.get() : governance.session(session, operation);
        }
    }

    private Accepted acceptInternal(
            Binding b,
            Command submitted,
            org.streamagent.domain.security.SessionSecurity.Identity caller,
            boolean channelInput) {
        if (localExecutionGuard != null && !"interrupt".equals(submitted.type()))
            localExecutionGuard.requireAdmission();
        if (submitted.id() == null
                || !submitted.id().matches("[A-Za-z0-9_-]{1,64}")
                || submitted.seq() < 1) throw new ProtocolException("invalid_command", 0);
        java.util.function.Supplier<Accepted> accept =
                () ->
                        transaction(
                                () -> {
                                    var session = lock(b.sessionId());
                                    long expected = number(session, "client_seq") + 1;
                                    Command c = submitted;
                                    if (channelInput) {
                                        var old =
                                                db.queryForList(
                                                        "SELECT client_seq FROM agent_command WHERE"
                                                                + " command_id=? AND session_id=?",
                                                        submitted.id(),
                                                        b.sessionId());
                                        long assigned =
                                                old.isEmpty()
                                                        ? expected
                                                        : ((Number)
                                                                        old.getFirst()
                                                                                .get("client_seq"))
                                                                .longValue();
                                        c =
                                                new Command(
                                                        submitted.id(),
                                                        assigned,
                                                        submitted.type(),
                                                        submitted.text(),
                                                        submitted.target(),
                                                        submitted.audio(),
                                                        submitted.traceParent());
                                    } else requireBinding(session, b, expected);
                                    if (security != null)
                                        security.require(
                                                b.sessionId(),
                                                c.type().equals("interrupt")
                                                        ? "runs:cancel"
                                                        : "runs:execute");
                                    if (security != null && caller != null)
                                        security.requireCaller(
                                                b.sessionId(),
                                                caller,
                                                c.type().equals("interrupt")
                                                        ? "runs:cancel"
                                                        : "runs:execute",
                                                channelInput);
                                    String fingerprint = fingerprint(c);
                                    var previous =
                                            db.queryForList(
                                                    "SELECT * FROM agent_command WHERE"
                                                            + " command_id=?",
                                                    c.id());
                                    if (!previous.isEmpty()) {
                                        var row = previous.getFirst();
                                        if (!b.sessionId().equals(row.get("session_id"))
                                                || number(row, "client_seq") != c.seq()
                                                || !fingerprint.equals(row.get("fingerprint")))
                                            throw new ProtocolException(
                                                    "command_conflict", expected);
                                        return new Accepted(
                                                (String) row.get("run_id"), expected, true);
                                    }
                                    if (!channelInput
                                            && db.queryForObject(
                                                            "SELECT COUNT(*) FROM"
                                                                + " agent_conversation_channel_input"
                                                                + " WHERE session_id=?",
                                                            Integer.class,
                                                            b.sessionId())
                                                    > 0)
                                        throw new ProtocolException(
                                                "channel_protocol_required", expected);
                                    if (c.seq() != expected)
                                        throw new ProtocolException(
                                                c.seq() > expected
                                                        ? "sequence_gap"
                                                        : "sequence_conflict",
                                                expected);
                                    String run = "";
                                    if (c.type().equals("interrupt")) {
                                        cancelRun(b.sessionId(), c.target(), "client_interrupt");
                                    } else {
                                        // Native capability checks happen after canonical input
                                        // validation and before execution.

                                        if (businessAdmissions != null)
                                            businessAdmissions.requireNewRun(b.sessionId());

                                        String text = c.text();
                                        byte[] audio = c.audio();
                                        if (c.type().equals("run.retry")) {
                                            Run old = run(c.target());
                                            if (old == null
                                                    || !old.sessionId().equals(b.sessionId())
                                                    || !Set.of(
                                                                    "RECOVERY_REQUIRED",
                                                                    "FAILED",
                                                                    "CANCELLED")
                                                            .contains(old.status()))
                                                throw new ProtocolException(
                                                        "run_not_retryable", expected);
                                            if (RunRecoveryDecisions.requiresReconciliation(
                                                    db, old.id()))
                                                throw new ProtocolException(
                                                        "run_reconciliation_required", expected);
                                            text = old.text();
                                            audio = text.isEmpty() ? old.audio() : null;
                                        } else if (!Set.of("text.submit", "audio.end")
                                                .contains(c.type()))
                                            throw new ProtocolException(
                                                    "invalid_command_type", expected);
                                        if ((text == null || text.isBlank())
                                                && (audio == null || audio.length == 0))
                                            throw new ProtocolException("empty_input", expected);
                                        if (text != null && text.length() > 4000
                                                || audio != null && audio.length > 960000)
                                            throw new ProtocolException(
                                                    "input_too_large", expected);
                                        var preflight =
                                                chatPreflight == null
                                                        ? null
                                                        : chatPreflight.getIfAvailable();
                                        org.streamagent.domain.routing.ConversationPreflight
                                                        .Decision
                                                decision = null;
                                        if (preflight != null
                                                && "CHAT".equals(session.get("execution_kind")))
                                            decision =
                                                    preflight.evaluate(
                                                            b.sessionId(),
                                                            text,
                                                            audio != null && audio.length > 0);
                                        if (decision != null
                                                && decision.allowed()
                                                && !decision.agentId()
                                                        .equals(session.get("agent_id"))) {
                                            if (security != null)
                                                security.requireAgent(
                                                        security.identity(b.sessionId()),
                                                        decision.agentId());
                                            db.update(
                                                    "UPDATE agent_session SET agent_id=? WHERE"
                                                            + " session_id=?",
                                                    decision.agentId(),
                                                    b.sessionId());
                                            session.put("agent_id", decision.agentId());
                                            if (security != null) {
                                                security.require(b.sessionId(), "runs:execute");
                                                if (caller != null)
                                                    security.requireCaller(
                                                            b.sessionId(),
                                                            caller,
                                                            "runs:execute",
                                                            channelInput);
                                            }
                                            append(
                                                    b.sessionId(),
                                                    ServerEvent.newBuilder()
                                                            .setType("agent.selected")
                                                            .setText(decision.agentId()));
                                        }
                                        boolean rejected = decision != null && !decision.allowed();
                                        if (!rejected && agents != null)
                                            agents.requireEnabled((String) session.get("agent_id"));
                                        if (governance != null)
                                            governance.checkAdmission(b.sessionId());
                                        if (!rejected && !channelInput)
                                            for (var old :
                                                    db.queryForList(
                                                            "SELECT run_id FROM agent_run WHERE"
                                                                    + " session_id=? AND status IN"
                                                                    + " ('CREATED','RUNNING')",
                                                            b.sessionId()))
                                                cancelRun(
                                                        b.sessionId(),
                                                        (String) old.get("run_id"),
                                                        "superseded");
                                        run = UUID.randomUUID().toString();
                                        long at = now();
                                        var submitter =
                                                security != null && security.enabled()
                                                        ? (caller == null
                                                                ? security.identity(b.sessionId())
                                                                : caller)
                                                        : null;
                                        if (submitter != null)
                                            submitter = security.acceptedRunIdentity(submitter);
                                        String callerPermissions =
                                                submitter == null
                                                        ? null
                                                        : json(
                                                                new TreeSet<>(
                                                                        submitter.permissions()));
                                        db.update(
                                                "INSERT INTO"
                                                    + " agent_run(run_id,session_id,command_id,status,input_text,input_audio,output_text,created_at,updated_at,trace_parent,caller_permissions_json,login_session_id,caller_identity_json)"
                                                    + " VALUES(?,?,?,'CREATED',?,?,"
                                                    + " '',?,?,?,?,?,?)",
                                                run,
                                                b.sessionId(),
                                                c.id(),
                                                text == null ? "" : text,
                                                audio,
                                                at,
                                                at,
                                                org.streamagent.infrastructure.observability
                                                                .ExecutionTelemetry.validParent(
                                                                c.traceParent())
                                                        ? c.traceParent()
                                                        : "",
                                                callerPermissions,
                                                submitter == null ? null : submitter.loginSession(),
                                                submitter == null ? null : json(submitter));
                                        if (!rejected && agentAcl != null)
                                            agentAcl.freeze(run, b.sessionId());
                                        if (c.type().equals("run.retry"))
                                            db.update(
                                                    "UPDATE agent_run SET retry_of_run=? WHERE"
                                                            + " run_id=?",
                                                    c.target(),
                                                    run);
                                        transition(
                                                run,
                                                null,
                                                "CREATED",
                                                c.type().equals("run.retry")
                                                        ? "explicit_retry"
                                                        : "command_accepted");
                                        append(
                                                b.sessionId(),
                                                ServerEvent.newBuilder()
                                                        .setType("run.created")
                                                        .setGenerationId(run)
                                                        .setCommandId(c.id())
                                                        .setText(text == null ? "" : text));
                                        if (decision != null)
                                            preflight.accepted(b.sessionId(), run, decision);
                                        var goals =
                                                accountWorkItems == null
                                                        ? null
                                                        : accountWorkItems.getIfAvailable();
                                        if (goals != null)
                                            goals.accepted(b.sessionId(), run, text, c.type());
                                        if (rejected) {
                                            db.update(
                                                    "UPDATE agent_run SET"
                                                        + " status='FAILED',finished_at=?,updated_at=?"
                                                        + " WHERE run_id=?",
                                                    at,
                                                    at,
                                                    run);
                                            transition(
                                                    run,
                                                    "CREATED",
                                                    "FAILED",
                                                    "preflight_"
                                                            + decision.outcome()
                                                                    .toLowerCase(
                                                                            java.util.Locale.ROOT));
                                            append(
                                                    b.sessionId(),
                                                    ServerEvent.newBuilder()
                                                            .setType("generation.failed")
                                                            .setGenerationId(run)
                                                            .setText(decision.message()));
                                        }
                                    }
                                    db.update(
                                            "INSERT INTO"
                                                + " agent_command(command_id,session_id,client_seq,fingerprint,run_id)"
                                                + " VALUES(?,?,?,?,?)",
                                            c.id(),
                                            b.sessionId(),
                                            c.seq(),
                                            fingerprint,
                                            run);
                                    db.update(
                                            "UPDATE agent_session SET client_seq=? WHERE"
                                                    + " session_id=?",
                                            c.seq(),
                                            b.sessionId());
                                    return new Accepted(run, expected + 1, false);
                                });
        return channelInput || governance == null
                ? accept.get()
                : governance.session(b.sessionId(), accept);
    }

    /** Proof for explicitly repairing a rejected command; never infer this from a missing ACK. */
    public long unacceptedSequence(Binding binding, Command command) {
        return transaction(
                () -> {
                    var session = lock(binding.sessionId());
                    if (number(session, "connection_epoch") != binding.epoch() || !owns(binding))
                        return 0L;
                    long expected = number(session, "client_seq") + 1;
                    if (command.seq() != expected
                            || db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_command WHERE command_id=?",
                                            Integer.class,
                                            command.id())
                                    != 0) return 0L;
                    return expected;
                });
    }

    public void cancelApiTask(String session, String id) {
        sessionTransaction(
                session,
                () -> {
                    cancelRun(session, id, "api_cancelled");
                    return null;
                });
    }

    /**
     * Authorization services already hold the tenant gate and may have revoked the identity. Join
     * that transaction without authenticating it again; retain the session lock and the ordinary
     * terminal-state projections.
     */
    public void cancelForAuthorization(String session, String reason) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException(
                    "authorization cancellation requires its policy transaction");
        sessionTransaction(
                session,
                () -> {
                    for (String id :
                            db.queryForList(
                                    "SELECT run_id FROM agent_run WHERE session_id=? AND status IN"
                                            + " ('CREATED','RUNNING') ORDER BY run_id",
                                    String.class,
                                    session)) cancelRun(session, id, reason, reason);
                    return null;
                });
    }

    /** Expiry and lease recovery use the same terminal transition under the session lock. */
    public boolean expireApiTask(String session, String id) {
        return sessionTransaction(session, () -> expireApiTaskLocked(session, id));
    }

    private boolean expireApiTaskLocked(String session, String id) {
        Run held = run(id);
        if (held != null && executionFloor() > 0 && held.createdAt() <= executionFloor())
            return false;
        var expired =
                db.queryForList(
                        "SELECT t.task_id FROM agent_api_task t JOIN agent_run r ON"
                                + " r.run_id=t.run_id WHERE t.session_id=? AND t.run_id=? AND"
                                + " t.deadline<=? AND r.status IN ('CREATED','RUNNING')",
                        String.class,
                        session,
                        id,
                        now());
        if (expired.isEmpty()) return false;
        db.update(
                "UPDATE agent_api_task SET error_code='TASK_DEADLINE_EXCEEDED' WHERE task_id=?",
                expired.getFirst());
        cancelRun(session, id, "api_deadline_exceeded");
        return true;
    }

    private void cancelRun(String session, String id, String reason) {
        cancelRun(session, id, reason, "run_cancelled");
    }

    private void cancelRun(String session, String id, String reason, String toolError) {
        Run previous = run(id);
        int changed =
                db.update(
                        "UPDATE agent_run SET"
                            + " status='CANCELLED',execution_epoch=execution_epoch+1,finished_at=?,updated_at=?"
                            + " WHERE run_id=? AND session_id=? AND status IN"
                            + " ('CREATED','RUNNING')",
                        now(),
                        now(),
                        id,
                        session);
        if (changed > 0) {
            db.update(
                    "UPDATE agent_tool_call SET status='UNKNOWN',error_code=?,finished_at=? WHERE"
                            + " run_id=? AND status='STARTED'",
                    toolError,
                    now(),
                    id);
            var taskCodes =
                    db.queryForList(
                            "SELECT error_code FROM agent_api_task WHERE run_id=?",
                            String.class,
                            id);
            String originalCode =
                    taskCodes.isEmpty() || taskCodes.getFirst() == null
                            ? reason
                            : taskCodes.getFirst();
            var failure = RecoveryDecisions.forCode(originalCode);
            if (failure.category() == Category.OPERATOR_ATTENTION)
                failure =
                        RecoveryDecisions.code(
                                originalCode,
                                reason.contains("revoked")
                                        ? Category.PERMISSION_REVOKED
                                        : Category.CANCELLED_DEADLINE);
            RunRecoveryDecisions.record(
                    db,
                    previous,
                    Stage.TERMINAL,
                    RecoveryDecisions.terminal(failure, RunRecoveryDecisions.effects(db, id)),
                    now());
            finishStages(previous, "CANCELLED", reason);
            transition(id, previous.status(), "CANCELLED", reason);
            append(
                    session,
                    ServerEvent.newBuilder()
                            .setType("generation.cancelled")
                            .setGenerationId(id)
                            .setText(reason));
        }
    }

    public ServerEvent append(String session, ServerEvent.Builder event) {
        if (!org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException("output append requires a transaction");
        // Caller holds session row lock and transaction; sequence rolls back with the event.
        var values = sequences();
        long[] counters = values == null ? null : values.sessions.get(session);
        if (telemetry != null)
            telemetry.event("durable.sequence_reuse", counters == null ? "miss" : "hit");
        long seq =
                (counters == null
                                ? db.queryForObject(
                                        "SELECT server_seq FROM agent_session WHERE session_id=?",
                                        Long.class,
                                        session)
                                : counters[0])
                        + 1;
        String id = UUID.randomUUID().toString();
        if (!Set.of("text.delta", "audio.chunk").contains(event.getType())) {
            long business =
                    (counters == null
                                    ? db.queryForObject(
                                            "SELECT business_seq FROM agent_session WHERE"
                                                    + " session_id=?",
                                            Long.class,
                                            session)
                                    : counters[1])
                            + 1;
            db.update(
                    "UPDATE agent_session SET business_seq=? WHERE session_id=?",
                    business,
                    session);
            event.setBusinessSeq(business);
            if (counters != null) counters[1] = business;
        }
        ServerEvent built = event.setSessionId(session).setServerSeq(seq).setEventId(id).build();
        var channelSignals = sequences();
        if (channelSignals != null) channelSignals.changed.add(session);
        db.update("UPDATE agent_session SET server_seq=? WHERE session_id=?", seq, session);
        if (counters != null) counters[0] = seq;
        long emittedAt = now();
        db.update(
                "INSERT INTO"
                    + " agent_event(event_id,session_id,server_seq,event_payload,created_at,run_id,output_seq)"
                    + " VALUES(?,?,?,?,?,?,?)",
                id,
                session,
                seq,
                built.toByteArray(),
                emittedAt,
                built.getGenerationId(),
                built.getOutputSeq());
        // INSERT ... SELECT uses the current registry view in MySQL's locking write statement.
        // No per-event cursor can skip a transaction that commits later than another Session.
        db.update(
                "INSERT INTO agent_output_active(scope_key,session_id,target_seq,next_at) SELECT"
                    + " scope_key,?,?,? FROM agent_output_projection_scope ON DUPLICATE KEY UPDATE"
                    + " target_seq=GREATEST(target_seq,VALUES(target_seq))",
                session,
                seq,
                emittedAt);
        if (outboxEnabled && !Set.of("text.delta", "audio.chunk").contains(built.getType()))
            db.update(
                    "INSERT INTO agent_outbox(event_id,session_id,server_seq) VALUES(?,?,?)",
                    id,
                    session,
                    seq);
        var publicEvents = apiEvents == null ? null : apiEvents.getIfAvailable();
        if (publicEvents != null
                && (counters != null
                        ? counters[2] == 1
                        : "API"
                                .equals(
                                        db.queryForObject(
                                                "SELECT execution_kind FROM agent_session WHERE"
                                                        + " session_id=?",
                                                String.class,
                                                session))))
            publicEvents.append(session, built, emittedAt);
        if (counters != null && counters[2] == 2) {
            var service = conversations == null ? null : conversations.getIfAvailable();
            if (service != null) service.committedEvent(session, seq);
        }
        if (workerNotifications != null
                && Set.of("run.created", "run.requeued").contains(built.getType()))
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support
                                    .TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    try {
                                        workerNotifications.committed();
                                    } catch (RuntimeException ignored) {
                                        /* SQL is authoritative; periodic scans recover lost hints. */
                                    }
                                }
                            });
        return built;
    }

    public List<ServerEvent> events(String session, long after, int limit) {
        return db.query(
                "SELECT event_payload FROM agent_event WHERE session_id=? AND server_seq>? ORDER BY"
                        + " server_seq LIMIT ?",
                (r, i) -> {
                    try {
                        return ServerEvent.parseFrom(r.getBytes(1));
                    } catch (Exception e) {
                        throw new IllegalStateException(e);
                    }
                },
                session,
                after,
                limit);
    }

    public boolean output(Run run, ServerEvent event) {
        if (event.getType().equals("text.delta")) {
            if (event.getText().isEmpty()) throw new IllegalArgumentException("empty text output");
        } else if (event.getType().equals("audio.chunk")) {
            if (!event.getAudio().isEmpty()
                    || !event.getAudioSha256().matches("[a-f0-9]{64}")
                    || !event.getAudioRef().equals(event.getAudioSha256() + ".pcm")
                    || event.getAudioLength() == 0
                    || event.getAudioLength() > 4800
                    || event.getAudioLength() % 2 != 0)
                throw new IllegalArgumentException("invalid audio reference");
        } else throw new IllegalArgumentException("unsupported output type");
        return fenced(
                run,
                () -> {
                    long seq =
                            db.queryForObject(
                                            "SELECT output_seq FROM agent_run WHERE run_id=?",
                                            Long.class,
                                            run.id())
                                    + 1;
                    db.update(
                            "UPDATE agent_run SET output_seq=?,first_output_at=CASE WHEN"
                                + " first_output_at=0 THEN ? ELSE first_output_at"
                                + " END,text_characters=text_characters+?,audio_bytes=audio_bytes+?"
                                + " WHERE run_id=?",
                            seq,
                            now(),
                            event.getText().codePointCount(0, event.getText().length()),
                            event.getAudioLength(),
                            run.id());
                    append(
                            run.sessionId(),
                            event.toBuilder()
                                    .setGenerationId(run.id())
                                    .setOutputSeq(seq)
                                    .setSeq(seq)
                                    .setRequestId(run.commandId()));
                });
    }

    public void acknowledge(Binding binding, long received, long sent) {
        transaction(
                () -> {
                    var row = lock(binding.sessionId());
                    requireBinding(row, binding, 0);
                    if (received < 0 || received > sent || received > number(row, "server_seq"))
                        throw new ProtocolException("invalid_event_ack", 0);
                    if (received > number(row, "received_seq"))
                        db.update(
                                "UPDATE agent_session SET received_seq=? WHERE session_id=?",
                                received,
                                binding.sessionId());
                    return null;
                });
    }

    public void played(Binding binding, String runId, long outputSeq) {
        transaction(
                () -> {
                    var row = lock(binding.sessionId());
                    requireBinding(row, binding, 0);
                    Run run = run(runId);
                    if (run == null || !run.sessionId().equals(binding.sessionId()))
                        throw new ProtocolException("invalid_playback_ack", 0);
                    long previous =
                            db.queryForObject(
                                    "SELECT played_output_seq FROM agent_run WHERE run_id=?",
                                    Long.class,
                                    runId);
                    if (outputSeq <= previous) return null;
                    // Verify the target is a committed, received audio chunk; every earlier audio
                    // chunk is covered by this cumulative ACK.
                    boolean valid = false;
                    var found =
                            db.query(
                                    "SELECT event_payload FROM agent_event WHERE session_id=? AND"
                                            + " run_id=? AND output_seq=?",
                                    (r, i) -> r.getBytes(1),
                                    binding.sessionId(),
                                    runId,
                                    outputSeq);
                    if (!found.isEmpty())
                        try {
                            var event = ServerEvent.parseFrom(found.getFirst());
                            valid =
                                    event.getType().equals("audio.chunk")
                                            && event.getServerSeq() <= number(row, "received_seq");
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                    if (!valid) throw new ProtocolException("invalid_playback_ack", 0);
                    db.update(
                            "UPDATE agent_run SET played_output_seq=? WHERE run_id=?",
                            outputSeq,
                            runId);
                    return null;
                });
    }

    public void discarded(Binding binding, String runId) {
        transaction(
                () -> {
                    var row = lock(binding.sessionId());
                    requireBinding(row, binding, 0);
                    if (db.update(
                                    "UPDATE agent_run SET playback_discarded=1 WHERE session_id=?"
                                            + " AND run_id=?",
                                    binding.sessionId(),
                                    runId)
                            != 1) throw new ProtocolException("invalid_playback_ack", 0);
                    return null;
                });
    }

    public List<String> sessions() {
        return db.queryForList(
                "SELECT session_id FROM agent_session ORDER BY session_id", String.class);
    }

    /** Keyset paging keeps maintenance work bounded independently of historical session count. */
    public List<String> sessionPage(String after, int limit) {
        if (after == null || limit < 1 || limit > 1024)
            throw new IllegalArgumentException("invalid session page");
        return db.queryForList(
                "SELECT session_id FROM agent_session WHERE session_id>? ORDER BY session_id LIMIT"
                        + " ?",
                String.class,
                after,
                limit);
    }

    /** Disjoint primary-key ranges cover the entire ID space without hashing every stored row. */
    public List<String> sessionPage(int shard, String after, int limit) {
        if (shard < 0
                || shard >= org.streamagent.infrastructure.output.OutputMaintenance.SHARDS
                || after == null
                || limit < 1
                || limit > 1024)
            throw new IllegalArgumentException("invalid maintenance shard page");
        String digits = "0123456789abcdef";
        var parameters = new ArrayList<Object>();
        parameters.add(after);
        StringBuilder sql =
                new StringBuilder("SELECT session_id FROM agent_session WHERE session_id>?");
        if (shard > 0) {
            sql.append(" AND session_id>=?");
            parameters.add(digits.substring(shard, shard + 1));
        }
        if (shard < 15) {
            sql.append(" AND session_id<?");
            parameters.add(digits.substring(shard + 1, shard + 2));
        }
        sql.append(" ORDER BY session_id LIMIT ?");
        parameters.add(limit);
        return db.queryForList(sql.toString(), String.class, parameters.toArray());
    }

    public long highWater(String session) {
        return db.queryForObject(
                "SELECT server_seq FROM agent_session WHERE session_id=?", Long.class, session);
    }

    public long floor(String session) {
        return db.queryForObject(
                "SELECT event_floor FROM agent_session WHERE session_id=?", Long.class, session);
    }

    public boolean hasActiveRun(String session) {
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run WHERE session_id=? AND status IN"
                                + " ('CREATED','RUNNING')",
                        Integer.class,
                        session)
                > 0;
    }

    public int trim(String session, long retentionMs) {
        if (retentionMs <= 0) return 0;
        return transaction(
                () -> {
                    var row = lock(session);
                    long floor = number(row, "event_floor"),
                            received = number(row, "received_seq"),
                            cutoff = now() - retentionMs;
                    int count = 0;
                    var candidates =
                            db.query(
                                    "SELECT event_payload,created_at FROM agent_event WHERE"
                                        + " session_id=? AND server_seq>? ORDER BY server_seq LIMIT"
                                        + " 128",
                                    (r, i) -> new Object[] {r.getBytes(1), r.getLong(2)},
                                    session,
                                    floor);
                    for (var item : candidates) {
                        ServerEvent event;
                        try {
                            event = ServerEvent.parseFrom((byte[]) item[0]);
                        } catch (Exception ex) {
                            throw new IllegalStateException(ex);
                        }
                        if (event.getServerSeq() != floor + 1
                                || event.getServerSeq() > received
                                || (long) item[1] > cutoff) break;
                        Run run =
                                event.getGenerationId().isEmpty()
                                        ? null
                                        : run(event.getGenerationId());
                        if (run != null && Set.of("CREATED", "RUNNING").contains(run.status()))
                            break;
                        if (run != null
                                && event.getType().equals("audio.chunk")
                                && !run.status().equals("CANCELLED")
                                && db.queryForObject(
                                                "SELECT playback_discarded FROM agent_run WHERE"
                                                        + " run_id=?",
                                                Integer.class,
                                                run.id())
                                        == 0
                                && db.queryForObject(
                                                "SELECT played_output_seq FROM agent_run WHERE"
                                                        + " run_id=?",
                                                Long.class,
                                                run.id())
                                        < event.getOutputSeq()) break;
                        if (outboxEnabled
                                && db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_outbox WHERE event_id=?"
                                                        + " AND published=0",
                                                Integer.class,
                                                event.getEventId())
                                        > 0) break;
                        db.update("DELETE FROM agent_outbox WHERE event_id=?", event.getEventId());
                        db.update("DELETE FROM agent_event WHERE event_id=?", event.getEventId());
                        floor = event.getServerSeq();
                        count++;
                    }
                    db.update(
                            "UPDATE agent_session SET event_floor=? WHERE session_id=?",
                            floor,
                            session);
                    return count;
                });
    }

    public Run run(String id) {
        var result =
                db.query(
                        "SELECT * FROM agent_run WHERE run_id=?",
                        (r, i) ->
                                new Run(
                                        r.getString("run_id"),
                                        r.getString("session_id"),
                                        r.getString("command_id"),
                                        r.getString("status"),
                                        r.getString("input_text"),
                                        r.getBytes("input_audio"),
                                        r.getString("output_text"),
                                        r.getLong("execution_epoch"),
                                        r.getString("owner_id"),
                                        r.getLong("lease_until"),
                                        r.getLong("created_at"),
                                        r.getLong("started_at")),
                        id);
        return result.isEmpty() ? null : result.getFirst();
    }

    public String traceParent(String id) {
        return db.queryForObject(
                "SELECT trace_parent FROM agent_run WHERE run_id=?", String.class, id);
    }

    private record CandidateCursor(long dispatched, long created, String run) {}

    private record Candidate(
            String run,
            String session,
            String tenant,
            String kind,
            String definition,
            long dispatched,
            long created) {
        CandidateCursor cursor() {
            return new CandidateCursor(dispatched, created, run);
        }
    }

    private static final CandidateCursor CANDIDATE_START = new CandidateCursor(-1, -1, "");
    private CandidateCursor candidateCursor = CANDIDATE_START;

    /**
     * Filter local capability before tenant selection, and page beyond an incompatible prefix. The
     * bounded cursor survives polls so a large incompatible queue cannot hide later work.
     */
    public synchronized List<String> candidates() {
        var api = apiTasks == null ? null : apiTasks.getIfAvailable();
        boolean governed = governance != null && governance.enabled(),
                wrapped = candidateCursor.equals(CANDIDATE_START);
        var selected = new ArrayList<String>();
        var tenants = new HashSet<String>();
        for (int page = 0; page < 8; page++) {
            var rows = candidatePage(api, governed, candidateCursor);
            var admitted =
                    businessAdmissions == null
                            ? Set.<String>of()
                            : businessAdmissions.eligibleRuns(
                                    rows.stream().map(Candidate::run).toList());
            var executable =
                    governed
                            ? governance.executableBusinessSessions(
                                    rows.stream()
                                            .filter(
                                                    row ->
                                                            Set.of("API", "CONVERSATION")
                                                                    .contains(row.kind()))
                                            .map(Candidate::session)
                                            .toList(),
                                    now())
                            : Set.<String>of();
            for (var row : rows) {
                candidateCursor = row.cursor();
                // A held business must not consume its tenant's only candidate slot and hide
                // an unrelated capability. This is advisory; claim performs the locked check.
                if (businessAdmissions != null && !admitted.contains(row.run())) continue;
                if (governed && tenants.contains(row.tenant())) continue;
                if ("CONVERSATION".equals(row.kind()) && !conversationAvailable(row.session()))
                    continue;
                if ("API".equals(row.kind())
                        && (api == null || !api.supports(candidateDefinition(row.definition()))))
                    continue;
                // A full household/user must not hide another eligible scope in the same app.
                if (governed
                        && Set.of("API", "CONVERSATION").contains(row.kind())
                        && !executable.contains(row.session())) continue;
                selected.add(row.run());
                tenants.add(row.tenant());
                if (selected.size() == 32) return List.copyOf(selected);
            }
            if (rows.size() < 64) {
                candidateCursor = CANDIDATE_START;
                if (wrapped || !selected.isEmpty()) break;
                wrapped = true;
            }
        }
        return List.copyOf(selected);
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.domain.conversation.Conversations>
            conversations;

    private boolean conversationAvailable(String session) {
        var service = conversations == null ? null : conversations.getIfAvailable();
        return service != null && service.executable(session);
    }

    private org.streamagent.domain.access.ApiAccess.Definition candidateDefinition(String body) {
        try {
            return json.readValue(body, org.streamagent.domain.access.ApiAccess.Definition.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalStateException("invalid stored task definition", invalid);
        }
    }

    private List<Candidate> candidatePage(
            org.streamagent.domain.access.ApiTasks api, boolean governed, CandidateCursor cursor) {
        String dispatch = governed ? "p.last_dispatch_at" : "0";
        String joins =
                governed
                        ? " JOIN agent_tenant_policy p ON p.tenant_id=s.tenant_id LEFT JOIN (SELECT"
                              + " s2.tenant_id,COUNT(*) AS running FROM agent_run r2 JOIN"
                              + " agent_session s2 ON s2.session_id=r2.session_id WHERE"
                              + " r2.status='RUNNING' AND r2.lease_until>? GROUP BY s2.tenant_id) e"
                              + " ON e.tenant_id=s.tenant_id"
                        : "";
        String protocols =
                api == null
                        ? "s.execution_kind<>'API'"
                        : "(s.execution_kind<>'API' OR t.protocol_version IN (1,"
                                + (api.supportsProtocol(2) ? 2 : 1)
                                + "))";
        var parameters = new ArrayList<Object>();
        if (governed) parameters.add(now());
        parameters.add(now());
        parameters.add(cursor.dispatched());
        parameters.add(cursor.dispatched());
        parameters.add(cursor.created());
        parameters.add(cursor.created());
        parameters.add(cursor.run());
        return db.query(
                "SELECT"
                    + " r.run_id,r.session_id,r.created_at,s.tenant_id,s.execution_kind,t.definition_json,"
                        + dispatch
                        + " AS dispatched FROM agent_run r JOIN agent_session s ON"
                        + " s.session_id=r.session_id LEFT JOIN agent_api_task t ON"
                        + " t.run_id=r.run_id"
                        + joins
                        + " WHERE r.status='CREATED'"
                        + executionBoundary("r.")
                        + " AND r.model_not_before<=? AND "
                        + protocols
                        + (governed ? " AND COALESCE(e.running,0)<p.max_running_runs" : "")
                        + " AND ("
                        + dispatch
                        + ">? OR ("
                        + dispatch
                        + "=? AND (r.created_at>? OR (r.created_at=? AND r.run_id>?)))) ORDER BY"
                        + " dispatched,r.created_at,r.run_id LIMIT 64",
                (r, n) ->
                        new Candidate(
                                r.getString("run_id"),
                                r.getString("session_id"),
                                r.getString("tenant_id"),
                                r.getString("execution_kind"),
                                r.getString("definition_json"),
                                r.getLong("dispatched"),
                                r.getLong("created_at")),
                parameters.toArray());
    }

    public Run claim(String id, String owner, long lease) {
        Run initial = run(id);
        if (initial == null || executionFloor() > 0 && initial.createdAt() <= executionFloor())
            return null;
        if (localExecutionGuard != null) {
            try {
                localExecutionGuard.requireAdmission();
            } catch (RuntimeException unavailable) {
                // If the shared ledger itself is unavailable the original exception still wins;
                // no lease, epoch or attempt may be consumed to report an infrastructure refusal.
                try {
                    sessionTransaction(
                            initial.sessionId(),
                            () -> {
                                var current = run(id);
                                if (current != null && "CREATED".equals(current.status()))
                                    recordDispatchHold(
                                            current, RecoveryDecisions.classify(unavailable));
                                return null;
                            });
                } catch (RuntimeException ledgerUnavailable) {
                    /* original structural error wins */
                }
                throw unavailable;
            }
        }
        java.util.function.Supplier<Run> claim =
                () ->
                        transaction(
                                () -> {
                                    // Preserve tenant/client -> business -> session lock order.
                                    Failure denial =
                                            businessAdmissions == null
                                                    ? null
                                                    : businessAdmissions.claimFailure(id);
                                    var sessionRow = lock(initial.sessionId());
                                    Run current = run(id);
                                    if (current == null || !current.status().equals("CREATED"))
                                        return null;
                                    if (denial != null) {
                                        recordDispatchHold(current, denial);
                                        return null;
                                    }
                                    if (db.queryForObject(
                                                            "SELECT COUNT(*) FROM"
                                                                + " agent_conversation_channel_input"
                                                                + " WHERE command_id=?",
                                                            Integer.class,
                                                            current.commandId())
                                                    > 0
                                            && db.queryForObject(
                                                            "SELECT COUNT(*) FROM agent_run prior"
                                                                + " JOIN agent_command pc ON"
                                                                + " pc.command_id=prior.command_id"
                                                                + " JOIN agent_command own ON"
                                                                + " own.command_id=? WHERE"
                                                                + " prior.session_id=? AND"
                                                                + " prior.status IN"
                                                                + " ('CREATED','RUNNING') AND"
                                                                + " pc.client_seq<own.client_seq",
                                                            Integer.class,
                                                            current.commandId(),
                                                            current.sessionId())
                                                    > 0) return null;
                                    boolean application =
                                            "API".equals(sessionRow.get("execution_kind"));
                                    if ("CONVERSATION".equals(sessionRow.get("execution_kind"))
                                            && !conversationAvailable(current.sessionId()))
                                        return null;
                                    // A node without the API projector cannot publish the
                                    // corresponding terminal.
                                    if (application && !apiMaintenanceAvailable()) return null;
                                    if (application && expireApiTaskLocked(current.sessionId(), id))
                                        return null;
                                    // Expiry is independent of this worker's model/runtime
                                    // availability.
                                    if (expireModelCapacityWaitLocked(current, now())) return null;
                                    String mode =
                                            db.queryForObject(
                                                    "SELECT recovery_mode FROM agent_run WHERE"
                                                            + " run_id=?",
                                                    String.class,
                                                    id);
                                    if (!Set.of("UNSTARTED", "REPLAYABLE", "MODEL_RETRYABLE")
                                                    .contains(mode)
                                            || !"UNSTARTED".equals(mode)
                                                    && current.audio() != null
                                                    && current.audio().length > 0) {
                                        long at = now();
                                        db.update(
                                                "UPDATE agent_run SET"
                                                    + " status='RECOVERY_REQUIRED',execution_epoch=execution_epoch+1,owner_id=NULL,lease_until=0,finished_at=?,updated_at=?"
                                                    + " WHERE run_id=?",
                                                at,
                                                at,
                                                id);
                                        RunRecoveryDecisions.record(
                                                db,
                                                current,
                                                Stage.CLAIM,
                                                new Decision(
                                                        RecoveryDecisions.code(
                                                                "PREPARATION_UNKNOWN",
                                                                Category.OPERATOR_ATTENTION),
                                                        Action.ATTENTION,
                                                        false,
                                                        0,
                                                        true,
                                                        true),
                                                at);
                                        finishStages(
                                                current,
                                                "RECOVERY_REQUIRED",
                                                "preparation_unknown");
                                        transition(
                                                id,
                                                "CREATED",
                                                "RECOVERY_REQUIRED",
                                                "preparation_unknown");
                                        append(
                                                current.sessionId(),
                                                ServerEvent.newBuilder()
                                                        .setType("run.recovery_required")
                                                        .setGenerationId(id)
                                                        .setText(
                                                                "Previous execution preparation is"
                                                                    + " unknown; inspect task"
                                                                    + " history before explicitly"
                                                                    + " retrying."));
                                        return null;
                                    }
                                    if (db.queryForObject(
                                                    "SELECT model_not_before FROM agent_run WHERE"
                                                            + " run_id=?",
                                                    Long.class,
                                                    id)
                                            > now()) return null;
                                    if (application
                                            && !apiTasks.getIfAvailable()
                                                    .executable(current.sessionId())) return null;
                                    if (security != null
                                            && !security.serviceClaimAllowed(current.sessionId())) {
                                        cancelRun(
                                                current.sessionId(),
                                                id,
                                                "api_authorization_revoked");
                                        return null;
                                    }
                                    long at = now();
                                    if (governance != null
                                            && !governance.canExecute(current.sessionId(), at)) {
                                        recordDispatchHold(
                                                current,
                                                RecoveryDecisions.forCode(
                                                        "TENANT_EXECUTION_CAPACITY"));
                                        return null;
                                    }
                                    at = now(); // Sample the execution lease after potentially
                                    // slow quota checks.
                                    // A provider read may have opened an older database snapshot
                                    // before this session lock. The current-write predicate, not
                                    // that snapshot, must decide whether ownership can change.
                                    if (db.update(
                                                    "UPDATE agent_run SET"
                                                        + " status='RUNNING',owner_id=?,execution_epoch=execution_epoch+1,lease_until=?,started_at=?,updated_at=?,model_not_before=0,recovery_mode='UNSTARTED'"
                                                        + " WHERE run_id=? AND status='CREATED' AND"
                                                        + " execution_epoch=? AND"
                                                        + " model_not_before<=?",
                                                    owner,
                                                    at + lease,
                                                    at,
                                                    at,
                                                    id,
                                                    current.epoch(),
                                                    at)
                                            != 1) return null;
                                    transition(id, "CREATED", "RUNNING", "worker_claimed");
                                    if (governance != null)
                                        governance.dispatched(current.sessionId(), at);
                                    append(
                                            current.sessionId(),
                                            ServerEvent.newBuilder()
                                                    .setType("generation.started")
                                                    .setGenerationId(id)
                                                    .setRequestId(current.commandId()));
                                    return run(id);
                                });
        var claimed =
                governance == null ? claim.get() : governance.session(initial.sessionId(), claim);
        if (claimed != null && observations != null)
            observations.record(
                    org.streamagent.infrastructure.observability.WorkerObservations.Stage.QUEUE,
                    java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(
                            Math.max(0, claimed.startedAt() - claimed.createdAt())));
        return claimed;
    }

    private void recordDispatchHold(Run current, Failure failure) {
        long at = now();
        var decision =
                failure.category() == Category.CAPACITY_DEFERRED
                                || failure.category() == Category.TRANSIENT_INFRASTRUCTURE
                        ? new Decision(failure, Action.WAIT, true, at + 1000, false, false)
                        : new Decision(failure, Action.ATTENTION, false, 0, false, true);
        RunRecoveryDecisions.record(db, current, Stage.CLAIM, decision, at);
        if (decision.action() == Action.WAIT)
            db.update(
                    "UPDATE agent_run SET model_not_before=? WHERE run_id=? AND status='CREATED'",
                    decision.nextRetryAt(),
                    current.id());
    }

    private boolean apiMaintenanceAvailable() {
        return apiTasks != null
                && apiTasks.getIfAvailable() != null
                && apiEvents != null
                && apiEvents.getIfAvailable() != null;
    }

    /** Fence recovery before invoking policy, skills, runtime or other extensible preparation. */
    public boolean beginExecution(Run run) {
        Objects.requireNonNull(run);
        return sessionTransaction(
                run.sessionId(),
                () ->
                        active(run)
                                && db.update(
                                                "UPDATE agent_run SET recovery_mode='PREPARING'"
                                                        + " WHERE run_id=? AND status='RUNNING' AND"
                                                        + " execution_epoch=? AND owner_id=? AND"
                                                        + " lease_until>? AND"
                                                        + " recovery_mode='UNSTARTED'",
                                                run.id(),
                                                run.epoch(),
                                                run.owner(),
                                                now())
                                        == 1);
    }

    /** The worker must prove the actual preparation chain has no effects before model admission. */
    public boolean allowAutomaticReplay(Run run) {
        Objects.requireNonNull(run);
        return sessionTransaction(
                run.sessionId(),
                () -> {
                    if (!active(run)) return false;
                    var current = run(run.id());
                    if (current == null
                            || current.text() == null
                            || current.text().isBlank()
                            || current.audio() != null && current.audio().length > 0) return false;
                    return db.update(
                                    "UPDATE agent_run SET recovery_mode='REPLAYABLE' WHERE run_id=?"
                                            + " AND status='RUNNING' AND execution_epoch=? AND"
                                            + " owner_id=? AND lease_until>? AND"
                                            + " recovery_mode='PREPARING'",
                                    run.id(),
                                    run.epoch(),
                                    run.owner(),
                                    now())
                            == 1;
                });
    }

    /**
     * Narrow engine retry proof; tools and committed output still block recovery at decision time.
     */
    public boolean allowModelOnlyReplay(Run run) {
        Objects.requireNonNull(run);
        return sessionTransaction(
                run.sessionId(),
                () -> {
                    if (!active(run)
                            || run.text() == null
                            || run.text().isBlank()
                            || run.audio() != null && run.audio().length > 0) return false;
                    return db.update(
                                    "UPDATE agent_run SET recovery_mode='MODEL_RETRYABLE' WHERE"
                                        + " run_id=? AND status='RUNNING' AND execution_epoch=? AND"
                                        + " owner_id=? AND lease_until>? AND"
                                        + " recovery_mode='PREPARING'",
                                    run.id(),
                                    run.epoch(),
                                    run.owner(),
                                    now())
                            == 1;
                });
    }

    /** Zero means this run has never entered persistent model-capacity waiting. */
    public long modelCapacityDeadline(String runId) {
        var values =
                db.queryForList(
                        "SELECT model_wait_deadline FROM agent_run WHERE run_id=?",
                        Long.class,
                        runId);
        return values.isEmpty() ? 0 : values.getFirst();
    }

    /**
     * Requeue only a live, effect-free attempt. The caller must additionally prove that its runtime
     * and extensions can safely prepare context again. No model is invoked here.
     */
    public CapacityWaitResult deferModelCapacity(Run run, long retryAt, long generationDeadlineAt) {
        return deferModelCapacity(
                run,
                retryAt,
                generationDeadlineAt,
                RecoveryDecisions.forCode("MODEL_CAPACITY_EXCEEDED"));
    }

    public CapacityWaitResult deferModelCapacity(
            Run run, long retryAt, long generationDeadlineAt, Throwable error) {
        return deferModelCapacity(
                run, retryAt, generationDeadlineAt, RecoveryDecisions.classify(error));
    }

    private CapacityWaitResult deferModelCapacity(
            Run run, long retryAt, long generationDeadlineAt, Failure failure) {
        if (failure.category() != Category.CAPACITY_DEFERRED)
            throw new IllegalArgumentException("capacity deferral requires a capacity failure");
        if (run == null || retryAt <= 0 || generationDeadlineAt <= 0)
            throw new IllegalArgumentException("invalid model capacity wait");
        Supplier<CapacityWaitResult> defer =
                () ->
                        sessionTransaction(
                                run.sessionId(),
                                () -> {
                                    Run current = run(run.id());
                                    long at = now();
                                    if ("API"
                                                    .equals(
                                                            db.queryForObject(
                                                                    "SELECT execution_kind FROM"
                                                                            + " agent_session WHERE"
                                                                            + " session_id=?",
                                                                    String.class,
                                                                    run.sessionId()))
                                            && !apiMaintenanceAvailable())
                                        return CapacityWaitResult.FENCED;
                                    if (current == null
                                            || !current.sessionId().equals(run.sessionId())
                                            || !current.status().equals("RUNNING")
                                            || current.epoch() != run.epoch()
                                            || !Objects.equals(current.owner(), run.owner())
                                            || current.lease() <= at)
                                        return CapacityWaitResult.FENCED;
                                    // Service identities expire with the task deadline. Persist
                                    // that terminal
                                    // before the ordinary authorization check can reject the old
                                    // identity.
                                    if (expireApiTaskLocked(current.sessionId(), current.id()))
                                        return CapacityWaitResult.EXPIRED;
                                    if (!active(run)) return CapacityWaitResult.FENCED;
                                    var state =
                                            db.queryForMap(
                                                    "SELECT"
                                                        + " output_seq,model_wait_deadline,recovery_mode"
                                                        + " FROM agent_run WHERE run_id=?",
                                                    run.id());
                                    if (!Set.of("UNSTARTED", "REPLAYABLE")
                                                    .contains(state.get("recovery_mode"))
                                            || current.text() == null
                                            || current.text().isBlank()
                                            || current.audio() != null && current.audio().length > 0
                                            || number(state, "output_seq") != 0
                                            || db.queryForObject(
                                                            "SELECT COUNT(*) FROM agent_model_usage"
                                                                    + " WHERE run_id=?",
                                                            Integer.class,
                                                            run.id())
                                                    > 0
                                            || db.queryForObject(
                                                            "SELECT COUNT(*) FROM agent_tool_call"
                                                                    + " WHERE run_id=?",
                                                            Integer.class,
                                                            run.id())
                                                    > 0) return CapacityWaitResult.UNSAFE;
                                    long deadline = Math.min(at + 60000L, generationDeadlineAt),
                                            previous = number(state, "model_wait_deadline");
                                    if (previous > 0) deadline = Math.min(deadline, previous);
                                    var taskDeadline =
                                            db.queryForList(
                                                    "SELECT deadline FROM agent_api_task WHERE"
                                                            + " run_id=?",
                                                    Long.class,
                                                    run.id());
                                    if (!taskDeadline.isEmpty())
                                        deadline = Math.min(deadline, taskDeadline.getFirst());
                                    at = now();
                                    if (expireApiTaskLocked(current.sessionId(), current.id()))
                                        return CapacityWaitResult.EXPIRED;
                                    // A heartbeat can renew without taking the session lock.
                                    // Recheck the
                                    // live row in the UPDATE rather than rejecting from an older
                                    // lease snapshot.
                                    if (db.update(
                                                    "UPDATE agent_run SET model_wait_deadline=?"
                                                        + " WHERE run_id=? AND status='RUNNING' AND"
                                                        + " execution_epoch=? AND owner_id=? AND"
                                                        + " lease_until>?",
                                                    deadline,
                                                    run.id(),
                                                    run.epoch(),
                                                    run.owner(),
                                                    at)
                                            != 1) return CapacityWaitResult.FENCED;
                                    if (at >= deadline) {
                                        expireModelCapacityWaitLocked(current, at);
                                        return CapacityWaitResult.EXPIRED;
                                    }
                                    var decision =
                                            RecoveryDecisions.waitForCapacity(
                                                    failure,
                                                    true,
                                                    Math.min(
                                                            Math.max(at + 1000L, retryAt),
                                                            deadline));
                                    long ready = decision.nextRetryAt();
                                    RunRecoveryDecisions.record(
                                            db, current, Stage.CAPACITY, decision, at);
                                    db.update(
                                            "UPDATE agent_run SET"
                                                + " status='CREATED',execution_epoch=execution_epoch+1,owner_id=NULL,lease_until=0,finished_at=0,updated_at=?,model_not_before=?,model_wait_attempts=model_wait_attempts+1,recovery_mode='UNSTARTED'"
                                                + " WHERE run_id=?",
                                            at,
                                            ready,
                                            run.id());
                                    finishStages(current, "CREATED", "model_capacity_wait");
                                    transition(
                                            run.id(), "RUNNING", "CREATED", "model_capacity_wait");
                                    append(
                                            run.sessionId(),
                                            ServerEvent.newBuilder()
                                                    .setType("run.requeued")
                                                    .setGenerationId(run.id())
                                                    .setText(
                                                            "Shared model capacity is temporarily"
                                                                    + " unavailable; queued until"
                                                                    + " capacity can be retried."));
                                    return CapacityWaitResult.DEFERRED;
                                });
        return governance == null ? defer.get() : governance.session(run.sessionId(), defer);
    }

    private record CapacityWaitCursor(long deadline, String run) {}

    private static final CapacityWaitCursor CAPACITY_WAIT_START = new CapacityWaitCursor(0, "");
    private CapacityWaitCursor capacityWaitCursor = CAPACITY_WAIT_START;

    /** Bounded maintenance, including when no local worker can execute the saved model policy. */
    public synchronized int expireModelCapacityWaits(int limit) {
        if (limit < 1 || limit > 256)
            throw new IllegalArgumentException("invalid model capacity expiry batch");
        long at = now();
        var rows = capacityWaitExpiryPage(capacityWaitCursor, at, limit);
        if (rows.isEmpty() && !capacityWaitCursor.equals(CAPACITY_WAIT_START)) {
            capacityWaitCursor = CAPACITY_WAIT_START;
            rows = capacityWaitExpiryPage(capacityWaitCursor, at, limit);
        }
        int expired = 0;
        for (var row : rows) {
            String session = (String) row.get("session_id"), id = (String) row.get("run_id");
            capacityWaitCursor = new CapacityWaitCursor(number(row, "model_wait_deadline"), id);
            Supplier<Integer> expire =
                    () ->
                            transaction(
                                    () -> {
                                        var kinds =
                                                db.queryForList(
                                                        "SELECT execution_kind FROM agent_session"
                                                            + " WHERE session_id=? FOR UPDATE SKIP"
                                                            + " LOCKED",
                                                        String.class,
                                                        session);
                                        if (kinds.isEmpty()
                                                || "API".equals(kinds.getFirst())
                                                        && !apiMaintenanceAvailable()) return 0;
                                        lock(session);
                                        Run current = run(id);
                                        return current != null
                                                        && current.status().equals("CREATED")
                                                        && expireModelCapacityWaitLocked(
                                                                current, now())
                                                ? 1
                                                : 0;
                                    });
            expired +=
                    governance == null ? expire.get() : governance.trySession(session, expire, 0);
        }
        return expired;
    }

    private List<Map<String, Object>> capacityWaitExpiryPage(
            CapacityWaitCursor cursor, long at, int limit) {
        return db.queryForList(
                "SELECT run_id,session_id,model_wait_deadline FROM agent_run WHERE status='CREATED'"
                        + executionBoundary("")
                        + " AND model_wait_deadline>0 AND model_wait_deadline<=? AND"
                        + " (model_wait_deadline>? OR (model_wait_deadline=? AND run_id>?)) ORDER"
                        + " BY model_wait_deadline,run_id LIMIT ?",
                at,
                cursor.deadline(),
                cursor.deadline(),
                cursor.run(),
                limit);
    }

    /** Caller owns the session lock; authorization expiry must not prevent terminal maintenance. */
    private boolean expireModelCapacityWaitLocked(Run current, long at) {
        if ("API"
                        .equals(
                                db.queryForObject(
                                        "SELECT execution_kind FROM agent_session WHERE"
                                                + " session_id=?",
                                        String.class,
                                        current.sessionId()))
                && !apiMaintenanceAvailable()) return false;
        long deadline = modelCapacityDeadline(current.id());
        if (deadline <= 0
                || deadline > at
                || !Set.of("CREATED", "RUNNING").contains(current.status())) return false;
        if (expireApiTaskLocked(current.sessionId(), current.id())) return true;
        db.update(
                "UPDATE agent_api_task SET error_code='MODEL_CAPACITY_WAIT_EXPIRED' WHERE run_id=?"
                        + " AND error_code IS NULL",
                current.id());
        db.update(
                "UPDATE agent_run SET"
                    + " status='FAILED',execution_epoch=execution_epoch+1,owner_id=NULL,lease_until=0,finished_at=?,updated_at=?"
                    + " WHERE run_id=?",
                at,
                at,
                current.id());
        RunRecoveryDecisions.record(
                db,
                current,
                Stage.TERMINAL,
                RecoveryDecisions.terminal(
                        RecoveryDecisions.forCode("MODEL_CAPACITY_WAIT_EXPIRED"),
                        RunRecoveryDecisions.effects(db, current.id())),
                at);
        finishStages(current, "FAILED", "model_capacity_wait_expired");
        transition(current.id(), current.status(), "FAILED", "model_capacity_wait_expired");
        append(
                current.sessionId(),
                ServerEvent.newBuilder()
                        .setType("generation.failed")
                        .setGenerationId(current.id())
                        .setText("Model capacity waiting exceeded the execution deadline."));
        return true;
    }

    public boolean active(Run run) {
        if (businessAdmissions != null && !businessAdmissions.active(run.id())) return false;
        if (security != null && security.enabled()) {
            try {
                security.executionIdentity(run);
            } catch (ProtocolException ex) {
                return false;
            }
        }
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run WHERE run_id=? AND status='RUNNING' AND"
                                + " execution_epoch=? AND owner_id=? AND lease_until>?",
                        Integer.class,
                        run.id(),
                        run.epoch(),
                        run.owner(),
                        now())
                == 1;
    }

    public boolean renew(Run run, long lease) {
        if (!active(run)) return false;
        long at = now();
        return db.update(
                        "UPDATE agent_run SET lease_until=? WHERE run_id=? AND status='RUNNING' AND"
                                + " execution_epoch=? AND owner_id=? AND lease_until>?",
                        at + lease,
                        run.id(),
                        run.epoch(),
                        run.owner(),
                        at)
                == 1;
    }

    public boolean fenced(Run run, Runnable change) {
        return transaction(
                () -> {
                    lock(run.sessionId());
                    if (!active(run)) return false;
                    change.run();
                    return true;
                });
    }

    public void transcript(Run run, String text) {
        fenced(
                run,
                () -> {
                    db.update("UPDATE agent_run SET input_text=? WHERE run_id=?", text, run.id());
                    append(
                            run.sessionId(),
                            ServerEvent.newBuilder()
                                    .setType("transcript.final")
                                    .setGenerationId(run.id())
                                    .setText(text));
                });
    }

    public void step(Run run, String key, String status) {
        fenced(
                run,
                () -> {
                    // A missing-key UPDATE followed by INSERT can deadlock on InnoDB gap locks
                    // when different sessions write their first step concurrently.
                    long at = now(), finished = status.equals("RUNNING") ? 0 : at;
                    var prior =
                            db.queryForList(
                                    "SELECT to_status FROM agent_run_transition WHERE run_id=? AND"
                                        + " execution_epoch=? AND kind='STEP' AND step_key=? ORDER"
                                        + " BY transition_id DESC LIMIT 1",
                                    String.class,
                                    run.id(),
                                    run.epoch(),
                                    key);
                    journal(
                            run,
                            "STEP",
                            key,
                            prior.isEmpty() ? null : prior.getFirst(),
                            status,
                            "stage_update",
                            at);
                    db.update(
                            "INSERT INTO"
                                + " agent_step(run_id,step_key,status,updated_at,started_at,finished_at)"
                                + " VALUES(?,?,?,?,?,?) ON DUPLICATE KEY UPDATE"
                                + " status=?,updated_at=?,started_at=CASE WHEN started_at=0 THEN ?"
                                + " ELSE started_at END,finished_at=?",
                            run.id(),
                            key,
                            status,
                            at,
                            at,
                            finished,
                            status,
                            at,
                            at,
                            finished);
                });
    }

    public void complete(Run run, String text) {
        fenced(
                run,
                () -> {
                    var api = apiTasks == null ? null : apiTasks.getIfAvailable();
                    if (api != null) api.complete(run, text);
                    db.update(
                            "UPDATE agent_run SET"
                                    + " status='COMPLETED',output_text=?,finished_at=?,updated_at=?"
                                    + " WHERE run_id=?",
                            text,
                            now(),
                            now(),
                            run.id());
                    finishStages(run, "COMPLETED", "run_completed");
                    transition(run.id(), "RUNNING", "COMPLETED", "execution_completed");
                    append(
                            run.sessionId(),
                            ServerEvent.newBuilder()
                                    .setType("text.final")
                                    .setGenerationId(run.id())
                                    .setText(text));
                    append(
                            run.sessionId(),
                            ServerEvent.newBuilder()
                                    .setType("generation.completed")
                                    .setGenerationId(run.id()));
                });
    }

    public void fail(Run run, String reason) {
        fail(run, null, reason);
    }

    /**
     * Persist the public error code before projecting the failure event, under the same live owner
     * fence.
     */
    public void fail(Run run, String code, String reason) {
        if (code != null && !code.isEmpty() && !code.matches("[A-Z][A-Z0-9_]{0,63}"))
            throw new IllegalArgumentException("invalid public task error code");
        fail(
                run,
                RecoveryDecisions.forCode(
                        code == null || code.isEmpty() ? "EXECUTION_FAILED" : code),
                reason,
                code != null && !code.isEmpty());
    }

    /** Native and external engines share classification and the same live terminal fence. */
    public void fail(Run run, Throwable error) {
        var failure = RecoveryDecisions.classify(error);
        fail(run, failure, failure.code() + ": " + failure.reason(), true);
    }

    private void fail(Run run, Failure failure, String reason, boolean persistPublicCode) {
        String code = failure.code();
        fenced(
                run,
                () -> {
                    var previousCodes =
                            db.queryForList(
                                    "SELECT error_code FROM agent_api_task WHERE run_id=?",
                                    String.class,
                                    run.id());
                    Failure terminalFailure =
                            previousCodes.isEmpty() || previousCodes.getFirst() == null
                                    ? failure
                                    : RecoveryDecisions.forCode(previousCodes.getFirst());
                    if (persistPublicCode)
                        db.update(
                                "UPDATE agent_api_task SET error_code=? WHERE run_id=? AND"
                                        + " error_code IS NULL",
                                code,
                                run.id());
                    db.update(
                            "UPDATE agent_tool_call SET"
                                + " status='UNKNOWN',error_code='execution_failed',finished_at=?"
                                + " WHERE run_id=? AND status='STARTED'",
                            now(),
                            run.id());
                    db.update(
                            "UPDATE agent_run SET status='FAILED',finished_at=?,updated_at=? WHERE"
                                    + " run_id=?",
                            now(),
                            now(),
                            run.id());
                    RunRecoveryDecisions.record(
                            db,
                            run,
                            Stage.TERMINAL,
                            RecoveryDecisions.terminal(
                                    terminalFailure, RunRecoveryDecisions.effects(db, run.id())),
                            now());
                    finishStages(run, "FAILED", "execution_failed");
                    transition(run.id(), "RUNNING", "FAILED", "execution_failed");
                    boolean writes =
                            db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=?"
                                                + " AND is_write=1 AND tool_name<>'sandbox_execute'"
                                                + " AND status IN ('COMPLETED','UNKNOWN')",
                                            Integer.class,
                                            run.id())
                                    > 0;
                    String message =
                            writes && !reason.contains("uncertain")
                                    ? "Execution failed after tool writes. Inspect tool history"
                                            + " before retrying; earlier operations may have"
                                            + " completed."
                                    : reason;
                    append(
                            run.sessionId(),
                            ServerEvent.newBuilder()
                                    .setType("generation.failed")
                                    .setGenerationId(run.id())
                                    .setText(message));
                });
    }

    private void journal(
            Run run, String kind, String step, String from, String to, String reason, long at) {
        db.update(
                "INSERT INTO"
                    + " agent_run_transition(run_id,session_id,kind,step_key,from_status,to_status,reason_code,owner_id,execution_epoch,occurred_at)"
                    + " VALUES(?,?,?,?,?,?,?,?,?,?)",
                run.id(),
                run.sessionId(),
                kind,
                step,
                from,
                to,
                reason,
                run.owner(),
                run.epoch(),
                at);
    }

    private void committedObservation(String operation, String outcome) {
        if (telemetry == null) return;
        org.springframework.transaction.support.TransactionSynchronizationManager
                .registerSynchronization(
                        new org.springframework.transaction.support.TransactionSynchronization() {
                            @Override
                            public void afterCommit() {
                                try {
                                    telemetry.event(operation, outcome);
                                } catch (RuntimeException ignored) {
                                    /* Observability cannot undo a committed transition. */
                                }
                            }
                        });
    }

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.springframework.beans.factory.ObjectProvider<
                    org.streamagent.infrastructure.execution.TerminalRunHints>
            terminalRunHints;

    private void transition(String id, String from, String to, String reason) {
        Run current = run(id);
        long at = now();
        journal(current, "RUN", null, from, to, reason, at);
        committedObservation("task.transition", to.toLowerCase(java.util.Locale.ROOT));
        if (to.equals("RUNNING"))
            db.update(
                    "INSERT INTO"
                        + " agent_run_attempt(run_id,execution_epoch,owner_id,status,reason_code,started_at)"
                        + " VALUES(?,?,?,'RUNNING',?,?)",
                    id,
                    current.epoch(),
                    current.owner(),
                    reason,
                    at);
        else if ("RUNNING".equals(from))
            db.update(
                    "UPDATE agent_run_attempt SET status=?,reason_code=?,finished_at=? WHERE"
                            + " run_id=? AND status='RUNNING'",
                    to,
                    reason,
                    at,
                    id);
        // Independent advisory notification: it cannot undo the transaction, and never invokes
        // settlement on the writer thread. No synchronization means no trustworthy commit signal.
        if (terminalRunHints != null
                && Set.of("COMPLETED", "FAILED", "CANCELLED").contains(to)
                && org.springframework.transaction.support.TransactionSynchronizationManager
                        .isSynchronizationActive())
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support
                                    .TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    try {
                                        var hints = terminalRunHints.getIfAvailable();
                                        if (hints != null) hints.committed();
                                    } catch (RuntimeException ignored) {
                                        // A lost hint is repaired by the independent SQL sweep.
                                    }
                                }
                            });
        // A hint only: never lock/update parent workflows while holding a child session lock.
        if (workflowNotifications != null
                && Set.of("COMPLETED", "FAILED", "CANCELLED", "RECOVERY_REQUIRED").contains(to))
            org.springframework.transaction.support.TransactionSynchronizationManager
                    .registerSynchronization(
                            new org.springframework.transaction.support
                                    .TransactionSynchronization() {
                                @Override
                                public void afterCommit() {
                                    try {
                                        workflowNotifications.committed();
                                    } catch (RuntimeException ignored) {
                                    }
                                }
                            });
    }

    private void finishStages(Run run, String status, String reason) {
        long at = now();
        for (String key :
                db.queryForList(
                        "SELECT step_key FROM agent_step WHERE run_id=? AND status='RUNNING'",
                        String.class,
                        run.id())) journal(run, "STEP", key, "RUNNING", status, reason, at);
        db.update(
                "UPDATE agent_step SET status=?,finished_at=?,updated_at=? WHERE run_id=? AND"
                        + " status='RUNNING'",
                status,
                at,
                at,
                run.id());
    }

    public Map<String, Object> executionHistory(String session, String id, long after, int limit) {
        if (after < 0 || limit < 1 || limit > 200)
            throw new IllegalArgumentException("invalid history page");
        return sessionTransaction(
                session,
                () -> {
                    Run current = run(id);
                    if (current == null || !session.equals(current.sessionId()))
                        throw new IllegalArgumentException("unknown run");
                    var entries =
                            auditRows(
                                    "SELECT"
                                        + " transition_id,kind,step_key,from_status,to_status,reason_code,owner_id,execution_epoch,occurred_at"
                                        + " FROM agent_run_transition WHERE run_id=? AND"
                                        + " transition_id>? ORDER BY transition_id LIMIT ?",
                                    id,
                                    after,
                                    limit + 1);
                    boolean more = entries.size() > limit;
                    if (more) entries = new ArrayList<>(entries.subList(0, limit));
                    var result = new LinkedHashMap<String, Object>();
                    result.put("run_id", id);
                    result.put("status", current.status());
                    result.put(
                            "recovery_mode",
                            db.queryForObject(
                                    "SELECT recovery_mode FROM agent_run WHERE run_id=?",
                                    String.class,
                                    id));
                    result.put(
                            "recovery_attempts",
                            db.queryForObject(
                                    "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                                    Integer.class,
                                    id));
                    result.put(
                            "retry_of_run",
                            db.queryForObject(
                                    "SELECT retry_of_run FROM agent_run WHERE run_id=?",
                                    String.class,
                                    id));
                    result.put("entries", entries);
                    result.put("has_more", more);
                    result.put(
                            "next_after",
                            entries.isEmpty() ? after : number(entries.getLast(), "transition_id"));
                    result.put(
                            "attempts",
                            auditRows(
                                    "SELECT"
                                        + " execution_epoch,owner_id,status,reason_code,started_at,finished_at"
                                        + " FROM agent_run_attempt WHERE run_id=? ORDER BY"
                                        + " execution_epoch LIMIT 200",
                                    id));
                    return result;
                });
    }

    private List<Map<String, Object>> auditRows(String sql, Object... arguments) {
        return db.query(
                sql,
                (row, index) -> {
                    var values = new LinkedHashMap<String, Object>();
                    var metadata = row.getMetaData();
                    for (int column = 1; column <= metadata.getColumnCount(); column++)
                        values.put(
                                metadata.getColumnLabel(column).toLowerCase(java.util.Locale.ROOT),
                                row.getObject(column));
                    return values;
                },
                arguments);
    }

    public record RecoveryAssessment(
            String run_id,
            String status,
            String action,
            boolean retry_requires_new_run,
            boolean checkpoint_resume_supported,
            int completed_writes,
            int uncertain_writes) {}

    /**
     * Advisory only: callers must still reconcile external effects and revalidate retry admission.
     */
    public RecoveryAssessment recoveryAssessment(String session, String id) {
        return sessionTransaction(
                session,
                () -> {
                    Run run = run(id);
                    if (run == null || !session.equals(run.sessionId()))
                        throw new IllegalArgumentException("unknown run");
                    int completed =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=? AND"
                                            + " is_write=1 AND status='COMPLETED'",
                                    Integer.class,
                                    id);
                    int uncertain =
                            db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=? AND"
                                            + " is_write=1 AND status IN ('STARTED','UNKNOWN')",
                                    Integer.class,
                                    id);
                    boolean retryable =
                            Set.of("RECOVERY_REQUIRED", "FAILED", "CANCELLED")
                                    .contains(run.status());
                    String action =
                            switch (run.status()) {
                                case "CREATED" -> "WAIT_FOR_WORKER";
                                case "RUNNING" -> "WAIT_FOR_EXECUTION_OR_LEASE_RECOVERY";
                                case "COMPLETED" -> "REPLAY_COMMITTED_OUTPUT";
                                default ->
                                        uncertain > 0
                                                        || completed > 0
                                                        || RunRecoveryDecisions
                                                                .requiresReconciliation(db, id)
                                                ? "RECONCILE_BUSINESS_EFFECTS_BEFORE_RETRY"
                                                : "EXPLICIT_RETRY_NEW_RUN";
                            };
                    return new RecoveryAssessment(
                            id, run.status(), action, retryable, false, completed, uncertain);
                });
    }

    public void recoverExpired() {
        recoverExpired(32, 250);
    }

    private record RecoveryCursor(long leaseUntil, String runId) {}

    private static final RecoveryCursor RECOVERY_START = new RecoveryCursor(Long.MIN_VALUE, "");
    private RecoveryCursor recoveryCursor = RECOVERY_START;

    /** Bounded admission budget; a JDBC operation already in flight follows its own timeout. */
    public synchronized int recoverExpired(int batch, long workBudgetMs) {
        return recoverExpired(batch, workBudgetMs, 0);
    }

    public synchronized int recoverExpired(int batch, long workBudgetMs, int maxRestarts) {
        if (batch < 1 || batch > 256 || workBudgetMs < 1 || workBudgetMs > 5000)
            throw new IllegalArgumentException("invalid recovery limits");
        if (maxRestarts < 0 || maxRestarts > 10)
            throw new IllegalArgumentException("invalid automatic recovery limit");
        long at = now();
        var expired = expiredPage(recoveryCursor, at, batch);
        if (expired.isEmpty() && !recoveryCursor.equals(RECOVERY_START)) {
            recoveryCursor = RECOVERY_START;
            expired = expiredPage(recoveryCursor, at, batch);
        }
        // Candidate selection follows JDBC timeouts; the processing budget starts after selection.
        long deadline =
                System.nanoTime()
                        + java.util.concurrent.TimeUnit.MILLISECONDS.toNanos(workBudgetMs);
        int recovered = 0;
        boolean attempted = false;
        for (var row : expired) {
            if (attempted && System.nanoTime() >= deadline) break;
            attempted = true;
            recoveryCursor =
                    new RecoveryCursor(
                            ((Number) row.get("lease_until")).longValue(),
                            (String) row.get("run_id"));
            recovered +=
                    transaction(
                            () -> {
                                String session = (String) row.get("session_id"),
                                        id = (String) row.get("run_id");
                                // Keep session -> run lock order. Another worker's recovery must
                                // not wait on this session.
                                var kinds =
                                        db.queryForList(
                                                "SELECT execution_kind FROM agent_session WHERE"
                                                        + " session_id=? FOR UPDATE SKIP LOCKED",
                                                String.class,
                                                session);
                                if (kinds.isEmpty()) return 0;
                                boolean application = "API".equals(kinds.getFirst());
                                if (application && !apiMaintenanceAvailable()) return 0;
                                // A task whose deadline has passed must expire before recovery can
                                // publish a terminal failure.
                                if (application && expireApiTaskLocked(session, id)) return 1;
                                if (application && !apiTasks.getIfAvailable().executable(session))
                                    return 0;
                                long checkedAt = now();
                                var state =
                                        db.queryForList(
                                                "SELECT recovery_attempts,output_seq,recovery_mode"
                                                        + " FROM agent_run WHERE run_id=?",
                                                id);
                                if (state.isEmpty()) return 0;
                                Run previous = run(id);
                                boolean model =
                                        db.queryForObject(
                                                        "SELECT COUNT(*) FROM agent_model_usage"
                                                                + " WHERE run_id=?",
                                                        Integer.class,
                                                        id)
                                                > 0;
                                boolean tools =
                                        db.queryForObject(
                                                        "SELECT COUNT(*) FROM agent_tool_call WHERE"
                                                                + " run_id=?",
                                                        Integer.class,
                                                        id)
                                                > 0;
                                Object mode = state.getFirst().get("recovery_mode");
                                boolean preparation =
                                        "UNSTARTED".equals(mode)
                                                || Set.of("REPLAYABLE", "MODEL_RETRYABLE")
                                                                .contains(mode)
                                                        && (previous.audio() == null
                                                                || previous.audio().length == 0);
                                boolean replaySafe =
                                        number(state.getFirst(), "output_seq") == 0
                                                && !tools
                                                && (!model || "MODEL_RETRYABLE".equals(mode))
                                                && preparation;
                                var recoveryDecision =
                                        RecoveryDecisions.lease(
                                                replaySafe,
                                                (int) number(state.getFirst(), "recovery_attempts"),
                                                maxRestarts,
                                                RunRecoveryDecisions.effects(db, id),
                                                checkedAt);
                                boolean restart =
                                        recoveryDecision.action() == Action.RETRY_SAME_RUN;
                                String decision =
                                        restart
                                                ? "requeued"
                                                : maxRestarts == 0
                                                        ? "disabled"
                                                        : number(
                                                                                state.getFirst(),
                                                                                "recovery_attempts")
                                                                        >= maxRestarts
                                                                ? "limit_reached"
                                                                : number(
                                                                                        state
                                                                                                .getFirst(),
                                                                                        "output_seq")
                                                                                > 0
                                                                        ? "blocked_output"
                                                                        : tools
                                                                                ? "blocked_tools"
                                                                                : model
                                                                                        ? "blocked_model"
                                                                                        : "blocked_preparation";
                                int n =
                                        db.update(
                                                "UPDATE agent_run SET"
                                                    + " status='RECOVERY_REQUIRED',execution_epoch=execution_epoch+1,finished_at=?,updated_at=?"
                                                    + " WHERE run_id=? AND status='RUNNING' AND"
                                                    + " lease_until<=?",
                                                checkedAt,
                                                checkedAt,
                                                id,
                                                checkedAt);
                                if (n > 0) {
                                    RunRecoveryDecisions.record(
                                            db,
                                            previous,
                                            Stage.LEASE_RECOVERY,
                                            recoveryDecision,
                                            checkedAt);
                                    db.update(
                                            "UPDATE agent_tool_call SET"
                                                + " status='UNKNOWN',error_code='execution_lost',finished_at=?"
                                                + " WHERE run_id=? AND status='STARTED'",
                                            checkedAt,
                                            id);
                                    finishStages(previous, "RECOVERY_REQUIRED", "lease_expired");
                                    transition(
                                            id,
                                            "RUNNING",
                                            "RECOVERY_REQUIRED",
                                            restart
                                                    ? "lease_expired"
                                                    : "lease_expired_" + decision);
                                    if (restart) {
                                        committedObservation(
                                                "worker.recovery.decision", "requeued");
                                        var priorContext =
                                                db.queryForList(
                                                        "SELECT"
                                                            + " provenance,context_characters,created_at"
                                                            + " FROM agent_run_context WHERE"
                                                            + " run_id=?",
                                                        id);
                                        if (!priorContext.isEmpty())
                                            append(
                                                    session,
                                                    ServerEvent.newBuilder()
                                                            .setType("run.context_archived")
                                                            .setGenerationId(id)
                                                            .setText(
                                                                    json(priorContext.getFirst())));
                                        db.update(
                                                "UPDATE agent_run SET"
                                                    + " status='CREATED',owner_id=NULL,lease_until=0,finished_at=0,recovery_attempts=recovery_attempts+1,recovery_mode='UNSTARTED'"
                                                    + " WHERE run_id=?",
                                                id);
                                        transition(
                                                id,
                                                "RECOVERY_REQUIRED",
                                                "CREATED",
                                                "automatic_restart");
                                        append(
                                                session,
                                                ServerEvent.newBuilder()
                                                        .setType("run.requeued")
                                                        .setGenerationId(id)
                                                        .setText(
                                                                "Execution lease expired before"
                                                                    + " model admission, output or"
                                                                    + " tool calls, with"
                                                                    + " replay-safe preparation;"
                                                                    + " queued for automatic"
                                                                    + " restart."));
                                    } else {
                                        committedObservation("worker.recovery.decision", decision);
                                        append(
                                                session,
                                                ServerEvent.newBuilder()
                                                        .setType("run.recovery_required")
                                                        .setGenerationId(id)
                                                        .setText(
                                                                "Execution lease expired; automatic"
                                                                    + " restart blocked by model"
                                                                    + " admission, preparation"
                                                                    + " safety, output, tool"
                                                                    + " history or restart limit."
                                                                    + " Inspect history before"
                                                                    + " retrying."));
                                    }
                                }
                                return n;
                            });
        }
        return recovered;
    }

    private List<Map<String, Object>> expiredPage(RecoveryCursor cursor, long at, int batch) {
        return db.queryForList(
                "SELECT run_id,session_id,lease_until FROM agent_run WHERE status='RUNNING'"
                        + executionBoundary("")
                        + " AND lease_until<=? AND (lease_until>? OR (lease_until=? AND run_id>?))"
                        + " ORDER BY lease_until,run_id LIMIT ?",
                at,
                cursor.leaseUntil(),
                cursor.leaseUntil(),
                cursor.runId(),
                batch);
    }

    public List<Models.Message> history(String session) {
        return history(session, null);
    }

    public List<Models.Message> history(String session, String modelMode) {
        var pairs =
                db.query(
                        "SELECT r.input_text,r.output_text,ctx.provenance FROM agent_run r JOIN"
                            + " agent_command c ON c.command_id=r.command_id LEFT JOIN"
                            + " agent_run_context ctx ON ctx.run_id=r.run_id WHERE r.session_id=?"
                            + " AND r.status='COMPLETED' ORDER BY c.client_seq DESC LIMIT 10",
                        (r, i) -> {
                            if (modelMode != null) {
                                String provenance = r.getString(3);
                                // Legacy runs may contain simulated replies copied by a live model.
                                // Require recorded provenance.
                                if (provenance == null) return List.<Models.Message>of();
                                try {
                                    if (!modelMode.equals(
                                            json.readTree(provenance).path("model_mode").asText()))
                                        return List.<Models.Message>of();
                                } catch (java.io.IOException ex) {
                                    throw new IllegalStateException(
                                            "invalid stored context provenance", ex);
                                }
                            }
                            return List.of(
                                    new Models.Message("user", r.getString(1)),
                                    new Models.Message("assistant", r.getString(2)));
                        },
                        session);
        var result = new ArrayList<Models.Message>();
        int size = 0;
        for (var pair : pairs) {
            int count = pair.stream().mapToInt(m -> m.content().length()).sum();
            if (size + count > 16000) break;
            result.addAll(0, pair);
            size += count;
        }
        return result;
    }

    public Map<String, Object> snapshot(String session) {
        return transaction(
                () -> {
                    var row = lock(session);
                    return Map.of(
                            "server_seq",
                            number(row, "server_seq"),
                            "expected_client_seq",
                            number(row, "client_seq") + 1,
                            "agent_id",
                            row.get("agent_id"),
                            "runs",
                            db.query(
                                    "SELECT"
                                        + " r.run_id,r.status,r.input_text,r.output_text,r.execution_epoch,r.output_seq,r.played_output_seq,r.trace_parent"
                                        + " FROM agent_run r JOIN agent_command c ON"
                                        + " c.command_id=r.command_id WHERE r.session_id=? ORDER BY"
                                        + " c.client_seq DESC LIMIT 20",
                                    (r, i) ->
                                            Map.of(
                                                    "run_id",
                                                    r.getString(1),
                                                    "status",
                                                    r.getString(2),
                                                    "input_text",
                                                    r.getString(3),
                                                    "output_text",
                                                    r.getString(4),
                                                    "execution_epoch",
                                                    r.getLong(5),
                                                    "output_seq",
                                                    r.getLong(6),
                                                    "played_output_seq",
                                                    r.getLong(7),
                                                    "trace_parent",
                                                    r.getString(8)),
                                    session));
                });
    }

    public record Pending(String id, byte[] payload) {}

    public boolean outboxEnabled() {
        return outboxEnabled;
    }

    /** Discard only explicitly abandoned delivery records; retain events for normal replay. */
    public int discardUnpublishedOutbox() {
        if (outboxEnabled || !discardUnpublishedWhenDisabled) return 0;
        return db.update("DELETE FROM agent_outbox WHERE published=0 LIMIT 1000");
    }

    public List<Pending> pendingOutbox(int limit) {
        return db.query(
                "SELECT o.event_id,e.event_payload FROM agent_outbox o JOIN agent_event e ON"
                        + " e.event_id=o.event_id WHERE o.published=0 AND o.available_at<=? AND NOT"
                        + " EXISTS (SELECT 1 FROM agent_outbox prior WHERE"
                        + " prior.session_id=o.session_id AND prior.server_seq<o.server_seq AND"
                        + " prior.published=0) ORDER BY o.session_id,o.server_seq LIMIT ?",
                (r, i) -> new Pending(r.getString(1), r.getBytes(2)),
                now(),
                limit);
    }

    public void published(String event) {
        db.update("UPDATE agent_outbox SET published=1 WHERE event_id=?", event);
    }

    public void retryOutbox(String event) {
        db.update(
                "UPDATE agent_outbox SET attempts=attempts+1,available_at=? WHERE event_id=?",
                now() + 5000,
                event);
    }

    public String json(Object value) {
        try {
            return json.writeValueAsString(value);
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private String fingerprint(Command c) {
        try {
            var digest = MessageDigest.getInstance("SHA-256");
            digest.update(
                    json(List.of(c.type(), c.text(), c.target())).getBytes(StandardCharsets.UTF_8));
            if (c.audio() != null) digest.update(c.audio());
            return HexFormat.of().formatHex(digest.digest());
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String hash(byte[] value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(value));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
