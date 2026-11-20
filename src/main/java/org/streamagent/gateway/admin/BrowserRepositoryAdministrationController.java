package org.streamagent.gateway.admin;

import java.util.Map;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.ServerHttpRequest;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.review.BrowserRepositoryAdministration;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.domain.security.PlatformAuthorities;
import org.streamagent.gateway.http.DatabaseTasks;
import reactor.core.publisher.Mono;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@ConditionalOnProperty(name={"agent.api.review-business-enabled", "agent.login.unified-enabled"}, havingValue="true")
@RequestMapping("/api/admin/console/repository-enablement")
public final class BrowserRepositoryAdministrationController {
    private final AdminSecurity admin;
    private final BrowserRepositoryAdministration service;
    private final TransactionTemplate tx;
    private final DatabaseTasks tasks;
    private final PlatformAuthorities authorities;
    public BrowserRepositoryAdministrationController(AdminSecurity admin, BrowserRepositoryAdministration service, TransactionTemplate tx, DatabaseTasks tasks, PlatformAuthorities authorities) {
        this.admin=admin; this.service=service; this.tx=tx; this.tasks=tasks; this.authorities=authorities;
    }
    @PostMapping
    public Mono<Map<String,Object>> apply(ServerHttpRequest request, @RequestBody BrowserRepositoryAdministration.Change change) {
        return tasks.call(() -> tx.execute(status -> {
            authorities.lock();
            var session = admin.authenticate(request, true);
            return service.apply(change, session.actor());
        }));
    }
    @ExceptionHandler(AdminSecurity.Rejected.class)
    public ResponseEntity<Map<String,String>> rejected(AdminSecurity.Rejected e) { return ResponseEntity.status(e.status).body(Map.of("error", e.code)); }
    @ExceptionHandler(UserLogins.Rejected.class)
    public ResponseEntity<Map<String,String>> rejected(UserLogins.Rejected e) { return ResponseEntity.status(e.status).body(Map.of("error", e.code)); }
    @ExceptionHandler(ApiProblem.class)
    public ResponseEntity<Map<String,String>> rejected(ApiProblem e) { return ResponseEntity.status(e.status).body(Map.of("error", e.code)); }
    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String,String>> invalid() { return ResponseEntity.badRequest().body(Map.of("error", "invalid_repository_change")); }
}
