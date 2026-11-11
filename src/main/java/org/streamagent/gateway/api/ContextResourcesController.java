package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Map;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/v1/context-resources")
public final class ContextResourcesController {
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ContextResources resources;
    private final ApiTransport transport;

    public ContextResourcesController(
            DatabaseTasks database,
            ApiAccess access,
            ContextResources resources,
            ApiTransport transport) {
        this.database = database;
        this.access = access;
        this.resources = resources;
        this.transport = transport;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> upload(
            ServerHttpRequest request, @RequestBody byte[] body) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "context:write");
                    var keys = request.getHeaders().get("Idempotency-Key");
                    if (keys == null || keys.size() != 1)
                        throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                    var result =
                            resources.upload(
                                    caller, keys.getFirst(), ContextResources.parseUpload(body));
                    return ResponseEntity.created(
                                    URI.create(
                                            "/api/v1/context-resources/"
                                                    + result.get("resource_id")))
                            .body(result);
                });
    }

    @DeleteMapping("/{id}/history")
    public Mono<Map<String, Object>> forget(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () ->
                        resources.forget(
                                transport.authenticate(request, access, "context:write"), id));
    }

    @GetMapping("/usage")
    public Mono<Map<String, Object>> usage(ServerHttpRequest request) {
        return database.call(
                () -> resources.usage(transport.authenticate(request, access, "context:read")));
    }

    @GetMapping("/{id}/content")
    public Mono<Map<String, Object>> content(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () ->
                        resources.content(
                                transport.authenticate(request, access, "context:read"), id));
    }

    @PostMapping("/{id}/release")
    public Mono<Map<String, Object>> release(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () ->
                        resources.release(
                                transport.authenticate(request, access, "context:write"), id));
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> metadata(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () ->
                        resources.metadata(
                                transport.authenticate(request, access, "context:read"), id));
    }

    @DeleteMapping("/{id}")
    public Mono<Map<String, Object>> delete(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () ->
                        resources.delete(
                                transport.authenticate(request, access, "context:write"), id));
    }
}
