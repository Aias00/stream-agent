package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.security.AccountWorkItems;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/account/work-items")
public class AccountWorkItemsController {
    private final AccountWorkItems work;
    private final DatabaseTasks tasks;

    public AccountWorkItemsController(AccountWorkItems work, DatabaseTasks tasks) {
        this.work = work;
        this.tasks = tasks;
    }

    public record Transition(long revision, String action) {}

    @GetMapping
    public Mono<Map<String, Object>> list(
            @RequestHeader("Authorization") String bearer,
            @RequestParam(defaultValue = "20") int limit,
            @RequestParam(defaultValue = "") String cursor) {
        return tasks.call(() -> work.list(bearer, limit, cursor));
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> view(
            @RequestHeader("Authorization") String bearer, @PathVariable String id) {
        return tasks.call(() -> work.view(bearer, id));
    }

    @PostMapping("/{id}/state")
    public Mono<Map<String, Object>> state(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @RequestBody Transition command) {
        return tasks.call(() -> work.transition(bearer, id, command.revision(), command.action()));
    }

    @ModelAttribute
    void headers(org.springframework.http.server.reactive.ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
    }

    @ExceptionHandler(DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, String>> invalid(DurableStore.ProtocolException e) {
        return ResponseEntity.status(e.code.equals("unauthorized") ? 404 : 409)
                .body(Map.of("error", e.code));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> bad() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_work_request"));
    }
}
