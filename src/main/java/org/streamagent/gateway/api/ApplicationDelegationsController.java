package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.*;

/**
 * Trusted backend delegation references; every operation still authenticates the application API
 * key.
 */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
@RequestMapping("/api/v3/delegations")
public final class ApplicationDelegationsController {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            new com.fasterxml.jackson.databind.ObjectMapper();
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final ApplicationDelegations delegations;

    public ApplicationDelegationsController(
            DatabaseTasks database,
            ApiAccess access,
            ApiTransport transport,
            ApplicationDelegations delegations) {
        this.database = database;
        this.access = access;
        this.transport = transport;
        this.delegations = delegations;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private ApiAccess.Principal caller(ServerHttpRequest request, String scope) {
        return transport.authenticate(request, access, scope);
    }

    private static String text(JsonNode body, String name) {
        if (!body.path(name).isTextual()) throw new ApiProblem(400, "INVALID_REQUEST");
        return body.get(name).textValue();
    }

    private static Set<String> strings(JsonNode body, String name) {
        var values = body.path(name);
        if (!values.isArray() || values.size() > 64) throw new ApiProblem(400, "INVALID_REQUEST");
        var result = new HashSet<String>();
        for (var value : values)
            if (!value.isTextual() || !result.add(value.textValue()))
                throw new ApiProblem(400, "INVALID_REQUEST");
        return Set.copyOf(result);
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> issue(
            ServerHttpRequest request, @RequestBody String raw) {
        return database.call(
                () -> {
                    var caller = caller(request, "delegations:create");
                    var keys = request.getHeaders().get("Idempotency-Key");
                    if (keys == null || keys.size() != 1)
                        throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                    var body = ExecutionApiJson.parse(raw, 32768);
                    ExecutionApiJson.fields(
                            body,
                            "subject",
                            "capabilities",
                            "scopes",
                            "resources",
                            "connection_ids",
                            "expires_at");
                    var value =
                            new ApplicationDelegations.IssueRequest(
                                    text(body, "subject"),
                                    strings(body, "capabilities"),
                                    strings(body, "scopes"),
                                    strings(body, "resources"),
                                    strings(body, "connection_ids"),
                                    ExecutionApiJson.revision(body, "expires_at"));
                    var receipt = delegations.issue(caller, keys.getFirst(), value);
                    return ResponseEntity.created(
                                    URI.create("/api/v3/delegations/" + receipt.get("id")))
                            .body(
                                    Map.of(
                                            "id",
                                            receipt.get("id"),
                                            "delegation",
                                            projection(receipt.get("delegation"))));
                });
    }

    private static Map<String, Object> projection(Object snapshot) {
        JsonNode value = JSON.valueToTree(snapshot);
        var result = new LinkedHashMap<String, Object>();
        for (String field :
                List.of(
                        "id",
                        "subject",
                        "capabilities",
                        "scopes",
                        "resources",
                        "connections",
                        "revoked")) result.put(field, value.get(field));
        for (var field :
                Map.of(
                                "client_id",
                                "clientId",
                                "policy_revision",
                                "policyRevision",
                                "expires_at",
                                "expiresAt",
                                "created_at",
                                "createdAt")
                        .entrySet()) result.put(field.getKey(), value.get(field.getValue()));
        return result;
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> view(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () -> projection(delegations.view(caller(request, "delegations:read"), id)));
    }

    @DeleteMapping("/{id}")
    public Mono<Map<String, Boolean>> revoke(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () -> {
                    delegations.revoke(caller(request, "delegations:revoke"), id);
                    return Map.of("revoked", true);
                });
    }
}
