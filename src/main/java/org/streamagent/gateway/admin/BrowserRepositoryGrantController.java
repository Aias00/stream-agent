package org.streamagent.gateway.admin;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.support.TransactionTemplate;
import org.springframework.web.bind.annotation.*;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.*;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.review-business-enabled", havingValue = "true")
@RequestMapping("/api/admin/console/repository-mappings")
public final class BrowserRepositoryGrantController {
    private final AdminSecurity admin;
    private final PlatformAuthorities authorities;
    private final BrowserReviewAccess access;
    private final AdminAudit audit;
    private final TransactionTemplate tx;
    private final JdbcTemplate db;
    private final DatabaseTasks tasks;

    public BrowserRepositoryGrantController(
            AdminSecurity admin,
            PlatformAuthorities authorities,
            BrowserReviewAccess access,
            AdminAudit audit,
            TransactionTemplate tx,
            JdbcTemplate db,
            DatabaseTasks tasks) {
        this.admin = admin;
        this.authorities = authorities;
        this.access = access;
        this.audit = audit;
        this.tx = tx;
        this.db = db;
        this.tasks = tasks;
    }

    private java.util.List<Map<String, Object>> rows(String sql) {
        return db.queryForList(sql).stream()
                .map(
                        row -> {
                            Map<String, Object> item = new java.util.LinkedHashMap<>();
                            row.forEach(
                                    (k, v) -> item.put(k.toLowerCase(java.util.Locale.ROOT), v));
                            return item;
                        })
                .toList();
    }

    @GetMapping
    public Mono<Map<String, Object>> configurations(ServerHttpRequest r) {
        return tasks.call(
                () -> {
                    admin.authenticate(r, false);
                    return Map.of(
                            "repositories",
                            rows(
                                    "SELECT"
                                        + " scope_key,repository,client_id,business_tenant,business_subject,enabled"
                                        + " FROM agent_review_repository ORDER BY"
                                        + " scope_key,repository"),
                            "grants",
                            rows(
                                    "SELECT tenant_id,user_id,scope_key,repository,enabled,revision"
                                            + " FROM agent_browser_repository_grant ORDER BY"
                                            + " tenant_id,user_id,repository"));
                });
    }

    @PostMapping("/plan")
    public Mono<Map<String, Object>> plan(
            ServerHttpRequest r, @RequestBody BrowserReviewAccess.Mapping m) {
        return tasks.call(
                () -> {
                    admin.authenticate(r, true);
                    return access.plan(m, authorities);
                });
    }

    @PostMapping
    public Mono<Map<String, Long>> apply(
            ServerHttpRequest r, @RequestBody BrowserReviewAccess.Mapping m) {
        return tasks.call(
                () ->
                        tx.execute(
                                s -> {
                                    authorities.lock();
                                    var user = admin.authenticate(r, true);
                                    return Map.of(
                                            "revision",
                                            access.apply(m, authorities, audit, user.actor()));
                                }));
    }

    @ModelAttribute
    void headers(ServerHttpResponse r) {
        r.getHeaders().setCacheControl("no-store");
    }

    @ExceptionHandler(AdminSecurity.Rejected.class)
    public ResponseEntity<Map<String, String>> rejected(AdminSecurity.Rejected e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.code));
    }

    @ExceptionHandler(UserLogins.Rejected.class)
    public ResponseEntity<Map<String, String>> rejected(UserLogins.Rejected e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.code));
    }

    @ExceptionHandler(ApiProblem.class)
    public ResponseEntity<Map<String, String>> rejected(ApiProblem e) {
        return ResponseEntity.status(e.status).body(Map.of("error", e.code));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_mapping_request"));
    }
}
