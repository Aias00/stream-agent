package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.streamagent.domain.security.OidcLogin;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.ScimMutationLimits;
import org.streamagent.domain.security.ScimProtocol;
import org.streamagent.domain.security.ScimRequests;
import org.streamagent.domain.security.ScimUsers;
import org.streamagent.domain.security.UserLogins;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.util.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:scim-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=true",
            "agent.login.cookie-secure=false",
            "agent.login.public-origin=http://127.0.0.1:8080",
            "agent.scim.enabled=true",
            "agent.oidc.enabled=true",
            "agent.organization.require-managed=true",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0"
        })
class ScimHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> TENANTS =
            List.of(
                    "crud",
                    "query",
                    "auth",
                    "atomic",
                    "discovery",
                    "conditional",
                    "busy",
                    "rate",
                    "write-budget",
                    "write-audit",
                    "write-unavailable");
    static final OidcLoginTest.Provider PROVIDER = provider();

    static OidcLoginTest.Provider provider() {
        try {
            return new OidcLoginTest.Provider();
        } catch (Exception failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    static String key(String tenant) {
        return String.valueOf((char) ('a' + TENANTS.indexOf(tenant))).repeat(43);
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        var settings = PROVIDER.settings();
        registry.add("agent.oidc.issuer", settings::issuer);
        registry.add("agent.oidc.authorization-uri", settings::authorizationUri);
        registry.add("agent.oidc.token-uri", settings::tokenUri);
        registry.add("agent.oidc.jwk-set-uri", settings::jwkSetUri);
        registry.add("agent.oidc.client-id", settings::clientId);
        registry.add("agent.oidc.client-secret", settings::clientSecret);
        for (int i = 0; i < TENANTS.size(); i++) {
            String tenant = TENANTS.get(i), prefix = "agent.scim.tenants[" + i + "]";
            registry.add(prefix + ".id", () -> tenant);
            registry.add(
                    prefix + ".token-hashes[0]",
                    () -> {
                        try {
                            return OidcLoginTest.hash(key(tenant));
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    });
            registry.add(prefix + ".role-ids[0]", () -> "member");
        }
    }

    @AfterAll
    static void close() {
        PROVIDER.close();
    }

    @LocalServerPort int port;
    @Autowired OrganizationAccess organizations;
    @Autowired JdbcTemplate db;
    @Autowired OidcLogin oidc;
    @Autowired UserLogins logins;
    @Autowired org.streamagent.gateway.http.DatabaseTasks tasks;
    @Autowired ScimRequests requests;
    @Autowired io.micrometer.core.instrument.MeterRegistry meters;
    @Autowired ScimUsers users;
    @Autowired ScimMutationLimits mutations;

    String url(String path) {
        return "http://127.0.0.1:" + port + path;
    }

    String root(String tenant) {
        return "/api/scim/v2/" + tenant;
    }

    void provision(String tenant) {
        organizations.update(
                new OrganizationAccess.Organization(tenant, 0, tenant, true, true, 0), "fixture");
        organizations.updateRole(
                tenant,
                new OrganizationAccess.Role(
                        "member", 0, "Member", true, UserAccessPolicyTest.FULL, null, 0),
                "fixture");
    }

    static Map<String, Object> user(String name, String external) {
        var value = new HashMap<String, Object>();
        value.put("schemas", List.of(ScimProtocol.USER, ScimProtocol.OIDC));
        value.put("userName", name);
        value.put("displayName", name);
        value.put("active", true);
        if (external != null) value.put("externalId", external);
        value.put(
                ScimProtocol.OIDC,
                Map.of("subject", name.equals("alice") ? "subject-alice" : "subject-" + name));
        return value;
    }

    HttpResponse<String> send(String method, String path, Object body, Map<String, String> headers)
            throws Exception {
        String text =
                body == null ? null : body instanceof String s ? s : JSON.writeValueAsString(body);
        var request =
                HttpRequest.newBuilder(URI.create(url(path)))
                        .timeout(java.time.Duration.ofSeconds(15));
        headers.forEach(request::header);
        request.method(
                method,
                text == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(text));
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> scim(String tenant, String method, String path, Object body, String etag)
            throws Exception {
        var headers = new HashMap<String, String>();
        headers.put("Authorization", "Bearer " + key(tenant));
        headers.put("Content-Type", "application/scim+json");
        if (etag != null) headers.put("If-Match", etag);
        return send(method, root(tenant) + path, body, headers);
    }

    JsonNode create(String tenant, String name, String external) throws Exception {
        var response = scim(tenant, "POST", "/Users", user(name, external), null);
        assertEquals(201, response.statusCode(), response.body());
        assertEquals("W/\"1\"", response.headers().firstValue("etag").orElseThrow());
        assertTrue(response.headers().allValues("set-cookie").isEmpty());
        assertEquals("no-store", response.headers().firstValue("cache-control").orElseThrow());
        return JSON.readTree(response.body());
    }

    static Map<String, Object> patch(Object... operations) {
        return Map.of("schemas", List.of(ScimProtocol.PATCH), "Operations", List.of(operations));
    }

    @Test
    void realHttpSsoIsRevokedByPatchAndDeletionDoesNotRecyclePrincipal() throws Exception {
        String tenant = "crud";
        provision(tenant);
        var created = create(tenant, "alice", "directory-id");
        String id = created.path("id").asText(), path = "/Users/" + id;
        var attempt = PROVIDER.begin(oidc, tenant, null);
        var callback =
                send(
                        "GET",
                        "/api/login/oidc/callback?state="
                                + attempt.state()
                                + "&code="
                                + attempt.code(),
                        null,
                        Map.of("Cookie", "stream_oidc_flow=" + attempt.browser()));
        assertEquals(303, callback.statusCode());
        String
                cookie =
                        callback.headers().allValues("set-cookie").stream()
                                .filter(v -> v.startsWith("stream_user_login="))
                                .findFirst()
                                .orElseThrow()
                                .split(";", 2)[0],
                raw = cookie.substring(cookie.indexOf('=') + 1);
        var issued =
                send(
                        "POST",
                        "/api/login/token",
                        Map.of(),
                        Map.of(
                                "Content-Type",
                                "application/json",
                                "Origin",
                                "http://127.0.0.1:8080",
                                "Cookie",
                                cookie,
                                "X-CSRF-Token",
                                logins.cookie(raw).csrf()));
        assertEquals(200, issued.statusCode(), issued.body());
        String bearer = "Bearer " + JSON.readTree(issued.body()).path("accessToken").asText();
        assertEquals(
                200,
                send("GET", "/api/identity", null, Map.of("Authorization", bearer)).statusCode());
        var disabled =
                scim(
                        tenant,
                        "PATCH",
                        path,
                        patch(Map.of("op", "replace", "path", "active", "value", false)),
                        "W/\"1\"");
        assertEquals(200, disabled.statusCode(), disabled.body());
        assertFalse(JSON.readTree(disabled.body()).path("active").asBoolean());
        assertEquals(
                401,
                send("GET", "/api/identity", null, Map.of("Authorization", bearer)).statusCode());
        String oldUser =
                db.queryForObject(
                        "SELECT user_id FROM agent_scim_user WHERE resource_id=?",
                        String.class,
                        id);
        assertEquals(204, scim(tenant, "DELETE", path, null, "W/\"2\"").statusCode());
        assertEquals(404, scim(tenant, "GET", path, null, null).statusCode());
        var fresh = create(tenant, "alice", "directory-id");
        assertNotEquals(id, fresh.path("id").asText());
        assertNotEquals(
                oldUser,
                db.queryForObject(
                        "SELECT user_id FROM agent_scim_user WHERE resource_id=?",
                        String.class,
                        fresh.path("id").asText()));
    }

    @Test
    void queriesAreTenantScopedBoundedAndParameterBoundWithAttributeProjection() throws Exception {
        String tenant = "query";
        provision(tenant);
        create(tenant, "alice", "same-id");
        create(tenant, "bob", "same-id");
        create(tenant, "charlie", "other");
        var response =
                scim(
                        tenant,
                        "GET",
                        "/Users?filter="
                                + URLEncoder.encode(
                                        "externalId eq \"same-id\"", StandardCharsets.UTF_8)
                                + "&count=1&startIndex=0&attributes=userName",
                        null,
                        null);
        assertEquals(200, response.statusCode(), response.body());
        var page = JSON.readTree(response.body());
        assertEquals(2, page.path("totalResults").asInt());
        assertEquals(1, page.path("startIndex").asInt());
        assertEquals(1, page.path("itemsPerPage").asInt());
        assertTrue(page.path("Resources").get(0).has("id"));
        assertFalse(page.path("Resources").get(0).has(ScimProtocol.OIDC));
        assertEquals(
                0,
                JSON.readTree(scim(tenant, "GET", "/Users?count=-1", null, null).body())
                        .path("itemsPerPage")
                        .asInt());
        assertEquals(
                400,
                scim(
                                tenant,
                                "GET",
                                "/Users?count=0&attributes=userName&excludedAttributes=active",
                                null,
                                null)
                        .statusCode());
        var injection =
                scim(
                        tenant,
                        "GET",
                        "/Users?filter="
                                + URLEncoder.encode(
                                        "userName eq \"' OR 1=1 --\"", StandardCharsets.UTF_8),
                        null,
                        null);
        assertEquals(200, injection.statusCode());
        assertEquals(0, JSON.readTree(injection.body()).path("totalResults").asInt());
        var compound =
                scim(
                        tenant,
                        "GET",
                        "/Users?filter="
                                + URLEncoder.encode(
                                        "active eq true and (userName sw \"a\" or userName eq"
                                                + " \"bob\")",
                                        StandardCharsets.UTF_8),
                        null,
                        null);
        assertEquals(200, compound.statusCode(), compound.body());
        assertEquals(2, JSON.readTree(compound.body()).path("totalResults").asInt());
        var unsupported =
                scim(
                        tenant,
                        "GET",
                        "/Users?filter="
                                + URLEncoder.encode("userName regex \"a\"", StandardCharsets.UTF_8),
                        null,
                        null);
        assertEquals(400, unsupported.statusCode());
        assertEquals("invalidFilter", JSON.readTree(unsupported.body()).path("scimType").asText());
        assertEquals(400, scim(tenant, "GET", "/Users?count=1&count=2", null, null).statusCode());
    }

    @Test
    void machineProofCannotUseCookiesCrossTenantsOrMergedHeadersAndBodiesAreBounded()
            throws Exception {
        String tenant = "auth";
        provision(tenant);
        String path = root(tenant) + "/Users";
        for (var headers :
                List.of(
                        Map.of("Cookie", "stream_user_login=anything"),
                        Map.of("Authorization", "Bearer " + key("query")),
                        Map.of(
                                "Authorization",
                                "Bearer " + key(tenant) + ", Bearer " + key(tenant)))) {
            var response = send("GET", path, null, headers);
            assertEquals(401, response.statusCode(), response.body());
            assertEquals("Bearer", response.headers().firstValue("www-authenticate").orElseThrow());
            assertEquals("401", JSON.readTree(response.body()).path("status").asText());
        }
        assertEquals(
                401,
                send(
                                "POST",
                                path,
                                "x".repeat(33000),
                                Map.of(
                                        "Authorization",
                                        "Bearer invalid",
                                        "Content-Type",
                                        "application/scim+json"))
                        .statusCode());
        assertEquals(413, scim(tenant, "POST", "/Users", "x".repeat(32769), null).statusCode());
        assertEquals(
                415,
                send(
                                "POST",
                                path,
                                "{}",
                                Map.of(
                                        "Authorization",
                                        "Bearer " + key(tenant),
                                        "Content-Type",
                                        "text/plain"))
                        .statusCode());
        var chunked =
                HttpRequest.newBuilder(URI.create(url(path)))
                        .timeout(java.time.Duration.ofSeconds(10))
                        .header("Authorization", "Bearer " + key(tenant))
                        .header("Content-Type", "application/scim+json")
                        .POST(
                                HttpRequest.BodyPublishers.ofInputStream(
                                        () -> new java.io.ByteArrayInputStream(new byte[32769])))
                        .build();
        assertEquals(
                413,
                HttpClient.newHttpClient()
                        .send(chunked, HttpResponse.BodyHandlers.ofString())
                        .statusCode());
        try (var socket = new java.net.Socket("127.0.0.1", port)) {
            socket.setSoTimeout(10000);
            socket.getOutputStream()
                    .write(
                            ("POST "
                                            + path
                                            + " HTTP/1.1\r\nHost: 127.0.0.1:"
                                            + port
                                            + "\r\nAuthorization: Bearer "
                                            + key(tenant)
                                            + "\r\n"
                                            + "Content-Type: application/scim+json\r\n"
                                            + "Transfer-Encoding: chunked\r\n"
                                            + "Connection: close\r\n\r\n"
                                            + "1\r\n"
                                            + "{\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
            String status =
                    new java.io.BufferedReader(
                                    new java.io.InputStreamReader(
                                            socket.getInputStream(), StandardCharsets.US_ASCII))
                            .readLine();
            assertTrue(status != null && status.contains(" 408 "), String.valueOf(status));
        }
        assertEquals(
                400,
                scim(tenant, "POST", "/Users", "{\"schemas\":[],\"schemas\":[]}", null)
                        .statusCode());
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_scim_user WHERE tenant_id=?",
                        Integer.class,
                        tenant));
    }

    @Test
    void atomicPatchRejectsRoleInjectionAndImmutableSubjectWithoutPartialDeactivation()
            throws Exception {
        String tenant = "atomic";
        provision(tenant);
        var created = create(tenant, "alice", null);
        String path = "/Users/" + created.path("id").asText();
        var invalid =
                scim(
                        tenant,
                        "PATCH",
                        path,
                        patch(
                                Map.of("op", "replace", "path", "active", "value", false),
                                Map.of(
                                        "op",
                                        "add",
                                        "path",
                                        "roles",
                                        "value",
                                        List.of("administrator"))),
                        null);
        assertEquals(400, invalid.statusCode());
        assertEquals("invalidPath", JSON.readTree(invalid.body()).path("scimType").asText());
        var retained = JSON.readTree(scim(tenant, "GET", path, null, null).body());
        assertTrue(retained.path("active").asBoolean());
        assertEquals("W/\"1\"", retained.path("meta").path("version").asText());
        var immutable =
                scim(
                        tenant,
                        "PATCH",
                        path,
                        patch(
                                Map.of(
                                        "op",
                                        "replace",
                                        "path",
                                        ScimProtocol.OIDC + ":subject",
                                        "value",
                                        "other")),
                        null);
        assertEquals("mutability", JSON.readTree(immutable.body()).path("scimType").asText());
        var updated =
                scim(
                        tenant,
                        "PATCH",
                        path,
                        patch(
                                Map.of(
                                        "op",
                                        "replace",
                                        "value",
                                        Map.of("displayName", "Updated", "active", false))),
                        null);
        assertEquals(200, updated.statusCode(), updated.body());
        assertEquals("Updated", JSON.readTree(updated.body()).path("displayName").asText());
    }

    @Test
    void conditionalPutAndDeleteRejectOldVersionsWhileUnconditionalWritesRemainAtomic()
            throws Exception {
        String tenant = "conditional";
        provision(tenant);
        var created = create(tenant, "alice", null);
        String path = "/Users/" + created.path("id").asText();
        var body = user("alice", null);
        body.put("displayName", "Replaced");
        var response = scim(tenant, "PUT", path, body, "W/\"1\"");
        assertEquals(200, response.statusCode(), response.body());
        assertEquals(412, scim(tenant, "DELETE", path, null, "W/\"1\"").statusCode());
        assertEquals(400, scim(tenant, "DELETE", path, null, "bad").statusCode());
        assertEquals(204, scim(tenant, "DELETE", path, null, "*").statusCode());
    }

    @Test
    void discoveryAndUnknownRoutesAreAuthenticatedAndRevealOnlySupportedProfile() throws Exception {
        String tenant = "discovery";
        provision(tenant);
        for (String path : List.of("/ServiceProviderConfig", "/ResourceTypes", "/Schemas")) {
            assertEquals(401, send("GET", root(tenant) + path, null, Map.of()).statusCode());
            var response = scim(tenant, "GET", path, null, null);
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(
                    response.headers()
                            .firstValue("content-type")
                            .orElseThrow()
                            .startsWith("application/scim+json"));
            assertFalse(response.body().contains(key(tenant)));
        }
        assertEquals(404, scim(tenant, "GET", "/Groups", null, null).statusCode());
        assertEquals(401, send("GET", root(tenant) + "/Groups", null, Map.of()).statusCode());
    }

    @Test
    void globalDatabaseAdmissionReturnsScim503AndReleasesTheUnusedScimPermit() throws Exception {
        String tenant = "busy";
        provision(tenant);
        var entered = new java.util.concurrent.CountDownLatch(64);
        var release = new java.util.concurrent.CountDownLatch(1);
        var finished = new java.util.concurrent.CountDownLatch(64);
        var held = new ArrayList<reactor.core.Disposable>();
        try {
            for (int i = 0; i < 64; i++)
                held.add(
                        tasks.call(
                                        () -> {
                                            entered.countDown();
                                            try {
                                                release.await();
                                                return true;
                                            } finally {
                                                finished.countDown();
                                            }
                                        })
                                .subscribe());
            assertTrue(entered.await(5, java.util.concurrent.TimeUnit.SECONDS));
            var response = scim(tenant, "GET", "/Users", null, null);
            assertEquals(503, response.statusCode(), response.body());
            assertEquals("503", JSON.readTree(response.body()).path("status").asText());
            assertEquals("1", response.headers().firstValue("retry-after").orElseThrow());
            assertEquals(0, meters.get("agent.scim.http.active").gauge().value());
        } finally {
            release.countDown();
            assertTrue(finished.await(5, java.util.concurrent.TimeUnit.SECONDS));
            held.forEach(reactor.core.Disposable::dispose);
        }
    }

    @Test
    void tenantRateLimitUsesScim429AndFixedMetricsWithoutIdentityLabels() throws Exception {
        String tenant = "rate";
        provision(tenant);
        org.springframework.test.util.ReflectionTestUtils.setField(
                requests, "clock", (java.util.function.LongSupplier) () -> 0L);
        double before = meters.counter("agent.scim.http.responses", "outcome", "limited").count();
        for (int i = 0; i < 60; i++)
            assertEquals(200, scim(tenant, "GET", "/Users?count=0", null, null).statusCode());
        var response = scim(tenant, "GET", "/Users?count=0", null, null);
        assertEquals(429, response.statusCode(), response.body());
        assertEquals("60", response.headers().firstValue("retry-after").orElseThrow());
        assertEquals(
                before + 1,
                meters.get("agent.scim.http.responses")
                        .tag("outcome", "limited")
                        .counter()
                        .count());
        for (var meter : meters.find("agent.scim.http.responses").meters())
            assertTrue(
                    meter.getId().getTags().stream().allMatch(t -> t.getKey().equals("outcome")));
    }

    @Test
    void sharedWriteBudgetSurvivesInvalidBusinessRequestsAndDoesNotBlockReads() throws Exception {
        String tenant = "write-budget";
        provision(tenant);
        assertEquals(
                400,
                scim(tenant, "POST", "/Users", Map.of("schemas", List.of()), null).statusCode());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE tenant_id=?",
                        Integer.class,
                        tenant));
        long now =
                db.queryForObject("SELECT CURRENT_TIMESTAMP(3)", java.sql.Timestamp.class)
                        .getTime();
        db.update(
                "UPDATE agent_tenant_policy SET scim_mutation_window=?,scim_mutation_attempts=60"
                        + " WHERE tenant_id=?",
                now,
                tenant);
        var denied = scim(tenant, "POST", "/Users", user("alice", null), null);
        assertEquals(429, denied.statusCode(), denied.body());
        assertEquals("60", denied.headers().firstValue("retry-after").orElseThrow());
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_scim_user WHERE tenant_id=?",
                        Integer.class,
                        tenant));
        assertEquals(200, scim(tenant, "GET", "/Users", null, null).statusCode());
        db.update(
                "UPDATE agent_tenant_policy SET scim_mutation_window=? WHERE tenant_id=?",
                now - 60001,
                tenant);
        create(tenant, "alice", null);
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE tenant_id=?",
                        Integer.class,
                        tenant));
        assertTrue(
                meters.get("agent.scim.mutation.admission")
                                .tag("outcome", "limited")
                                .counter()
                                .count()
                        >= 1);
        for (var meter : meters.find("agent.scim.mutation.admission").meters())
            assertTrue(
                    meter.getId().getTags().stream()
                            .allMatch(tag -> tag.getKey().equals("outcome")));
    }

    @Test
    void auditRollbackCannotRefundACommittedHttpWriteAttempt() throws Exception {
        String tenant = "write-audit";
        provision(tenant);
        var original =
                (org.streamagent.domain.admin.AdminAudit)
                        org.springframework.test.util.ReflectionTestUtils.getField(users, "audit");
        var failing = org.mockito.Mockito.spy(original);
        org.mockito.Mockito.doThrow(new IllegalStateException("fixture audit failure"))
                .when(failing)
                .record(
                        org.mockito.ArgumentMatchers.eq("scim"),
                        org.mockito.ArgumentMatchers.eq(tenant),
                        org.mockito.ArgumentMatchers.anyString(),
                        org.mockito.ArgumentMatchers.eq("scim_user_created"),
                        org.mockito.ArgumentMatchers.anyMap());
        org.springframework.test.util.ReflectionTestUtils.setField(users, "audit", failing);
        try {
            var response = scim(tenant, "POST", "/Users", user("alice", null), null);
            assertEquals(500, response.statusCode(), response.body());
            assertFalse(response.body().contains("fixture audit failure"));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_user_account WHERE tenant_id=?",
                            Integer.class,
                            tenant));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id=?",
                            Integer.class,
                            tenant));
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(users, "audit", original);
        }
        create(tenant, "alice", null);
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE tenant_id=?",
                        Integer.class,
                        tenant));
    }

    @Test
    void unavailableSharedBudgetFailsClosedBeforeCreatingAnAccount() throws Exception {
        String tenant = "write-unavailable";
        provision(tenant);
        var original =
                (JdbcTemplate)
                        org.springframework.test.util.ReflectionTestUtils.getField(mutations, "db");
        var failing = org.mockito.Mockito.spy(original);
        org.mockito.Mockito.doThrow(
                        new org.springframework.jdbc.CannotGetJdbcConnectionException(
                                "fixture private database detail"))
                .when(failing)
                .queryForMap(
                        "SELECT scim_mutation_window,scim_mutation_attempts FROM"
                                + " agent_tenant_policy WHERE tenant_id=?",
                        tenant);
        org.springframework.test.util.ReflectionTestUtils.setField(mutations, "db", failing);
        try {
            var response = scim(tenant, "POST", "/Users", user("alice", null), null);
            assertEquals(503, response.statusCode(), response.body());
            assertFalse(response.body().contains("fixture private database detail"));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_user_account WHERE tenant_id=?",
                            Integer.class,
                            tenant));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE"
                                    + " tenant_id=?",
                            Integer.class,
                            tenant));
            assertTrue(
                    meters.get("agent.scim.mutation.admission")
                                    .tag("outcome", "unavailable")
                                    .counter()
                                    .count()
                            >= 1);
        } finally {
            org.springframework.test.util.ReflectionTestUtils.setField(mutations, "db", original);
        }
        create(tenant, "alice", null);
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT scim_mutation_attempts FROM agent_tenant_policy WHERE tenant_id=?",
                        Integer.class,
                        tenant));
    }
}
