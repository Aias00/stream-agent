package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/v{protocol:[12]}/tasks/{task}/delivery-tools")
public class TaskDeliveryToolsController {
    @ModelAttribute
    void headers(org.springframework.http.server.reactive.ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private final TaskDeliveryTools tools;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final DatabaseTasks database;

    public TaskDeliveryToolsController(
            TaskDeliveryTools tools,
            ApiAccess access,
            ApiTransport transport,
            DatabaseTasks database) {
        this.tools = tools;
        this.access = access;
        this.transport = transport;
        this.database = database;
    }

    @PostMapping
    public Mono<Map<String, Object>> prepare(
            ServerHttpRequest request,
            @PathVariable int protocol,
            @PathVariable String task,
            @RequestBody TaskDeliveryTools.Request body) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "tasks:create");
                    var keys = request.getHeaders().get("Idempotency-Key");
                    if (keys == null || keys.size() != 1)
                        throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
                    return tools.prepare(caller, task, protocol, keys.getFirst(), body);
                });
    }

    @PostMapping("/{operation}/start")
    public Mono<Map<String, Object>> start(
            ServerHttpRequest request,
            @PathVariable int protocol,
            @PathVariable String task,
            @PathVariable String operation) {
        return database.call(
                () ->
                        tools.start(
                                transport.authenticate(request, access, "tasks:create"),
                                task,
                                protocol,
                                operation));
    }

    @PostMapping("/{operation}/receipt")
    public Mono<Map<String, Object>> receipt(
            ServerHttpRequest request,
            @PathVariable int protocol,
            @PathVariable String task,
            @PathVariable String operation,
            @RequestBody JsonNode receipt) {
        return database.call(
                () ->
                        tools.receipt(
                                transport.authenticate(request, access, "tasks:read"),
                                task,
                                protocol,
                                operation,
                                receipt));
    }

    @GetMapping("/{operation}")
    public Mono<Map<String, Object>> view(
            ServerHttpRequest request,
            @PathVariable int protocol,
            @PathVariable String task,
            @PathVariable String operation) {
        return database.call(
                () ->
                        tools.get(
                                transport.authenticate(request, access, "tasks:read"),
                                task,
                                protocol,
                                operation));
    }
}
