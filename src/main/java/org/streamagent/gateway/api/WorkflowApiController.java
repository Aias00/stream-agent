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
import java.nio.charset.StandardCharsets;
import java.util.Map;

/** Bounded durable plans over published capabilities; child tasks retain their own protocols. */
@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.workflows-enabled"},
        havingValue = "true")
@RequestMapping("/api/v2/workflows")
public class WorkflowApiController {
    @org.springframework.beans.factory.annotation.Autowired private ExecutionTaskEvents eventLog;
    @org.springframework.beans.factory.annotation.Autowired private ApiEventStreams eventStreams;
    private static final int MAX_BODY_BYTES = 65536;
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
                                                    .maxStringLength(MAX_BODY_BYTES)
                                                    .maxNumberLength(128)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ApiWorkflows workflows;
    private final ApiTransport transport;

    public WorkflowApiController(
            DatabaseTasks database,
            ApiAccess access,
            ApiWorkflows workflows,
            ApiTransport transport) {
        this.database = database;
        this.access = access;
        this.workflows = workflows;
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

    private JsonNode parse(String body) {
        return parse(body, MAX_BODY_BYTES);
    }

    private JsonNode parse(String body, int limit) {
        if (body == null || body.isBlank()) throw new ApiProblem(400, "INVALID_REQUEST");
        if (body.length() > limit || body.getBytes(StandardCharsets.UTF_8).length > limit)
            throw new ApiProblem(413, "INPUT_TOO_LARGE");
        try {
            var value = JSON.readTree(body);
            if (value == null || !value.isObject()) throw new ApiProblem(400, "INVALID_REQUEST");
            return value;
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
    }

    @PostMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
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
                                        workflows.submit(
                                                principal,
                                                key,
                                                workflows.request(parse(body)),
                                                parent);
                                return ResponseEntity.accepted()
                                        .location(
                                                URI.create("/api/v2/workflows/" + result.get("id")))
                                        .body(result);
                            });
                });
    }

    @PostMapping(value = "/batches", consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ResponseEntity<Map<String, Object>>> batch(
            ServerHttpRequest request, @RequestBody String body) {
        return Mono.deferContextual(
                context -> {
                    String parent = ApiTaskTracing.parent(request, context);
                    return database.call(
                            () -> {
                                var principal = caller(request, "tasks:create");
                                var result =
                                        workflows.submit(
                                                principal,
                                                commandKey(request),
                                                workflows.batchRequest(parse(body, 1024 * 1024)),
                                                parent);
                                return ResponseEntity.accepted()
                                        .location(
                                                URI.create("/api/v2/workflows/" + result.get("id")))
                                        .body(result);
                            });
                });
    }

    @GetMapping(value = "/{id}/events", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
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

    @GetMapping("/{id}/consumers/{consumer}")
    public Mono<Map<String, Object>> consumer(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String consumer) {
        return database.call(
                () -> eventLog.consumer(caller(request, "tasks:read"), id, consumer, 2));
    }

    @PostMapping(
            value = "/{id}/consumers/{consumer}/ack",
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

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> workflow(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> workflows.view(caller(request, "tasks:read"), id));
    }

    @GetMapping("/{id}/result")
    public Mono<Map<String, Object>> result(ServerHttpRequest request, @PathVariable String id) {
        return database.call(() -> workflows.result(caller(request, "tasks:read"), id));
    }

    @PostMapping(value = "/{id}/cancel", consumes = MediaType.APPLICATION_JSON_VALUE)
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
                    return workflows.cancel(principal, id, revision.longValue(), key);
                });
    }
}
