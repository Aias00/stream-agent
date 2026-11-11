package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.work-items-enabled"},
        havingValue = "true")
@RequestMapping("/api/admin/console/integrations/clients/{clientId}/work-items")
public final class WorkItemsAdminController {
    private final WorkItems work;
    private final AdminSecurity admin;
    private final ApiTransport transport;
    private final DatabaseTasks database;

    public WorkItemsAdminController(
            WorkItems work, AdminSecurity admin, ApiTransport transport, DatabaseTasks database) {
        this.work = work;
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
    public Mono<Map<String, Object>> list(
            ServerHttpRequest request,
            @PathVariable String clientId,
            @RequestParam(required = false) String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return work.adminList(clientId, cursor, limit);
                });
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> view(
            ServerHttpRequest request, @PathVariable String clientId, @PathVariable String id) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return work.adminView(clientId, id);
                });
    }

    @GetMapping("/{id}/executions/{taskId}")
    public Mono<Map<String, Object>> execution(
            ServerHttpRequest request,
            @PathVariable String clientId,
            @PathVariable String id,
            @PathVariable String taskId) {
        return database.call(
                () -> {
                    transport.require(request);
                    admin.authenticate(request, false);
                    return work.adminExecution(clientId, id, taskId);
                });
    }
}
