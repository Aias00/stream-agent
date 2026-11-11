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
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/admin/console/integrations/clients/{client}/schedules")
public final class ApplicationSchedulesAdminController {
    private final ApplicationSchedules schedules;
    private final AdminSecurity admin;
    private final ApiTransport transport;
    private final DatabaseTasks database;

    public ApplicationSchedulesAdminController(
            ApplicationSchedules s, AdminSecurity a, ApiTransport t, DatabaseTasks d) {
        schedules = s;
        admin = a;
        transport = t;
        database = d;
    }

    @ModelAttribute
    void headers(ServerHttpResponse r) {
        r.getHeaders().setCacheControl("no-store");
    }

    @GetMapping
    public Mono<Map<String, Object>> list(ServerHttpRequest r, @PathVariable String client) {
        return database.call(
                () -> {
                    transport.require(r);
                    admin.authenticate(r, false);
                    return schedules.list(client);
                });
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> view(
            ServerHttpRequest r, @PathVariable String client, @PathVariable String id) {
        return database.call(
                () -> {
                    transport.require(r);
                    admin.authenticate(r, false);
                    return schedules.view(client, id);
                });
    }

    @PutMapping("/{id}")
    public Mono<Map<String, Object>> save(
            ServerHttpRequest r,
            @PathVariable String client,
            @PathVariable String id,
            @RequestBody ApplicationSchedules.Configuration body) {
        return database.call(
                () -> {
                    transport.require(r);
                    return schedules.save(client, id, body, admin.authenticate(r, true).actor());
                });
    }

    public record Reconciliation(String run_id, String note) {}

    @PostMapping("/{id}/reconcile")
    public Mono<Map<String, Object>> reconcile(
            ServerHttpRequest r,
            @PathVariable String client,
            @PathVariable String id,
            @RequestBody Reconciliation body) {
        return database.call(
                () -> {
                    transport.require(r);
                    return schedules.reconcile(
                            client,
                            id,
                            body.run_id(),
                            body.note(),
                            admin.authenticate(r, true).actor());
                });
    }
}
