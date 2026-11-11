package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.security.AccountTasks;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/account/tasks")
public class AccountTasksController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.routing.RouterAdvisor router;

    private final AccountTasks tasks;
    private final DatabaseTasks database;

    public AccountTasksController(AccountTasks tasks, DatabaseTasks database) {
        this.tasks = tasks;
        this.database = database;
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

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_task_query"));
    }
}
