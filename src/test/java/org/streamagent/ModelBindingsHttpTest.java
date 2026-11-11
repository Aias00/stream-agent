package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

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
            "spring.datasource.url=jdbc:h2:mem:model-bindings-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY
        })
class ModelBindingsHttpTest {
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
    void modelBindingsAreManagedAndSelectedWithoutApplicationApis() throws Exception {
        assertEquals(401, call("GET", "/model-bindings", null, null, null, null).statusCode());
        var login =
                call(
                        "POST",
                        "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        null,
                        null,
                        base());
        assertEquals(200, login.statusCode());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var model =
                Map.of(
                        "id",
                        "native-fast",
                        "revision",
                        0,
                        "name",
                        "Native fast",
                        "enabled",
                        true,
                        "route",
                        "default",
                        "model",
                        "small-model");
        assertEquals(
                403,
                call("PUT", "/model-bindings/native-fast", model, cookie, null, base())
                        .statusCode());
        assertEquals(
                403,
                call(
                                "PUT",
                                "/model-bindings/native-fast",
                                model,
                                cookie,
                                csrf,
                                "https://foreign.example")
                        .statusCode());
        var saved = call("PUT", "/model-bindings/native-fast", model, cookie, csrf, base());
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals(1, JSON.readTree(saved.body()).path("revision").asLong());
        var catalog = call("GET", "/model-bindings", null, cookie, null, null);
        assertEquals(200, catalog.statusCode());
        assertTrue(catalog.body().contains("small-model"));
        assertFalse(catalog.body().contains("apiKey"));
        assertFalse(catalog.body().contains("baseUrl"));
        var current =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        JSON.readTree(
                                call("GET", "/agents/default", null, cookie, null, null).body());
        current.put("modelBindingId", "missing-model");
        assertEquals(
                404, call("PUT", "/agents/default", current, cookie, csrf, base()).statusCode());
        current.put("modelBindingId", "native-fast");
        var configured = call("PUT", "/agents/default", current, cookie, csrf, base());
        assertEquals(200, configured.statusCode(), configured.body());
        var next =
                (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(configured.body());
        assertEquals("native-fast", next.path("modelBindingId").asText());
        next.putNull("modelBindingId");
        var defaults = call("PUT", "/agents/default", next, cookie, csrf, base());
        assertEquals(200, defaults.statusCode(), defaults.body());
        assertFalse(JSON.readTree(defaults.body()).has("modelBindingId"));
        assertEquals(204, call("POST", "/logout", null, cookie, csrf, base()).statusCode());
    }

    @Test
    void providerBindingsExposeProviderIdentityAndRejectRequestSuppliedEndpoints()
            throws Exception {
        assertEquals(401, call("GET", "/providers", null, null, null, null).statusCode());
        var login =
                call(
                        "POST",
                        "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        null,
                        null,
                        base());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var providers = call("GET", "/providers", null, cookie, null, null);
        assertEquals(200, providers.statusCode());
        assertFalse(providers.body().contains("apiKey"));
        assertFalse(providers.body().contains("baseUrl"));
        assertEquals(
                "default",
                JSON.readTree(providers.body()).path("items").get(0).path("id").asText());
        var binding =
                Map.of(
                        "id",
                        "provider-choice",
                        "revision",
                        0,
                        "name",
                        "Provider choice",
                        "enabled",
                        true,
                        "providerId",
                        "default",
                        "model",
                        "shared-model");
        assertEquals(
                403,
                call("PUT", "/provider-bindings/provider-choice", binding, cookie, null, base())
                        .statusCode());
        var arbitrary = new LinkedHashMap<String, Object>(binding);
        arbitrary.put("baseUrl", "https://untrusted.invalid");
        assertEquals(
                400,
                call("PUT", "/provider-bindings/provider-choice", arbitrary, cookie, csrf, base())
                        .statusCode());
        var saved =
                call("PUT", "/provider-bindings/provider-choice", binding, cookie, csrf, base());
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals("default", JSON.readTree(saved.body()).path("providerId").asText());
        assertFalse(JSON.readTree(saved.body()).has("route"));
        assertEquals(
                409,
                call("PUT", "/provider-bindings/provider-choice", binding, cookie, csrf, base())
                        .statusCode());
        var draft =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        JSON.readTree(
                                call("GET", "/agents/default", null, cookie, null, null).body());
        draft.put("providerBindingId", "provider-choice");
        draft.remove("modelBindingId");
        var configured = call("PUT", "/agents/default", draft, cookie, csrf, base());
        assertEquals(200, configured.statusCode(), configured.body());
        var next =
                (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(configured.body());
        assertEquals("provider-choice", next.path("providerBindingId").asText());
        assertFalse(next.has("modelBindingId"));
        next.putNull("providerBindingId");
        assertEquals(200, call("PUT", "/agents/default", next, cookie, csrf, base()).statusCode());
        assertEquals(204, call("POST", "/logout", null, cookie, csrf, base()).statusCode());
    }
}
