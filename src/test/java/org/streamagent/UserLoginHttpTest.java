package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.database.http-concurrency=2",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:login-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=true",
            "agent.login.cookie-secure=false",
            "agent.login.public-origin=",
            "agent.login.max-active-tokens=4",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.organization.require-managed=true",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0"
        })
class UserLoginHttpTest {
    @org.springframework.beans.factory.annotation.Autowired
    org.streamagent.infrastructure.persistence.DurableStore nativeStore;

    @Test
    void accountHistoryWorksAcrossLoginSessionsAndHidesOtherUsers() throws Exception {
        var admin = admin();
        String tenant = "account-history-http";
        provision(admin, tenant, "Alice", false);
        assertEquals(
                201,
                manage(
                                admin,
                                "POST",
                                "/tenants/" + tenant + "/accounts",
                                Map.of(
                                        "loginName",
                                        "Bob",
                                        "displayName",
                                        "Bob",
                                        "password",
                                        PASSWORD,
                                        "mustChangePassword",
                                        false,
                                        "roleIds",
                                        List.of("member")))
                        .statusCode());
        var alice = login(tenant, "Alice");
        var second = login(tenant, "Alice");
        var bob = login(tenant, "Bob");
        var created =
                request(
                        "POST",
                        "/api/sessions",
                        Map.of("client_stream_id", java.util.UUID.randomUUID().toString()),
                        Map.of("Authorization", alice.bearer()));
        assertEquals(200, created.statusCode());
        var c = JSON.readTree(created.body());
        String id = c.path("session_id").asText();
        var binding =
                nativeStore.attach(
                        id,
                        c.path("resume_token").asText(),
                        c.path("client_stream_id").asText(),
                        0);
        nativeStore.accept(binding, DurableStoreTest.command(1, "Cross-device history fixture"));
        var list =
                request(
                        "GET",
                        "/api/account/conversations",
                        null,
                        Map.of("Authorization", second.bearer()));
        assertEquals(200, list.statusCode());
        assertEquals(id, JSON.readTree(list.body()).path("items").get(0).path("id").asText());
        assertEquals("no-store", list.headers().firstValue("cache-control").orElseThrow());
        assertFalse(list.body().contains("resume_token"));
        var history =
                request(
                        "GET",
                        "/api/account/conversations/" + id + "/history",
                        null,
                        Map.of("Authorization", second.bearer()));
        assertEquals(200, history.statusCode());
        assertTrue(history.body().contains("Cross-device history fixture"));
        assertTrue(JSON.readTree(history.body()).path("runs").get(0).path("run_id").isTextual());
        assertEquals(
                404,
                request(
                                "GET",
                                "/api/account/conversations/" + id + "/history",
                                null,
                                Map.of("Authorization", bob.bearer()))
                        .statusCode());
        var body =
                Map.of(
                        "client_stream_id",
                        "second-device",
                        "resume_token",
                        java.util.UUID.randomUUID() + "-" + java.util.UUID.randomUUID(),
                        "expected_connection_epoch",
                        JSON.readTree(history.body()).path("connection_epoch").asLong());
        assertEquals(
                200,
                request(
                                "POST",
                                "/api/account/conversations/" + id + "/restore",
                                body,
                                Map.of("Authorization", second.bearer()))
                        .statusCode());
        assertEquals(
                200,
                request(
                                "POST",
                                "/api/account/conversations/" + id + "/restore",
                                body,
                                Map.of("Authorization", second.bearer()))
                        .statusCode());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run WHERE session_id=?", Integer.class, id));
    }

    @Test
    void scimIsDisabledByDefaultAndDoesNotAcceptBrowserOrAdminProofs() throws Exception {
        var response =
                request(
                        "POST",
                        "/api/scim/v2/unknown/Users",
                        Map.of(),
                        Map.of(
                                "Cookie",
                                "stream_user_login=anything",
                                "Authorization",
                                "Bearer anything"));
        assertEquals(404, response.statusCode(), response.body());
        assertEquals(
                "urn:ietf:params:scim:api:messages:2.0:Error",
                JSON.readTree(response.body()).path("schemas").get(0).asText());
        assertTrue(response.headers().allValues("set-cookie").isEmpty());
        assertEquals("no-store", response.headers().firstValue("cache-control").orElseThrow());
    }

    @Test
    void invitationAcceptanceIsOriginProtectedSingleUseAndDoesNotReplaceAnotherAccountsCookie()
            throws Exception {
        var a = admin();
        String tenant = "login-invitation";
        provision(a, tenant, "Alice", false);
        var alice = login(tenant, "Alice");
        var created =
                manage(
                        a,
                        "POST",
                        "/tenants/" + tenant + "/accounts/invitations",
                        Map.of(
                                "loginName",
                                "Bob",
                                "displayName",
                                "Invited Bob",
                                "roleIds",
                                List.of("member")));
        assertEquals(201, created.statusCode(), created.body());
        String code = JSON.readTree(created.body()).path("token").asText();
        assertEquals(43, code.length());
        assertEquals("no-store", created.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(
                403,
                request("POST", "/api/login/invitation", Map.of("token", code), Map.of())
                        .statusCode());
        var inspected =
                request(
                        "POST",
                        "/api/login/invitation",
                        Map.of("token", code),
                        Map.of("Origin", base()));
        assertEquals(200, inspected.statusCode());
        assertEquals("bob", JSON.readTree(inspected.body()).path("loginName").asText());
        var accepted =
                request(
                        "POST",
                        "/api/login/invitation/accept",
                        Map.of("token", code, "password", CHANGED),
                        Map.of("Origin", base(), "Cookie", alice.cookie()));
        assertEquals(200, accepted.statusCode(), accepted.body());
        assertTrue(accepted.headers().allValues("set-cookie").isEmpty());
        assertFalse(accepted.body().contains("accessToken"));
        assertEquals(
                200,
                request("GET", "/api/identity", null, Map.of("Authorization", alice.bearer()))
                        .statusCode());
        assertEquals(
                401,
                request(
                                "POST",
                                "/api/login/invitation/accept",
                                Map.of("token", code, "password", CHANGED),
                                Map.of("Origin", base()))
                        .statusCode());
        var bob =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of("tenant", tenant, "loginName", "bob", "password", CHANGED),
                        Map.of("Origin", base()));
        assertEquals(200, bob.statusCode());
        assertFalse(JSON.readTree(bob.body()).path("passwordChangeRequired").asBoolean());
        var page = request("GET", "/invite.html", null, Map.of());
        assertEquals(200, page.statusCode());
        assertEquals("no-store", page.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals("DENY", page.headers().firstValue("X-Frame-Options").orElseThrow());
        assertTrue(
                page.headers()
                        .firstValue("Content-Security-Policy")
                        .orElseThrow()
                        .contains("frame-ancestors 'none'"));
    }

    @Test
    void bulkLoginRevocationRequiresOriginCsrfAndExpectedOwnerWithoutClearingCurrentCookie()
            throws Exception {
        var a = admin();
        String tenant = "login-revoke-others";
        provision(a, tenant, "Alice", false);
        assertEquals(
                201,
                manage(
                                a,
                                "POST",
                                "/tenants/" + tenant + "/accounts",
                                Map.of(
                                        "loginName",
                                        "Bob",
                                        "displayName",
                                        "Bob",
                                        "password",
                                        PASSWORD,
                                        "mustChangePassword",
                                        false,
                                        "roleIds",
                                        List.of("member")))
                        .statusCode());
        var current = login(tenant, "Alice");
        var other = login(tenant, "Alice");
        var bob = login(tenant, "Bob");
        var body = Map.of("accountKey", current.body().path("accountKey").asText());
        String path = "/api/login/sessions/revoke-others";
        assertEquals(
                403,
                request(
                                "POST",
                                path,
                                body,
                                Map.of("Cookie", current.cookie(), "X-CSRF-Token", current.csrf()))
                        .statusCode());
        assertEquals(
                403,
                request("POST", path, body, Map.of("Origin", base(), "Cookie", current.cookie()))
                        .statusCode());
        assertEquals(
                409,
                request(
                                "POST",
                                path,
                                Map.of("accountKey", bob.body().path("accountKey").asText()),
                                proofs(current))
                        .statusCode());
        var revoked = request("POST", path, body, proofs(current));
        assertEquals(200, revoked.statusCode());
        assertEquals(1, JSON.readTree(revoked.body()).path("revoked").asInt());
        assertTrue(revoked.headers().allValues("set-cookie").isEmpty());
        assertEquals(
                0,
                JSON.readTree(request("POST", path, body, proofs(current)).body())
                        .path("revoked")
                        .asInt());
        assertEquals(
                401,
                request("GET", "/api/identity", null, Map.of("Authorization", other.bearer()))
                        .statusCode());
        for (var retained : List.of(current, bob))
            assertEquals(
                    200,
                    request(
                                    "GET",
                                    "/api/identity",
                                    null,
                                    Map.of("Authorization", retained.bearer()))
                            .statusCode());
    }

    @Autowired io.micrometer.core.instrument.MeterRegistry meters;

    @Test
    void realLoginPublishesBoundedHashMetricsForKnownAndUnknownAccounts() throws Exception {
        var a = admin();
        String tenant = "login-hash-metrics";
        provision(a, tenant, "Alice", false);
        var timer = meters.get("agent.login.hash.duration").tag("operation", "verify").timer();
        long before = timer.count();
        var unknown =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of(
                                "tenant",
                                tenant,
                                "loginName",
                                "missing-account",
                                "password",
                                PASSWORD),
                        Map.of("Origin", base()));
        assertEquals(401, unknown.statusCode());
        assertEquals("invalid_login", JSON.readTree(unknown.body()).path("error").asText());
        login(tenant, "Alice");
        assertEquals(before + 2, timer.count());
        assertEquals(0, meters.get("agent.login.hash.active").gauge().value());
        assertEquals(4, meters.get("agent.login.hash.capacity").gauge().value());
    }

    @Test
    void configuredTokenCapacityReturns429WithoutRevokingExistingAccess() throws Exception {
        var a = admin();
        String tenant = "login-token-capacity";
        provision(a, tenant, "Alice", false);
        var login = login(tenant, "Alice");
        for (int i = 0; i < 3; i++)
            assertEquals(
                    200,
                    request(
                                    "POST",
                                    "/api/login/token",
                                    Map.of("accountKey", login.body().path("accountKey").asText()),
                                    proofs(login))
                            .statusCode());
        var full =
                request(
                        "POST",
                        "/api/login/token",
                        Map.of("accountKey", login.body().path("accountKey").asText()),
                        proofs(login));
        assertEquals(429, full.statusCode());
        assertEquals("login_token_limit", JSON.readTree(full.body()).path("error").asText());
        assertEquals("no-store", full.headers().firstValue("Cache-Control").orElseThrow());
        assertEquals(
                200,
                request("GET", "/api/identity", null, Map.of("Authorization", login.bearer()))
                        .statusCode());
        assertEquals(
                4,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_login_token t JOIN agent_login_session l ON"
                                + " l.session_id=t.session_id WHERE l.tenant_id=?",
                        Integer.class,
                        tenant));
    }

    static final ObjectMapper JSON = new ObjectMapper();
    static final String PASSWORD = "initial password for login 123",
            CHANGED = "changed password for login 456";
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired javax.sql.DataSource dataSource;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    record Login(JsonNode body, String cookie) {
        String csrf() {
            return body.path("csrfToken").asText();
        }

        String bearer() {
            return "Bearer " + body.path("accessToken").asText();
        }
    }

    record Admin(String cookie, String csrf) {}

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

    Admin admin() throws Exception {
        var response =
                request(
                        "POST",
                        "/api/admin/console/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        Map.of("Origin", base()));
        assertEquals(200, response.statusCode(), response.body());
        return new Admin(
                response.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                JSON.readTree(response.body()).path("csrfToken").asText());
    }

    HttpResponse<String> manage(Admin a, String method, String path, Object body) throws Exception {
        return request(
                method,
                "/api/admin/console" + path,
                body,
                Map.of("Origin", base(), "Cookie", a.cookie(), "X-CSRF-Token", a.csrf()));
    }

    JsonNode provision(Admin a, String tenant, String name, boolean change) throws Exception {
        String root = "/tenants/" + tenant;
        assertEquals(
                200,
                manage(a, "PUT", root + "/organization", OrganizationHttpTest.organization(tenant))
                        .statusCode());
        assertEquals(
                200,
                manage(
                                a,
                                "PUT",
                                root + "/roles/member",
                                OrganizationHttpTest.role(
                                        "member",
                                        0,
                                        List.of("runs:read", "runs:execute", "runs:cancel")))
                        .statusCode());
        var response =
                manage(
                        a,
                        "POST",
                        root + "/accounts",
                        Map.of(
                                "loginName",
                                name,
                                "displayName",
                                name,
                                "password",
                                PASSWORD,
                                "mustChangePassword",
                                change,
                                "roleIds",
                                List.of("member")));
        assertEquals(201, response.statusCode(), response.body());
        assertFalse(response.body().contains(PASSWORD));
        return JSON.readTree(response.body());
    }

    Login login(String tenant, String name) throws Exception {
        var response =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of("tenant", tenant, "loginName", name, "password", PASSWORD),
                        Map.of("Origin", base()));
        assertEquals(200, response.statusCode(), response.body());
        String cookie = response.headers().firstValue("set-cookie").orElseThrow();
        assertTrue(cookie.contains("HttpOnly"));
        assertTrue(cookie.contains("SameSite=Lax"));
        assertTrue(cookie.contains("Path=/api/login"));
        assertEquals("no-store", response.headers().firstValue("cache-control").orElseThrow());
        return new Login(JSON.readTree(response.body()), cookie.split(";", 2)[0]);
    }

    Map<String, String> proofs(Login l) {
        return Map.of("Origin", base(), "Cookie", l.cookie(), "X-CSRF-Token", l.csrf());
    }

    @Autowired org.streamagent.gateway.http.DatabaseTasks databaseTasks;

    @Test
    void admissionExhaustionReturnsRetryableJsonWithoutInvalidatingLogin() throws Exception {
        var a = admin();
        String tenant = "login-admission-busy";
        provision(a, tenant, "Alice", false);
        var login = login(tenant, "Alice");
        var entered = new java.util.concurrent.CountDownLatch(2);
        var release = new java.util.concurrent.CountDownLatch(1);
        var held = new ArrayList<java.util.concurrent.CompletableFuture<String>>();
        double unavailableBefore =
                meters.get("agent.database.unavailable.responses").counter().count();
        try {
            for (int i = 0; i < 2; i++)
                held.add(
                        databaseTasks
                                .call(
                                        () -> {
                                            entered.countDown();
                                            assertTrue(release.await(10, TimeUnit.SECONDS));
                                            return "done";
                                        })
                                .toFuture());
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var busy =
                    request("GET", "/api/identity", null, Map.of("Authorization", login.bearer()));
            assertEquals(503, busy.statusCode());
            assertEquals("database_busy", JSON.readTree(busy.body()).path("error").asText());
            assertEquals("1", busy.headers().firstValue("Retry-After").orElseThrow());
            assertEquals("no-store", busy.headers().firstValue("Cache-Control").orElseThrow());
            assertEquals(
                    unavailableBefore,
                    meters.get("agent.database.unavailable.responses").counter().count());
            var callback =
                    request(
                            "GET",
                            "/api/login/oidc/callback?state=private-state&code=private-code",
                            null,
                            Map.of("Cookie", login.cookie()));
            assertEquals(303, callback.statusCode());
            assertEquals(
                    "/?login_error=unavailable",
                    callback.headers().firstValue("Location").orElseThrow());
            assertTrue(
                    callback.headers().allValues("set-cookie").stream()
                            .allMatch(value -> value.startsWith("stream_oidc_flow=")));

        } finally {
            release.countDown();
            for (var future : held) future.get(5, TimeUnit.SECONDS);
        }
        assertEquals(
                200,
                request("GET", "/api/identity", null, Map.of("Authorization", login.bearer()))
                        .statusCode());
    }

    @Test
    void databaseExhaustionDoesNotInvalidateAnOtherwiseValidLocalLogin() throws Exception {
        var admin = admin();
        String tenant = "login-database-outage";
        provision(admin, tenant, "Alice", false);
        var login = login(tenant, "Alice");
        var held = new ArrayList<java.sql.Connection>();
        var pool = dataSource.unwrap(com.zaxxer.hikari.HikariDataSource.class);
        try {
            for (int i = 0; i < pool.getMaximumPoolSize(); i++)
                held.add(dataSource.getConnection());
            var unavailable =
                    request("GET", "/api/identity", null, Map.of("Authorization", login.bearer()));
            assertEquals(503, unavailable.statusCode(), unavailable.body());
            assertEquals(
                    "database_unavailable",
                    JSON.readTree(unavailable.body()).path("error").asText());
            assertEquals("1", unavailable.headers().firstValue("Retry-After").orElseThrow());
        } finally {
            for (var connection : held) connection.close();
        }
        assertEquals(
                200,
                request("GET", "/api/identity", null, Map.of("Authorization", login.bearer()))
                        .statusCode());
    }

    @Test
    void localOnlyDeploymentEnforcesOriginCsrfAndMandatoryChangeBeforeBusinessAccess()
            throws Exception {
        var a = admin();
        String tenant = "login-change";
        var account = provision(a, tenant, "Alice", true);
        var body = Map.of("tenant", tenant, "loginName", "Alice", "password", PASSWORD);
        assertEquals(403, request("POST", "/api/login/password", body, Map.of()).statusCode());
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/login/password",
                                body,
                                Map.of("Origin", "https://foreign.example"))
                        .statusCode());
        var initial = login(tenant, "ALICE");
        assertTrue(initial.body().path("passwordChangeRequired").asBoolean());
        assertFalse(initial.body().has("accessToken"));
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/login/token",
                                Map.of(),
                                Map.of("Origin", base(), "Cookie", initial.cookie()))
                        .statusCode());
        assertEquals(
                409, request("POST", "/api/login/token", Map.of(), proofs(initial)).statusCode());
        var session =
                request("GET", "/api/login/session", null, Map.of("Cookie", initial.cookie()));
        assertTrue(JSON.readTree(session.body()).path("authenticated").asBoolean());
        var changed =
                request(
                        "POST",
                        "/api/login/password/change",
                        Map.of(
                                "currentPassword",
                                PASSWORD,
                                "newPassword",
                                CHANGED,
                                "accountKey",
                                initial.body().path("accountKey").asText()),
                        proofs(initial));
        assertEquals(200, changed.statusCode(), changed.body());
        var current =
                new Login(
                        JSON.readTree(changed.body()),
                        changed.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0]);
        assertFalse(current.body().path("passwordChangeRequired").asBoolean());
        assertEquals(
                200,
                request("GET", "/api/identity", null, Map.of("Authorization", current.bearer()))
                        .statusCode());
        assertEquals(
                401, request("POST", "/api/login/token", Map.of(), proofs(initial)).statusCode());
        assertEquals(
                401,
                request("POST", "/api/login/password", body, Map.of("Origin", base()))
                        .statusCode());
        var refreshed =
                request(
                        "POST",
                        "/api/login/token",
                        Map.of("accountKey", current.body().path("accountKey").asText()),
                        proofs(current));
        assertEquals(200, refreshed.statusCode(), refreshed.body());
        assertNotEquals(
                current.body().path("accessToken").asText(),
                JSON.readTree(refreshed.body()).path("accessToken").asText());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_user_account WHERE tenant_id=? AND user_id=?"
                                + " AND password_change_required=0",
                        Integer.class,
                        tenant,
                        account.path("userId").asText()));
    }

    @Test
    void logoutRevokesActualWsTaskAndCannotClearAnotherAccountsCookie() throws Exception {
        var a = admin();
        String tenant = "login-logout";
        provision(a, tenant, "Alice", false);
        var bobResponse =
                manage(
                        a,
                        "POST",
                        "/tenants/" + tenant + "/accounts",
                        Map.of(
                                "loginName",
                                "Bob",
                                "displayName",
                                "Bob",
                                "password",
                                PASSWORD,
                                "mustChangePassword",
                                false,
                                "roleIds",
                                List.of("member")));
        assertEquals(201, bobResponse.statusCode(), bobResponse.body());
        var alice = login(tenant, "Alice");
        var bob = login(tenant, "Bob");
        var create =
                request(
                        "POST",
                        "/api/sessions",
                        Map.of("client_stream_id", UUID.randomUUID().toString()),
                        Map.of("Authorization", alice.bearer()));
        assertEquals(200, create.statusCode(), create.body());
        var credentials = (ObjectNode) JSON.readTree(create.body());
        credentials.put("identity_token", alice.bearer());
        String session = credentials.path("session_id").asText();
        try (var peer = new WirePeer(base(), credentials, 0)) {
            peer.text("cancel on logout");
            var ack = peer.acks.poll(3, TimeUnit.SECONDS);
            assertNotNull(ack);
            String run = ack.path("run_id").asText();
            assertEquals(
                    403,
                    request(
                                    "POST",
                                    "/api/login/logout",
                                    null,
                                    Map.of("Origin", base(), "Cookie", alice.cookie()))
                            .statusCode());
            assertEquals(
                    409,
                    request(
                                    "POST",
                                    "/api/login/token",
                                    Map.of("accountKey", alice.body().path("accountKey").asText()),
                                    proofs(bob))
                            .statusCode());
            var logout =
                    request(
                            "POST",
                            "/api/login/logout",
                            null,
                            Map.of(
                                    "Origin",
                                    base(),
                                    "Cookie",
                                    bob.cookie(),
                                    "X-CSRF-Token",
                                    alice.csrf(),
                                    "Authorization",
                                    alice.bearer()));
            assertEquals(204, logout.statusCode(), logout.body());
            assertTrue(logout.headers().allValues("set-cookie").isEmpty());
            peer.closed.get(3, TimeUnit.SECONDS);
            assertEquals(
                    "CANCELLED",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            session));
        }
        assertEquals(
                401,
                request("GET", "/api/identity", null, Map.of("Authorization", alice.bearer()))
                        .statusCode());
        assertEquals(
                200,
                request("GET", "/api/identity", null, Map.of("Authorization", bob.bearer()))
                        .statusCode());
        var logout = request("POST", "/api/login/logout", null, proofs(bob));
        assertEquals(204, logout.statusCode());
        assertTrue(logout.headers().firstValue("set-cookie").orElseThrow().contains("Max-Age=0"));
        assertFalse(
                JSON.readTree(
                                request(
                                                "GET",
                                                "/api/login/session",
                                                null,
                                                Map.of("Cookie", bob.cookie()))
                                        .body())
                        .path("authenticated")
                        .asBoolean());
    }

    @Test
    void administrativeResetAndDisableAreVersionedAndImmediatelyRevokeTokens() throws Exception {
        var a = admin();
        String tenant = "login-reset";
        var account = provision(a, tenant, "Alice", false);
        var login = login(tenant, "Alice");
        String path = "/tenants/" + tenant + "/accounts/" + account.path("userId").asText();
        assertEquals(
                403,
                request(
                                "PUT",
                                "/api/admin/console" + path + "/password",
                                Map.of("password", CHANGED, "revision", 1),
                                Map.of("Origin", base(), "Cookie", a.cookie()))
                        .statusCode());
        assertEquals(
                409,
                manage(a, "PUT", path + "/password", Map.of("password", CHANGED, "revision", 0))
                        .statusCode());
        var reset =
                manage(a, "PUT", path + "/password", Map.of("password", CHANGED, "revision", 1));
        assertEquals(200, reset.statusCode(), reset.body());
        assertEquals(
                401,
                request("GET", "/api/identity", null, Map.of("Authorization", login.bearer()))
                        .statusCode());
        assertEquals(
                200,
                manage(
                                a,
                                "PUT",
                                path,
                                Map.of(
                                        "displayName",
                                        "Alice disabled",
                                        "enabled",
                                        false,
                                        "revision",
                                        2))
                        .statusCode());
        var denied =
                request(
                        "POST",
                        "/api/login/password",
                        Map.of("tenant", tenant, "loginName", "Alice", "password", CHANGED),
                        Map.of("Origin", base()));
        assertEquals(401, denied.statusCode());
        var list = manage(a, "GET", "/tenants/" + tenant + "/accounts?limit=1", null);
        assertEquals(1, JSON.readTree(list.body()).path("items").size());
        assertFalse(list.body().contains(CHANGED));
        assertFalse(
                db.queryForList("SELECT * FROM agent_admin_audit WHERE tenant_id=?", tenant)
                        .toString()
                        .contains(CHANGED));
    }
}
