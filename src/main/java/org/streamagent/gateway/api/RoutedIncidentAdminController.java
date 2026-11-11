package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled", "agent.routing.enabled"},
        havingValue = "true")
@RequestMapping("/api/admin/console/integrations/clients/{client}/incidents")
public final class RoutedIncidentAdminController {
    private final RoutedIncidents incidents;
    private final AdminSecurity admin;
    private final ApiTransport transport;
    private final DatabaseTasks database;

    public RoutedIncidentAdminController(
            RoutedIncidents incidents,
            AdminSecurity admin,
            ApiTransport transport,
            DatabaseTasks database) {
        this.incidents = incidents;
        this.admin = admin;
        this.transport = transport;
        this.database = database;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping
    public Mono<Map<String, Object>> list(ServerHttpRequest request, @PathVariable String client) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return incidents.adminList(client);
                });
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> detail(
            ServerHttpRequest request, @PathVariable String client, @PathVariable String id) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return incidents.adminView(client, id);
                });
    }

    @PostMapping("/{id}/actions")
    public Mono<Map<String, Object>> action(
            ServerHttpRequest request,
            @PathVariable String client,
            @PathVariable String id,
            @RequestBody String raw) {
        return database.call(
                () -> {
                    transport.require(request);
                    var actor = admin.authenticate(request, true).actor();
                    var body = ExecutionApiJson.parse(raw, 16000);
                    ExecutionApiJson.fields(body, "revision", "action", "note", "evidence_ref");
                    if (!body.path("action").isTextual()
                            || !body.path("note").isTextual()
                            || !body.path("evidence_ref").isTextual())
                        throw new ApiProblem(400, "INVALID_INCIDENT_ACTION");
                    return incidents.adminAction(
                            client,
                            id,
                            new RoutedIncidents.ManualAction(
                                    ExecutionApiJson.revision(body, "revision"),
                                    body.get("action").asText(),
                                    body.get("note").asText(),
                                    body.get("evidence_ref").asText()),
                            actor);
                });
    }
}
