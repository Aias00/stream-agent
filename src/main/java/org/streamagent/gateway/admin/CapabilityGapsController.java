package org.streamagent.gateway.admin;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.routing.CapabilityGaps;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@EnabledRole("gateway")
@RequestMapping("/api/admin/console/capability-gaps")
public final class CapabilityGapsController {
    private final AdminSecurity admin;
    private final CapabilityGaps gaps;
    private final DatabaseTasks tasks;

    public CapabilityGapsController(AdminSecurity admin, CapabilityGaps gaps, DatabaseTasks tasks) {
        this.admin = admin;
        this.gaps = gaps;
        this.tasks = tasks;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping
    public Mono<CapabilityGaps.Page> list(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "") String cursor,
            @RequestParam(defaultValue = "50") int limit) {
        return tasks.call(
                () -> {
                    admin.authenticate(request, false);
                    return gaps.listForAdmin(cursor, limit);
                });
    }

    @GetMapping("/summary")
    public Mono<Map<String, Long>> summary(ServerHttpRequest request) {
        return tasks.call(
                () -> {
                    admin.authenticate(request, false);
                    return Map.of("pendingCount", gaps.pendingCount());
                });
    }

    @ExceptionHandler(AdminSecurity.Rejected.class)
    ResponseEntity<Map<String, String>> rejected(AdminSecurity.Rejected ex) {
        return ResponseEntity.status(ex.status).body(Map.of("error", ex.code));
    }

    @ExceptionHandler(CapabilityGaps.Disabled.class)
    ResponseEntity<Map<String, String>> disabled() {
        return ResponseEntity.status(404).body(Map.of("error", "capability_gaps_disabled"));
    }

    @ExceptionHandler({
        IllegalArgumentException.class,
        org.springframework.web.server.ServerWebInputException.class
    })
    ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_gap_query"));
    }
}
