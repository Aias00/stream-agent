package org.streamagent.gateway.security;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.security.AccountInvitations;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SharedKnowledge;
import org.streamagent.domain.security.TenantAdministration;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Mono;

import java.util.Map;

@RestController
@EnabledRole("gateway")
@RequestMapping("/api/tenant-admin")
public class TenantAdministrationController {
    private final TenantAdministration service;
    private final DatabaseTasks tasks;

    public TenantAdministrationController(TenantAdministration service, DatabaseTasks tasks) {
        this.service = service;
        this.tasks = tasks;
    }

    @ModelAttribute
    void headers(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("Pragma", "no-cache");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    private String bearer(ServerHttpRequest request) {
        return request.getHeaders().getFirst(HttpHeaders.AUTHORIZATION);
    }

    @GetMapping("/me")
    public Mono<Map<String, Object>> me(ServerHttpRequest request) {
        return tasks.call(() -> service.overview(bearer(request)));
    }

    @GetMapping("/roles")
    public Mono<Map<String, Object>> roles(ServerHttpRequest request) {
        return tasks.call(() -> service.roles(bearer(request)));
    }

    @PutMapping("/roles/{role}")
    public Mono<OrganizationAccess.Role> role(
            ServerHttpRequest request,
            @PathVariable String role,
            @RequestBody OrganizationAccess.Role body) {
        return tasks.call(
                () -> {
                    if (!role.equals(body.id()))
                        throw new IllegalArgumentException("role owner mismatch");
                    return service.updateRole(bearer(request), body);
                });
    }

    @GetMapping("/members")
    public Mono<Map<String, Object>> members(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "") String after,
            @RequestParam(defaultValue = "50") int limit) {
        return tasks.call(() -> service.members(bearer(request), after, limit));
    }

    @GetMapping("/members/{user}")
    public Mono<Map<String, Object>> member(ServerHttpRequest request, @PathVariable String user) {
        return tasks.call(() -> service.member(bearer(request), user));
    }

    @PutMapping("/members/{user}")
    public Mono<OrganizationAccess.Member> member(
            ServerHttpRequest request,
            @PathVariable String user,
            @RequestBody OrganizationAccess.Member body) {
        return tasks.call(
                () -> {
                    if (!user.equals(body.userId()))
                        throw new IllegalArgumentException("member owner mismatch");
                    return service.updateMember(bearer(request), body);
                });
    }

    @GetMapping("/audit")
    public Mono<Map<String, Object>> audit(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(required = false) String cursor) {
        return tasks.call(
                () -> {
                    if (cursor != null && offset != 0)
                        throw new IllegalArgumentException("ambiguous audit page");
                    return cursor == null
                            ? service.audit(bearer(request), limit, offset)
                            : service.auditCursor(bearer(request), limit, cursor);
                });
    }

    public record KnowledgeDocument(long revision, String title, String source, String content) {}

    @GetMapping("/knowledge")
    public Mono<Map<String, Object>> knowledge(ServerHttpRequest request) {
        return tasks.call(() -> service.knowledgeLibraries(bearer(request)));
    }

    @GetMapping("/knowledge/reader-roles")
    public Mono<Map<String, Object>> knowledgeRoles(ServerHttpRequest request) {
        return tasks.call(() -> service.knowledgeReaderRoles(bearer(request)));
    }

    @GetMapping("/knowledge/agents")
    public Mono<Map<String, Object>> knowledgeAgents(ServerHttpRequest request) {
        return tasks.call(() -> service.knowledgeAgents(bearer(request)));
    }

    @PutMapping("/knowledge/{library}")
    public Mono<SharedKnowledge.Library> knowledge(
            ServerHttpRequest request,
            @PathVariable String library,
            @RequestBody SharedKnowledge.Library body) {
        return tasks.call(
                () -> {
                    if (!library.equals(body.id()))
                        throw new IllegalArgumentException("library owner mismatch");
                    return service.updateKnowledgeLibrary(bearer(request), body);
                });
    }

    @GetMapping("/knowledge/{library}/documents")
    public Mono<Map<String, Object>> knowledgeDocuments(
            ServerHttpRequest request, @PathVariable String library) {
        return tasks.call(() -> service.knowledgeDocuments(bearer(request), library));
    }

    @PostMapping("/knowledge/{library}/documents")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<Map<String, Object>> knowledgeDocument(
            ServerHttpRequest request,
            @PathVariable String library,
            @RequestBody KnowledgeDocument body) {
        return tasks.call(
                () ->
                        service.addKnowledgeDocument(
                                bearer(request),
                                library,
                                body.revision(),
                                body.title(),
                                body.source() == null ? "" : body.source(),
                                body.content()));
    }

    @DeleteMapping("/knowledge/{library}/documents/{document}")
    public Mono<Map<String, Boolean>> deleteKnowledgeDocument(
            ServerHttpRequest request,
            @PathVariable String library,
            @PathVariable String document,
            @RequestParam long revision) {
        return tasks.call(
                () ->
                        Map.of(
                                "deleted",
                                service.deleteKnowledgeDocument(
                                        bearer(request), library, document, revision)));
    }

    public record AccountUpdate(long revision, String displayName, Boolean enabled) {}

    public record InvitationRevision(long revision) {}

    @PostMapping("/accounts/invitations")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<AccountInvitations.Issued> invite(
            ServerHttpRequest request, @RequestBody AccountInvitations.Draft body) {
        return tasks.call(() -> service.createInvitation(bearer(request), body));
    }

    @GetMapping("/accounts/{user}/invitation")
    public Mono<AccountInvitations.Info> invitation(
            ServerHttpRequest request, @PathVariable String user) {
        return tasks.call(() -> service.invitation(bearer(request), user));
    }

    @PostMapping("/accounts/{user}/invitation")
    public Mono<AccountInvitations.Issued> invitation(
            ServerHttpRequest request,
            @PathVariable String user,
            @RequestBody InvitationRevision body) {
        return tasks.call(() -> service.reissueInvitation(bearer(request), user, body.revision()));
    }

    @DeleteMapping("/accounts/{user}/invitation")
    public Mono<UserLogins.Account> revokeInvitation(
            ServerHttpRequest request, @PathVariable String user, @RequestParam long revision) {
        return tasks.call(() -> service.revokeInvitation(bearer(request), user, revision));
    }

    @GetMapping("/accounts")
    public Mono<Map<String, Object>> accounts(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "") String after,
            @RequestParam(defaultValue = "50") int limit) {
        return tasks.call(() -> service.accounts(bearer(request), after, limit));
    }

    @GetMapping("/accounts/{user}")
    public Mono<Map<String, Object>> account(ServerHttpRequest request, @PathVariable String user) {
        return tasks.call(() -> service.account(bearer(request), user));
    }

    @PostMapping("/accounts")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<UserLogins.Account> createAccount(
            ServerHttpRequest request, @RequestBody UserLogins.Created body) {
        return tasks.call(() -> service.createAccount(bearer(request), body));
    }

    @PutMapping("/accounts/{user}")
    public Mono<UserLogins.Account> updateAccount(
            ServerHttpRequest request, @PathVariable String user, @RequestBody AccountUpdate body) {
        return tasks.call(
                () -> {
                    if (body.enabled() == null)
                        throw new IllegalArgumentException("account state required");
                    return service.updateAccount(
                            bearer(request),
                            user,
                            body.revision(),
                            body.displayName(),
                            body.enabled());
                });
    }

    @PutMapping("/accounts/{user}/password")
    public Mono<UserLogins.Account> resetPassword(
            ServerHttpRequest request,
            @PathVariable String user,
            @RequestBody UserLogins.Password body) {
        return tasks.call(() -> service.resetPassword(bearer(request), user, body));
    }

    @ExceptionHandler(TenantAdministration.Denied.class)
    public ResponseEntity<Map<String, String>> denied() {
        return ResponseEntity.status(403).body(Map.of("error", "tenant_admin_denied"));
    }

    @ExceptionHandler(DurableStore.ProtocolException.class)
    public ResponseEntity<Map<String, String>> unauthorized() {
        return ResponseEntity.status(401).body(Map.of("error", "identity_required"));
    }

    @ExceptionHandler({OrganizationAccess.Conflict.class, SharedKnowledge.Conflict.class})
    public ResponseEntity<Map<String, String>> conflict() {
        return ResponseEntity.status(409).body(Map.of("error", "revision_conflict"));
    }

    @ExceptionHandler({
        OrganizationAccess.Missing.class,
        org.streamagent.domain.admin.AgentConfiguration.Missing.class,
        SharedKnowledge.Missing.class
    })
    public ResponseEntity<Map<String, String>> missing() {
        return ResponseEntity.status(404).body(Map.of("error", "record_not_found"));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_tenant_admin_request"));
    }

    @ExceptionHandler(UserLogins.Conflict.class)
    public ResponseEntity<Map<String, String>> accountConflict() {
        return ResponseEntity.status(409).body(Map.of("error", "revision_conflict"));
    }

    @ExceptionHandler(UserLogins.Missing.class)
    public ResponseEntity<Map<String, String>> accountMissing() {
        return ResponseEntity.status(404).body(Map.of("error", "account_not_found"));
    }

    @ExceptionHandler(UserLogins.Rejected.class)
    public ResponseEntity<Map<String, String>> accountRejected(UserLogins.Rejected error) {
        return ResponseEntity.status(error.status).body(Map.of("error", error.code));
    }
}
