package org.streamagent.gateway.security;

import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ServerHttpResponse;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@EnabledRole("gateway")
public class IdentityController {
    private final SessionSecurity security;
    private final DurableStore store;
    private final DatabaseTasks tasks;

    public IdentityController(SessionSecurity security, DurableStore store, DatabaseTasks tasks) {
        this.security = security;
        this.store = store;
        this.tasks = tasks;
    }

    @ModelAttribute
    void noStore(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("Pragma", "no-cache");
    }

    @GetMapping("/api/identity")
    public Mono<Map<String, Object>> identity(
            @RequestHeader(value = "Authorization", required = false) String bearer) {
        if (!security.enabled())
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND));
        return tasks.call(
                () -> {
                    try {
                        var identity = security.currentIdentity(bearer);
                        return Map.<String, Object>of(
                                "tenant",
                                identity.tenant(),
                                "user",
                                identity.user(),
                                "displayName",
                                identity.profile().getOrDefault("display_name", identity.user()),
                                "expiresAt",
                                identity.expiresAt(),
                                "accountKey",
                                SessionSecurity.accountKey(identity));
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }

    @GetMapping("/api/sessions/{session}/owner")
    public Mono<Map<String, String>> owner(
            @PathVariable String session,
            @RequestHeader(value = "Authorization", required = false) String capability,
            @RequestHeader(value = "X-Client-Stream", required = false) String stream,
            @RequestHeader(value = "X-Identity-Token", required = false) String bearer) {
        if (!security.enabled())
            return Mono.error(new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (capability == null || stream == null || bearer == null)
            return Mono.error(new ResponseStatusException(HttpStatus.UNAUTHORIZED));
        return tasks.call(
                () -> {
                    try {
                        return store.sessionTransaction(
                                session,
                                () -> {
                                    var identity =
                                            security.currentCaller(session, bearer, null, true);
                                    store.authenticateOwnerCapability(
                                            session,
                                            capability.replaceFirst("^Bearer ", ""),
                                            stream);
                                    return Map.of(
                                            "tenant",
                                            identity.tenant(),
                                            "user",
                                            identity.user(),
                                            "accountKey",
                                            SessionSecurity.accountKey(identity));
                                });
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
                    }
                });
    }
}
