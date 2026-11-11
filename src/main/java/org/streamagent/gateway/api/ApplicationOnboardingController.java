package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.access.ApplicationOnboarding;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.executions-enabled"},
        havingValue = "true")
@RequestMapping("/api/admin/console/integrations/onboarding")
public class ApplicationOnboardingController {
    private final ApplicationOnboarding onboarding;
    private final AdminSecurity admin;
    private final DatabaseTasks database;
    private final ApiTransport transport;

    public ApplicationOnboardingController(
            ApplicationOnboarding onboarding,
            AdminSecurity admin,
            DatabaseTasks database,
            ApiTransport transport) {
        this.onboarding = onboarding;
        this.admin = admin;
        this.database = database;
        this.transport = transport;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping("/defaults")
    public Mono<ApplicationOnboarding.Limits> defaults(ServerHttpRequest r) {
        return database.call(
                () -> {
                    transport.require(r);
                    admin.authenticate(r, false);
                    return onboarding.defaults();
                });
    }

    @PostMapping("/preview")
    public Mono<Map<String, Object>> preview(
            ServerHttpRequest r, @RequestBody ApplicationOnboarding.Request body) {
        return database.call(
                () -> {
                    transport.require(r);
                    admin.authenticate(r, true);
                    return onboarding.preview(body);
                });
    }

    @PostMapping
    public Mono<Map<String, Object>> provision(
            ServerHttpRequest r, @RequestBody ApplicationOnboarding.Request body) {
        return database.call(
                () -> {
                    transport.require(r);
                    return onboarding.provision(body, admin.authenticate(r, true).actor());
                });
    }
}
