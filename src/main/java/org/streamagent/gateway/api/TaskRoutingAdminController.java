package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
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
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
@RequestMapping("/api/admin/console/integrations/clients/{client}/routing")
public final class TaskRoutingAdminController {
    private final DatabaseTasks database;
    private final ApiTransport transport;
    private final AdminSecurity admin;
    private final TaskRouting routing;

    public TaskRoutingAdminController(
            DatabaseTasks database,
            ApiTransport transport,
            AdminSecurity admin,
            TaskRouting routing) {
        this.database = database;
        this.transport = transport;
        this.admin = admin;
        this.routing = routing;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private <T> Mono<T> read(ServerHttpRequest request, Supplier<T> work) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return work.get();
                });
    }

    private <T> Mono<T> write(ServerHttpRequest request, Function<String, T> work) {
        return database.call(
                () -> {
                    transport.require(request);
                    return work.apply(admin.authenticate(request, true).actor());
                });
    }

    @GetMapping("/policies")
    public Mono<Map<String, Object>> policies(
            ServerHttpRequest request, @PathVariable String client) {
        return read(request, () -> routing.policies(client));
    }

    @PostMapping(value = "/policies", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<TaskRouting.Publication> publish(
            ServerHttpRequest request, @PathVariable String client, @RequestBody String raw) {
        return write(
                request,
                actor ->
                        routing.publish(
                                client,
                                routing.policyRequest(ExecutionApiJson.parse(raw, 65536)),
                                actor));
    }

    @GetMapping("/policies/{id}/versions/{version}")
    public Mono<TaskRouting.Publication> policy(
            ServerHttpRequest request,
            @PathVariable String client,
            @PathVariable String id,
            @PathVariable String version) {
        return read(request, () -> routing.viewPolicy(client, id, version));
    }

    @PutMapping(
            value = "/policies/{id}/versions/{version}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<TaskRouting.Publication> enabled(
            ServerHttpRequest request,
            @PathVariable String client,
            @PathVariable String id,
            @PathVariable String version,
            @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var body = ExecutionApiJson.parse(raw, 1024);
                    ExecutionApiJson.fields(body, "enabled");
                    if (!body.path("enabled").isBoolean())
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    return routing.enable(
                            client, id, version, body.get("enabled").booleanValue(), actor);
                });
    }

    @GetMapping("/binding")
    public Mono<TaskRouting.Binding> binding(
            ServerHttpRequest request, @PathVariable String client) {
        return read(request, () -> routing.binding(client));
    }

    @PutMapping(value = "/binding", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<TaskRouting.Binding> bind(
            ServerHttpRequest request, @PathVariable String client, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var body = ExecutionApiJson.parse(raw, 4096);
                    ExecutionApiJson.fields(body, "revision", "policyId", "policyVersion", "mode");
                    if (!body.path("policyId").isTextual()
                            || !body.path("policyVersion").isTextual()
                            || !body.path("mode").isTextual())
                        throw new ApiProblem(400, "INVALID_ROUTE_BINDING");
                    return routing.bind(
                            client,
                            new TaskRouting.Binding(
                                    ExecutionApiJson.revision(body, "revision"),
                                    body.get("policyId").textValue(),
                                    body.get("policyVersion").textValue(),
                                    TaskRouting.Mode.valueOf(body.get("mode").textValue())),
                            actor);
                });
    }

    @PostMapping(value = "/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> preview(
            ServerHttpRequest request, @PathVariable String client, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var body = ExecutionApiJson.parse(raw, 65536);
                    ExecutionApiJson.fields(body, "keyId", "request");
                    if (!body.path("keyId").isTextual())
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    return routing.previewAdmin(
                            client,
                            body.get("keyId").textValue(),
                            routing.request(body.get("request")));
                });
    }

    @GetMapping("/binding/history")
    public Mono<Map<String, Object>> history(
            ServerHttpRequest request, @PathVariable String client) {
        return read(request, () -> Map.of("items", routing.bindingHistory(client)));
    }
}
