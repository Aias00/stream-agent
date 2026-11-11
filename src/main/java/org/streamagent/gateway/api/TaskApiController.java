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

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/v1")
public class TaskApiController {
    @org.springframework.beans.factory.annotation.Autowired private ApiTaskEvents eventLog;
    @org.springframework.beans.factory.annotation.Autowired private ApiEventStreams eventStreams;
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final ApiTransport transport;

    public TaskApiController(
            DatabaseTasks database, ApiAccess access, ApiTasks tasks, ApiTransport transport) {
        this.database = database;
        this.access = access;
        this.tasks = tasks;
        this.transport = transport;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping("/capacity")
    public Mono<Map<String, Object>> capacity(ServerHttpRequest request) {
        return database.call(() -> tasks.capacity(caller(request, "tasks:create")));
    }

    private ApiAccess.Principal caller(ServerHttpRequest request, String scope) {
        return transport.authenticate(request, access, scope);
    }

    @GetMapping("/capabilities")
    public Mono<Map<String, Object>> capabilities(ServerHttpRequest request) {
        return database.call(
                () -> {
                    var principal = caller(request, "capabilities:read");
                    var client = access.client(principal.clientId());
                    return Map.of(
                            "items",
                            access.capabilities(client).stream()
                                    .map(ApiAccess.Definition::capability)
                                    .toList());
                });
    }

    @GetMapping("/capabilities/{id}")
    public Mono<ApiAccess.Capability> capability(
            ServerHttpRequest request, @PathVariable String id, @RequestParam String version) {
        return database.call(
                () -> {
                    var principal = caller(request, "capabilities:read");
                    access.requireGrant(access.client(principal.clientId()), id, version);
                    var definition = access.definition(id, version, true);
                    access.requireProtocol(definition, 1);
                    return definition.capability();
                });
    }

    @PostMapping("/tasks")
    public Mono<ResponseEntity<Map<String, Object>>> submit(
            ServerHttpRequest request, @RequestBody JsonNode body) {
        return Mono.deferContextual(
                context -> {
                    String parent = ApiTaskTracing.parent(request, context);
                    return database.call(
                            () -> {
                                var principal = caller(request, "tasks:create");
                                var keys = request.getHeaders().get("Idempotency-Key");
                                if (keys == null || keys.size() != 1)
                                    throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                                var result =
                                        tasks.submit(
                                                principal,
                                                keys.getFirst(),
                                                () -> tasks.request(body),
                                                1,
                                                parent);
                                return ResponseEntity.accepted()
                                        .location(URI.create("/api/v1/tasks/" + result.get("id")))
                                        .body(result);
                            });
                });
    }

    @GetMapping("/tasks/{id}")
    public Mono<Map<String, Object>> task(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.view(caller(request, "tasks:read"), id));
    }

    @GetMapping("/tasks/{id}/execution")
    public Mono<Map<String, Object>> execution(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.execution(caller(request, "tasks:read"), id, 1));
    }

    @PostMapping(value = "/tasks/{id}/observations", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> observation(
            ServerHttpRequest request, @PathVariable String id, @RequestBody byte[] body) {
        return database.call(
                () -> tasks.clientObservation(caller(request, "tasks:read"), id, 1, body));
    }

    @GetMapping("/tasks/{id}/usage")
    public Mono<Map<String, Object>> usage(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.taskUsage(caller(request, "tasks:read"), id, 1));
    }

    @GetMapping("/tasks/{id}/result")
    public Mono<Map<String, Object>> result(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.result(caller(request, "tasks:read"), id));
    }

    @GetMapping(value = "/tasks/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public Mono<
                    ResponseEntity<
                            reactor.core.publisher.Flux<
                                    org.springframework.http.codec.ServerSentEvent<
                                            Map<String, Object>>>>>
            events(
                    ServerHttpRequest request,
                    @PathVariable String id,
                    @RequestParam(defaultValue = "false") boolean preview,
                    @RequestParam(required = false) String consumer) {
        return eventStreams.response(
                eventLog,
                () -> {
                    var principal = caller(request, "tasks:read");
                    var cursors = request.getHeaders().get("Last-Event-ID");
                    if (cursors != null && cursors.size() != 1)
                        throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
                    return eventLog.open(
                            principal,
                            id,
                            cursors == null ? null : cursors.getFirst(),
                            preview,
                            1,
                            consumer);
                });
    }

    @GetMapping("/tasks/{id}/consumers/{consumer}")
    public Mono<Map<String, Object>> consumer(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String consumer) {
        return database.call(
                () -> eventLog.consumer(caller(request, "tasks:read"), id, consumer, 1));
    }

    @PostMapping(
            value = "/tasks/{id}/consumers/{consumer}/ack",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> acknowledge(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String consumer,
            @RequestBody String body) {
        return database.call(
                () -> {
                    var principal = caller(request, "tasks:read");
                    return eventLog.ack(
                            principal, id, consumer, ApiEventAcknowledgement.eventId(body), 1);
                });
    }

    @PostMapping("/tasks/{id}/cancel")
    public Mono<Map<String, Object>> cancel(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.cancel(caller(request, "tasks:cancel"), id));
    }
}
