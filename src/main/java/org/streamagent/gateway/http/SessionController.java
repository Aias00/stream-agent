package org.streamagent.gateway.http;

import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@RequestMapping("/api/sessions")
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class SessionController {
    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.SessionSecurity security;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.admin.AgentConfiguration agents;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.output.RedisOutputNotifications notifications;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.routing.ConversationPreflight preflight;

    private final DurableStore store;
    private final DatabaseTasks tasks;

    public SessionController(DurableStore store, DatabaseTasks tasks) {
        this.store = store;
        this.tasks = tasks;
    }

    @PostMapping
    public Mono<DurableStore.Credentials> create(
            @RequestBody Map<String, String> body,
            @RequestHeader(value = "Authorization", required = false) String authorization) {
        if (notifications != null && !notifications.available())
            return Mono.error(
                    new org.streamagent.infrastructure.output.RedisOutputNotifications
                            .Unavailable());
        return tasks.call(
                () -> {
                    try {
                        var credentials =
                                store.create(
                                        body.get("client_stream_id"),
                                        security.verify(authorization),
                                        body.get("agent_id"));
                        if ("automatic".equals(body.get("routing_mode")))
                            store.sessionTransaction(
                                    credentials.session_id(),
                                    () -> {
                                        preflight.automatic(credentials.session_id());
                                        return null;
                                    });
                        return credentials;
                    } catch (org.streamagent.domain.admin.AgentConfiguration.Missing ex) {
                        throw new ResponseStatusException(HttpStatus.NOT_FOUND);
                    } catch (IllegalArgumentException ex) {
                        throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(
                                ex.code.equals("agent_disabled")
                                        ? HttpStatus.CONFLICT
                                        : ex.code.equals("agent_forbidden")
                                                ? HttpStatus.FORBIDDEN
                                                : HttpStatus.UNAUTHORIZED,
                                ex.code);
                    }
                });
    }

    @GetMapping("/{id}/agents")
    public Mono<Map<String, Object>> agents(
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
                                    var identity = security.identity(id);
                                    var items =
                                            agents.list().stream()
                                                    .filter(
                                                            a ->
                                                                    a.enabled()
                                                                            && security.allowsAgent(
                                                                                    identity,
                                                                                    a.id()))
                                                    .map(
                                                            a ->
                                                                    Map.of(
                                                                            "id", a.id(), "name",
                                                                            a.name()))
                                                    .toList();
                                    return Map.<String, Object>of("items", items);
                                });
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }

    @PostMapping("/{id}/identity")
    public Mono<Map<String, Boolean>> refresh(
            @PathVariable String id,
            @RequestHeader("Authorization") String jwt,
            @RequestHeader("X-Session-Token") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        if (!security.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return tasks.call(
                () -> {
                    try {
                        store.refreshIdentity(id, token, stream, security.verify(jwt));
                        return Map.of("refreshed", true);
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }

    @DeleteMapping("/{id}")
    public Mono<Map<String, Boolean>> revoke(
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
                                    store.revoke(id);
                                    return Map.of("revoked", true);
                                });
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }

    @GetMapping("/{id}")
    public Mono<Map<String, Object>> snapshot(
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
                                    return store.snapshot(id);
                                });
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }
}
