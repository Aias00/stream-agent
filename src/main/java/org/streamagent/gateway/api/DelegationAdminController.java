package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
@RequestMapping("/api/admin/console/integrations")
public final class DelegationAdminController {
    private static final com.fasterxml.jackson.databind.ObjectMapper JSON =
            com.fasterxml.jackson.databind.json.JsonMapper.builder()
                    .enable(
                            com.fasterxml.jackson.databind.DeserializationFeature
                                    .FAIL_ON_UNKNOWN_PROPERTIES)
                    .enable(
                            com.fasterxml.jackson.databind.DeserializationFeature
                                    .FAIL_ON_NULL_FOR_PRIMITIVES)
                    .enable(
                            com.fasterxml.jackson.databind.DeserializationFeature
                                    .FAIL_ON_MISSING_CREATOR_PROPERTIES)
                    .disable(
                            com.fasterxml.jackson.databind.DeserializationFeature
                                    .ACCEPT_FLOAT_AS_INT)
                    .disable(com.fasterxml.jackson.databind.MapperFeature.ALLOW_COERCION_OF_SCALARS)
                    .build();
    private final ApplicationDelegations delegations;
    private final ManagedConnections connections;
    private final ConnectionCatalog catalog;
    private final AdminSecurity admin;
    private final DatabaseTasks database;
    private final ApiTransport transport;

    public DelegationAdminController(
            ApplicationDelegations delegations,
            ManagedConnections connections,
            ConnectionCatalog catalog,
            AdminSecurity admin,
            DatabaseTasks database,
            ApiTransport transport) {
        this.delegations = delegations;
        this.connections = connections;
        this.catalog = catalog;
        this.admin = admin;
        this.database = database;
        this.transport = transport;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private <T> Mono<T> read(ServerHttpRequest request, Supplier<T> action) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return action.get();
                });
    }

    private <T> Mono<T> write(ServerHttpRequest request, Function<String, T> action) {
        return database.call(
                () -> {
                    transport.require(request);
                    return action.apply(admin.authenticate(request, true).actor());
                });
    }

    private static <T> T body(String raw, Class<T> type) {
        var tree = ExecutionApiJson.parse(raw, 32768);
        for (String name :
                List.of("capabilities", "scopes", "connectionIds", "resources", "operations"))
            if (tree.has(name)) {
                var values = tree.get(name);
                if (!values.isArray() || values.size() > ("operations".equals(name) ? 32 : 64))
                    throw new ApiProblem(400, "INVALID_REQUEST");
                var distinct = new HashSet<String>();
                for (var value : values)
                    if (!value.isTextual() || !distinct.add(value.textValue()))
                        throw new ApiProblem(400, "INVALID_REQUEST");
            }
        try {
            return JSON.treeToValue(tree, type);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    @GetMapping("/connection-connectors")
    public Mono<Map<String, Object>> connectors(ServerHttpRequest request) {
        return read(request, () -> Map.of("items", catalog.publicCatalog()));
    }

    @GetMapping("/clients/{id}/delegation-policy")
    public Mono<ApplicationDelegations.Policy> policy(
            ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> delegations.policy(id));
    }

    @PutMapping("/clients/{id}/delegation-policy")
    public Mono<ApplicationDelegations.Policy> policy(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var body = body(raw, ApplicationDelegations.Policy.class);
                    if (!id.equals(body.clientId()))
                        throw new ApiProblem(400, "CLIENT_ID_MISMATCH");
                    return delegations.savePolicy(body, actor);
                });
    }

    @GetMapping("/clients/{id}/connections")
    public Mono<Map<String, Object>> connections(
            ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> Map.of("items", connections.list(id)));
    }

    @PutMapping("/clients/{id}/connections/{connection}")
    public Mono<ManagedConnections.Connection> connection(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String connection,
            @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var body = body(raw, ManagedConnections.Connection.class);
                    if (!id.equals(body.clientId()) || !connection.equals(body.id()))
                        throw new ApiProblem(400, "CONNECTION_ID_MISMATCH");
                    return connections.save(body, actor);
                });
    }
}
