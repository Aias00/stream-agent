package org.streamagent.gateway.admin;

import org.springframework.http.*;
import org.springframework.http.server.reactive.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.web.bind.annotation.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.admin.AdminDirectory;
import org.streamagent.domain.admin.AdminSecurity;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.security.AccountInvitations;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantAdministration;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.security.UserAccessPolicy;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.gateway.http.DatabaseTasks;

import reactor.core.publisher.Mono;

import java.util.*;
import java.util.function.*;

/**
 * Browser administration remains separate from user/session capabilities and the legacy ops key
 * API.
 */
@RestController
@EnabledRole("gateway")
@RequestMapping("/api/admin/console")
public class ConsoleController {
    private final DatabaseTasks tasks;
    private final AdminSecurity admin;
    private final SessionSecurity identities;
    private final AgentConfiguration agents;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.admin.AgentToolManagement toolManagement;

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.AgentAcl agentAcl;

    @GetMapping("/agents/{id}/permissions")
    public Mono<org.streamagent.domain.security.AgentAcl.Policy> permissions(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestParam(defaultValue = "") String clientId,
            @RequestParam(defaultValue = "") String businessTenant) {
        return read(request, () -> agentAcl.get(id, clientId, businessTenant));
    }

    @GetMapping("/agents/{id}/permissions/scopes")
    public Mono<Map<String, Object>> permissionScopes(
            ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> Map.of("items", agentAcl.scopes(id)));
    }

    @PutMapping("/agents/{id}/permissions")
    public Mono<org.streamagent.domain.security.AgentAcl.Policy> permissions(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestBody org.streamagent.domain.security.AgentAcl.Policy body) {
        return write(request, false, actor -> agentAcl.save(id, body, actor));
    }

    private final AdminDirectory directory;
    private final UserAccessPolicy users;
    private final TenantGovernance governance;
    private final ToolSettings tools;
    private final JdbcTemplate db;

    @org.springframework.beans.factory.annotation.Autowired
    private OrganizationAccess organizations;

    @org.springframework.beans.factory.annotation.Autowired private UserLogins logins;
    @org.springframework.beans.factory.annotation.Autowired private AccountInvitations invitations;

    public record InvitationRevision(long revision) {}

    @PostMapping("/tenants/{tenant}/accounts/invitations")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<AccountInvitations.Issued> invite(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestBody AccountInvitations.Draft body) {
        return write(request, true, actor -> invitations.create(tenant, body, actor));
    }

    @GetMapping("/tenants/{tenant}/accounts/{user}/invitation")
    public Mono<AccountInvitations.Info> invitation(
            ServerHttpRequest request, @PathVariable String tenant, @PathVariable String user) {
        return read(request, () -> invitations.info(tenant, user));
    }

    @PostMapping("/tenants/{tenant}/accounts/{user}/invitation")
    public Mono<AccountInvitations.Issued> invitation(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody InvitationRevision body) {
        return write(
                request,
                true,
                actor -> invitations.reissue(tenant, user, body.revision(), actor, null, 0));
    }

    @DeleteMapping("/tenants/{tenant}/accounts/{user}/invitation")
    public Mono<UserLogins.Account> revokeInvitation(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestParam long revision) {
        return write(request, true, actor -> invitations.revoke(tenant, user, revision, actor));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private TenantAdministration tenantAdministration;

    public record AccountUpdate(long revision, String displayName, boolean enabled) {}

    public ConsoleController(
            DatabaseTasks tasks,
            AdminSecurity admin,
            SessionSecurity identities,
            AgentConfiguration agents,
            AdminDirectory directory,
            UserAccessPolicy users,
            TenantGovernance governance,
            ToolSettings tools,
            JdbcTemplate db) {
        this.tasks = tasks;
        this.admin = admin;
        this.identities = identities;
        this.agents = agents;
        this.directory = directory;
        this.users = users;
        this.governance = governance;
        this.tools = tools;
        this.db = db;
    }

    @ModelAttribute
    void noStore(ServerHttpResponse response) {
        response.getHeaders().setCacheControl("no-store");
        response.getHeaders().set("Pragma", "no-cache");
        response.getHeaders().set("X-Content-Type-Options", "nosniff");
    }

    public record LoginBody(String key, String password) {
        public LoginBody(String key) {
            this(key, null);
        }
    }

    public record Permissions(long revision, Set<String> permissions, Set<String> allowedAgents) {}

    public record Block(Boolean blocked) {}

    private Map<String, Object> session(AdminSecurity.Session session) {
        return Map.of(
                "authenticated",
                true,
                "csrfToken",
                session.csrfToken(),
                "expiresAt",
                session.expiresAt(),
                "authenticationEnabled",
                identities.enabled(),
                "userAuthenticationEnabled",
                identities.enabled());
    }

    @PostMapping("/login")
    public Mono<ResponseEntity<Map<String, Object>>> login(
            ServerHttpRequest request, @RequestBody LoginBody body) {
        return tasks.call(
                () -> {
                    var login =
                            admin.login(
                                    request,
                                    body.password() != null ? body.password() : body.key());
                    return ResponseEntity.ok()
                            .header(HttpHeaders.SET_COOKIE, login.cookie().toString())
                            .body(session(login.session()));
                });
    }

    /** Public session discovery is a normal logged-out state, not a failed protected request. */
    @GetMapping("/session/status")
    public Mono<ResponseEntity<Map<String, Object>>> sessionStatus(ServerHttpRequest request) {
        return tasks.call(
                () -> {
                    Map<String, Object> value;
                    try {
                        value = session(admin.authenticate(request, false));
                    } catch (AdminSecurity.Rejected rejected) {
                        if (rejected.status != HttpStatus.UNAUTHORIZED) throw rejected;
                        value = Map.of("authenticated", false);
                    }
                    return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(value);
                });
    }

    @GetMapping("/session")
    public Mono<Map<String, Object>> session(ServerHttpRequest request) {
        return tasks.call(() -> session(admin.authenticate(request, false)));
    }

    @PostMapping("/logout")
    public Mono<ResponseEntity<Void>> logout(ServerHttpRequest request) {
        return tasks.call(
                () ->
                        ResponseEntity.noContent()
                                .header(HttpHeaders.SET_COOKIE, admin.logout(request).toString())
                                .build());
    }

    private <T> Mono<T> read(ServerHttpRequest request, Supplier<T> work) {
        return tasks.call(
                () -> {
                    admin.authenticate(request, false);
                    return work.get();
                });
    }

    private <T> Mono<T> write(
            ServerHttpRequest request, boolean requireIdentity, Function<String, T> work) {
        return tasks.call(
                () -> {
                    var session = admin.authenticate(request, true);
                    if (requireIdentity && !identities.enabled())
                        throw new AdminSecurity.Rejected(
                                HttpStatus.CONFLICT, "user_authentication_disabled");
                    return work.apply(session.actor());
                });
    }

    @GetMapping("/overview")
    public Mono<Map<String, Object>> overview(ServerHttpRequest request) {
        return read(
                request,
                () ->
                        Map.of(
                                "authenticationEnabled",
                                identities.enabled(),
                                "userAuthenticationEnabled",
                                identities.enabled(),
                                "userLoginEnabled",
                                logins.enabled(),
                                "oidcConfigured",
                                logins.oidcConfigured(),
                                "organizationRequired",
                                organizations.requiresManaged(),
                                "provider",
                                agents.providerOverview(),
                                "deploymentTools",
                                Map.of(
                                        "enabled",
                                        tools.enabled(),
                                        "allowWrites",
                                        tools.allowWrites(),
                                        "allowed",
                                        tools.allowed()),
                                "counts",
                                directory.overviewCounts(),
                                "permissions",
                                permissions()));
    }

    @GetMapping("/tools")
    public Mono<Map<String, Object>> toolCatalog(ServerHttpRequest request) {
        return read(request, () -> Map.of("items", toolManagement.catalog()));
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.admin.AgentPresets agentPresets;

    @GetMapping("/agent-presets")
    public Mono<Map<String, Object>> agentPresets(ServerHttpRequest request) {
        return read(request, agentPresets::catalog);
    }

    @GetMapping("/agents")
    public Mono<Map<String, Object>> agents(ServerHttpRequest request) {
        return read(request, () -> Map.of("items", toolManagement.list()));
    }

    @org.springframework.beans.factory.annotation.Autowired private AgentAssistant assistant;

    @GetMapping("/agents/limits")
    public Mono<Map<String, Integer>> agentLimits(ServerHttpRequest request) {
        return read(request, agents::limits);
    }

    @PostMapping("/agents/assist")
    public Mono<Map<String, Object>> assist(
            ServerHttpRequest request, @RequestBody AgentAssistant.Request body) {
        return tasks.call(
                        () -> {
                            admin.authenticate(request, true);
                            if (body == null || body.configuration() == null)
                                throw new IllegalArgumentException();
                            if (!body.creation()) agents.validate(assistant.baseline(body));
                            return true;
                        })
                .flatMap(ignored -> assistant.suggest(body))
                .flatMap(
                        draft ->
                                tasks.call(
                                        () -> {
                                            admin.authenticate(request, true);
                                            agents.validate(draft.configuration());
                                            return Map.<String, Object>of(
                                                    "configuration",
                                                    toolManagement.view(draft.configuration()),
                                                    "summary",
                                                    draft.summary());
                                        }));
    }

    public record ProcessorCatalog(
            List<org.streamagent.domain.execution.ExecutionProcessors.CatalogEntry> items,
            String nextCursor) {}

    @GetMapping("/execution-processors")
    public Mono<ProcessorCatalog> executionProcessors(ServerHttpRequest request) {
        return read(request, () -> new ProcessorCatalog(agents.processorCatalog(), null));
    }

    @PostMapping("/agents/validate")
    public Mono<AgentConfiguration.Validation> validateAgent(
            ServerHttpRequest request,
            @RequestBody com.fasterxml.jackson.databind.JsonNode configuration) {
        return write(
                request,
                false,
                actor -> agents.validate(toolManagement.configuration(configuration)));
    }

    @GetMapping("/agents/{id}")
    public Mono<com.fasterxml.jackson.databind.node.ObjectNode> agent(
            ServerHttpRequest request, @PathVariable String id) {
        return read(request, () -> toolManagement.get(id));
    }

    @PostMapping("/agents")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<com.fasterxml.jackson.databind.node.ObjectNode> createAgent(
            ServerHttpRequest request,
            @RequestBody com.fasterxml.jackson.databind.JsonNode configuration) {
        return write(
                request,
                false,
                actor ->
                        toolManagement.view(
                                agents.create(toolManagement.configuration(configuration), actor)));
    }

    @PutMapping("/agents/{id}")
    public Mono<com.fasterxml.jackson.databind.node.ObjectNode> updateAgent(
            ServerHttpRequest request,
            @PathVariable String id,
            @RequestBody com.fasterxml.jackson.databind.JsonNode body) {
        return write(
                request,
                false,
                actor -> {
                    var configuration = toolManagement.configuration(body);
                    if (!id.equals(configuration.id()))
                        throw new IllegalArgumentException("agent id is immutable");
                    return toolManagement.view(agents.update(configuration, actor));
                });
    }

    @GetMapping("/tenants")
    public Mono<Map<String, Object>> tenants(
            ServerHttpRequest request,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(defaultValue = "all") String scope) {
        if (!Set.of("all", "interactive").contains(scope))
            throw new IllegalArgumentException("invalid tenant scope");
        return read(request, () -> directory.tenants(limit, offset, scope.equals("interactive")));
    }

    @GetMapping("/tenants/{tenant}/users")
    public Mono<Map<String, Object>> users(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset) {
        return read(request, () -> directory.users(tenant, limit, offset));
    }

    @GetMapping("/tenants/{tenant}/users/{user}/permissions")
    public Mono<UserAccessPolicy.Policy> permissions(
            ServerHttpRequest request, @PathVariable String tenant, @PathVariable String user) {
        return read(request, () -> users.get(tenant, user));
    }

    @PutMapping("/tenants/{tenant}/users/{user}/permissions")
    public Mono<UserAccessPolicy.Policy> updatePermissions(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody Permissions policy) {
        return write(
                request,
                true,
                actor -> {
                    if (policy.allowedAgents() != null) {
                        if (policy.allowedAgents().size() > 64)
                            throw new IllegalArgumentException("too many agent permissions");
                        for (String id : policy.allowedAgents()) agents.get(id);
                    }
                    return users.update(
                            tenant,
                            user,
                            policy.permissions(),
                            policy.allowedAgents(),
                            policy.revision(),
                            actor);
                });
    }

    @PutMapping("/tenants/{tenant}/users/{user}/blocked")
    public Mono<Map<String, Boolean>> blockUser(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody Block block) {
        return write(
                request,
                true,
                actor -> {
                    if (block.blocked() == null)
                        throw new IllegalArgumentException("blocked required");
                    governance.block(tenant, user, block.blocked(), actor);
                    return Map.of("blocked", block.blocked());
                });
    }

    @PutMapping("/tenants/{tenant}/blocked")
    public Mono<Map<String, Boolean>> blockTenant(
            ServerHttpRequest request, @PathVariable String tenant, @RequestBody Block block) {
        return write(
                request,
                true,
                actor -> {
                    if (block.blocked() == null)
                        throw new IllegalArgumentException("blocked required");
                    governance.block(tenant, "", block.blocked(), actor);
                    return Map.of("blocked", block.blocked());
                });
    }

    @org.springframework.beans.factory.annotation.Autowired
    private org.streamagent.domain.security.TokenBudgetPolicy tokenBudgets;

    @GetMapping("/tenants/{tenant}/token-usage")
    public Mono<Map<String, Object>> tokenUsage(
            ServerHttpRequest request, @PathVariable String tenant) {
        return read(
                request,
                () -> {
                    TenantGovernance.validateId(tenant);
                    return Map.of(
                            "tenant_id",
                            tenant,
                            "observe_only",
                            tokenBudgets.observeOnlyTenant(tenant),
                            "counter_type",
                            "cumulative_reserved_tokens",
                            "usage",
                            db.queryForList(
                                    "SELECT period_key,reserved_tokens FROM agent_tenant_usage"
                                        + " WHERE tenant_id=? ORDER BY period_key DESC LIMIT 64",
                                    tenant));
                });
    }

    @GetMapping("/tenants/{tenant}/quota")
    public Mono<TenantGovernance.Policy> quota(
            ServerHttpRequest request, @PathVariable String tenant) {
        return read(
                request,
                () -> {
                    TenantGovernance.validateId(tenant);
                    var policies =
                            db.query(
                                    "SELECT max_active_runs,daily_tokens,monthly_tokens FROM"
                                            + " agent_tenant_policy WHERE tenant_id=?",
                                    (r, i) ->
                                            new TenantGovernance.Policy(
                                                    r.getInt(1), r.getLong(2), r.getLong(3)),
                                    tenant);
                    return policies.isEmpty() ? governance.defaults() : policies.getFirst();
                });
    }

    @PutMapping("/tenants/{tenant}/quota")
    public Mono<TenantGovernance.Policy> quota(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestBody TenantGovernance.Policy policy) {
        return write(
                request,
                true,
                actor -> {
                    governance.update(tenant, policy, actor);
                    return governance.policy(tenant);
                });
    }

    @GetMapping("/tenants/{tenant}/resources")
    public Mono<TenantGovernance.Resources> resources(
            ServerHttpRequest request, @PathVariable String tenant) {
        return read(request, () -> governance.resources(tenant));
    }

    @PutMapping("/tenants/{tenant}/resources")
    public Mono<TenantGovernance.Resources> resources(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestBody TenantGovernance.Resources policy) {
        return write(request, true, actor -> governance.updateResources(tenant, policy, actor));
    }

    @GetMapping("/audit")
    public Mono<Map<String, Object>> audit(
            ServerHttpRequest request,
            @RequestParam(required = false) String tenant,
            @RequestParam(defaultValue = "50") int limit,
            @RequestParam(defaultValue = "0") int offset,
            @RequestParam(required = false) String cursor) {
        return read(
                request,
                () -> {
                    if (cursor != null && offset != 0)
                        throw new IllegalArgumentException("ambiguous audit page");
                    return cursor == null
                            ? directory.audit(tenant, limit, offset)
                            : directory.auditCursor(tenant, limit, cursor, false);
                });
    }

    @GetMapping("/tenants/{tenant}/organization")
    public Mono<OrganizationAccess.Organization> organization(
            ServerHttpRequest request, @PathVariable String tenant) {
        return read(request, () -> organizations.organization(tenant));
    }

    @GetMapping("/tenants/{tenant}/administrators/{user}")
    public Mono<TenantAdministration.Grant> tenantAdministrator(
            ServerHttpRequest request, @PathVariable String tenant, @PathVariable String user) {
        return read(request, () -> tenantAdministration.grant(tenant, user));
    }

    @PutMapping("/tenants/{tenant}/administrators/{user}")
    public Mono<TenantAdministration.Grant> tenantAdministrator(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody TenantAdministration.Grant body) {
        return write(
                request,
                true,
                actor -> {
                    if (!user.equals(body.userId()))
                        throw new IllegalArgumentException("administrator owner mismatch");
                    return tenantAdministration.updateGrant(tenant, body, actor);
                });
    }

    @GetMapping("/tenants/{tenant}/accounts")
    public Mono<Map<String, Object>> accounts(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestParam(defaultValue = "") String after,
            @RequestParam(defaultValue = "50") int limit) {
        return read(request, () -> logins.accounts(tenant, after, limit));
    }

    @PostMapping("/tenants/{tenant}/accounts")
    @ResponseStatus(HttpStatus.CREATED)
    public Mono<UserLogins.Account> account(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestBody UserLogins.Created body) {
        return write(request, true, actor -> logins.create(tenant, body, actor));
    }

    @PutMapping("/tenants/{tenant}/accounts/{user}")
    public Mono<UserLogins.Account> account(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody AccountUpdate body) {
        return write(
                request,
                true,
                actor ->
                        logins.update(
                                tenant,
                                user,
                                body.revision(),
                                body.displayName(),
                                body.enabled(),
                                actor));
    }

    @PutMapping("/tenants/{tenant}/accounts/{user}/password")
    public Mono<UserLogins.Account> password(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody UserLogins.Password body) {
        return write(request, true, actor -> logins.resetPassword(tenant, user, body, actor));
    }

    @GetMapping("/tenants/{tenant}/accounts/{user}/oidc")
    public Mono<UserLogins.OidcBinding> oidcBinding(
            ServerHttpRequest request, @PathVariable String tenant, @PathVariable String user) {
        return read(request, () -> logins.oidcBinding(tenant, user));
    }

    @PutMapping("/tenants/{tenant}/accounts/{user}/oidc")
    public Mono<UserLogins.OidcBinding> oidcBinding(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody UserLogins.OidcBindingUpdate body) {
        return write(request, true, actor -> logins.updateOidcBinding(tenant, user, body, actor));
    }

    @PutMapping("/tenants/{tenant}/organization")
    public Mono<OrganizationAccess.Organization> organization(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestBody OrganizationAccess.Organization organization) {
        return write(
                request,
                true,
                actor -> {
                    if (!tenant.equals(organization.tenantId()))
                        throw new IllegalArgumentException("organization owner mismatch");
                    return organizations.update(organization, actor);
                });
    }

    @GetMapping("/tenants/{tenant}/roles")
    public Mono<Map<String, Object>> roles(ServerHttpRequest request, @PathVariable String tenant) {
        return read(request, () -> Map.of("items", organizations.roles(tenant)));
    }

    @PutMapping("/tenants/{tenant}/roles/{role}")
    public Mono<OrganizationAccess.Role> role(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String role,
            @RequestBody OrganizationAccess.Role policy) {
        return write(
                request,
                true,
                actor -> {
                    if (!role.equals(policy.id()))
                        throw new IllegalArgumentException("role id mismatch");
                    if (policy.allowedAgents() != null) policy.allowedAgents().forEach(agents::get);
                    return organizations.updateRole(tenant, policy, actor);
                });
    }

    @GetMapping("/tenants/{tenant}/members")
    public Mono<Map<String, Object>> members(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @RequestParam(defaultValue = "") String after,
            @RequestParam(defaultValue = "50") int limit) {
        return read(request, () -> organizations.members(tenant, after, limit));
    }

    @GetMapping("/tenants/{tenant}/members/{user}")
    public Mono<OrganizationAccess.Member> member(
            ServerHttpRequest request, @PathVariable String tenant, @PathVariable String user) {
        return read(request, () -> organizations.member(tenant, user));
    }

    @PutMapping("/tenants/{tenant}/members/{user}")
    public Mono<OrganizationAccess.Member> member(
            ServerHttpRequest request,
            @PathVariable String tenant,
            @PathVariable String user,
            @RequestBody OrganizationAccess.Member member) {
        return write(
                request,
                true,
                actor -> {
                    if (!user.equals(member.userId()))
                        throw new IllegalArgumentException("member owner mismatch");
                    return organizations.updateMember(tenant, member, actor);
                });
    }

    private List<Map<String, String>> permissions() {
        var result = new ArrayList<Map<String, String>>();
        var known = new LinkedHashMap<String, String>();
        known.put("runs:read", "查看任务");
        known.put("runs:execute", "执行任务");
        known.put("runs:cancel", "取消任务");
        known.put("knowledge:read", "读取知识");
        known.put("knowledge:write", "管理知识");
        known.put("memory:read", "读取记忆");
        known.put("memory:write", "写入记忆");
        known.put("tools:write", "使用写入工具");
        known.put("tenant:usage", "查看租户用量");
        for (String tool : tools.allowed()) known.put("tool:" + tool, "调用 " + tool);
        known.forEach(
                (id, label) ->
                        result.add(
                                Map.of(
                                        "id",
                                        id,
                                        "label",
                                        label,
                                        "description",
                                        "与已验证 JWT 权限取交集；后台配置不能增加 JWT 未授予的权限。")));
        return List.copyOf(result);
    }

    @ExceptionHandler(AdminSecurity.Rejected.class)
    public ResponseEntity<Map<String, String>> rejected(AdminSecurity.Rejected failure) {
        return ResponseEntity.status(failure.status).body(Map.of("error", failure.code));
    }

    @ExceptionHandler(TenantAdministration.Denied.class)
    public ResponseEntity<Map<String, String>> delegationDenied() {
        return ResponseEntity.status(403).body(Map.of("error", "tenant_admin_denied"));
    }

    @ExceptionHandler({
        AgentConfiguration.Conflict.class,
        UserAccessPolicy.Conflict.class,
        OrganizationAccess.Conflict.class,
        UserLogins.Conflict.class
    })
    public ResponseEntity<Map<String, String>> conflict() {
        return ResponseEntity.status(HttpStatus.CONFLICT)
                .body(Map.of("error", "revision_conflict"));
    }

    @ExceptionHandler(UserLogins.Rejected.class)
    public ResponseEntity<Map<String, String>> loginRejected(UserLogins.Rejected ex) {
        return ResponseEntity.status(ex.status).body(Map.of("error", ex.code));
    }

    @ExceptionHandler(UserLogins.Missing.class)
    public ResponseEntity<Map<String, String>> accountMissing() {
        return ResponseEntity.status(404).body(Map.of("error", "account_not_found"));
    }

    @ExceptionHandler(OrganizationAccess.Missing.class)
    public ResponseEntity<Map<String, String>> organizationMissing() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND)
                .body(Map.of("error", "organization_or_role_not_found"));
    }

    @ExceptionHandler(AgentConfiguration.Missing.class)
    public ResponseEntity<Map<String, String>> missing() {
        return ResponseEntity.status(HttpStatus.NOT_FOUND).body(Map.of("error", "agent_not_found"));
    }

    @ExceptionHandler(org.streamagent.domain.access.ApiProblem.class)
    public ResponseEntity<Map<String, String>> executionConfig(
            org.streamagent.domain.access.ApiProblem failure) {
        return ResponseEntity.status(failure.status).body(Map.of("error", failure.code));
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<Map<String, String>> invalid() {
        return ResponseEntity.badRequest().body(Map.of("error", "invalid_console_request"));
    }
}
