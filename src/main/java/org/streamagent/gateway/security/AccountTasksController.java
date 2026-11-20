package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.routing.CapabilityGaps;
import org.streamagent.domain.security.AccountTasks;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/account/tasks")
public class AccountTasksController {
    private final org.streamagent.domain.routing.RouterAdvisor router;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.domain.routing.CapabilityGapResolution resolution;

    private final CapabilityGaps gaps;

    private final AccountTasks tasks;
    private final DatabaseTasks database;

    public AccountTasksController(
            AccountTasks tasks,
            DatabaseTasks database,
            org.streamagent.domain.routing.RouterAdvisor router,
            CapabilityGaps gaps) {
        this.router = router;
        this.gaps = gaps;
        this.tasks = tasks;
        this.database = database;
    }

    @PostMapping("/gaps")
    public Mono<CapabilityGaps.Created> createGap(
            @RequestHeader(value = "Authorization", required = false) String bearer,
            @RequestBody CapabilityGaps.Request request) {
        return database.call(
                () -> gaps.create(bearer, request.text(), request.sessionId(), request.source()));
    }

    @GetMapping("/gaps")
    public Mono<CapabilityGaps.Page> gaps(
            @RequestHeader(value = "Authorization", required = false) String bearer,
            @RequestParam(defaultValue = "") String cursor,
            @RequestParam(defaultValue = "30") int limit) {
        return database.call(() -> gaps.listForAccount(bearer, cursor, limit));
    }

    @GetMapping("/gaps/{id}/recovery")
    public Mono<org.streamagent.domain.routing.CapabilityGapResolution.View> recovery(
            @RequestHeader(value = "Authorization", required = false) String bearer,
            @PathVariable("id") String id) {
        return database.call(() -> resolution.accountView(bearer, id));
    }

    @ExceptionHandler(CapabilityGaps.Disabled.class)
    public ResponseEntity<Map<String, String>> gapsDisabled() {
        return ResponseEntity.status(404).body(Map.of("error", "capability_gaps_disabled"));
    }

    @ExceptionHandler(CapabilityGaps.LimitExceeded.class)
    public ResponseEntity<Map<String, String>> gapsLimit() {
        return ResponseEntity.status(429).body(Map.of("error", "capability_gap_limit"));
    }

    @PostMapping("/route")
    public Mono<org.streamagent.domain.routing.RouterAdvisor.Advice> route(
            @RequestHeader("Authorization") String bearer,
            @RequestBody org.streamagent.domain.routing.RouterAdvisor.Request request) {
        return router.advise(bearer, request);
    }

    @GetMapping
    public Mono<Map<String, Object>> list(
            @RequestHeader("Authorization") String bearer,
            @RequestParam(defaultValue = "30") int limit,
            @RequestParam(defaultValue = "") String cursor,
            @RequestParam(defaultValue = "ALL") String status) {
        return database.call(() -> tasks.list(bearer, limit, cursor, status));
    }

    @ModelAttribute
    void headers(org.springframework.http.server.reactive.ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
    }

    @ExceptionHandler(DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, String>> denied() {
        return ResponseEntity.status(401).body(Map.of("error", "account_required"));
    }

    @ExceptionHandler({
        IllegalArgumentException.class,
        org.springframework.web.server.ServerWebInputException.class
    })
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_task_query"));
    }
}
