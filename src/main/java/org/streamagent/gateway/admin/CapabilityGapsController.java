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
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.routing.CapabilityGapResolution resolution;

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

    @GetMapping("/{id}/configuration")
    public Mono<org.streamagent.domain.routing.CapabilityGapResolution.View> configuration(
            ServerHttpRequest request, @PathVariable("id") String id) {
        return tasks.call(
                () -> {
                    admin.authenticate(request, false);
                    return resolution.adminView(id);
                });
    }

    @PostMapping("/{id}/link")
    public Mono<org.streamagent.domain.routing.CapabilityGapResolution.View> link(
            ServerHttpRequest request,
            @PathVariable("id") String id,
            @RequestBody org.streamagent.domain.routing.CapabilityGapResolution.Link input) {
        return tasks.call(
                () -> {
                    var session = admin.authenticate(request, true);
                    return resolution.link(id, input, session.actor());
                });
    }

    @PostMapping("/{id}/resolve")
    public Mono<org.streamagent.domain.routing.CapabilityGapResolution.View> resolve(
            ServerHttpRequest request,
            @PathVariable("id") String id,
            @RequestBody org.streamagent.domain.routing.CapabilityGapResolution.Resolve input) {
        return tasks.call(
                () -> {
                    var session = admin.authenticate(request, true);
                    return resolution.resolve(id, input, session.actor());
                });
    }

    @ExceptionHandler(org.streamagent.domain.routing.CapabilityGapResolution.Conflict.class)
    ResponseEntity<Map<String, String>> conflict() {
        return ResponseEntity.status(409).body(Map.of("error", "capability_gap_changed"));
    }

    @ExceptionHandler(org.streamagent.domain.routing.CapabilityGapResolution.Unusable.class)
    ResponseEntity<Map<String, String>> unusable() {
        return ResponseEntity.unprocessableEntity()
                .body(Map.of("error", "capability_gap_configuration_unusable"));
    }

    @ExceptionHandler(
            org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class)
    ResponseEntity<Map<String, String>> missing() {
        return ResponseEntity.status(404).body(Map.of("error", "capability_gap_unavailable"));
    }

    @ExceptionHandler(org.streamagent.domain.admin.AgentConfiguration.Missing.class)
    ResponseEntity<Map<String, String>> missingAgent() {
        return ResponseEntity.status(404).body(Map.of("error", "agent_unavailable"));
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
