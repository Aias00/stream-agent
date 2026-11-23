package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.review.ReviewConsole;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.review-business-enabled", havingValue = "true")
@RequestMapping({"/api/admin/console/reviews", "/api/business/reviews"})
public final class ReviewConsoleController {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.review.ReviewNativeExecution execution;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.UnifiedBrowserSecurity browser;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.review.BrowserReviewAccess access;

    private final AdminSecurity auth;
    private final ReviewConsole console;
    private final DatabaseTasks database;

    public ReviewConsoleController(
            AdminSecurity auth, ReviewConsole console, DatabaseTasks database) {
        this.auth = auth;
        this.console = console;
        this.database = database;
    }

    @ModelAttribute
    void headers(ServerHttpResponse r) {
        r.getHeaders().setCacheControl("no-store");
        r.getHeaders().set("X-Review-Implementation", "java-platform");
    }

    @GetMapping
    public Mono<Map<String, Object>> repositories(ServerHttpRequest r) {
        return database.call(
                () -> {
                    var s = browser.authenticate(r, false);
                    return access.repositories(s, console.repositories());
                });
    }

    @GetMapping("/events")
    public Mono<Map<String, Object>> list(
            ServerHttpRequest r,
            @RequestParam String scope,
            @RequestParam String repository,
            @RequestParam(defaultValue = "9223372036854775807") long before,
            @RequestParam(defaultValue = "100") int limit,
            @RequestParam(required = false) String state,
            @RequestParam(required = false) String supersession,
            @RequestParam(required = false) String preparation,
            @RequestParam(required = false) String reconciliation,
            @RequestParam(required = false) String continuation) {
        return database.call(
                () -> {
                    var s = browser.authenticate(r, false);
                    access.require(s, scope, repository);
                    return console.list(
                            scope,
                            repository,
                            before,
                            limit,
                            new org.streamagent.domain.review.ReviewReadOnlyStatus.Filters(
                                    state,
                                    supersession,
                                    preparation,
                                    reconciliation,
                                    continuation));
                });
    }

    @GetMapping("/events/{id}")
    public Mono<Map<String, Object>> view(
            ServerHttpRequest r, @RequestParam String scope, @PathVariable String id) {
        return database.call(
                () -> {
                    var s = browser.authenticate(r, false);
                    access.event(s, scope, id);
                    return console.view(scope, id);
                });
    }

    public record Intake(String scope, String repository, long number, String kind) {}

    @GetMapping("/execution")
    public Mono<Map<String, Object>> execution(ServerHttpRequest r) {
        return database.call(
                () -> {
                    browser.authenticate(r, false);
                    if (execution == null) return Map.of("enabled", false);
                    var v = execution.status();
                    return Map.of("enabled", v.get("enabled"), "ready", v.get("ready"));
                });
    }

    @PostMapping("/intake")
    public Mono<Map<String, Object>> intake(ServerHttpRequest r, @RequestBody Intake body) {
        return database.call(
                () -> {
                    var user = browser.authenticate(r, true);
                    access.require(user, body.scope(), body.repository());
                    var session =
                            new AdminSecurity.Session(
                                    org.streamagent.domain.security.PlatformAuthorities.actor(
                                            user.tenant(), user.user()),
                                    user.csrf(),
                                    user.expiresAt());
                    if (execution == null)
                        throw new org.streamagent.domain.access.ApiProblem(
                                503, "LOCAL_EXECUTION_DISABLED");
                    return execution.intake(
                            body.scope(),
                            body.repository(),
                            body.number(),
                            body.kind(),
                            session.actor());
                });
    }

    @PostMapping("/events/{id}/advance")
    public Mono<Map<String, Object>> advance(
            ServerHttpRequest r, @RequestParam String scope, @PathVariable String id) {
        return database.call(
                () -> {
                    var user = browser.authenticate(r, true);
                    access.event(user, scope, id);
                    var session =
                            new AdminSecurity.Session(
                                    org.streamagent.domain.security.PlatformAuthorities.actor(
                                            user.tenant(), user.user()),
                                    user.csrf(),
                                    user.expiresAt());
                    if (execution == null)
                        throw new org.streamagent.domain.access.ApiProblem(
                                503, "LOCAL_EXECUTION_DISABLED");
                    return execution.advance(scope, id, session.actor());
                });
    }

    public record Retry(String reason) {}

    @PostMapping("/events/{id}/retry")
    public Mono<Map<String, Object>> retry(
            ServerHttpRequest r,
            @RequestParam String scope,
            @PathVariable String id,
            @RequestBody Retry body) {
        return database.call(
                () -> {
                    var user = browser.authenticate(r, true);
                    access.event(user, scope, id);
                    var keys = r.getHeaders().get("Idempotency-Key");
                    if (keys == null || keys.size() != 1)
                        throw new org.streamagent.domain.access.ApiProblem(
                                400, "INVALID_IDEMPOTENCY_KEY");
                    if (execution == null)
                        throw new org.streamagent.domain.access.ApiProblem(
                                503, "LOCAL_EXECUTION_DISABLED");
                    return execution.retry(
                            scope,
                            id,
                            keys.getFirst(),
                            body.reason(),
                            org.streamagent.domain.security.PlatformAuthorities.actor(
                                    user.tenant(), user.user()));
                });
    }

    public record FuturePolicy(
            String scope,
            String repository,
            String expected_hash,
            String publication,
            String resource_source) {}

    @GetMapping("/future-policy")
    public Mono<Map<String, Object>> futurePolicy(
            ServerHttpRequest r, @RequestParam String scope, @RequestParam String repository) {
        return database.call(
                () -> {
                    var user = browser.authenticate(r, false);
                    access.require(user, scope, repository);
                    var session = auth.authenticate(r, false);
                    if (execution == null)
                        throw new org.streamagent.domain.access.ApiProblem(
                                503, "LOCAL_EXECUTION_DISABLED");
                    return execution.futureConfiguration(scope, repository, session.actor());
                });
    }

    @PutMapping("/future-policy")
    public Mono<Map<String, Object>> futurePolicy(
            ServerHttpRequest r, @RequestBody FuturePolicy b) {
        return database.call(
                () -> {
                    var user = browser.authenticate(r, true);
                    access.require(user, b.scope(), b.repository());
                    var session = auth.authenticate(r, true);
                    if (execution == null)
                        throw new org.streamagent.domain.access.ApiProblem(
                                503, "LOCAL_EXECUTION_DISABLED");
                    return execution.configureFuture(
                            b.scope(),
                            b.repository(),
                            b.expected_hash(),
                            b.publication(),
                            b.resource_source(),
                            session.actor());
                });
    }

    public record Policy(long expected_revision, boolean paused, String reason) {}

    @PostMapping("/events/{id}/policy")
    public Mono<Map<String, Object>> policy(
            ServerHttpRequest r,
            @RequestParam String scope,
            @PathVariable String id,
            @RequestBody Policy p) {
        return database.call(
                () -> {
                    var user = browser.authenticate(r, true);
                    access.event(user, scope, id);
                    var session =
                            new AdminSecurity.Session(
                                    org.streamagent.domain.security.PlatformAuthorities.actor(
                                            user.tenant(), user.user()),
                                    user.csrf(),
                                    user.expiresAt());
                    return console.policy(
                            scope,
                            id,
                            p.expected_revision(),
                            p.paused(),
                            p.reason(),
                            session.actor());
                });
    }

    @ExceptionHandler(AdminSecurity.Rejected.class)
    public org.springframework.http.ResponseEntity<Map<String, String>> rejected(
            AdminSecurity.Rejected e) {
        return org.springframework.http.ResponseEntity.status(e.status)
                .body(Map.of("error", e.code));
    }
}
