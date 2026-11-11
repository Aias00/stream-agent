package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.*;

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

/** Application-owned agent tasks with frozen read-only or isolated Sandbox tool contracts. */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.agent-tasks-enabled"},
        havingValue = "true")
@RequestMapping("/api/v2")
public class TaskApiV2Controller {
    private static final ObjectMapper JSON =
            new ObjectMapper(
                            com.fasterxml.jackson.core.JsonFactory.builder()
                                    .enable(
                                            com.fasterxml.jackson.core.StreamReadFeature
                                                    .STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            com.fasterxml.jackson.core.StreamReadConstraints
                                                    .builder()
                                                    .maxNestingDepth(24)
                                                    .maxStringLength(16000)
                                                    .maxNumberLength(128)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final ApiTransport transport;
    private final ApiTaskEvents eventLog;
    private final ApiEventStreams eventStreams;

    public TaskApiV2Controller(
            DatabaseTasks database,
            ApiAccess access,
            ApiTasks tasks,
            ApiTransport transport,
            ApiTaskEvents eventLog,
            ApiEventStreams eventStreams) {
        this.database = database;
        this.access = access;
        this.tasks = tasks;
        this.transport = transport;
        this.eventLog = eventLog;
        this.eventStreams = eventStreams;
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

    private JsonNode parse(String body) {
        if (body == null || body.isBlank()) throw new ApiProblem(400, "INVALID_REQUEST");
        if (body.length() > 16000
                || body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 16000)
            throw new ApiProblem(413, "INPUT_TOO_LARGE");
        try {
            var value = JSON.readTree(body);
            if (value == null || !value.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
            return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    private Map<String, Object> describe(ApiAccess.Definition definition) {
        access.requireProtocol(definition, 2);
        var capability = definition.capability();
        int seconds =
                definition.executionProfile() == null
                        ? capability.deadlineSeconds()
                        : Math.min(
                                capability.deadlineSeconds(),
                                definition.executionProfile().maxTaskSeconds());
        var description = new LinkedHashMap<String, Object>();
        description.put("id", capability.id());
        description.put("version", capability.version());
        description.put("task_protocol_versions", List.of("2"));
        description.put("execution_kind", "agent_task");
        var runtime = org.streamagent.domain.execution.AgentRuntime.NATIVE_DESCRIPTOR;
        description.put(
                "runtime",
                Map.of(
                        "kind",
                        runtime.id(),
                        "version",
                        runtime.version(),
                        "features",
                        runtime.features().stream().sorted().toList(),
                        "capabilities",
                        runtime.capabilities()));
        var tools = definition.agentTaskPolicy().tools();
        boolean sandbox = tools.stream().anyMatch(tool -> tool.sandboxPolicy() != null),
                reads = tools.stream().anyMatch(tool -> tool.sandboxPolicy() == null);
        var features = definition.agentTaskPolicy().features().stream().sorted().toList();
        description.put("features", features);
        description.put("input_schema", capability.inputSchema());
        description.put("result_schema", capability.resultSchema());
        var policy = new LinkedHashMap<String, Object>();
        policy.put("mode", sandbox ? (reads ? "mixed" : "sandbox") : "read_only");
        policy.put("max_calls", definition.agent().maxToolCalls());
        policy.put("max_parallel_calls", 1);
        if (sandbox)
            policy.put(
                    "sandbox",
                    tools.stream()
                            .filter(tool -> tool.sandboxPolicy() != null)
                            .map(
                                    tool -> {
                                        var p = tool.sandboxPolicy();
                                        return Map.of(
                                                "id",
                                                p.id(),
                                                "version",
                                                p.version(),
                                                "timeout_ms",
                                                p.timeoutMs(),
                                                "max_output_bytes",
                                                p.maxOutputBytes());
                                    })
                            .findFirst()
                            .orElseThrow());
        description.put("tool_policy", policy);
        description.put("interaction_kinds", List.of());
        description.put(
                "limits", Map.of("max_task_seconds", seconds, "max_interaction_seconds", 0));
        return description;
    }

    @GetMapping("/capabilities")
    public Mono<Map<String, Object>> capabilities(ServerHttpRequest request) {
        return database.call(
                () -> {
                    var principal = caller(request, "capabilities:read");
                    return Map.of(
                            "items",
                            access.capabilities(access.client(principal.clientId()), 2).stream()
                                    .map(this::describe)
                                    .toList());
                });
    }

    @GetMapping("/capabilities/{id}")
    public Mono<Map<String, Object>> capability(
            ServerHttpRequest request, @PathVariable String id, @RequestParam String version) {
        return database.call(
                () -> {
                    var principal = caller(request, "capabilities:read");
                    access.requireGrant(access.client(principal.clientId()), id, version);
                    return describe(access.definition(id, version, true));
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
                                var result =
                                        tasks.submit(
                                                principal,
                                                commandKey(request),
                                                () -> tasks.request(parse(body), 2),
                                                2,
                                                parent);
                                return ResponseEntity.accepted()
                                        .location(URI.create("/api/v2/tasks/" + result.get("id")))
                                        .body(result);
                            });
                });
    }

    @GetMapping("/tasks/{id}")
    public Mono<Map<String, Object>> task(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.view(caller(request, "tasks:read"), id, 2));
    }

    @GetMapping("/tasks/{id}/execution")
    public Mono<Map<String, Object>> execution(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.execution(caller(request, "tasks:read"), id, 2));
    }

    @PostMapping(value = "/tasks/{id}/observations", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> observation(
            ServerHttpRequest request, @PathVariable String id, @RequestBody byte[] body) {
        return database.call(
                () -> tasks.clientObservation(caller(request, "tasks:read"), id, 2, body));
    }

    @GetMapping("/tasks/{id}/usage")
    public Mono<Map<String, Object>> usage(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.taskUsage(caller(request, "tasks:read"), id, 2));
    }

    @GetMapping("/tasks/{id}/result")
    public Mono<Map<String, Object>> result(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> tasks.result(caller(request, "tasks:read"), id, 2));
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
                            2,
                            consumer);
                });
    }

    @GetMapping("/tasks/{id}/consumers/{consumer}")
    public Mono<Map<String, Object>> consumer(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String consumer) {
        return database.call(
                () -> eventLog.consumer(caller(request, "tasks:read"), id, consumer, 2));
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
                            principal, id, consumer, ApiEventAcknowledgement.eventId(body), 2);
                });
    }

    @PostMapping(value = "/tasks/{id}/cancel", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<Map<String, Object>> cancel(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return database.call(
                () -> {
                    var principal = caller(request, "tasks:cancel");
                    String key = commandKey(request);
                    var body = parse(raw);
                    body.fieldNames()
                            .forEachRemaining(
                                    name -> {
                                        if (!name.equals("expected_revision"))
                                            throw new ApiProblem(400, "UNKNOWN_FIELD");
                                    });
                    var revision = body.path("expected_revision");
                    if (!revision.isIntegralNumber()
                            || !revision.canConvertToLong()
                            || revision.longValue() < 0
                            || revision.longValue() > 9007199254740991L)
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    return tasks.cancel(principal, id, revision.longValue(), key, 2);
                });
    }
}
