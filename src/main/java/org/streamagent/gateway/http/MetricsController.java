package org.streamagent.gateway.http;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.infrastructure.observability.TaskMetrics;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class MetricsController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.SessionSecurity security;

    private final DurableStore store;
    private final DatabaseTasks tasks;
    private final TaskMetrics metrics;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.UnifiedBrowserSecurity browser;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.admin.AdminSecurity browserAdmin;

    private boolean unifiedEnabled() {
        return browser != null && browser.enabled();
    }

    private final String adminKey;

    public MetricsController(
            DurableStore store,
            DatabaseTasks tasks,
            TaskMetrics metrics,
            @Value("${agent.admin.key:}") String adminKey) {
        this.store = store;
        this.tasks = tasks;
        this.metrics = metrics;
        this.adminKey = adminKey;
    }

    @GetMapping("/api/sessions/{id}/metrics")
    public Mono<Map<String, Object>> session(
            @PathVariable String id,
            @RequestHeader("Authorization") String bearer,
            @RequestHeader("X-Client-Stream") String stream) {
        return tasks.call(
                () -> {
                    try {
                        return store.sessionTransaction(
                                id,
                                () -> {
                                    store.authenticate(
                                            id, bearer.replaceFirst("^Bearer ", ""), stream);
                                    security.require(id, "runs:read");
                                    return Map.of(
                                            "summary",
                                            metrics.summary(id, 0, Long.MAX_VALUE),
                                            "runs",
                                            metrics.runs(id));
                                });
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }

    @GetMapping("/api/admin/tasks/summary")
    public Mono<Map<String, Object>> summary(
            org.springframework.http.server.reactive.ServerHttpRequest request,
            @RequestHeader(value = "X-Admin-Key", defaultValue = "") String supplied,
            @RequestParam(defaultValue = "0") long since,
            @RequestParam(defaultValue = "9223372036854775807") long until) {
        if (!unifiedEnabled() && adminKey.isEmpty())
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (!unifiedEnabled()
                && !MessageDigest.isEqual(
                        adminKey.getBytes(StandardCharsets.UTF_8),
                        supplied.getBytes(StandardCharsets.UTF_8)))
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return tasks.call(
                () -> {
                    try {
                        if (unifiedEnabled()) browserAdmin.authenticate(request, false);
                        return metrics.summary(null, since, until);
                    } catch (IllegalArgumentException ex) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                    }
                });
    }

    @ExceptionHandler(org.streamagent.domain.admin.AdminSecurity.Rejected.class)
    public org.springframework.http.ResponseEntity<Map<String, String>> rejected(
            org.streamagent.domain.admin.AdminSecurity.Rejected e) {
        return org.springframework.http.ResponseEntity.status(e.status)
                .body(Map.of("error", e.code));
    }
}
