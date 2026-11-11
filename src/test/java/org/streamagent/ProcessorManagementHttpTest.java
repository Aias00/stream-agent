package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.context.TestConfiguration;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;
import org.streamagent.worker.tools.ToolRegistry;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:processor-management-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.api.enabled=true",
            "agent.api.agent-tasks-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.tools.enabled=true",
            "agent.tools.allowed=math_calculate",
            "agent.execution.processors.allowed=context.static@1,model.output-limit@1,result.required-fields@1,fixture.preview@1"
        })
@Import(ProcessorManagementHttpTest.Extension.class)
class ProcessorManagementHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger EXECUTIONS = new AtomicInteger();

    @TestConfiguration
    static class Extension {
        @Bean
        LifecycleProcessor.ContextContributor previewProcessor() {
            return new LifecycleProcessor.ContextContributor() {
                public Descriptor descriptor() {
                    return new Descriptor("fixture.preview", "1", ProcessorPlan.Kind.CONTEXT);
                }

                public String description() {
                    return "Test processor with a server-validated JSON configuration.";
                }

                public void validate(JsonNode config) {
                    if (config.size() != 1 || !config.path("text").isTextual())
                        throw new IllegalArgumentException("text required");
                }

                public List<String> contribute(ExecutionContext context, JsonNode config) {
                    EXECUTIONS.incrementAndGet();
                    throw new AssertionError("administration must never execute processors");
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired JdbcTemplate db;
    @Autowired ToolRegistry tools;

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

    int count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    @Test
    void catalogAndReadOnlyPreflightUseAdminAuthenticationAndCsrfWithoutCreatingWork()
            throws Exception {
        EXECUTIONS.set(0);
        assertEquals(
                401, call("GET", "/execution-processors", null, null, null, null).statusCode());
        var login =
                call(
                        "POST",
                        "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        null,
                        null,
                        base());
        assertEquals(200, login.statusCode(), login.body());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var directory = call("GET", "/execution-processors", null, cookie, null, null);
        assertEquals(200, directory.statusCode(), directory.body());
        assertTrue(directory.headers().firstValue("cache-control").orElse("").contains("no-store"));
        var catalog = JSON.readTree(directory.body());
        assertTrue(catalog.path("nextCursor").isNull());
        assertEquals(4, catalog.path("items").size());
        var first = catalog.path("items").get(0);
        assertEquals("context.static", first.path("id").asText());
        assertEquals("1", first.path("version").asText());
        assertEquals("CONTEXT", first.path("kind").asText());
        assertFalse(first.path("description").asText().isBlank());
        assertEquals("object", first.path("configSchema").path("type").asText());
        var external = catalog.path("items").get(1);
        assertEquals("fixture.preview", external.path("id").asText());
        assertTrue(external.path("configSchema").isNull());
        assertFalse(directory.body().contains(AdminConsoleSecurityTest.KEY));
        assertFalse(directory.body().contains("tool.deny"));
        assertFalse(directory.body().contains("org.streamagent"));
        var config =
                JSON.readTree(call("GET", "/agents/default", null, cookie, null, null).body())
                        .deepCopy();
        var object = (com.fasterxml.jackson.databind.node.ObjectNode) config;
        object.put("id", "preview-http")
                .put("name", "Preview HTTP")
                .put("revision", 0)
                .put("historyTurns", 0);
        object.remove("allowedTools");
        object.set("tools", JSON.createArrayNode());
        object.set(
                "processors",
                JSON.valueToTree(
                        Map.of(
                                "bindings",
                                List.of(
                                        Map.of(
                                                "kind",
                                                "CONTEXT",
                                                "id",
                                                "fixture.preview",
                                                "version",
                                                "1",
                                                "config",
                                                Map.of("text", "PRIVATE_PREVIEW_INPUT"))))));
        int agents = count("agent_runtime_config"),
                audit = count("agent_admin_audit"),
                runs = count("agent_run"),
                sessions = count("agent_session");
        assertEquals(
                401, call("POST", "/agents/validate", config, null, null, base()).statusCode());
        assertEquals(
                403, call("POST", "/agents/validate", config, cookie, null, base()).statusCode());
        assertEquals(
                403,
                call("POST", "/agents/validate", config, cookie, csrf, "https://foreign.example")
                        .statusCode());
        var preview = call("POST", "/agents/validate", config, cookie, csrf, base());
        assertEquals(200, preview.statusCode(), preview.body());
        var result = JSON.readTree(preview.body());
        assertEquals("preview-http", result.path("agentId").asText());
        assertEquals(0, result.path("revision").asLong());
        assertEquals(1, result.path("processorCount").asInt());
        assertTrue(result.path("processorPlanSha256").asText().matches("[a-f0-9]{64}"));
        assertFalse(preview.body().contains("PRIVATE_PREVIEW_INPUT"));
        assertEquals(agents, count("agent_runtime_config"));
        assertEquals(audit, count("agent_admin_audit"));
        assertEquals(runs, count("agent_run"));
        assertEquals(sessions, count("agent_session"));
        assertEquals(0, EXECUTIONS.get());
        var invalid = config.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode)
                        invalid.path("processors").path("bindings").get(0))
                .put("version", "missing");
        assertEquals(
                400, call("POST", "/agents/validate", invalid, cookie, csrf, base()).statusCode());
        assertEquals(agents, count("agent_runtime_config"));
        var created = call("POST", "/agents", config, cookie, csrf, base());
        assertEquals(201, created.statusCode(), created.body());
        assertEquals(
                409,
                call("POST", "/agents/validate", config, cookie, csrf, base()).statusCode(),
                "preflight checks the current revision");
        var saved = JSON.readTree(created.body());
        assertEquals(
                200, call("POST", "/agents/validate", saved, cookie, csrf, base()).statusCode());
        assertEquals(0, EXECUTIONS.get());
        assertEquals(runs, count("agent_run"));
        assertEquals(sessions, count("agent_session"));
    }

    Map<String, Integer> publicationFacts() {
        var facts = new LinkedHashMap<String, Integer>();
        for (String table :
                List.of(
                        "agent_api_capability",
                        "agent_api_client",
                        "agent_execution_grant",
                        "agent_api_task",
                        "agent_run",
                        "agent_session",
                        "agent_admin_audit")) facts.put(table, count(table));
        return facts;
    }

    @Test
    void publicationPreflightEnforcesCsrfAgentRevisionAndSchemaCompatibilityForBothProtocols()
            throws Exception {
        EXECUTIONS.set(0);
        var login =
                call(
                        "POST",
                        "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        null,
                        null,
                        base());
        assertEquals(200, login.statusCode(), login.body());
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        for (int protocol : List.of(1, 2)) {
            String id = "publish-http-" + protocol,
                    route =
                            protocol == 1
                                    ? "/integrations/capabilities"
                                    : "/integrations/agent-capabilities";
            var draft =
                    (com.fasterxml.jackson.databind.node.ObjectNode)
                            JSON.readTree(
                                    call("GET", "/agents/default", null, cookie, null, null)
                                            .body());
            draft.put("id", id).put("name", id).put("revision", 0).put("historyTurns", 0);
            draft.remove("allowedTools");
            draft.set(
                    "tools",
                    JSON.valueToTree(
                            protocol == 1
                                    ? List.of()
                                    : List.of(Map.of("ref", "math_calculate@1"))));
            draft.set(
                    "processors",
                    JSON.valueToTree(
                            Map.of(
                                    "bindings",
                                    List.of(
                                            Map.of(
                                                    "kind",
                                                    "CONTEXT",
                                                    "id",
                                                    "fixture.preview",
                                                    "version",
                                                    "1",
                                                    "config",
                                                    Map.of(
                                                            "text",
                                                            "PRIVATE_PUBLICATION_PREVIEW"))))));
            var created = call("POST", "/agents", draft, cookie, csrf, base());
            assertEquals(201, created.statusCode(), created.body());
            var source =
                    (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(created.body());
            long revision = source.path("revision").asLong();
            var capability =
                    new ApiAccess.Capability(
                            id,
                            "1",
                            id,
                            ApiAgentTaskAccessTest.INPUT,
                            ApiAgentTaskAccessTest.OUTPUT,
                            120);
            var policy =
                    new AgentTaskPolicy(
                            List.of(
                                    AgentTaskToolPolicyTest.contract(
                                            tools.snapshot().get("math_calculate"))));
            Object body =
                    protocol == 1
                            ? capability
                            : Map.of("capability", capability, "agentTaskPolicy", policy);
            String previewPath = route + "/validate?expectedAgentRevision=" + revision;
            var before = publicationFacts();
            assertEquals(401, call("POST", previewPath, body, null, null, base()).statusCode());
            assertEquals(403, call("POST", previewPath, body, cookie, null, base()).statusCode());
            assertEquals(
                    403,
                    call("POST", previewPath, body, cookie, csrf, "https://foreign.example")
                            .statusCode());
            var preview = call("POST", previewPath, body, cookie, csrf, base());
            assertEquals(200, preview.statusCode(), preview.body());
            var check = JSON.readTree(preview.body());
            assertEquals(id, check.path("agentId").asText());
            assertEquals(revision, check.path("agentRevision").asLong());
            assertEquals(protocol, check.path("protocolVersion").asInt());
            assertEquals(1, check.path("processorCount").asInt());
            assertTrue(check.path("processorPlanSha256").asText().matches("[a-f0-9]{64}"));
            assertFalse(preview.body().contains("PRIVATE_PUBLICATION_PREVIEW"));
            assertEquals(before, publicationFacts());
            assertEquals(0, EXECUTIONS.get());
            source.put("name", "Changed after publication preview");
            var changed = call("PUT", "/agents/" + id, source, cookie, csrf, base());
            assertEquals(200, changed.statusCode(), changed.body());
            source = (com.fasterxml.jackson.databind.node.ObjectNode) JSON.readTree(changed.body());
            long current = source.path("revision").asLong();
            var afterEdit = publicationFacts();
            for (String path : List.of(previewPath, route + "?expectedAgentRevision=" + revision)) {
                var conflict = call("POST", path, body, cookie, csrf, base());
                assertEquals(409, conflict.statusCode(), conflict.body());
                assertTrue(conflict.body().contains("AGENT_REVISION_CONFLICT"));
                assertEquals(afterEdit, publicationFacts());
            }
            var published =
                    call(
                            "POST",
                            route + "?expectedAgentRevision=" + current,
                            body,
                            cookie,
                            csrf,
                            base());
            assertEquals(200, published.statusCode(), published.body());
            assertEquals(
                    current,
                    JSON.readTree(published.body()).path("agent").path("revision").asLong());
            assertFalse(published.body().contains("expectedAgentRevision"));
            assertFalse(
                    db.queryForObject(
                                    "SELECT definition_json FROM agent_api_capability WHERE"
                                            + " capability_id=? AND version='1'",
                                    String.class,
                                    id)
                            .contains("expectedAgentRevision"));
            source.set(
                    "processors",
                    JSON.valueToTree(
                            Map.of(
                                    "bindings",
                                    List.of(
                                            Map.of(
                                                    "kind",
                                                    "RESULT",
                                                    "id",
                                                    "result.required-fields",
                                                    "version",
                                                    "1",
                                                    "config",
                                                    Map.of("fields", List.of("approved")))))));
            var stricter = call("PUT", "/agents/" + id, source, cookie, csrf, base());
            assertEquals(200, stricter.statusCode(), stricter.body());
            long strictRevision = JSON.readTree(stricter.body()).path("revision").asLong();
            var incompatible =
                    new ApiAccess.Capability(
                            id, "2", id, capability.inputSchema(), capability.resultSchema(), 120);
            Object invalid =
                    protocol == 1
                            ? incompatible
                            : Map.of("capability", incompatible, "agentTaskPolicy", policy);
            var beforeReject = publicationFacts();
            for (String path :
                    List.of(
                            route + "/validate?expectedAgentRevision=" + strictRevision,
                            route + "?expectedAgentRevision=" + strictRevision)) {
                var rejected = call("POST", path, invalid, cookie, csrf, base());
                assertEquals(422, rejected.statusCode(), rejected.body());
                assertTrue(rejected.body().contains("PROCESSOR_PUBLICATION_INCOMPATIBLE"));
                assertEquals(beforeReject, publicationFacts());
            }
            assertEquals(0, EXECUTIONS.get());
        }
    }
}
