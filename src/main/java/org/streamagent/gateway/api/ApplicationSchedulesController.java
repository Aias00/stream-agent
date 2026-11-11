package org.streamagent.gateway.api;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;

@RestController
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
@RequestMapping("/api/v1/schedules")
public final class ApplicationSchedulesController {
    private final ApplicationSchedules schedules;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final DatabaseTasks database;

    public ApplicationSchedulesController(
            ApplicationSchedules s, ApiAccess a, ApiTransport t, DatabaseTasks d) {
        schedules = s;
        access = a;
        transport = t;
        database = d;
    }

    public record Claim(List<String> jobs, String claim_token) {}

    public record Receipt(String lease_token, Boolean success, String code) {}

    @ModelAttribute
    void headers(ServerHttpResponse r) {
        r.getHeaders().setCacheControl("no-store");
    }

    @PostMapping("/claim")
    public Mono<Map<String, Object>> claim(ServerHttpRequest r, @RequestBody Claim body) {
        return database.call(
                () ->
                        schedules.claim(
                                transport.authenticate(r, access, "schedules:execute"),
                                body.jobs(),
                                body.claim_token()));
    }

    @PostMapping("/runs/{id}/heartbeat")
    public Mono<Map<String, Object>> heartbeat(
            ServerHttpRequest r, @PathVariable String id, @RequestBody Receipt body) {
        return database.call(
                () ->
                        schedules.updateRun(
                                transport.authenticateControlPlane(r, access, "schedules:execute"),
                                id,
                                body.lease_token(),
                                true,
                                null,
                                null));
    }

    @PostMapping("/runs/{id}/complete")
    public Mono<Map<String, Object>> complete(
            ServerHttpRequest r, @PathVariable String id, @RequestBody Receipt body) {
        return database.call(
                () ->
                        schedules.updateRun(
                                transport.authenticateControlPlane(r, access, "schedules:execute"),
                                id,
                                body.lease_token(),
                                false,
                                body.success(),
                                body.code()));
    }
}
