package org.streamagent.domain.security;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.AdminDirectory;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.function.BiFunction;

/**
 * Delegation is explicit platform policy, never a JWT role-name convention or a user-editable
 * organization role.
 */
@Service
public class TenantAdministration {
    @org.springframework.beans.factory.annotation.Autowired
    private org.springframework.beans.factory.ObjectProvider<AccountInvitations> invitations;

    private AccountInvitations invitationService() {
        var service = invitations == null ? null : invitations.getIfAvailable();
        if (service == null) throw new Denied();
        return service;
    }

    public AccountInvitations.Issued createInvitation(
            String bearer, AccountInvitations.Draft request) {
        var observed =
                authorized(
                        bearer,
                        "accounts",
                        (identity, grant) -> {
                            accountLogin();
                            creationRoles(identity.tenant(), request.roleIds(), grant);
                            return identity;
                        });
        var prepared = invitationService().prepare(request);
        return authorized(
                bearer,
                "accounts",
                (identity, grant) -> {
                    sameOwner(observed, identity);
                    accountLogin();
                    creationRoles(identity.tenant(), request.roleIds(), grant);
                    var saved =
                            invitationService()
                                    .createPrepared(
                                            identity.tenant(),
                                            prepared,
                                            actor(identity),
                                            identity.user(),
                                            grant.revision());
                    record(identity, saved.account().userId(), "account_invite");
                    return saved;
                });
    }

    public AccountInvitations.Info invitation(String bearer, String user) {
        return authorized(
                bearer,
                "accounts",
                (identity, grant) -> {
                    accountLogin();
                    if (!manageableAccount(identity.tenant(), user, grant)) throw new Denied();
                    return invitationService().info(identity.tenant(), user);
                });
    }

    public AccountInvitations.Issued reissueInvitation(String bearer, String user, long revision) {
        return authorized(
                bearer,
                "accounts",
                (identity, grant) -> {
                    accountLogin();
                    if (!manageableAccount(identity.tenant(), user, grant)) throw new Denied();
                    var saved =
                            invitationService()
                                    .reissue(
                                            identity.tenant(),
                                            user,
                                            revision,
                                            actor(identity),
                                            identity.user(),
                                            grant.revision());
                    record(identity, user, "account_invite");
                    return saved;
                });
    }

    public UserLogins.Account revokeInvitation(String bearer, String user, long revision) {
        return authorized(
                bearer,
                "accounts",
                (identity, grant) -> {
                    accountLogin();
                    if (!manageableAccount(identity.tenant(), user, grant)) throw new Denied();
                    return invitationService()
                            .revoke(identity.tenant(), user, revision, actor(identity));
                });
    }

    public static final Set<String> CAPABILITIES =
            Set.of("members", "roles", "audit", "accounts", "credentials", "knowledge");

    public record Grant(
            String userId,
            long revision,
            boolean enabled,
            Set<String> capabilities,
            Set<String> permissions,
            Set<String> allowedAgents,
            long updatedAt) {
        public Grant {
            TenantGovernance.validateId(userId);
            if (revision < 0
                    || revision == Long.MAX_VALUE
                    || updatedAt < 0
                    || capabilities == null
                    || capabilities.stream().anyMatch(v -> v == null || !CAPABILITIES.contains(v))
                    || enabled && capabilities.isEmpty()
                    || permissions == null
                    || permissions.size() > 128
                    || permissions.stream()
                            .anyMatch(v -> v == null || !v.matches("[a-zA-Z0-9_.:-]{1,100}"))
                    || allowedAgents == null
                    || allowedAgents.size() > 64
                    || allowedAgents.stream()
                            .anyMatch(v -> v == null || !v.matches("[A-Za-z0-9_-]{1,64}")))
                throw new IllegalArgumentException("invalid tenant administrator grant");
            capabilities = Set.copyOf(capabilities);
            permissions = Set.copyOf(permissions);
            allowedAgents = Set.copyOf(allowedAgents);
        }
    }

    public static final class Denied extends RuntimeException {
        public Denied() {
            super("tenant administration not permitted");
        }
    }

    private final JdbcTemplate db;
    private final ObjectMapper json;
    private final TenantGovernance governance;
    private final DurableStore store;
    private final SessionSecurity security;
    private final OrganizationAccess organizations;
    private final AgentConfiguration agents;
    private final AdminDirectory directory;
    private final AdminAudit audit;
    private final UserLogins logins;
    private final TenantAdminAccountSettings accountSettings;
    private final SharedKnowledge knowledge;

    public TenantAdministration(
            JdbcTemplate db,
            ObjectMapper json,
            TenantGovernance governance,
            DurableStore store,
            SessionSecurity security,
            OrganizationAccess organizations,
            AgentConfiguration agents,
            AdminDirectory directory,
            AdminAudit audit,
            UserLogins logins,
            TenantAdminAccountSettings accountSettings,
            SharedKnowledge knowledge) {
        this.db = db;
        this.json = json;
        this.governance = governance;
        this.store = store;
        this.security = security;
        this.organizations = organizations;
        this.agents = agents;
        this.directory = directory;
        this.audit = audit;
        this.logins = logins;
        this.accountSettings = accountSettings;
        this.knowledge = knowledge;
    }

    public Grant grant(String tenant, String user) {
        TenantGovernance.validateId(tenant);
        TenantGovernance.validateId(user);
        var rows =
                db.query(
                        "SELECT"
                            + " revision,enabled,capabilities_json,permissions_json,allowed_agents_json,updated_at"
                            + " FROM agent_tenant_admin WHERE tenant_id=? AND user_id=?",
                        (r, i) ->
                                new Grant(
                                        user,
                                        r.getLong(1),
                                        r.getInt(2) != 0,
                                        parse(r.getString(3)),
                                        parse(r.getString(4)),
                                        parse(r.getString(5)),
                                        r.getLong(6)),
                        tenant,
                        user);
        return rows.isEmpty()
                ? new Grant(user, 0, false, Set.of(), Set.of(), Set.of(), 0)
                : rows.getFirst();
    }

    /**
     * Called only by the independently authenticated global console. All mutations serialize on the
     * tenant row.
     */
    public Grant updateGrant(String tenant, Grant requested, String actor) {
        TenantNamespaces.requireUserTenant(tenant);
        if (!security.enabled() || !governance.enabled()) throw new Denied();
        return governance.tenant(
                tenant,
                () -> {
                    var old = grant(tenant, requested.userId());
                    if (old.revision() != requested.revision())
                        throw new OrganizationAccess.Conflict();
                    var org = organizations.organization(tenant);
                    var member = organizations.member(tenant, requested.userId());
                    if (org.revision() == 0 || member.revision() == 0)
                        throw new OrganizationAccess.Missing();
                    if (requested.enabled()
                            && (!org.managed() || !org.enabled() || !member.enabled()))
                        throw new Denied();
                    requested.allowedAgents().forEach(agents::get);
                    if (old.revision() == 0
                            && db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_tenant_admin WHERE"
                                                    + " tenant_id=?",
                                            Integer.class,
                                            tenant)
                                    >= 100)
                        throw new IllegalArgumentException("tenant administrator limit reached");
                    long revision = old.revision() + 1, at = store.now();
                    if (old.revision() == 0)
                        db.update(
                                "INSERT INTO"
                                    + " agent_tenant_admin(tenant_id,user_id,revision,enabled,capabilities_json,permissions_json,allowed_agents_json,updated_at)"
                                    + " VALUES(?,?,?,?,?,?,?,?)",
                                tenant,
                                requested.userId(),
                                revision,
                                requested.enabled() ? 1 : 0,
                                store.json(new TreeSet<>(requested.capabilities())),
                                store.json(new TreeSet<>(requested.permissions())),
                                store.json(new TreeSet<>(requested.allowedAgents())),
                                at);
                    else
                        db.update(
                                "UPDATE agent_tenant_admin SET"
                                    + " revision=?,enabled=?,capabilities_json=?,permissions_json=?,allowed_agents_json=?,updated_at=?"
                                    + " WHERE tenant_id=? AND user_id=?",
                                revision,
                                requested.enabled() ? 1 : 0,
                                store.json(new TreeSet<>(requested.capabilities())),
                                store.json(new TreeSet<>(requested.permissions())),
                                store.json(new TreeSet<>(requested.allowedAgents())),
                                at,
                                tenant,
                                requested.userId());
                    audit.record(
                            actor,
                            tenant,
                            requested.userId(),
                            "tenant_admin_updated",
                            Map.of(
                                    "revision",
                                    revision,
                                    "enabled",
                                    requested.enabled(),
                                    "capabilities",
                                    new TreeSet<>(requested.capabilities()),
                                    "permissions",
                                    new TreeSet<>(requested.permissions()),
                                    "allowedAgents",
                                    new TreeSet<>(requested.allowedAgents())));
                    return grant(tenant, requested.userId());
                });
    }

    private <T> T authorized(
            String bearer,
            String capability,
            BiFunction<SessionSecurity.Identity, Grant, T> action) {
        if (org.springframework.transaction.support.TransactionSynchronizationManager
                .isActualTransactionActive())
            throw new IllegalStateException(
                    "delegated administration requires a fresh transaction");
        if (!security.enabled() || !governance.enabled()) throw new Denied();
        var observed = security.currentIdentity(bearer);
        if (!grant(observed.tenant(), observed.user()).enabled()) throw new Denied();
        return governance.tenant(
                observed.tenant(),
                () -> {
                    db.queryForObject(
                            "SELECT revision FROM agent_platform_authority_gate WHERE id=1 FOR"
                                    + " UPDATE",
                            Long.class);
                    var identity = security.currentIdentity(bearer);
                    var grant = grant(identity.tenant(), identity.user());
                    var org = organizations.organization(identity.tenant());
                    if (!identity.tenant().equals(observed.tenant())
                            || !identity.user().equals(observed.user())
                            || !org.managed()
                            || !org.enabled()
                            || !organizations.member(identity.tenant(), identity.user()).enabled()
                            || !grant.enabled()
                            || capability != null && !grant.capabilities().contains(capability))
                        throw new Denied();
                    return action.apply(identity, grant);
                });
    }

    public Map<String, Object> overview(String bearer) {
        return authorized(
                bearer,
                null,
                (identity, grant) ->
                        Map.of(
                                "tenant",
                                identity.tenant(),
                                "user",
                                identity.user(),
                                "grant",
                                grant,
                                "organizationName",
                                organizations.organization(identity.tenant()).name(),
                                "userLoginEnabled",
                                logins.enabled(),
                                "agents",
                                grant.allowedAgents().stream()
                                        .sorted()
                                        .map(id -> Map.of("id", id, "name", agents.get(id).name()))
                                        .toList()));
    }

    public Map<String, Object> roles(String bearer) {
        return authorized(
                bearer,
                null,
                (identity, grant) -> {
                    if (!grant.capabilities().contains("roles")
                            && !grant.capabilities().contains("members")
                            && !grant.capabilities().contains("accounts")) throw new Denied();
                    return Map.of(
                            "items",
                            organizations.roles(identity.tenant()).stream()
                                    .filter(
                                            role ->
                                                    within(grant, role)
                                                            && !protectedRole(
                                                                    identity.tenant(), role.id()))
                                    .toList());
                });
    }

    public OrganizationAccess.Role updateRole(String bearer, OrganizationAccess.Role requested) {
        return authorized(
                bearer,
                "roles",
                (identity, grant) -> {
                    String tenant = identity.tenant();
                    var old =
                            organizations.roles(tenant).stream()
                                    .filter(r -> r.id().equals(requested.id()))
                                    .findFirst()
                                    .orElse(null);
                    if (!within(grant, requested)
                            || old != null && !within(grant, old)
                            || protectedRole(tenant, requested.id())) throw new Denied();
                    requested.allowedAgents().forEach(agents::get);
                    var saved = organizations.updateRole(tenant, requested, actor(identity));
                    record(identity, requested.id(), "role");
                    return saved;
                });
    }

    public Map<String, Object> members(String bearer, String after, int limit) {
        return authorized(
                bearer,
                "members",
                (identity, grant) -> organizations.members(identity.tenant(), after, limit));
    }

    public Map<String, Object> member(String bearer, String user) {
        return authorized(
                bearer,
                "members",
                (identity, grant) -> {
                    var member = organizations.member(identity.tenant(), user);
                    return Map.of(
                            "member",
                            member,
                            "editable",
                            editable(identity.tenant(), user, member, grant));
                });
    }

    public OrganizationAccess.Member updateMember(
            String bearer, OrganizationAccess.Member requested) {
        return authorized(
                bearer,
                "members",
                (identity, grant) -> {
                    String tenant = identity.tenant();
                    var old = organizations.member(tenant, requested.userId());
                    if (!editable(tenant, requested.userId(), old, grant)
                            || requested.roleIds().stream()
                                    .anyMatch(id -> !assignable(tenant, id, grant)))
                        throw new Denied();
                    var saved = organizations.updateMember(tenant, requested, actor(identity));
                    record(identity, requested.userId(), "member");
                    return saved;
                });
    }

    public Map<String, Object> audit(String bearer, int limit, int offset) {
        return authorized(
                bearer,
                "audit",
                (identity, grant) -> directory.delegatedAudit(identity.tenant(), limit, offset));
    }

    public Map<String, Object> auditCursor(String bearer, int limit, String cursor) {
        return authorized(
                bearer,
                "audit",
                (identity, grant) -> directory.auditCursor(identity.tenant(), limit, cursor, true));
    }

    public Map<String, Object> knowledgeLibraries(String bearer) {
        return authorized(
                bearer,
                "knowledge",
                (identity, grant) ->
                        Map.of(
                                "items",
                                knowledge.libraries(identity.tenant()).stream()
                                        .filter(library -> knowledgeWithin(grant, library))
                                        .toList()));
    }

    public Map<String, Object> knowledgeReaderRoles(String bearer) {
        return authorized(
                bearer,
                "knowledge",
                (identity, grant) ->
                        Map.of(
                                "items",
                                organizations.roles(identity.tenant()).stream()
                                        .map(
                                                role ->
                                                        Map.of(
                                                                "id",
                                                                role.id(),
                                                                "name",
                                                                role.name(),
                                                                "enabled",
                                                                role.enabled()))
                                        .toList()));
    }

    public Map<String, Object> knowledgeAgents(String bearer) {
        return authorized(
                bearer,
                "knowledge",
                (identity, grant) ->
                        Map.of(
                                "items",
                                grant.allowedAgents().stream()
                                        .sorted()
                                        .map(id -> Map.of("id", id, "name", agents.get(id).name()))
                                        .toList()));
    }

    public SharedKnowledge.Library updateKnowledgeLibrary(
            String bearer, SharedKnowledge.Library requested) {
        return authorized(
                bearer,
                "knowledge",
                (identity, grant) -> {
                    var old =
                            knowledge.libraries(identity.tenant()).stream()
                                    .filter(library -> library.id().equals(requested.id()))
                                    .findFirst()
                                    .orElse(null);
                    if (!knowledgeWithin(grant, requested)
                            || old != null && !knowledgeWithin(grant, old)) throw new Denied();
                    requested.allowedAgents().forEach(agents::get);
                    var saved = knowledge.update(identity.tenant(), requested, actor(identity));
                    record(identity, requested.id(), "knowledge_policy");
                    return saved;
                });
    }

    public Map<String, Object> knowledgeDocuments(String bearer, String library) {
        return authorized(
                bearer,
                "knowledge",
                (identity, grant) -> {
                    knowledgeTarget(identity, grant, library);
                    return Map.of("items", knowledge.documents(identity.tenant(), library));
                });
    }

    public Map<String, Object> addKnowledgeDocument(
            String bearer,
            String library,
            long revision,
            String title,
            String source,
            String content) {
        return authorized(
                bearer,
                "knowledge",
                (identity, grant) -> {
                    knowledgeTarget(identity, grant, library);
                    var saved =
                            knowledge.ingest(
                                    identity.tenant(),
                                    library,
                                    revision,
                                    title,
                                    source,
                                    content,
                                    actor(identity));
                    record(identity, library, "knowledge_document_add");
                    return saved;
                });
    }

    public boolean deleteKnowledgeDocument(
            String bearer, String library, String document, long revision) {
        return authorized(
                bearer,
                "knowledge",
                (identity, grant) -> {
                    knowledgeTarget(identity, grant, library);
                    boolean deleted =
                            knowledge.deleteDocument(
                                    identity.tenant(),
                                    library,
                                    document,
                                    revision,
                                    actor(identity));
                    if (deleted) record(identity, library, "knowledge_document_delete");
                    return deleted;
                });
    }

    private boolean knowledgeWithin(Grant grant, SharedKnowledge.Library library) {
        return grant.allowedAgents().containsAll(library.allowedAgents());
    }

    private void knowledgeTarget(SessionSecurity.Identity identity, Grant grant, String library) {
        if (!knowledgeWithin(grant, knowledge.library(identity.tenant(), library)))
            throw new Denied();
    }

    public Map<String, Object> accounts(String bearer, String after, int limit) {
        return authorized(
                bearer,
                null,
                (identity, grant) -> {
                    accountRead(grant);
                    return logins.accounts(identity.tenant(), after, limit);
                });
    }

    public Map<String, Object> account(String bearer, String user) {
        return authorized(
                bearer,
                null,
                (identity, grant) -> {
                    accountRead(grant);
                    var account = logins.account(identity.tenant(), user);
                    boolean manageable = manageableAccount(identity.tenant(), user, grant);
                    return Map.of(
                            "account",
                            account,
                            "editable",
                            manageable && grant.capabilities().contains("accounts"),
                            "canResetPassword",
                            manageable
                                    && account.hasPassword()
                                    && grant.capabilities().contains("credentials"),
                            "memberEnabled",
                            organizations.member(identity.tenant(), user).enabled());
                });
    }

    public UserLogins.Account createAccount(String bearer, UserLogins.Created request) {
        if (request.roleIds() == null
                || request.roleIds().isEmpty()
                || request.roleIds().size() > 32
                || request.roleIds().stream()
                        .anyMatch(id -> id == null || !id.matches("[A-Za-z0-9_-]{1,64}")))
            throw new IllegalArgumentException("explicit account roles required");
        var forced =
                new UserLogins.Created(
                        request.loginName(),
                        request.displayName(),
                        request.password(),
                        true,
                        Set.copyOf(request.roleIds()));
        var observed =
                authorized(
                        bearer,
                        "accounts",
                        (identity, grant) -> {
                            accountLogin();
                            creationRoles(identity.tenant(), forced.roleIds(), grant);
                            CredentialHasher.validate(forced.password());
                            return identity;
                        });
        logins.delegatedCredentialAdmission(observed.tenant(), observed.user(), accountSettings);
        var prepared = logins.prepareCreation(forced);
        return authorized(
                bearer,
                "accounts",
                (identity, grant) -> {
                    sameOwner(observed, identity);
                    accountLogin();
                    creationRoles(identity.tenant(), forced.roleIds(), grant);
                    var saved = logins.createPrepared(identity.tenant(), prepared, actor(identity));
                    record(identity, saved.userId(), "account_create");
                    return saved;
                });
    }

    public UserLogins.Account updateAccount(
            String bearer, String user, long revision, String displayName, boolean enabled) {
        return authorized(
                bearer,
                "accounts",
                (identity, grant) -> {
                    accountLogin();
                    if (!manageableAccount(identity.tenant(), user, grant)) throw new Denied();
                    var saved =
                            logins.update(
                                    identity.tenant(),
                                    user,
                                    revision,
                                    displayName,
                                    enabled,
                                    actor(identity));
                    record(identity, user, "account_update");
                    return saved;
                });
    }

    public UserLogins.Account resetPassword(
            String bearer, String user, UserLogins.Password request) {
        var observed =
                authorized(
                        bearer,
                        "credentials",
                        (identity, grant) -> {
                            passwordTarget(identity, grant, user, request.revision());
                            CredentialHasher.validate(request.password());
                            return identity;
                        });
        logins.delegatedCredentialAdmission(observed.tenant(), observed.user(), accountSettings);
        var prepared = logins.preparePassword(request.password());
        return authorized(
                bearer,
                "credentials",
                (identity, grant) -> {
                    sameOwner(observed, identity);
                    passwordTarget(identity, grant, user, request.revision());
                    var saved =
                            logins.resetPrepared(
                                    identity.tenant(),
                                    user,
                                    request.revision(),
                                    true,
                                    actor(identity),
                                    prepared);
                    record(identity, user, "account_password");
                    return saved;
                });
    }

    private void passwordTarget(
            SessionSecurity.Identity identity, Grant grant, String user, long revision) {
        accountLogin();
        var account = logins.account(identity.tenant(), user);
        if (!manageableAccount(identity.tenant(), user, grant) || !account.hasPassword())
            throw new Denied();
        if (account.revision() != revision) throw new UserLogins.Conflict();
    }

    private boolean manageableAccount(String tenant, String user, Grant grant) {
        var member = organizations.member(tenant, user);
        return member.revision() > 0 && editable(tenant, user, member, grant);
    }

    private void creationRoles(String tenant, Set<String> roles, Grant grant) {
        if (roles.stream().anyMatch(id -> !assignable(tenant, id, grant))) throw new Denied();
    }

    private void accountRead(Grant grant) {
        if (!grant.capabilities().contains("accounts")
                && !grant.capabilities().contains("credentials")) throw new Denied();
        accountLogin();
    }

    private void accountLogin() {
        if (!logins.enabled()) throw new UserLogins.Rejected(409, "user_login_disabled");
    }

    private void sameOwner(SessionSecurity.Identity observed, SessionSecurity.Identity current) {
        if (!SessionSecurity.accountKey(observed).equals(SessionSecurity.accountKey(current)))
            throw new Denied();
    }

    private boolean editable(
            String tenant, String user, OrganizationAccess.Member member, Grant grant) {
        return !protectedUser(tenant, user)
                && member.roleIds().stream().allMatch(id -> assignable(tenant, id, grant));
    }

    private boolean assignable(String tenant, String role, Grant grant) {
        return within(grant, organizations.role(tenant, role)) && !protectedRole(tenant, role);
    }

    private boolean within(Grant grant, OrganizationAccess.Role role) {
        return grant.permissions().containsAll(role.permissions())
                && role.allowedAgents() != null
                && grant.allowedAgents().containsAll(role.allowedAgents());
    }

    private boolean protectedUser(String tenant, String user) {
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_platform_administrator WHERE tenant_id=? AND"
                                + " user_id=? AND enabled=TRUE",
                        Integer.class,
                        tenant,
                        user)
                > 0) return true;
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_tenant_admin WHERE tenant_id=? AND user_id=?",
                        Integer.class,
                        tenant,
                        user)
                > 0;
    }

    private boolean protectedRole(String tenant, String role) {
        if (db.queryForObject(
                        "SELECT COUNT(*) FROM agent_org_member_role m JOIN"
                                + " agent_platform_administrator p ON p.tenant_id=m.tenant_id AND"
                                + " p.user_id=m.user_id WHERE m.tenant_id=? AND m.role_id=? AND"
                                + " p.enabled=TRUE",
                        Integer.class,
                        tenant,
                        role)
                > 0) return true;
        return db.queryForObject(
                        "SELECT COUNT(*) FROM agent_org_member_role m JOIN agent_tenant_admin d ON"
                            + " d.tenant_id=m.tenant_id AND d.user_id=m.user_id WHERE m.tenant_id=?"
                            + " AND m.role_id=?",
                        Integer.class,
                        tenant,
                        role)
                > 0;
    }

    private String actor(SessionSecurity.Identity identity) {
        return "tenant-admin:" + SessionSecurity.accountKey(identity);
    }

    private void record(SessionSecurity.Identity identity, String target, String type) {
        audit.record(
                actor(identity),
                identity.tenant(),
                type.equals("member") || type.startsWith("account_") ? target : "",
                "delegated_change",
                Map.of("administrator_user", identity.user(), "operation", type, "target", target));
    }

    private Set<String> parse(String body) {
        try {
            return Set.copyOf(Arrays.asList(json.readValue(body, String[].class)));
        } catch (Exception ex) {
            throw new IllegalStateException("invalid stored tenant administration", ex);
        }
    }
}
