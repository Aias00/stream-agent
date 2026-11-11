package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.security.AccountConversations;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/account/conversations")
public final class AccountConversationsController {
    private final AccountConversations history;
    private final DatabaseTasks tasks;

    public AccountConversationsController(AccountConversations history, DatabaseTasks tasks) {
        this.history = history;
        this.tasks = tasks;
    }

    public record Restore(
            String client_stream_id, String resume_token, long expected_connection_epoch) {
        @Override
        public String toString() {
            return "Restore[credentials redacted]";
        }
    }

    public record Rename(String title) {}

    @GetMapping
    public Mono<Map<String, Object>> list(
            @RequestHeader("Authorization") String bearer,
            @RequestParam(defaultValue = "30") int limit,
            @RequestParam(defaultValue = "") String cursor) {
        return tasks.call(() -> history.list(bearer, limit, cursor));
    }

    @GetMapping("/{id}/history")
    public Mono<Map<String, Object>> messages(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @RequestParam(defaultValue = "9223372036854775807") long before,
            @RequestParam(defaultValue = "20") int limit) {
        return tasks.call(() -> history.history(bearer, id, before, limit));
    }

    @PostMapping("/{id}/restore")
    public Mono<Map<String, Object>> restore(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @RequestBody Restore request) {
        return tasks.call(
                () ->
                        history.restore(
                                bearer,
                                id,
                                request.client_stream_id(),
                                request.resume_token(),
                                request.expected_connection_epoch()));
    }

    @PatchMapping("/{id}")
    public Mono<Map<String, Boolean>> rename(
            @RequestHeader("Authorization") String bearer,
            @PathVariable String id,
            @RequestBody Rename request) {
        return tasks.call(
                () -> {
                    history.rename(bearer, id, request.title());
                    return Map.of("updated", true);
                });
    }

    @ExceptionHandler(DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, String>> hidden() {
        return ResponseEntity.status(404).body(Map.of("error", "conversation_not_found"));
    }

    @ExceptionHandler(AccountConversations.RestoreConflict.class)
    public ResponseEntity<Map<String, String>> conflict() {
        return ResponseEntity.status(409)
                .body(Map.of("error", "conversation_changed_retry_explicitly"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_history_request"));
    }
}
