package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;
import java.util.function.Function;
import java.util.function.Supplier;

/** Administrator-only draft publication and per-application version selection. */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
@RequestMapping("/api/admin/console/integrations")
public class ExecutionGovernanceController {
    private final ExecutionDefinitionDrafts drafts;
    private final ExecutionBindings bindings;
    private final AdminSecurity admin;
    private final DatabaseTasks database;
    private final ApiTransport transport;

    public ExecutionGovernanceController(
            ExecutionDefinitionDrafts drafts,
            ExecutionBindings bindings,
            AdminSecurity admin,
            DatabaseTasks database,
            ApiTransport transport) {
        this.drafts = drafts;
        this.bindings = bindings;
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

    private static JsonNode body(String raw, String... fields) {
        var value = ExecutionApiJson.parse(raw, 131072);
        ExecutionApiJson.fields(value, fields);
        return value;
    }

    private static String text(JsonNode body, String name) {
        if (!body.path(name).isTextual()) throw new ApiProblem(400, "INVALID_REQUEST");
        return body.get(name).textValue();
    }

    @GetMapping("/execution-drafts")
    public Mono<CatalogPage<Map<String, Object>>> drafts(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> drafts.page(limit, cursor));
    }

    @GetMapping("/execution-drafts/{id}")
    public Mono<ExecutionDefinitionDrafts.Draft> draft(
            ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> drafts.view(id));
    }

    @PutMapping(value = "/execution-drafts/{id}", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ExecutionDefinitionDrafts.Draft> saveDraft(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var value = body(raw, "expectedRevision", "publication");
                    return drafts.save(
                            id,
                            ExecutionApiJson.revision(value, "expectedRevision"),
                            value.get("publication"),
                            actor);
                });
    }

    @PostMapping(
            value = "/execution-drafts/{id}/preflight",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ExecutionDefinitionDrafts.Preflight> preflight(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var value = body(raw, "expectedRevision");
                    return drafts.preflight(
                            id, ExecutionApiJson.revision(value, "expectedRevision"));
                });
    }

    @PostMapping(
            value = "/execution-drafts/{id}/publish",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ExecutionDefinitionDrafts.Draft> publish(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var value = body(raw, "expectedRevision", "definitionHash");
                    return drafts.publish(
                            id,
                            ExecutionApiJson.revision(value, "expectedRevision"),
                            text(value, "definitionHash"),
                            actor);
                });
    }

    @PostMapping(
            value = "/execution-drafts/{id}/archive",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ExecutionDefinitionDrafts.Draft> archive(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var value = body(raw, "expectedRevision");
                    return drafts.archive(
                            id, ExecutionApiJson.revision(value, "expectedRevision"), actor);
                });
    }

    @GetMapping("/execution-drafts/{id}/diff")
    public Mono<Map<String, Object>> diff(
            ServerHttpRequest request, @PathVariable String id, @RequestParam String baseVersion) {
        return read(request, () -> drafts.diff(id, baseVersion));
    }

    @GetMapping("/clients/{id}/execution-bindings")
    public Mono<CatalogPage<ExecutionBindings.Binding>> bindings(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> bindings.adminPage(id, limit, cursor));
    }

    @GetMapping("/clients/{id}/execution-bindings/{name}")
    public Mono<ExecutionBindings.Binding> binding(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String name) {
        return read(request, () -> bindings.view(id, name));
    }

    @PutMapping(
            value = "/clients/{id}/execution-bindings/{name}",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ExecutionBindings.Binding> saveBinding(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String name,
            @RequestBody String raw) {
        return write(
                request,
                actor -> {
                    var value =
                            body(
                                    raw,
                                    "expectedRevision",
                                    "capabilityId",
                                    "capabilityVersion",
                                    "enabled");
                    if (!value.path("enabled").isBoolean())
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    return bindings.save(
                            id,
                            name,
                            ExecutionApiJson.revision(value, "expectedRevision"),
                            text(value, "capabilityId"),
                            text(value, "capabilityVersion"),
                            value.get("enabled").booleanValue(),
                            actor);
                });
    }

    @GetMapping("/clients/{id}/execution-bindings/{name}/history")
    public Mono<CatalogPage<ExecutionBindings.History>> history(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String name,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return read(request, () -> bindings.history(id, name, limit, cursor));
    }
}
