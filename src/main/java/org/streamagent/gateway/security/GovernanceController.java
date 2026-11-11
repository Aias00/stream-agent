package org.streamagent.gateway.security;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.HttpStatus;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.server.ResponseStatusException;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class GovernanceController {
    private final TenantGovernance governance;
    private final SessionSecurity security;
    private final DurableStore store;
    private final DatabaseTasks tasks;
    private final String adminKey;

    public GovernanceController(
            TenantGovernance governance,
            SessionSecurity security,
            DurableStore store,
            DatabaseTasks tasks,
            @Value("${agent.admin.key:}") String key) {
        this.governance = governance;
        this.security = security;
        this.store = store;
        this.tasks = tasks;
        adminKey = key;
    }

    private void admin(String supplied) {
        if (adminKey.isEmpty() || !security.enabled())
            throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        if (!MessageDigest.isEqual(
                adminKey.getBytes(StandardCharsets.UTF_8),
                supplied.getBytes(StandardCharsets.UTF_8)))
            throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
    }

    @PutMapping("/api/admin/tenants/{tenant}/quota")
    public Mono<Map<String, Boolean>> quota(
            @PathVariable String tenant,
            @RequestHeader(value = "X-Admin-Key", defaultValue = "") String key,
            @RequestBody TenantGovernance.Policy policy) {
        admin(key);
        return tasks.call(
                () -> {
                    governance.update(tenant, policy);
                    return Map.of("updated", true);
                });
    }

    public record Block(String user_id, boolean blocked) {}

    @PutMapping("/api/admin/tenants/{tenant}/identity-block")
    public Mono<Map<String, Boolean>> block(
            @PathVariable String tenant,
            @RequestHeader(value = "X-Admin-Key", defaultValue = "") String key,
            @RequestBody Block block) {
        admin(key);
        if (block.user_id() == null) throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        return tasks.call(
                () -> {
                    governance.block(tenant, block.user_id(), block.blocked());
                    return Map.of("updated", true);
                });
    }

    @GetMapping("/api/sessions/{session}/tenant-usage")
    public Mono<Map<String, Object>> usage(
            @PathVariable String session,
            @RequestHeader("Authorization") String token,
            @RequestHeader("X-Client-Stream") String stream) {
        if (!security.enabled()) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
        return tasks.call(
                () -> {
                    try {
                        return governance.session(
                                session,
                                () ->
                                        store.sessionTransaction(
                                                session,
                                                () -> {
                                                    store.authenticate(
                                                            session,
                                                            token.replaceFirst("^Bearer ", ""),
                                                            stream);
                                                    security.require(session, "tenant:usage");
                                                    return governance.usageUnderTenantLock(session);
                                                }));
                    } catch (DurableStore.ProtocolException ex) {
                        throw new ResponseStatusException(HttpStatus.FORBIDDEN);
                    }
                });
    }

    @ExceptionHandler(IllegalArgumentException.class)
    @ResponseStatus(HttpStatus.BAD_REQUEST)
    public Map<String, String> invalid() {
        return Map.of("error", "invalid_governance_request");
    }
}
