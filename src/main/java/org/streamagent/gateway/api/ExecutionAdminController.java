package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.CatalogPage;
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
public class ExecutionAdminController {
    private final ExecutionDefinitions definitions;
    private final AdminSecurity admin;
    private final DatabaseTasks database;
    private final ApiTransport transport;

    public ExecutionAdminController(
            ExecutionDefinitions definitions,
            AdminSecurity admin,
            DatabaseTasks database,
            ApiTransport transport) {
        this.definitions = definitions;
        this.admin = admin;
        this.database = database;
        this.transport = transport;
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

    @GetMapping("/execution-definitions")
    public Mono<CatalogPage<Map<String, Object>>> definitions(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> definitions.adminPage(limit, cursor));
    }

    @PostMapping(value = "/execution-definitions", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ExecutionDefinitions.Definition> publish(
            ServerHttpRequest request, @RequestBody String body) {
        return write(
                request,
                actor ->
                        definitions.register(
                                definitions.request(ExecutionApiJson.parse(body, 131072)), actor));
    }

    @PutMapping(
            value = "/execution-definitions/{id}/versions/{version}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Boolean>> state(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String version,
            @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var body = ExecutionApiJson.parse(raw, 131072);
                    ExecutionApiJson.fields(body, "enabled");
                    if (!body.path("enabled").isBoolean())
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    boolean enabled = body.get("enabled").booleanValue();
                    definitions.enable(id, version, enabled, actor);
                    return Map.of("enabled", enabled);
                });
    }

    @GetMapping("/clients/{id}/execution-grants")
    public Mono<ExecutionDefinitions.Grants> grants(
            ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> definitions.grants(id));
    }

    @PutMapping(
            value = "/clients/{id}/execution-grants",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ExecutionDefinitions.Grants> saveGrants(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var body = ExecutionApiJson.parse(raw, 131072);
                    ExecutionApiJson.fields(body, "expectedRevision", "grants");
                    long revision = ExecutionApiJson.revision(body, "expectedRevision");
                    var values = body.get("grants");
                    if (values == null || !values.isArray())
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    Set<String> grants = new LinkedHashSet<>();
                    for (var value : values) {
                        if (!value.isTextual() || !grants.add(value.textValue()))
                            throw new ApiProblem(400, "INVALID_REQUEST");
                    }
                    return definitions.saveGrants(id, revision, grants, actor);
                });
    }
}
