package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.JsonNode;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.nio.*;
import java.nio.charset.*;
import java.util.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.work-items-enabled"},
        havingValue = "true")
@RequestMapping("/api/v1/work-items")
public final class WorkItemsController {
    private final WorkItems work;
    private final WorkWakeups wakeups;
    private final ApiAccess access;
    private final ApiTasks tasks;
    private final ApiTransport transport;
    private final DatabaseTasks database;

    public WorkItemsController(
            WorkItems work,
            ApiAccess access,
            ApiTasks tasks,
            ApiTransport transport,
            DatabaseTasks database,
            WorkWakeups wakeups) {
        this.wakeups = wakeups;
        this.work = work;
        this.access = access;
        this.tasks = tasks;
        this.transport = transport;
        this.database = database;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private String key(ServerHttpRequest request) {
        var values = request.getHeaders().get("Idempotency-Key");
        if (values == null || values.size() != 1)
            throw new ApiProblem(400, "INVALID_IDEMPOTENCY_KEY");
        return values.getFirst();
    }

    private JsonNode parse(byte[] raw, Set<String> fields) {
        return parse(raw, fields, 32768);
    }

    private JsonNode parse(byte[] raw, Set<String> fields, int limit) {
        if (raw == null || raw.length > limit) throw new ApiProblem(413, "INPUT_TOO_LARGE");
        final String text;
        try {
            text =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .onMalformedInput(CodingErrorAction.REPORT)
                            .onUnmappableCharacter(CodingErrorAction.REPORT)
                            .decode(ByteBuffer.wrap(raw))
                            .toString();
        } catch (CharacterCodingException invalid) {
            throw new ApiProblem(400, "INVALID_REQUEST");
        }
        var body = ExecutionApiJson.parse(text, limit);
        body.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!fields.contains(name)) throw new ApiProblem(400, "UNKNOWN_FIELD");
                        });
        return body;
    }

    private long revision(JsonNode body) {
        return positive(body, "expected_revision");
    }

    private long positive(JsonNode body, String name) {
        var value = body.path(name);
        if (!value.isIntegralNumber()
                || !value.canConvertToLong()
                || value.longValue() < 1
                || value.longValue() > 9007199254740991L)
            throw new ApiProblem(400, "INVALID_REQUEST");
        return value.longValue();
    }

    private String text(JsonNode body, String field) {
        if (!body.path(field).isTextual()) throw new ApiProblem(400, "INVALID_REQUEST");
        return body.path(field).textValue();
    }

    @PostMapping
    public Mono<Map<String, Object>> create(ServerHttpRequest request, @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body = parse(raw, Set.of("goal", "deadline_seconds"));
                    int seconds = 86400;
                    if (body.has("deadline_seconds")) {
                        long value = positive(body, "deadline_seconds");
                        if (value > 2592000) throw new ApiProblem(400, "INVALID_WORK_DEADLINE");
                        seconds = (int) value;
                    }
                    return work.create(caller, key(request), text(body, "goal"), seconds);
                });
    }

    @GetMapping
    public Mono<Map<String, Object>> list(
            ServerHttpRequest request,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return database.call(
                () ->
                        work.list(
                                transport.authenticate(request, access, "work:read"),
                                cursor,
                                limit));
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> view(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () -> work.view(transport.authenticate(request, access, "work:read"), id));
    }

    @PostMapping("/{id}/inputs")
    public Mono<Map<String, Object>> append(
            ServerHttpRequest request, @PathVariable String id, @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body = parse(raw, Set.of("expected_revision", "text"));
                    return work.append(
                            caller, id, key(request), revision(body), text(body, "text"));
                });
    }

    @GetMapping("/{id}/inputs/{input}")
    public Mono<Map<String, Object>> input(
            ServerHttpRequest request, @PathVariable String id, @PathVariable String input) {
        return database.call(
                () -> work.input(transport.authenticate(request, access, "work:read"), id, input));
    }

    @PostMapping("/{id}/inputs/{input}/execute")
    public Mono<Map<String, Object>> execute(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String input,
            @RequestBody byte[] raw) {
        return Mono.deferContextual(
                context -> {
                    String parent = ApiTaskTracing.parent(request, context);
                    return database.call(
                            () -> {
                                var caller =
                                        transport.authenticate(request, access, "work:execute");
                                var body = parse(raw, Set.of("expected_revision", "task"));
                                if (!body.path("task").isObject())
                                    throw new ApiProblem(400, "INVALID_REQUEST");
                                return work.dispatch(
                                        caller,
                                        id,
                                        input,
                                        revision(body),
                                        tasks.request(body.get("task")),
                                        parent);
                            });
                });
    }

    @PostMapping("/{id}/inputs/{input}/disposition")
    public Mono<Map<String, Object>> disposition(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String input,
            @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body =
                            parse(
                                    raw,
                                    Set.of(
                                            "expected_revision",
                                            "action",
                                            "reason",
                                            "target_work_id",
                                            "target_revision"));
                    String action = text(body, "action");
                    if (!action.equals("ROUTE")
                            && (body.has("target_work_id") || body.has("target_revision")))
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    return work.disposition(
                            caller,
                            id,
                            input,
                            key(request),
                            revision(body),
                            action,
                            action.equals("ROUTE") ? text(body, "target_work_id") : null,
                            action.equals("ROUTE") ? positive(body, "target_revision") : 0,
                            text(body, "reason"));
                });
    }

    @PostMapping("/{id}/recovery")
    public Mono<Map<String, Object>> recovery(
            ServerHttpRequest request, @PathVariable String id, @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body =
                            parse(
                                    raw,
                                    Set.of(
                                            "expected_revision",
                                            "status",
                                            "error_code",
                                            "retry_at",
                                            "attempt_count"));
                    var retry = body.path("retry_at");
                    var attempts = body.path("attempt_count");
                    if (!retry.isIntegralNumber()
                            || !retry.canConvertToLong()
                            || !attempts.isIntegralNumber()
                            || !attempts.canConvertToInt())
                        throw new ApiProblem(400, "INVALID_REQUEST");
                    return work.recovery(
                            caller,
                            id,
                            key(request),
                            revision(body),
                            text(body, "status"),
                            text(body, "error_code"),
                            retry.longValue(),
                            attempts.intValue());
                });
    }

    @PostMapping("/{id}/inputs/{input}/retry")
    public Mono<Map<String, Object>> retry(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String input,
            @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body = parse(raw, Set.of("expected_revision"));
                    return work.retry(caller, id, input, key(request), revision(body));
                });
    }

    @PostMapping("/{id}/reports")
    public Mono<Map<String, Object>> report(
            ServerHttpRequest request, @PathVariable String id, @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:report");
                    var body =
                            parse(
                                    raw,
                                    Set.of("expected_revision", "attempt_id", "kind", "summary"),
                                    524288);
                    return work.report(
                            caller,
                            id,
                            key(request),
                            revision(body),
                            text(body, "attempt_id"),
                            text(body, "kind"),
                            text(body, "summary"));
                });
    }

    @PostMapping("/{id}/attention/{attention}/answer")
    public Mono<Map<String, Object>> answer(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String attention,
            @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body = parse(raw, Set.of("expected_revision", "text"));
                    return work.answer(
                            caller,
                            id,
                            attention,
                            key(request),
                            revision(body),
                            text(body, "text"));
                });
    }

    @PostMapping("/{id}/transitions")
    public Mono<Map<String, Object>> transition(
            ServerHttpRequest request, @PathVariable String id, @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body = parse(raw, Set.of("expected_revision", "action", "reason"));
                    return work.transition(
                            caller,
                            id,
                            key(request),
                            revision(body),
                            text(body, "action"),
                            text(body, "reason"));
                });
    }

    @PostMapping("/{id}/wakeups")
    public Mono<Map<String, Object>> schedule(
            ServerHttpRequest request, @PathVariable String id, @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body =
                            parse(
                                    raw,
                                    Set.of(
                                            "expected_revision",
                                            "key",
                                            "source_input_id",
                                            "due_at",
                                            "about"));
                    return wakeups.schedule(
                            caller,
                            id,
                            key(request),
                            revision(body),
                            text(body, "key"),
                            text(body, "source_input_id"),
                            positive(body, "due_at"),
                            text(body, "about"));
                });
    }

    @PostMapping("/{id}/wakeups/{wakeupKey}/cancel")
    public Mono<Map<String, Object>> cancelWakeup(
            ServerHttpRequest request,
            @PathVariable String id,
            @PathVariable String wakeupKey,
            @RequestBody byte[] raw) {
        return database.call(
                () -> {
                    var caller = transport.authenticate(request, access, "work:write");
                    var body = parse(raw, Set.of("expected_revision", "reason"));
                    return wakeups.cancel(
                            caller,
                            id,
                            key(request),
                            revision(body),
                            wakeupKey,
                            text(body, "reason"));
                });
    }
}
