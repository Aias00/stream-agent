package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.CatalogPage;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.net.URI;
import java.util.Map;

/** One invocation contract for immutable single, workflow and multi-agent definitions. */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
@RequestMapping("/api/v3")
public class ExecutionApiController {
    @org.springframework.beans.factory.annotation.Autowired private ExecutionTaskEvents eventLog;
    @org.springframework.beans.factory.annotation.Autowired private ApiEventStreams eventStreams;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private ExecutionBindings bindings;

    @org.springframework.beans.factory.annotation.Autowired
    private ExecutionInteractions interactions;

    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ExecutionDefinitions definitions;
    private final ExecutionTasks tasks;
    private final ApiTransport transport;

    public ExecutionApiController(
            DatabaseTasks database,
            ApiAccess access,
            ExecutionDefinitions definitions,
            ExecutionTasks tasks,
            ApiTransport transport) {
        this.database = database;
        this.access = access;
        this.definitions = definitions;
        this.tasks = tasks;
        this.transport = transport;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private ApiAccess.Principal caller(ServerHttpRequest request, String scope) {
        return transport.authenticate(request, access, scope);
    }

    private String commandKey(ServerHttpRequest request) {
        var keys = request.getHeaders().get("Idempotency-Key");
        if (keys == null || keys.size() != 1) throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        return keys.getFirst();
    }

    @GetMapping("/capabilities")
    public Mono<CatalogPage<Map<String, Object>>> capabilities(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return database.call(
                () -> {
                    var principal = caller(request, "capabilities:read");
                    return definitions.publicPage(
                            access.client(principal.clientId()), limit, cursor);
                });
    }

    @GetMapping("/bindings")
    public Mono<CatalogPage<Map<String, Object>>> bindings(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String cursor) {
        return database.call(
                () -> {
                    var principal = caller(request, "capabilities:read");
                    return bindings.publicPage(access.client(principal.clientId()), limit, cursor);
                });
    }

    @PostMapping(value = "/tasks", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> submit(
            ServerHttpRequest request, @RequestBody String body) {
        return Mono.deferContextual(
                context -> {
                    String parent = ApiTaskTracing.parent(request, context);
                    return database.call(
                            () -> {
                                var principal = caller(request, "tasks:create");
                                String key = commandKey(request);
                                var result =
                                        tasks.submit(
                                                principal,
                                                key,
                                                tasks.request(ExecutionApiJson.parse(body, 65536)),
                                                parent);
                                return ResponseEntity.accepted()
                                        .location(URI.create("/api/v3/tasks/" + result.get("id")))
                                        .body(result);
                            });
                });
    }

    @GetMapping("/tasks/{id}")
    public Mono<Map<String, Object>> task(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.view(caller(request, "tasks:read"), id));
    }

    @GetMapping("/tasks/{id}/result")
    public Mono<Map<String, Object>> result(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.result(caller(request, "tasks:read"), id));
    }

    @GetMapping("/tasks/{id}/interactions")
    public Mono<Map<String, Object>> interactions(
            ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> interactions.list(caller(request, "tasks:read"), id));
    }

    @GetMapping("/tasks/{id}/interactions/{interaction}")
    public Mono<Map<String, Object>> interaction(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String interaction) {
        return database.call(
                () -> interactions.view(caller(request, "tasks:read"), id, interaction));
    }

    @PostMapping(
            value = "/tasks/{id}/interactions/{interaction}/responses",
            consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> respond(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String interaction,
            @RequestBody String raw) {
        return database.call(
                () -> {
                    var principal = caller(request, "tasks:respond");
                    String key = commandKey(request);
                    var body = ExecutionApiJson.parse(raw, 65536);
                    ExecutionApiJson.fields(
                            body, "expected_revision", "request_hash", "response", "delegation_id");
                    if (body.has("delegation_id")
                            && (!body.get("delegation_id").isTextual()
                                    || !body.get("delegation_id")
                                            .textValue()
                                            .matches(
                                                    "[a-f0-9]{8}(?:-[a-f0-9]{4}){3}-[a-f0-9]{12}")))
                        throw new ApiProblem(400, "INVALID_DELEGATION_ID");
                    return interactions.respond(
                            principal,
                            id,
                            interaction,
                            ExecutionApiJson.revision(body, "expected_revision"),
                            ExecutionApiJson.requestHash(body),
                            body.get("response"),
                            key,
                            body.has("delegation_id")
                                    ? body.get("delegation_id").textValue()
                                    : null);
                });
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
                            3,
                            consumer);
                });
    }

    @GetMapping("/tasks/{id}/consumers/{consumer}")
    public Mono<Map<String, Object>> consumer(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String consumer) {
        return database.call(
                () -> eventLog.consumer(caller(request, "tasks:read"), id, consumer, 3));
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
                            principal, id, consumer, ApiEventAcknowledgement.eventId(body), 3);
                });
    }

    @PostMapping(value = "/tasks/{id}/cancel", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> cancel(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return database.call(
                () -> {
                    var principal = caller(request, "tasks:cancel");
                    String key = commandKey(request);
                    var body = ExecutionApiJson.parse(raw, 65536);
                    ExecutionApiJson.fields(body, "expected_revision");
                    return tasks.cancel(
                            principal,
                            id,
                            ExecutionApiJson.revision(body, "expected_revision"),
                            key);
                });
    }
}
