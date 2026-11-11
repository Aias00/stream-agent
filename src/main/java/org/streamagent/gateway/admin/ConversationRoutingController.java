package org.streamagent.gateway.admin;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.routing.ConversationPreflight;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@RequestMapping("/api/admin/console/chat-routing")
public class ConversationRoutingController {
    private final ConversationPreflight routing;
    private final DatabaseTasks tasks;
    private final AdminSecurity admin;

    public ConversationRoutingController(
            ConversationPreflight routing, DatabaseTasks tasks, AdminSecurity admin) {
        this.routing = routing;
        this.tasks = tasks;
        this.admin = admin;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    @GetMapping
    public Mono<ConversationPreflight.Settings> get(ServerHttpRequest request) {
        return tasks.call(
                () -> {
                    admin.authenticate(request, false);
                    return routing.settings();
                });
    }

    @PutMapping(consumes = MediaType.APPLICATION_JSON_VALUE)
    public Mono<ConversationPreflight.Settings> save(
            ServerHttpRequest request, @RequestBody String raw) {
        return tasks.call(
                () -> {
                    var actor = admin.authenticate(request, true).actor();
                    return routing.save(routing.request(raw), actor);
                });
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "INVALID_CHAT_ROUTING_POLICY"));
    }

    @ExceptionHandler(AgentConfiguration.Missing.class)
    public ResponseEntity<Map<String, String>> missing() {
        return ResponseEntity.badRequest().body(Map.of("error", "AGENT_NOT_FOUND"));
    }

    @ExceptionHandler(AgentConfiguration.Conflict.class)
    public ResponseEntity<Map<String, String>> conflict() {
        return ResponseEntity.status(409).body(Map.of("error", "CHAT_ROUTING_REVISION_CONFLICT"));
    }
}
