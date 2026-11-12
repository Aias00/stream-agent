package org.streamagent.gateway.admin;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.AlertEvents;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@EnabledRole("gateway")
@RequestMapping("/api/admin/console/alerts")
public final class AlertsController {
    private final AdminSecurity admin;
    private final AlertEvents events;
    private final DatabaseTasks tasks;

    public AlertsController(AdminSecurity admin, AlertEvents events, DatabaseTasks tasks) {
        this.admin = admin;
        this.events = events;
        this.tasks = tasks;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping
    public Mono<AlertEvents.Page> list(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "all") String notify,
            @RequestParam(defaultValue = "all") String status,
            @RequestParam(defaultValue = "") String alertname,
            @RequestParam(defaultValue = "") String since,
            @RequestParam(defaultValue = "") String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return tasks.call(
                () -> {
                    admin.authenticate(request, false);
                    return events.list(notify, status, alertname, since, cursor, limit);
                });
    }

    @GetMapping("/summary")
    public Mono<AlertEvents.Summary> summary(ServerHttpRequest request) {
        return tasks.call(
                () -> {
                    admin.authenticate(request, false);
                    return events.summary();
                });
    }

    @ExceptionHandler(AdminSecurity.Rejected.class)
    ResponseEntity<Map<String, String>> rejected(AdminSecurity.Rejected ex) {
        return ResponseEntity.status(ex.status).body(Map.of("error", ex.code));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_alert_filter"));
    }
}
