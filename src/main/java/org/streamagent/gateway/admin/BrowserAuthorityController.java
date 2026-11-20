package org.streamagent.gateway.admin;

import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

/** Explicit platform-level authority; tenant administrators cannot reach these endpoints. */
@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/admin/console/platform-authority")
public final class BrowserAuthorityController {
    private final AdminSecurity admin;
    private final PlatformAuthorities authority;
    private final DatabaseTasks tasks;

    public BrowserAuthorityController(
            AdminSecurity admin, PlatformAuthorities authority, DatabaseTasks tasks) {
        this.admin = admin;
        this.authority = authority;
        this.tasks = tasks;
    }

    @GetMapping
    public Mono<Map<String, Object>> directory(ServerHttpRequest r) {
        return tasks.call(
                () -> {
                    admin.authenticate(r, false);
                    return authority.directory();
                });
    }

    @PostMapping("/plan")
    public Mono<Map<String, Object>> plan(
            ServerHttpRequest r, @RequestBody PlatformAuthorities.Change c) {
        return tasks.call(
                () -> {
                    admin.authenticate(r, true);
                    return authority.plan(c);
                });
    }

    @PostMapping
    public Mono<Map<String, Long>> apply(
            ServerHttpRequest r, @RequestBody PlatformAuthorities.Change c) {
        return tasks.call(
                () -> {
                    var s = admin.authenticate(r, true);
                    return Map.of("revision", authority.apply(c, s.actor(), false));
                });
    }

    @ModelAttribute
    void headers(org.springframework.http.server.reactive.ServerHttpResponse r) {
        r.getHeaders().setCacheControl("no-store");
    }

    @ExceptionHandler(AdminSecurity.Rejected.class)
    public ResponseEntity<Map<String, String>> rejected(AdminSecurity.Rejected e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.code));
    }

    @ExceptionHandler(UserLogins.Rejected.class)
    public ResponseEntity<Map<String, String>> rejected(UserLogins.Rejected e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.code));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_authority_request"));
    }
}
