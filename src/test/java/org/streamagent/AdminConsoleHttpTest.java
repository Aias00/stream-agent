package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;

import java.net.URI;
import java.net.http.*;
import java.util.*;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:admin-console-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY
        })
class AdminConsoleHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    @LocalServerPort int port;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    HttpResponse<String> call(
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

    @Test
    void publicSessionDiscoveryDoesNotGrantAccessOrLeakTokens() throws Exception {
        var anonymous = call("GET", "/session/status", null, null, null, null);
        assertEquals(200, anonymous.statusCode());
        assertEquals(JSON.readTree("{\"authenticated\":false}"), JSON.readTree(anonymous.body()));
        assertTrue(anonymous.headers().firstValue("cache-control").orElse("").contains("no-store"));
        assertEquals(401, call("GET", "/session", null, null, null, null).statusCode());
        assertEquals(401, call("GET", "/overview", null, null, null, null).statusCode());
        var login = call("POST", "/login", Map.of("key", AdminConsoleSecurityTest.KEY), null, null, base());
        assertEquals(200, login.statusCode());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        String csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var valid = call("GET", "/session/status", null, cookie, null, null);
        assertEquals(200, valid.statusCode());
        assertEquals(csrf, JSON.readTree(valid.body()).path("csrfToken").asText());
        assertTrue(JSON.readTree(valid.body()).path("authenticated").asBoolean());
        assertEquals(204, call("POST", "/logout", null, cookie, csrf, base()).statusCode());
        assertEquals(JSON.readTree(anonymous.body()), JSON.readTree(call("GET", "/session/status", null, cookie, null, null).body()));
    }

    @Test
    void
            browserConsoleUsesCookieCsrfPersistsIndependentAgentCatalogAndRejectsAnonymousUserMutation()
                    throws Exception {
        assertEquals(401, call("GET", "/overview", null, null, null, null).statusCode());
        assertEquals(
                403,
                call(
                                "POST",
                                "/login",
                                Map.of("key", AdminConsoleSecurityTest.KEY),
                                null,
                                null,
                                "https://foreign.example")
                        .statusCode());
        var login =
                call(
                        "POST",
                        "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        null,
                        null,
                        base());
        assertEquals(200, login.statusCode());
        assertTrue(login.headers().firstValue("cache-control").orElse("").contains("no-store"));
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        String csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        assertFalse(csrf.isBlank());
        var restored = call("GET", "/session", null, cookie, null, null);
        assertEquals(200, restored.statusCode());
        assertEquals(csrf, JSON.readTree(restored.body()).path("csrfToken").asText());
        var config = JSON.readTree(call("GET", "/agents/default", null, cookie, null, null).body());
        assertTrue(config.path("tools").isArray());
        assertFalse(config.has("allowedTools"));
        assertFalse(config.has("toolConfiguration"));
        assertEquals(401, call("GET", "/tools", null, null, null, null).statusCode());
        var toolCatalog = call("GET", "/tools", null, cookie, null, null);
        assertEquals(200, toolCatalog.statusCode());
        assertTrue(JSON.readTree(toolCatalog.body()).path("items").isArray());
        assertEquals(401, call("GET", "/agent-presets", null, null, null, null).statusCode());
        var presets = call("GET", "/agent-presets", null, cookie, null, null);
        assertEquals(200, presets.statusCode());
        var presetItems = JSON.readTree(presets.body()).path("items");
        assertEquals(10, presetItems.size());
        assertEquals(
                1,
                JSON.readTree(call("GET", "/agents", null, cookie, null, null).body())
                        .path("items")
                        .size(),
                "Browsing presets must not create or grant roles");
        var assist = Map.of("requirements", "Create a helpful assistant", "configuration", config);
        assertEquals(401, call("POST", "/agents/assist", assist, null, null, base()).statusCode());
        assertEquals(
                403, call("POST", "/agents/assist", assist, cookie, null, base()).statusCode());
        assertEquals(
                403,
                call("POST", "/agents/assist", assist, cookie, csrf, "https://foreign.example")
                        .statusCode());
        assertEquals(
                503, call("POST", "/agents/assist", assist, cookie, csrf, base()).statusCode());
        assertEquals(
                config,
                JSON.readTree(call("GET", "/agents/default", null, cookie, null, null).body()));
        assertEquals(401, call("GET", "/agents/limits", null, null, null, null).statusCode());
        assertTrue(
                JSON.readTree(call("GET", "/agents/limits", null, cookie, null, null).body())
                                .path("maxRunTokens")
                                .asInt()
                        > 0);
        var overview = call("GET", "/overview", null, cookie, null, null);
        assertEquals(200, overview.statusCode());
        assertFalse(JSON.readTree(overview.body()).path("authenticationEnabled").asBoolean());
        assertFalse(overview.body().contains(AdminConsoleSecurityTest.KEY));
        assertFalse(overview.body().contains("baseUrl"));
        JsonNode initial =
                JSON.readTree(call("GET", "/agents/default", null, cookie, null, null).body());
        var updated =
                JSON.convertValue(
                        initial,
                        new com.fasterxml.jackson.core.type.TypeReference<
                                Map<String, Object>>() {});
        updated.put("systemPrompt", "Configured through actual HTTP.");
        assertEquals(
                403, call("PUT", "/agents/default", updated, cookie, null, base()).statusCode());
        assertEquals(
                403,
                call("PUT", "/agents/default", updated, cookie, csrf, "https://foreign.example")
                        .statusCode());
        var saved = call("PUT", "/agents/default", updated, cookie, csrf, base());
        assertEquals(200, saved.statusCode());
        assertEquals(1, JSON.readTree(saved.body()).path("revision").asLong());
        assertEquals(
                409, call("PUT", "/agents/default", updated, cookie, csrf, base()).statusCode());
        assertEquals(
                400, call("PUT", "/agents/different", updated, cookie, csrf, base()).statusCode());
        updated.put("id", "custom_agent");
        updated.put("name", "Second Agent");
        updated.put("revision", 0);
        var created = call("POST", "/agents", updated, cookie, csrf, base());
        assertEquals(201, created.statusCode());
        assertEquals(
                2,
                JSON.readTree(call("GET", "/agents", null, cookie, null, null).body())
                        .path("items")
                        .size());
        assertEquals(404, call("GET", "/agents/missing", null, cookie, null, null).statusCode());
        var aclBody =
                Map.of(
                        "agentId",
                        "custom_agent",
                        "clientId",
                        "",
                        "businessTenant",
                        "TenantA",
                        "revision",
                        0,
                        "permissions",
                        List.of(
                                Map.of(
                                        "resource",
                                        "tool:clock_now",
                                        "actions",
                                        List.of("invoke"))));
        assertEquals(
                401,
                call("GET", "/agents/custom_agent/permissions", null, null, null, null)
                        .statusCode());
        assertEquals(
                403,
                call("PUT", "/agents/custom_agent/permissions", aclBody, cookie, null, base())
                        .statusCode());
        assertEquals(
                200,
                call("PUT", "/agents/custom_agent/permissions", aclBody, cookie, csrf, base())
                        .statusCode());
        assertEquals(
                409,
                call("PUT", "/agents/custom_agent/permissions", aclBody, cookie, csrf, base())
                        .statusCode());
        assertEquals(
                0,
                JSON.readTree(
                                call(
                                                "GET",
                                                "/agents/custom_agent/permissions?businessTenant=tenanta",
                                                null,
                                                cookie,
                                                null,
                                                null)
                                        .body())
                        .path("permissions")
                        .size());
        assertEquals(
                1,
                JSON.readTree(
                                call(
                                                "GET",
                                                "/agents/custom_agent/permissions?businessTenant=TenantA",
                                                null,
                                                cookie,
                                                null,
                                                null)
                                        .body())
                        .path("permissions")
                        .size());
        assertEquals(
                1,
                JSON.readTree(call("GET", "/agents/custom_agent", null, cookie, null, null).body())
                        .path("revision")
                        .asLong(),
                "ACL revisions do not modify Agent definitions");

        assertEquals(
                409,
                call(
                                "PUT",
                                "/tenants/tenant/users/user/permissions",
                                Map.of("revision", 0, "permissions", List.of("runs:read")),
                                cookie,
                                csrf,
                                base())
                        .statusCode());
        assertEquals(
                409,
                call(
                                "PUT",
                                "/tenants/tenant/quota",
                                Map.of(
                                        "maxActiveRuns",
                                        1,
                                        "dailyTokens",
                                        100,
                                        "monthlyTokens",
                                        1000),
                                cookie,
                                csrf,
                                base())
                        .statusCode());
        assertEquals(
                409,
                call(
                                "PUT",
                                "/tenants/tenant/resources",
                                Map.of("maxConnections", 1, "maxRunningRuns", 1),
                                cookie,
                                csrf,
                                base())
                        .statusCode());
        assertEquals(
                409,
                call(
                                "PUT",
                                "/tenants/tenant/organization",
                                OrganizationHttpTest.organization("tenant"),
                                cookie,
                                csrf,
                                base())
                        .statusCode());
        assertEquals(
                409,
                call(
                                "PUT",
                                "/tenants/tenant/roles/reader",
                                OrganizationHttpTest.role("reader", 0, List.of("runs:read")),
                                cookie,
                                csrf,
                                base())
                        .statusCode());
        assertEquals(
                409,
                call(
                                "PUT",
                                "/tenants/tenant/members/alice",
                                OrganizationHttpTest.member("alice", "reader"),
                                cookie,
                                csrf,
                                base())
                        .statusCode());
        assertEquals(
                200,
                call("GET", "/tenants?limit=1&offset=0", null, cookie, null, null).statusCode());
        assertEquals(400, call("GET", "/tenants?limit=101", null, cookie, null, null).statusCode());
        var audit = call("GET", "/audit", null, cookie, null, null);
        assertEquals(200, audit.statusCode());
        assertTrue(audit.body().contains("agent_config_created"));
        assertTrue(audit.body().contains("admin:"));
        assertFalse(audit.body().contains("Configured through actual HTTP."));
        var cursorPage = call("GET", "/audit?cursor=&limit=1", null, cookie, null, null);
        assertEquals(200, cursorPage.statusCode());
        String cursor = JSON.readTree(cursorPage.body()).path("nextCursor").asText();
        assertFalse(cursor.isEmpty());
        assertEquals(
                200,
                call("GET", "/audit?limit=1&cursor=" + cursor, null, cookie, null, null)
                        .statusCode());
        assertEquals(
                400,
                call("GET", "/audit?cursor=" + cursor + "&offset=1", null, cookie, null, null)
                        .statusCode());
        assertEquals(
                400, call("GET", "/audit?cursor=invalid", null, cookie, null, null).statusCode());
        assertEquals(204, call("POST", "/logout", null, cookie, csrf, base()).statusCode());
        assertEquals(401, call("GET", "/session", null, cookie, null, null).statusCode());
    }
}
