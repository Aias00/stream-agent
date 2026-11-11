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
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:tenant-resource-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=" + SessionSecurityTest.SECRET,
            "agent.auth.issuer=test-issuer",
            "agent.auth.audience=test-app",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.tenant.resources.connection-lease-ms=3000",
            "agent.tenant.resources.max-connections=7",
            "agent.tenant.resources.max-running-runs=2",
            "agent.worker.poll-ms=600000",
            "agent.worker.drain-ms=0"
        })
class TenantResourceHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired org.streamagent.infrastructure.persistence.DurableStore store;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    HttpResponse<String> admin(
            String method, String path, Object body, String cookie, String csrf, String origin)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(base() + "/api/admin/console" + path))
                        .header("Content-Type", "application/json");
        if (cookie != null) request.header("Cookie", cookie);
        if (csrf != null) request.header("X-CSRF-Token", csrf);
        if (origin != null) request.header("Origin", origin);
        request.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    ObjectNode create(String tenant) throws Exception {
        String jwt =
                SessionSecurityTest.token(
                        tenant,
                        "alice",
                        "runs:read runs:execute tenant:usage",
                        "test-issuer",
                        "test-app",
                        System.currentTimeMillis() + 120000);
        var response =
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(URI.create(base() + "/api/sessions"))
                                        .header("Authorization", jwt)
                                        .header("Content-Type", "application/json")
                                        .POST(
                                                HttpRequest.BodyPublishers.ofString(
                                                        JSON.writeValueAsString(
                                                                Map.of(
                                                                        "client_stream_id",
                                                                        UUID.randomUUID()
                                                                                .toString()))))
                                        .build(),
                                HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode(), response.body());
        var credentials = (ObjectNode) JSON.readTree(response.body());
        credentials.put("identity_token", jwt);
        return credentials;
    }

    long lease(JsonNode c) {
        return db.queryForObject(
                "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                Long.class,
                c.path("session_id").asText());
    }

    @Test
    void adminResourcePolicyRequiresCookieOriginCsrfAndAuditsValidChanges() throws Exception {
        String path = "/tenants/http-policy/resources";
        var policy = Map.of("maxConnections", 5, "maxRunningRuns", 2);
        assertEquals(401, admin("GET", path, null, null, null, null).statusCode());
        var login =
                admin(
                        "POST",
                        "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        null,
                        null,
                        base());
        assertEquals(200, login.statusCode());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var defaults = JSON.readTree(admin("GET", path, null, cookie, null, null).body());
        assertEquals(7, defaults.path("maxConnections").asInt());
        assertEquals(2, defaults.path("maxRunningRuns").asInt());
        assertEquals(403, admin("PUT", path, policy, cookie, null, base()).statusCode());
        assertEquals(
                403,
                admin("PUT", path, policy, cookie, csrf, "https://foreign.example").statusCode());
        assertEquals(
                400,
                admin(
                                "PUT",
                                path,
                                Map.of("maxConnections", 0, "maxRunningRuns", 1),
                                cookie,
                                csrf,
                                base())
                        .statusCode());
        var saved = admin("PUT", path, policy, cookie, csrf, base());
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals(
                JSON.valueToTree(policy),
                JSON.readTree(admin("GET", path, null, cookie, null, null).body()));
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id='http-policy' AND"
                                + " action_name='resources_updated'",
                        Integer.class));
        assertTrue(saved.headers().firstValue("cache-control").orElse("").contains("no-store"));
    }

    @Test
    void websocketEnforcesTenantLeaseRenewsIdleConnectionAndSafelyTransfersOwnership()
            throws Exception {
        assertEquals(1000, store.connectionRenewMs());
        var a = create("wire-resources");
        var b = create("wire-resources");
        var other = create("other-tenant");
        db.update(
                "UPDATE agent_tenant_policy SET max_connections=1 WHERE"
                        + " tenant_id='wire-resources'");
        try (var first = new WirePeer(base(), a, 0);
                var independent = new WirePeer(base(), other, 0)) {
            long initial = lease(a);
            assertTrue(initial > System.currentTimeMillis());
            try (var rejected =
                    new CurrentUserOwnershipHttpTest.RawSocket(
                            base(), b, b.path("identity_token").asText())) {
                var error = rejected.events.poll(3, TimeUnit.SECONDS);
                assertNotNull(error);
                assertEquals("recovery.error", error.path("type").asText());
                assertEquals(0, lease(b));
            }
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (lease(a) <= initial && System.nanoTime() < end) Thread.sleep(50);
            assertFalse(
                    first.closed.isDone(),
                    () -> "connection closed before renewal: " + first.controls);
            assertTrue(lease(a) > initial, "idle connection lease must renew before expiry");
            try (var replacement = new WirePeer(base(), a, 0)) {
                first.closed.get(3, TimeUnit.SECONDS);
                assertTrue(
                        lease(a) > System.currentTimeMillis(),
                        "old connection cleanup must not release replacement lease");
                replacement.raw(Map.of("type", "heartbeat", "request_id", "still-owned"));
                assertEquals(
                        "still-owned",
                        replacement.await("heartbeat.pong").path("request_id").asText());
            }
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (lease(a) != 0 && System.nanoTime() < end) Thread.sleep(25);
            assertEquals(0, lease(a));
            try (var next = new WirePeer(base(), b, 0)) {
                assertTrue(lease(b) > System.currentTimeMillis());
            }
        }
    }
}
