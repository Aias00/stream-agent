package org.streamagent.domain.conversation;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.tools.ArgumentsValidator;
import org.streamagent.domain.tools.ResultValidator;
import org.streamagent.domain.tools.ToolCatalog;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.http.BoundedHttp;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

/**
 * Cross-Run stable operation identity; uncertain writes are queried, never automatically replayed.
 */
@Component
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class BusinessOperations implements AutoCloseable {
    private static final class ReadUnavailable extends RuntimeException {}

    private static final class ReadRejected extends Exception {}

    public record Prepare(
            String connection_id, String operation, String resource_ref, JsonNode parameters) {}

    private final BusinessConnectionGrants grants;
    private final Conversations conversations;
    private final BusinessConnectionSettings settings;
    private final JdbcTemplate db;
    private final DurableStore store;
    private final ApiAccess access;
    private final ObjectMapper json;
    private final Environment env;
    private final TenantGovernance governance;
    private final ToolSettings tools;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

    public BusinessOperations(
            BusinessConnectionGrants grants,
            Conversations conversations,
            BusinessConnectionSettings settings,
            JdbcTemplate db,
            DurableStore store,
            ApiAccess access,
            ObjectMapper json,
            Environment env,
            TenantGovernance governance,
            ToolSettings tools) {
        this.grants = grants;
        this.conversations = conversations;
        this.settings = settings;
        this.db = db;
        this.store = store;
        this.access = access;
        this.json = json;
        this.env = env;
        this.governance = governance;
        this.tools = tools;
    }

    private String encode(Object v) {
        try {
            return json.writeValueAsString(v);
        } catch (Exception failure) {
            throw new IllegalArgumentException("invalid business payload");
        }
    }

    private JsonNode decode(String v) {
        try {
            return json.readTree(v);
        } catch (Exception failure) {
            throw new IllegalStateException("invalid stored business payload");
        }
    }

    private String scope(Map<String, Object> row) {
        return ApiAccess.hash(
                row.get("client_id")
                        + "\n"
                        + row.get("business_tenant")
                        + "\n"
                        + row.get("business_subject"));
    }

    private BusinessConnectionSettings.Connection connection(Map<String, Object> owner, String id) {
        var definition = conversations.forSession((String) owner.get("session_id"));
        var hash = definition.businessAuthorities().get(id);
        if (hash == null || !hash.equals(settings.authority(id)))
            throw new ApiProblem(403, "BUSINESS_CONNECTION_CHANGED");
        return settings.require(id, (String) owner.get("client_id"));
    }

    public Map<String, Object> prepare(
            ApiAccess.Principal caller, String id, String idem, Prepare request) {
        return conversations.command(
                caller,
                "conversations:write",
                () -> {
                    var owner = conversations.owned(caller, id);
                    if (!"OPEN".equals(owner.get("status"))
                            || ((Number) owner.get("expires_at")).longValue() <= store.now())
                        throw new ApiProblem(409, "CONVERSATION_CLOSED");
                    if (request == null
                            || idem == null
                            || !idem.matches("[A-Za-z0-9_.:-]{1,128}")
                            || request.parameters() == null
                            || encode(request.parameters()).length() > 8000)
                        throw new ApiProblem(400, "INVALID_BUSINESS_OPERATION");
                    var c = connection(owner, request.connection_id());
                    var contract = c.getOperations().get(request.operation());
                    if (contract == null || !c.getResources().contains(request.resource_ref()))
                        throw new ApiProblem(403, "BUSINESS_RESOURCE_DENIED");
                    var allowed =
                            conversations
                                    .forSession((String) owner.get("session_id"))
                                    .agent()
                                    .allowedTools();
                    if (!allowed.contains(contract.writes() ? "business_apply" : "business_read"))
                        throw new ApiProblem(403, "BUSINESS_OPERATION_DENIED");
                    grants.resource(
                            caller.clientId(),
                            request.connection_id(),
                            settings.authority(request.connection_id()),
                            request.resource_ref());
                    new ArgumentsValidator(contract.input()).parse(encode(request.parameters()));
                    var sorted = json.convertValue(request.parameters(), Object.class);
                    String canonical;
                    try {
                        canonical =
                                json.copy()
                                        .configure(
                                                SerializationFeature.ORDER_MAP_ENTRIES_BY_KEYS,
                                                true)
                                        .writeValueAsString(sorted);
                    } catch (Exception invalid) {
                        throw new ApiProblem(400, "INVALID_BUSINESS_OPERATION");
                    }
                    String
                            hash =
                                    ApiAccess.hash(
                                            encode(
                                                    List.of(
                                                            request.connection_id(),
                                                            request.operation(),
                                                            request.resource_ref(),
                                                            canonical))),
                            key = ApiAccess.hash(access.scopeKey(caller, idem));
                    var previous =
                            db.queryForList(
                                    "SELECT operation_id,request_hash FROM"
                                            + " agent_conversation_operation WHERE client_id=? AND"
                                            + " idempotency_hash=?",
                                    caller.clientId(),
                                    key);
                    if (!previous.isEmpty()) {
                        if (!hash.equals(previous.getFirst().get("request_hash")))
                            throw new ApiProblem(409, "IDEMPOTENCY_CONFLICT");
                        return viewOwned(owner, (String) previous.getFirst().get("operation_id"));
                    }
                    if (db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_conversation_operation WHERE"
                                            + " conversation_id=?",
                                    Integer.class,
                                    id)
                            >= 128) throw new ApiProblem(429, "BUSINESS_OPERATION_LIMITED");
                    String operation = UUID.randomUUID().toString();
                    db.update(
                            "INSERT INTO"
                                + " agent_conversation_operation(operation_id,conversation_id,client_id,scope_hash,idempotency_hash,request_hash,connection_id,operation_name,resource_ref,parameters_json,authority_hash,writes,created_at,updated_at)"
                                + " VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?)",
                            operation,
                            id,
                            caller.clientId(),
                            scope(owner),
                            key,
                            hash,
                            request.connection_id(),
                            request.operation(),
                            request.resource_ref(),
                            canonical,
                            settings.authority(request.connection_id()),
                            contract.writes(),
                            store.now(),
                            store.now());
                    return viewOwned(owner, operation);
                });
    }

    private Map<String, Object> operation(Map<String, Object> owner, String id) {
        return operation(owner, id, false);
    }

    private Map<String, Object> operation(Map<String, Object> owner, String id, boolean locked) {
        var rows =
                db.queryForList(
                        "SELECT * FROM agent_conversation_operation WHERE operation_id=? AND"
                                + " client_id=? AND scope_hash=?"
                                + (locked ? " FOR UPDATE" : ""),
                        id,
                        owner.get("client_id"),
                        scope(owner));
        if (rows.isEmpty()) throw new ApiProblem(404, "BUSINESS_OPERATION_NOT_FOUND");
        return rows.getFirst();
    }

    private Map<String, Object> viewOwned(Map<String, Object> owner, String id) {
        var op = operation(owner, id);
        connection(owner, (String) op.get("connection_id"));
        grants.resource(
                (String) owner.get("client_id"),
                (String) op.get("connection_id"),
                (String) op.get("authority_hash"),
                (String) op.get("resource_ref"));
        var view = new LinkedHashMap<String, Object>();
        for (String k :
                List.of(
                        "operation_id",
                        "request_hash",
                        "connection_id",
                        "operation_name",
                        "resource_ref",
                        "status",
                        "created_at",
                        "updated_at")) view.put(k, op.get(k));
        if (op.get("receipt_json") != null)
            view.put("receipt", decode((String) op.get("receipt_json")));
        return view;
    }

    public Map<String, Object> view(
            ApiAccess.Principal caller, String conversation, String operation) {
        return conversations.command(
                caller,
                "conversations:read",
                () -> viewOwned(conversations.owned(caller, conversation), operation));
    }

    public Object invoke(ToolCatalog.Invocation invocation, String id, boolean apply, boolean query)
            throws Exception {
        invocation.checkActive();
        var owners =
                db.queryForList(
                        "SELECT * FROM agent_conversation WHERE session_id=?",
                        invocation.run().sessionId());
        if (owners.isEmpty()) throw new ToolFailure("business_identity_required", false);
        var owner = owners.getFirst();
        var op = operation(owner, id);
        String connection = (String) op.get("connection_id");
        var configured = connection(owner, connection);
        grants.resource(
                (String) owner.get("client_id"),
                connection,
                (String) op.get("authority_hash"),
                (String) op.get("resource_ref"));
        var contract = configured.getOperations().get((String) op.get("operation_name"));
        if (contract == null
                || !Objects.equals(op.get("authority_hash"), settings.authority(connection))
                || apply != Boolean.TRUE.equals(op.get("writes")) && !query
                || apply && (!tools.allowWrites() || !tools.allowed().contains("business_apply")))
            throw new ToolFailure("business_operation_denied", false);
        if (query
                && (!Boolean.TRUE.equals(op.get("writes"))
                        || Set.of("PREPARED", "APPLIED", "REJECTED").contains(op.get("status"))))
            return viewOwned(owner, id);
        if (!query && "PREPARED".equals(op.get("status"))) {
            var origins =
                    db.queryForList(
                            "SELECT status,expires_at FROM agent_conversation WHERE"
                                    + " conversation_id=?",
                            op.get("conversation_id"));
            if (origins.isEmpty()
                    || !"OPEN".equals(origins.getFirst().get("status"))
                    || ((Number) origins.getFirst().get("expires_at")).longValue() <= store.now())
                throw new ToolFailure("business_operation_expired", false);
        }
        String readOwner = !apply && !query ? UUID.randomUUID().toString() : "";
        if (!query) {
            var claimed = new java.util.concurrent.atomic.AtomicBoolean();
            if (!store.fenced(
                    invocation.run(),
                    () -> {
                        invocation.checkActive();
                        if (db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_conversation WHERE"
                                                + " conversation_id=? AND status='OPEN' AND"
                                                + " expires_at>?",
                                        Integer.class,
                                        op.get("conversation_id"),
                                        store.now())
                                != 1)
                            throw new java.util.concurrent.CancellationException(
                                    "business operation expired");
                        if (apply)
                            claimed.set(
                                    db.update(
                                                    "UPDATE agent_conversation_operation SET"
                                                        + " status='IN_FLIGHT',updated_at=? WHERE"
                                                        + " operation_id=? AND status='PREPARED'",
                                                    store.now(),
                                                    id)
                                            == 1);
                        else
                            claimed.set(
                                    db.update(
                                                    "UPDATE agent_conversation_operation SET"
                                                        + " status='IN_FLIGHT',read_owner=?,read_lease_until=?,updated_at=?"
                                                        + " WHERE operation_id=? AND writes=FALSE"
                                                        + " AND status IN"
                                                        + " ('PREPARED','UNKNOWN','IN_FLIGHT') AND"
                                                        + " (status<>'IN_FLIGHT' OR"
                                                        + " read_lease_until<=?)",
                                                    readOwner,
                                                    store.now()
                                                            + Math.min(
                                                                    5000, invocation.remainingMs())
                                                            + 1000,
                                                    store.now(),
                                                    id,
                                                    store.now())
                                            == 1);
                    }))
                throw new java.util.concurrent.CancellationException("business operation fenced");
            if (!claimed.get()) {
                var current = operation(owner, id);
                if (!apply && !Set.of("APPLIED", "REJECTED").contains(current.get("status")))
                    throw new ToolFailure("upstream_unavailable", false);
                return viewOwned(owner, id);
            }
        }
        String token = env.getProperty(configured.getCredentialVariable());
        if (token == null
                || token.isBlank()
                || token.length() > 4096
                || token.chars().anyMatch(c -> c < 33 || c > 126)) {
            if (!readOwner.isEmpty()) releaseRead(id, readOwner);
            else if (apply) unknown(invocation, id);
            throw new ToolFailure("business_credential_unavailable", false);
        }
        var payload = new LinkedHashMap<String, Object>();
        payload.put("operation_id", id);
        payload.put("request_hash", op.get("request_hash"));
        payload.put("operation", op.get("operation_name"));
        payload.put("version", contract.version());
        payload.put("resource_ref", op.get("resource_ref"));
        if (!query) payload.put("parameters", decode((String) op.get("parameters_json")));
        try {
            invocation.checkActive();
            connection(owner, connection);
            grants.resource(
                    (String) owner.get("client_id"),
                    connection,
                    (String) op.get("authority_hash"),
                    (String) op.get("resource_ref"));
            long timeout = Math.min(5000, invocation.remainingMs());
            var request =
                    HttpRequest.newBuilder(
                                    URI.create(configured.getEndpoint())
                                            .resolve(query ? "/receipts/query" : "/invoke"))
                            .timeout(Duration.ofMillis(timeout))
                            .header("Authorization", "Bearer " + token)
                            .header("Content-Type", "application/json")
                            .header("X-Agent-App", (String) owner.get("client_id"))
                            .header("X-Agent-Tenant", (String) owner.get("business_tenant"))
                            .header("X-Agent-Subject", (String) owner.get("business_subject"))
                            .header("Idempotency-Key", id)
                            .POST(HttpRequest.BodyPublishers.ofString(encode(payload)))
                            .build();
            var response = BoundedHttp.send(http, request, timeout, 32768);
            if (response.statusCode() < 200 || response.statusCode() >= 300) {
                if (!readOwner.isEmpty()) {
                    if (response.statusCode() == 429 || response.statusCode() >= 500)
                        throw new ReadUnavailable();
                    throw new ReadRejected();
                }
                throw new IllegalStateException("business response unavailable");
            }
            var receipt = json.readTree(response.body());
            if (receipt == null
                    || !receipt.isObject()
                    || !receipt.path("operation_id").isTextual()
                    || !receipt.path("request_hash").isTextual()
                    || !receipt.path("status").isTextual())
                throw new IllegalStateException("business receipt malformed");
            var names = receipt.fieldNames();
            while (names.hasNext())
                if (!Set.of(
                                "operation_id",
                                "request_hash",
                                "status",
                                "receipt_id",
                                "result",
                                "error_code")
                        .contains(names.next()))
                    throw new IllegalStateException("business receipt envelope mismatch");
            String state = receipt.path("status").asText();
            if (!readOwner.isEmpty() && Set.of("UNKNOWN", "PREPARED").contains(state))
                throw new ReadUnavailable();
            if (receipt.has("receipt_id")
                            && (!receipt.path("receipt_id").isTextual()
                                    || receipt.path("receipt_id").asText().length() > 128)
                    || receipt.has("error_code")
                            && (!receipt.path("error_code").isTextual()
                                    || !receipt.path("error_code")
                                            .asText()
                                            .matches("[A-Za-z0-9_.-]{1,64}"))
                    || !state.equals("APPLIED") && receipt.has("result"))
                throw new IllegalStateException("business receipt envelope mismatch");
            if (!id.equals(receipt.path("operation_id").asText())
                    || !op.get("request_hash").equals(receipt.path("request_hash").asText())
                    || !Set.of("APPLIED", "REJECTED", "UNKNOWN", "PREPARED").contains(state)
                    || state.equals("APPLIED") && receipt.path("receipt_id").asText().isBlank()
                    || !query && state.equals("PREPARED"))
                throw new IllegalStateException("business receipt mismatch");
            if (state.equals("APPLIED"))
                new ResultValidator(contract.output())
                        .validate(receipt.path("result"), json, 16000);
            // A query returning PREPARED does not authorize an implicit second write.
            String next = state.equals("PREPARED") ? "UNKNOWN" : state;
            if (!store.fenced(
                    invocation.run(),
                    () -> {
                        invocation.checkActive();
                        connection(owner, connection);
                        var current = operation(owner, id, true);
                        String currentState = (String) current.get("status");
                        if (!readOwner.isEmpty() && !readOwner.equals(current.get("read_owner")))
                            throw new ReadUnavailable();
                        if (Set.of("APPLIED", "REJECTED").contains(currentState)) {
                            if (!next.equals(currentState)
                                    || !receipt.equals(
                                            decode((String) current.get("receipt_json"))))
                                throw new IllegalStateException(
                                        "business terminal receipt conflict");
                        } else
                            db.update(
                                    "UPDATE agent_conversation_operation SET"
                                            + " status=?,receipt_json=?,updated_at=? WHERE"
                                            + " operation_id=?",
                                    next,
                                    encode(receipt),
                                    store.now(),
                                    id);
                    }))
                throw new java.util.concurrent.CancellationException("business receipt fenced");
            return viewOwned(owner, id);
        } catch (Exception failure) {
            if (failure instanceof InterruptedException) Thread.currentThread().interrupt();
            if (!readOwner.isEmpty()) {
                releaseRead(id, readOwner);
                if (failure instanceof java.util.concurrent.CancellationException) throw failure;
                boolean transientFailure =
                        failure instanceof ReadUnavailable
                                || failure instanceof java.io.IOException
                                        && !(failure
                                                instanceof
                                                com.fasterxml.jackson.core.JsonProcessingException)
                                || failure instanceof java.util.concurrent.TimeoutException;
                throw new ToolFailure(
                        transientFailure
                                ? "upstream_unavailable"
                                : failure instanceof ReadRejected
                                        ? "business_request_rejected"
                                        : "business_response_invalid",
                        false);
            }
            if (!query) unknown(invocation, id);
            throw new ToolFailure("business_result_unknown", apply);
        }
    }

    private void releaseRead(String id, String owner) {
        store.transaction(
                () -> {
                    db.update(
                            "UPDATE agent_conversation_operation SET"
                                + " status='PREPARED',read_owner=NULL,read_lease_until=0,updated_at=?"
                                + " WHERE operation_id=? AND writes=FALSE AND status='IN_FLIGHT'"
                                + " AND read_owner=?",
                            store.now(),
                            id,
                            owner);
                    return null;
                });
    }

    private void unknown(ToolCatalog.Invocation invocation, String id) {
        governance.tenant(
                ApiAccess.tenant(
                        (String)
                                db.queryForObject(
                                        "SELECT client_id FROM agent_conversation_operation WHERE"
                                                + " operation_id=?",
                                        String.class,
                                        id)),
                () -> {
                    db.update(
                            "UPDATE agent_conversation_operation SET status='UNKNOWN',updated_at=?"
                                    + " WHERE operation_id=? AND status='IN_FLIGHT'",
                            store.now(),
                            id);
                    return null;
                });
    }

    @jakarta.annotation.PreDestroy
    public void close() {
        http.close();
    }
}
