package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Map;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
@RequestMapping("/api/v3/routes")
public final class TaskRoutingController {
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final TaskRouting routing;

    public TaskRoutingController(
            DatabaseTasks database, ApiAccess access, ApiTransport transport, TaskRouting routing) {
        this.database = database;
        this.access = access;
        this.transport = transport;
        this.routing = routing;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @PostMapping(value = "/preview", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> preview(ServerHttpRequest request, @RequestBody String raw) {
        return database.call(
                () ->
                        routing.preview(
                                transport.authenticate(request, access, "tasks:create"),
                                routing.request(ExecutionApiJson.parse(raw, 65536))));
    }

    @PostMapping(value = "/dispatch", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> dispatch(
            ServerHttpRequest request, @RequestBody String raw) {
        return Mono.deferContextual(
                context -> {
                    String parent = ApiTaskTracing.parent(request, context);
                    return database.call(
                            () -> {
                                var caller =
                                        transport.authenticate(request, access, "tasks:create");
                                var keys = request.getHeaders().get("Idempotency-Key");
                                if (keys == null || keys.size() != 1)
                                    throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                                var result =
                                        routing.dispatch(
                                                caller,
                                                keys.getFirst(),
                                                routing.request(ExecutionApiJson.parse(raw, 65536)),
                                                parent);
                                return ResponseEntity.status(
                                                result.containsKey("task_id")
                                                        ? HttpStatus.ACCEPTED
                                                        : HttpStatus.OK)
                                        .location(
                                                URI.create(
                                                        "/api/v3/routes/decisions/"
                                                                + result.get("id")))
                                        .body(result);
                            });
                });
    }

    @GetMapping("/decisions/{id}")
    public Mono<Map<String, Object>> decision(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () -> routing.view(transport.authenticate(request, access, "tasks:read"), id));
    }
}
