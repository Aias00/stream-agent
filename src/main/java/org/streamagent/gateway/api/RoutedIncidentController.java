package org.streamagent.gateway.api;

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
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
@RequestMapping("/api/v3/incidents")
public final class RoutedIncidentController {
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final RoutedIncidents incidents;

    public RoutedIncidentController(
            DatabaseTasks database,
            ApiAccess access,
            ApiTransport transport,
            RoutedIncidents incidents) {
        this.database = database;
        this.access = access;
        this.transport = transport;
        this.incidents = incidents;
    }

    @PostMapping
    public Mono<Map<String, Object>> report(ServerHttpRequest request, @RequestBody String raw) {
        return database.call(
                () -> {
                    var body = ExecutionApiJson.parse(raw, 65536);
                    ExecutionApiJson.fields(
                            body,
                            "event_key",
                            "task_type",
                            "code",
                            "source_task",
                            "evidence_ref",
                            "evidence");
                    var report =
                            new RoutedIncidents.Report(
                                    text(body, "event_key"),
                                    text(body, "task_type"),
                                    text(body, "code"),
                                    text(body, "source_task"),
                                    text(body, "evidence_ref"),
                                    text(body, "evidence"));
                    return incidents.report(
                            transport.authenticate(request, access, "tasks:create"), report);
                });
    }

    private static String text(com.fasterxml.jackson.databind.JsonNode value, String name) {
        var n = value.get(name);
        if (n == null) return null;
        if (!n.isTextual()) throw new ApiProblem(400, "INVALID_INCIDENT");
        return n.asText();
    }

    @GetMapping
    public Mono<Map<String, Object>> list(ServerHttpRequest request) {
        return database.call(
                () -> incidents.list(transport.authenticate(request, access, "tasks:read")));
    }

    @PostMapping("/{id}/retry")
    public Mono<Map<String, Object>> retry(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () ->
                        incidents.transition(
                                transport.authenticate(request, access, "tasks:create"),
                                id,
                                "RETRY"));
    }

    @PostMapping("/{id}/recovered")
    public Mono<Map<String, Object>> recovered(
            ServerHttpRequest request, @PathVariable String id, @RequestBody String raw) {
        return database.call(
                () -> {
                    var body = ExecutionApiJson.parse(raw, 2048);
                    ExecutionApiJson.fields(body, "evidence_ref");
                    return incidents.recovered(
                            transport.authenticate(request, access, "tasks:create"),
                            id,
                            text(body, "evidence_ref"));
                });
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> view(ServerHttpRequest request, @PathVariable String id) {
        return database.call(
                () -> incidents.view(transport.authenticate(request, access, "tasks:read"), id));
    }
}
