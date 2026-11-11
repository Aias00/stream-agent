package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.SharedKnowledge;
import org.streamagent.domain.security.TenantAdminAccountSettings;
import org.streamagent.domain.security.TenantAdministration;
import org.streamagent.domain.security.UserLogins;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:tenant-administration-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.login.enabled=true",
            "agent.login.cookie-secure=false",
            "agent.login.public-origin=",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.organization.require-managed=true",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0",
            "agent.tenant.administration.credential-attempts-per-admin=5",
            "agent.tenant.administration.credential-attempts-per-tenant=8"
        })
class TenantAdministrationHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @LocalServerPort int port;
    @Autowired OrganizationAccess org;
    @Autowired TenantAdministration service;
    @Autowired UserLogins logins;
    @Autowired JdbcTemplate db;
    @Autowired TenantAdminAccountSettings credentialLimits;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    HttpResponse<String> request(
            String method, String path, Object body, Map<String, String> headers) throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base() + path))
                        .header("Content-Type", "application/json");
        headers.forEach(builder::header);
        return HttpClient.newHttpClient()
                .send(
                        builder.method(
                                        method,
                                        body == null
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofString(
                                                        JSON.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    void provision(String tenant) {
        org.update(
                new OrganizationAccess.Organization(tenant, 0, tenant, true, true, 0), "platform");
        org.updateRole(
                tenant,
                TenantAdministrationTest.role(
                        "administrator", 0, TenantAdministrationTest.ENVELOPE, Set.of("default")),
                "platform");
        org.updateRole(
                tenant,
                TenantAdministrationTest.role(
                        "writer", 0, TenantAdministrationTest.ENVELOPE, Set.of("default")),
                "platform");
        org.updateMember(
                tenant,
                TenantAdministrationTest.member("admin", 0, true, "administrator"),
                "platform");
        org.updateMember(
                tenant, TenantAdministrationTest.member("alice", 0, true, "writer"), "platform");
    }

    TenantAdministration.Grant grant(String user, long revision, boolean enabled) {
        return new TenantAdministration.Grant(
                user,
                revision,
                enabled,
                TenantAdministration.CAPABILITIES,
                TenantAdministrationTest.ENVELOPE,
                Set.of("default"),
                0);
    }

    String jwt(String tenant, String user) throws Exception {
        return SessionSecurityTest.token(
                tenant,
                user,
                "runs:read runs:execute tenant:admin",
                "test-issuer",
                "test-app",
                System.currentTimeMillis() + 120000);
    }

    Map<String, String> bearer(String value) {
        return Map.of("Authorization", value);
    }

    @Test
    void proofDomainsStaySeparateAndOnlyTheGlobalConsoleCanDelegate() throws Exception {
        String tenant = "proof-domain";
        provision(tenant);
        String path = "/api/admin/console/tenants/" + tenant + "/administrators/admin";
        assertEquals(
                401,
                request(
                                "PUT",
                                path,
                                grant("admin", 0, true),
                                Map.of("Authorization", jwt(tenant, "admin"), "Origin", base()))
                        .statusCode());
        var login =
                request(
                        "POST",
                        "/api/admin/console/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        Map.of("Origin", base()));
        assertEquals(200, login.statusCode());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        assertEquals(
                403,
                request(
                                "PUT",
                                path,
                                grant("admin", 0, true),
                                Map.of("Cookie", cookie, "Origin", base()))
                        .statusCode());
        var headers = Map.of("Cookie", cookie, "Origin", base(), "X-CSRF-Token", csrf);
        assertEquals(400, request("PUT", path, grant("other", 0, true), headers).statusCode());
        assertEquals(200, request("PUT", path, grant("admin", 0, true), headers).statusCode());
        assertEquals(409, request("PUT", path, grant("admin", 0, true), headers).statusCode());
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/tenant-admin/me",
                                null,
                                Map.of(
                                        "Cookie",
                                        cookie,
                                        "X-Admin-Key",
                                        AdminConsoleSecurityTest.KEY))
                        .statusCode());
        assertEquals(
                200,
                request("GET", "/api/tenant-admin/me", null, bearer(jwt(tenant, "admin")))
                        .statusCode());
        assertEquals(
                403,
                request("GET", "/api/tenant-admin/me", null, bearer(jwt(tenant, "alice")))
                        .statusCode());
        assertEquals(
                404,
                request(
                                "PUT",
                                "/api/tenant-admin/administrators/alice",
                                grant("alice", 0, true),
                                bearer(jwt(tenant, "admin")))
                        .statusCode());
        assertEquals(
                404,
                request(
                                "PUT",
                                "/api/tenant-admin/tenants/foreign/members/alice",
                                TenantAdministrationTest.member("alice", 1, false),
                                bearer(jwt(tenant, "admin")))
                        .statusCode());
    }

    @Test
    void localPasswordIdentityWorksWithoutManagementCookieAndLogoutRevokesDelegatedAccess()
            throws Exception {
        String tenant = "local-delegate";
        provision(tenant);
        String password = "tenant administrator password fixture 123";
        var account =
                logins.create(
                        tenant,
                        new UserLogins.Created(
                                "operator", "Operator", password, false, Set.of("administrator")),
                        "platform");
        service.updateGrant(tenant, grant(account.userId(), 0, true), "platform");
        var login =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of("tenant", tenant, "loginName", "operator", "password", password),
                        Map.of("Origin", base()));
        assertEquals(200, login.statusCode());
        var body = JSON.readTree(login.body());
        String token = "Bearer " + body.path("accessToken").asText(),
                cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        var me = request("GET", "/api/tenant-admin/me", null, bearer(token));
        assertEquals(200, me.statusCode());
        assertEquals("no-store", me.headers().firstValue("cache-control").orElseThrow());
        assertFalse(me.body().contains(password));
        var save =
                request(
                        "PUT",
                        "/api/tenant-admin/members/alice",
                        TenantAdministrationTest.member("alice", 1, false),
                        bearer(token));
        assertEquals(200, save.statusCode(), save.body());
        assertEquals(
                401,
                request("GET", "/api/admin/console/tenants", null, bearer(token)).statusCode());
        var logout =
                request(
                        "POST",
                        "/api/login/logout",
                        Map.of(),
                        Map.of(
                                "Origin",
                                base(),
                                "Cookie",
                                cookie,
                                "X-CSRF-Token",
                                body.path("csrfToken").asText(),
                                "Authorization",
                                token));
        assertEquals(204, logout.statusCode(), logout.body());
        assertEquals(401, request("GET", "/api/tenant-admin/me", null, bearer(token)).statusCode());
    }

    @Test
    void delegatedRevocationFencesARealConnectionAndCannotTouchAdministratorOrWiderRole()
            throws Exception {
        String tenant = "delegated-wire";
        provision(tenant);
        service.updateGrant(tenant, grant("admin", 0, true), "platform");
        String token = jwt(tenant, "admin");
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/tenant-admin/members/admin",
                                TenantAdministrationTest.member("admin", 1, false),
                                bearer(token))
                        .statusCode());
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/tenant-admin/roles/writer",
                                TenantAdministrationTest.role(
                                        "writer", 1, Set.of("tools:write"), Set.of("default")),
                                bearer(token))
                        .statusCode());
        var created =
                request(
                        "POST",
                        "/api/sessions",
                        Map.of("client_stream_id", UUID.randomUUID().toString()),
                        bearer(jwt(tenant, "alice")));
        assertEquals(200, created.statusCode());
        var credentials =
                (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(created.body());
        credentials.put("identity_token", jwt(tenant, "alice"));
        assertEquals(
                401,
                request(
                                "GET",
                                "/api/tenant-admin/me",
                                null,
                                bearer("Bearer " + credentials.path("resume_token").asText()))
                        .statusCode());
        try (var peer = new WirePeer(base(), credentials, 0)) {
            peer.text("cancel through delegated management");
            var ack = peer.acks.poll(3, TimeUnit.SECONDS);
            assertNotNull(ack);
            String run = ack.path("run_id").asText();
            var changed =
                    request(
                            "PUT",
                            "/api/tenant-admin/members/alice",
                            TenantAdministrationTest.member("alice", 1, false),
                            bearer(token));
            assertEquals(200, changed.statusCode(), changed.body());
            peer.closed.get(3, TimeUnit.SECONDS);
            assertEquals(
                    "CANCELLED",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run));
        }
        assertTrue(org.member(tenant, "admin").enabled());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id=? AND"
                                + " action_name='delegated_change'",
                        Integer.class,
                        tenant));
        assertEquals(
                400,
                request(
                                "PUT",
                                "/api/tenant-admin/members/alice",
                                TenantAdministrationTest.member("wrong", 1, false),
                                bearer(token))
                        .statusCode());
        assertEquals(
                400,
                request("GET", "/api/tenant-admin/members?limit=101", null, bearer(token))
                        .statusCode());
    }

    @Test
    void delegatedCreationAndResetForceChangeAndRevokeARealPasswordSessionAndWs() throws Exception {
        assertEquals(5, credentialLimits.credentialAttemptsPerAdmin());
        assertEquals(8, credentialLimits.credentialAttemptsPerTenant());
        String tenant = "delegated-account-wire",
                initial = "delegated HTTP temporary password 123",
                changed = "delegated HTTP changed password 456",
                replacement = "delegated HTTP reset password 789";
        provision(tenant);
        service.updateGrant(tenant, grant("admin", 0, true), "platform");
        String token = jwt(tenant, "admin");
        var created =
                request(
                        "POST",
                        "/api/tenant-admin/accounts",
                        Map.of(
                                "loginName",
                                "ordinary",
                                "displayName",
                                "Ordinary",
                                "password",
                                initial,
                                "mustChangePassword",
                                false,
                                "roleIds",
                                List.of("writer")),
                        bearer(token));
        assertEquals(201, created.statusCode(), created.body());
        var account = JSON.readTree(created.body());
        String user = account.path("userId").asText();
        assertTrue(account.path("passwordChangeRequired").asBoolean());
        assertFalse(created.body().contains(initial));
        assertEquals("no-store", created.headers().firstValue("cache-control").orElseThrow());
        var login =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of("tenant", tenant, "loginName", "ordinary", "password", initial),
                        Map.of("Origin", base()));
        assertEquals(200, login.statusCode());
        var issued = JSON.readTree(login.body());
        assertTrue(issued.path("passwordChangeRequired").asBoolean());
        assertFalse(issued.has("accessToken"));
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        var change =
                request(
                        "POST",
                        "/api/login/password/change",
                        Map.of("currentPassword", initial, "newPassword", changed),
                        Map.of(
                                "Origin",
                                base(),
                                "Cookie",
                                cookie,
                                "X-CSRF-Token",
                                issued.path("csrfToken").asText()));
        assertEquals(200, change.statusCode(), change.body());
        String identity = "Bearer " + JSON.readTree(change.body()).path("accessToken").asText();
        var session =
                request(
                        "POST",
                        "/api/sessions",
                        Map.of("client_stream_id", UUID.randomUUID().toString()),
                        bearer(identity));
        assertEquals(200, session.statusCode(), session.body());
        var credentials =
                (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(session.body());
        credentials.put("identity_token", identity);
        try (var peer = new WirePeer(base(), credentials, 0)) {
            peer.text("cancel on delegated password reset");
            var ack = peer.acks.poll(3, TimeUnit.SECONDS);
            assertNotNull(ack);
            String run = ack.path("run_id").asText();
            var current = logins.account(tenant, user);
            var reset =
                    request(
                            "PUT",
                            "/api/tenant-admin/accounts/" + user + "/password",
                            new UserLogins.Password(replacement, false, current.revision()),
                            bearer(token));
            assertEquals(200, reset.statusCode(), reset.body());
            assertTrue(JSON.readTree(reset.body()).path("passwordChangeRequired").asBoolean());
            assertFalse(reset.body().contains(replacement));
            peer.closed.get(3, TimeUnit.SECONDS);
            assertEquals(
                    "CANCELLED",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run));
        }
        assertEquals(401, request("GET", "/api/identity", null, bearer(identity)).statusCode());
        assertEquals(
                401,
                request(
                                "POST",
                                "/api/login/password",
                                Map.of(
                                        "tenant",
                                        tenant,
                                        "loginName",
                                        "ordinary",
                                        "password",
                                        changed),
                                Map.of("Origin", base()))
                        .statusCode());
        var relogin =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of("tenant", tenant, "loginName", "ordinary", "password", replacement),
                        Map.of("Origin", base()));
        assertEquals(200, relogin.statusCode());
        assertTrue(JSON.readTree(relogin.body()).path("passwordChangeRequired").asBoolean());
    }

    @Test
    void accountApiRejectsProtectedPasswordlessForeignAndUnprivilegedOperations() throws Exception {
        String tenant = "account-http-boundary", password = "delegated HTTP fixture password 123";
        provision(tenant);
        service.updateGrant(tenant, grant("admin", 0, true), "platform");
        String token = jwt(tenant, "admin");
        var target =
                logins.create(
                        tenant,
                        new UserLogins.Created(
                                "ordinary", "Ordinary", password, false, Set.of("writer")),
                        "platform");
        var sso =
                logins.create(
                        tenant,
                        new UserLogins.Created("sso-only", "SSO", null, false, Set.of("writer")),
                        "platform");
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/tenant-admin/accounts/" + sso.userId() + "/password",
                                new UserLogins.Password(password, true, sso.revision()),
                                bearer(token))
                        .statusCode());
        assertEquals(
                404,
                request(
                                "PUT",
                                "/api/tenant-admin/accounts/" + target.userId() + "/oidc",
                                Map.of("revision", target.revision(), "subject", "attacker"),
                                bearer(token))
                        .statusCode());
        assertEquals(
                400,
                request(
                                "PUT",
                                "/api/tenant-admin/accounts/" + target.userId(),
                                Map.of("revision", target.revision(), "displayName", "x"),
                                bearer(token))
                        .statusCode());
        assertEquals(
                400,
                request("GET", "/api/tenant-admin/accounts?limit=101", null, bearer(token))
                        .statusCode());
        var old = service.grant(tenant, "admin");
        service.updateGrant(
                tenant,
                new TenantAdministration.Grant(
                        "admin",
                        old.revision(),
                        true,
                        Set.of("credentials"),
                        TenantAdministrationTest.ENVELOPE,
                        Set.of("default"),
                        0),
                "platform");
        var detail =
                request(
                        "GET",
                        "/api/tenant-admin/accounts/" + target.userId(),
                        null,
                        bearer(token));
        assertEquals(200, detail.statusCode());
        assertFalse(JSON.readTree(detail.body()).path("editable").asBoolean());
        assertTrue(JSON.readTree(detail.body()).path("canResetPassword").asBoolean());
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/tenant-admin/accounts/" + target.userId(),
                                Map.of(
                                        "revision",
                                        target.revision(),
                                        "displayName",
                                        "x",
                                        "enabled",
                                        false),
                                bearer(token))
                        .statusCode());
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/tenant-admin/accounts",
                                Map.of(
                                        "loginName",
                                        "denied",
                                        "displayName",
                                        "Denied",
                                        "password",
                                        password,
                                        "roleIds",
                                        List.of("writer")),
                                bearer(token))
                        .statusCode());
        service.updateGrant(
                tenant,
                new TenantAdministration.Grant(
                        target.userId(), 0, false, Set.of(), Set.of(), Set.of(), 0),
                "platform");
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/tenant-admin/accounts/" + target.userId() + "/password",
                                new UserLogins.Password(password, true, target.revision()),
                                bearer(token))
                        .statusCode());
    }

    @Test
    void knowledgeDelegationUsesBearerAgentEnvelopeAndAtomicConsumerRevocation() throws Exception {
        String tenant = "knowledge-delegate-http";
        provision(tenant);
        org.updateRole(
                tenant,
                TenantAdministrationTest.role(
                        "writer",
                        1,
                        Set.of("runs:read", "runs:execute", "knowledge:read"),
                        Set.of("default")),
                "platform");
        service.updateGrant(
                tenant,
                new TenantAdministration.Grant(
                        "admin",
                        0,
                        true,
                        Set.of("knowledge"),
                        TenantAdministrationTest.ENVELOPE,
                        Set.of("default"),
                        0),
                "platform");
        String token = jwt(tenant, "admin"),
                root = "/api/tenant-admin/knowledge",
                user =
                        SessionSecurityTest.token(
                                tenant,
                                "alice",
                                "runs:read runs:execute knowledge:read",
                                "test-issuer",
                                "test-app",
                                System.currentTimeMillis() + 120000);
        var library =
                new SharedKnowledge.Library(
                        "team",
                        0,
                        "Shared manual",
                        true,
                        Set.of("alice"),
                        Set.of(),
                        Set.of("default"),
                        0);
        assertEquals(
                401,
                request("GET", root, null, Map.of("X-Admin-Key", AdminConsoleSecurityTest.KEY))
                        .statusCode());
        assertEquals(
                403,
                request("PUT", root + "/team", library, bearer(jwt(tenant, "alice"))).statusCode());
        assertEquals(400, request("PUT", root + "/different", library, bearer(token)).statusCode());
        assertEquals(200, request("PUT", root + "/team", library, bearer(token)).statusCode());
        var added =
                request(
                        "POST",
                        root + "/team/documents",
                        Map.of(
                                "revision",
                                1,
                                "title",
                                "Orchid manual",
                                "content",
                                "orchid DELEGATED_REFERENCE"),
                        bearer(token));
        assertEquals(201, added.statusCode(), added.body());
        String document = JSON.readTree(added.body()).path("document_id").asText();
        var metadata =
                JSON.readTree(request("GET", root + "/team/documents", null, bearer(token)).body())
                        .path("items")
                        .get(0);
        assertEquals("Orchid manual", metadata.path("title").asText());
        assertEquals(document, metadata.path("document_id").asText());
        assertEquals(
                409,
                request(
                                "POST",
                                root + "/team/documents",
                                Map.of("revision", 1, "title", "Stale", "content", "not written"),
                                bearer(token))
                        .statusCode());
        var listing = request("GET", root, null, bearer(token));
        assertEquals("no-store", listing.headers().firstValue("cache-control").orElseThrow());
        assertEquals(1, JSON.readTree(listing.body()).path("items").size());
        var roles = request("GET", root + "/reader-roles", null, bearer(token));
        assertEquals(200, roles.statusCode());
        assertFalse(roles.body().contains("permissions"));
        assertEquals(
                403, request("GET", "/api/tenant-admin/roles", null, bearer(token)).statusCode());
        var credentials =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        JSON.readTree(
                                request(
                                                "POST",
                                                "/api/sessions",
                                                Map.of(
                                                        "client_stream_id",
                                                        UUID.randomUUID().toString()),
                                                bearer(user))
                                        .body());
        credentials.put("identity_token", user);
        String session = credentials.path("session_id").asText();
        var owner =
                Map.of(
                        "Authorization",
                        "Bearer " + credentials.path("resume_token").asText(),
                        "X-Client-Stream",
                        credentials.path("client_stream_id").asText(),
                        "X-Identity-Token",
                        user);
        try (var peer = new WirePeer(base(), credentials, 0)) {
            var search =
                    request(
                            "POST",
                            "/api/sessions/" + session + "/knowledge/search",
                            Map.of("query", "orchid"),
                            owner);
            assertEquals(200, search.statusCode());
            assertTrue(search.body().contains("DELEGATED_REFERENCE"));
            peer.text("orchid task");
            assertNotNull(peer.acks.poll(3, TimeUnit.SECONDS));
            var disabled =
                    new SharedKnowledge.Library(
                            "team",
                            2,
                            "Shared manual",
                            false,
                            Set.of("alice"),
                            Set.of(),
                            Set.of("default"),
                            0);
            assertEquals(200, request("PUT", root + "/team", disabled, bearer(token)).statusCode());
            peer.closed.get(3, TimeUnit.SECONDS);
            assertEquals(
                    "CANCELLED",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE session_id=?",
                            String.class,
                            session));
            assertEquals(401, request("GET", "/api/sessions/" + session, null, owner).statusCode());
        }
        assertEquals(
                200,
                request(
                                "DELETE",
                                root + "/team/documents/" + document + "?revision=3",
                                null,
                                bearer(token))
                        .statusCode());
        assertEquals(
                0,
                JSON.readTree(request("GET", root + "/team/documents", null, bearer(token)).body())
                        .path("items")
                        .size());
        var old = service.grant(tenant, "admin");
        service.updateGrant(
                tenant,
                new TenantAdministration.Grant(
                        "admin",
                        old.revision(),
                        true,
                        Set.of("audit"),
                        old.permissions(),
                        old.allowedAgents(),
                        0),
                "platform");
        assertEquals(403, request("GET", root, null, bearer(token)).statusCode());
        assertEquals(
                403,
                request(
                                "POST",
                                root + "/team/documents",
                                Map.of("revision", 4, "title", "Revoked", "content", "not written"),
                                bearer(token))
                        .statusCode());
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_shared_document WHERE tenant_id=?",
                        Integer.class,
                        tenant));
    }
}
