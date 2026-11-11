package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:execution-governance-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.routing.enabled=true",
            "agent.api.enabled=true",
            "agent.api.executions-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.models.mode=compatible",
            "agent.models.chat-model=governance-fixture",
            "agent.models.api-key=fixture-key"
        })
class ExecutionGovernanceHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger CALLS = new AtomicInteger();
    static final reactor.netty.DisposableServer MODEL =
            reactor.netty.http.server.HttpServer.create()
                    .host("127.0.0.1")
                    .port(0)
                    .route(
                            routes ->
                                    routes.post(
                                            "/v1/chat/completions",
                                            (request, response) ->
                                                    request.receive()
                                                            .aggregate()
                                                            .asString()
                                                            .flatMapMany(
                                                                    body -> {
                                                                        CALLS.incrementAndGet();
                                                                        try {
                                                                            return response.header(
                                                                                            "Content-Type",
                                                                                            "text/event-stream")
                                                                                    .sendString(
                                                                                            reactor
                                                                                                    .core
                                                                                                    .publisher
                                                                                                    .Flux
                                                                                                    .just(
                                                                                                            "data:"
                                                                                                                + " "
                                                                                                                    + JSON
                                                                                                                            .writeValueAsString(
                                                                                                                                    Map
                                                                                                                                            .of(
                                                                                                                                                    "choices",
                                                                                                                                                    List
                                                                                                                                                            .of(
                                                                                                                                                                    Map
                                                                                                                                                                            .of(
                                                                                                                                                                                    "delta",
                                                                                                                                                                                    Map
                                                                                                                                                                                            .of(
                                                                                                                                                                                                    "content",
                                                                                                                                                                                                    "{\"answer\":\"generated\"}")))))
                                                                                                                    + "\n\n",
                                                                                                            "data:"
                                                                                                                + " [DONE]\n\n"));
                                                                        } catch (
                                                                                Exception failure) {
                                                                            throw new IllegalStateException(
                                                                                    failure);
                                                                        }
                                                                    })))
                    .bindNow();

    @DynamicPropertySource
    static void model(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + MODEL.port() + "/v1");
    }

    @AfterAll
    static void closeModel() {
        MODEL.disposeNow();
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired JdbcTemplate db;

    record Login(String cookie, String csrf) {}

    String base() {
        return "http://127.0.0.1:" + port;
    }

    HttpResponse<String> admin(String method, String path, Object body, Login login, String origin)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(base() + "/api/admin/console" + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json");
        if (login != null) {
            request.header("Cookie", login.cookie());
            if (login.csrf() != null) request.header("X-CSRF-Token", login.csrf());
        }
        if (origin != null) request.header("Origin", origin);
        request.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(
                                body instanceof String raw ? raw : JSON.writeValueAsString(body)));
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    Login login() throws Exception {
        var response =
                admin("POST", "/login", Map.of("key", AdminConsoleSecurityTest.KEY), null, base());
        assertEquals(200, response.statusCode(), response.body());
        return new Login(
                response.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                JSON.readTree(response.body()).path("csrfToken").asText());
    }

    JsonNode ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    int count(String table) {
        return db.queryForObject("SELECT COUNT(*) FROM " + table, Integer.class);
    }

    Map<String, Object> publication(String id, String version) throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        id,
                        0,
                        id,
                        "PRIVATE_GOVERNANCE_PROMPT: Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "test");
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
        access.register(new ApiAccess.Capability(id, "1", id, input, output, 120), "test");
        return Map.of(
                "id",
                id,
                "version",
                version,
                "mode",
                "SINGLE_AGENT",
                "inputSchema",
                input,
                "resultSchema",
                output,
                "limits",
                Map.of("maxTokens", 64000, "deadlineSeconds", 120, "maxParallel", 1, "maxSteps", 1),
                "single",
                Map.of("capability", Map.of("id", id, "version", "1")));
    }

    @Test
    void persistedDraftsRequireAdminCsrfAndStrictCommandsAndPublicationIsReplayable()
            throws Exception {
        var login = login();
        String id = UUID.randomUUID().toString(), path = "/integrations/execution-drafts/" + id;
        var value = publication("governed-draft", "1");
        int runs = count("agent_run"), definitions = count("agent_execution_definition");
        assertEquals(401, admin("GET", path, null, null, null).statusCode());
        assertEquals(
                403,
                admin(
                                "PUT",
                                path,
                                Map.of("expectedRevision", 0, "publication", value),
                                new Login(login.cookie(), null),
                                base())
                        .statusCode());
        assertEquals(
                403,
                admin(
                                "PUT",
                                path,
                                Map.of("expectedRevision", 0, "publication", value),
                                login,
                                "https://foreign.example")
                        .statusCode());
        assertEquals(404, admin("GET", path, null, login, null).statusCode());
        for (String invalid :
                List.of(
                        "{} {}",
                        "{\"expectedRevision\":0,\"expectedRevision\":0,\"publication\":{}}",
                        "{\"expectedRevision\":\"0\",\"publication\":{}}",
                        "{\"expectedRevision\":0,\"publication\":{},\"actor\":\"forged\"}"))
            assertEquals(400, admin("PUT", path, invalid, login, base()).statusCode());
        var saved =
                ok(
                        admin(
                                "PUT",
                                path,
                                Map.of(
                                        "expectedRevision",
                                        0,
                                        "publication",
                                        Map.of("id", "unfinished")),
                                login,
                                base()));
        assertEquals(1, saved.path("revision").asLong());
        assertEquals("DRAFT", saved.path("status").asText());
        assertEquals(
                400,
                admin("POST", path + "/preflight", Map.of("expectedRevision", 1), login, base())
                        .statusCode());
        assertEquals(definitions, count("agent_execution_definition"));
        saved =
                ok(
                        admin(
                                "PUT",
                                path,
                                Map.of("expectedRevision", 1, "publication", value),
                                login,
                                base()));
        assertEquals(2, saved.path("revision").asLong());
        assertEquals(
                409,
                admin(
                                "PUT",
                                path,
                                Map.of("expectedRevision", 1, "publication", Map.of()),
                                login,
                                base())
                        .statusCode());
        int audit = count("agent_admin_audit");
        var preview =
                ok(
                        admin(
                                "POST",
                                path + "/preflight",
                                Map.of("expectedRevision", 2),
                                login,
                                base()));
        assertEquals(audit, count("agent_admin_audit"));
        assertEquals(definitions, count("agent_execution_definition"));
        assertEquals(runs, count("agent_run"));
        assertEquals(
                403,
                admin(
                                "POST",
                                path + "/publish",
                                Map.of(
                                        "expectedRevision",
                                        2,
                                        "definitionHash",
                                        preview.path("definitionHash").asText()),
                                new Login(login.cookie(), null),
                                base())
                        .statusCode());
        assertEquals(
                409,
                admin(
                                "POST",
                                path + "/publish",
                                Map.of("expectedRevision", 2, "definitionHash", "0".repeat(64)),
                                login,
                                base())
                        .statusCode());
        var command =
                Map.of(
                        "expectedRevision",
                        2,
                        "definitionHash",
                        preview.path("definitionHash").asText());
        var published = ok(admin("POST", path + "/publish", command, login, base()));
        assertEquals("PUBLISHED", published.path("status").asText());
        assertEquals(3, published.path("revision").asLong());
        assertEquals(published, ok(admin("POST", path + "/publish", command, login, base())));
        assertEquals(definitions + 1, count("agent_execution_definition"));
        assertEquals(
                409,
                admin(
                                "PUT",
                                path,
                                Map.of("expectedRevision", 3, "publication", value),
                                login,
                                base())
                        .statusCode());
        var clone = new LinkedHashMap<>(value);
        clone.put("version", "2");
        String clonePath = "/integrations/execution-drafts/" + UUID.randomUUID();
        ok(
                admin(
                        "PUT",
                        clonePath,
                        Map.of("expectedRevision", 0, "publication", clone),
                        login,
                        base()));
        var changes = ok(admin("GET", clonePath + "/diff?baseVersion=1", null, login, null));
        assertTrue(changes.path("changes").toString().contains("/version"));
        assertFalse(changes.path("truncated").asBoolean());
        var listResponse =
                admin("GET", "/integrations/execution-drafts?limit=1", null, login, null);
        var list = ok(listResponse);
        assertEquals(1, list.path("items").size());
        assertFalse(list.path("items").get(0).has("publication"));
        assertTrue(
                listResponse.headers().firstValue("cache-control").orElse("").contains("no-store"));
        assertEquals(
                "ARCHIVED",
                ok(admin(
                                "POST",
                                clonePath + "/archive",
                                Map.of("expectedRevision", 1),
                                login,
                                base()))
                        .path("status")
                        .asText());
        assertEquals(runs, count("agent_run"));
        assertFalse(
                db.queryForList("SELECT details_json FROM agent_admin_audit", String.class)
                        .toString()
                        .contains("PRIVATE_GOVERNANCE_PROMPT"));
    }

    HttpResponse<String> api(
            String method, String path, String key, String idempotency, Object body)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(base() + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Content-Type", "application/json");
        if (key != null) request.header("X-API-Key", key);
        if (idempotency != null) request.header("Idempotency-Key", idempotency);
        request.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return HttpClient.newHttpClient()
                .send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    String submit(String key, String idempotency, Map<String, Object> body, String version)
            throws Exception {
        var response = api("POST", "/api/v3/tasks", key, idempotency, body);
        assertEquals(202, response.statusCode(), response.body());
        var task = JSON.readTree(response.body());
        assertEquals(version, task.path("capability_version").asText());
        return task.path("id").asText();
    }

    void completed(String key, String id) throws Exception {
        long until = System.nanoTime() + Duration.ofSeconds(10).toNanos();
        JsonNode task = null;
        while (System.nanoTime() < until) {
            task = ok(api("GET", "/api/v3/tasks/" + id, key, null, null));
            if (task.path("status").asText().equals("COMPLETED")) break;
            Thread.sleep(20);
        }
        assertNotNull(task);
        assertEquals("COMPLETED", task.path("status").asText(), task.toString());
        assertEquals(
                "generated",
                ok(api("GET", "/api/v3/tasks/" + id + "/result", key, null, null))
                        .path("data")
                        .path("answer")
                        .asText());
    }

    @Test
    void businessBindingSwitchAndRollbackResolveOnceAndPreserveAcceptedWork() throws Exception {
        var login = login();
        String client = "governed-client", capability = "governed-live";
        var first = publication(capability, "1");
        var second = new LinkedHashMap<>(first);
        second.put("version", "2");
        for (var value : List.of(first, second)) {
            String path = "/integrations/execution-drafts/" + UUID.randomUUID();
            ok(
                    admin(
                            "PUT",
                            path,
                            Map.of("expectedRevision", 0, "publication", value),
                            login,
                            base()));
            var preview =
                    ok(
                            admin(
                                    "POST",
                                    path + "/preflight",
                                    Map.of("expectedRevision", 1),
                                    login,
                                    base()));
            ok(
                    admin(
                            "POST",
                            path + "/publish",
                            Map.of(
                                    "expectedRevision",
                                    1,
                                    "definitionHash",
                                    preview.path("definitionHash").asText()),
                            login,
                            base()));
        }
        access.save(
                new ApiAccess.Client(
                        client,
                        client,
                        "test",
                        true,
                        0,
                        Set.of(capability + "@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test");
        String key =
                access.issue(
                                client,
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "test")
                        .apiKey();
        String path = "/integrations/clients/" + client + "/execution-bindings/stable";
        assertEquals(
                403,
                admin(
                                "PUT",
                                path,
                                Map.of(
                                        "expectedRevision",
                                        0,
                                        "capabilityId",
                                        capability,
                                        "capabilityVersion",
                                        "1",
                                        "enabled",
                                        true),
                                login,
                                base())
                        .statusCode());
        ok(
                admin(
                        "PUT",
                        "/integrations/clients/" + client + "/execution-grants",
                        Map.of(
                                "expectedRevision",
                                0,
                                "grants",
                                List.of(capability + "@1", capability + "@2")),
                        login,
                        base()));
        ok(
                admin(
                        "PUT",
                        path,
                        Map.of(
                                "expectedRevision",
                                0,
                                "capabilityId",
                                capability,
                                "capabilityVersion",
                                "1",
                                "enabled",
                                true),
                        login,
                        base()));
        var directory = ok(api("GET", "/api/v3/bindings", key, null, null));
        assertEquals("stable", directory.path("items").get(0).path("name").asText());
        assertFalse(directory.toString().contains("PRIVATE_GOVERNANCE_PROMPT"));
        var input =
                Map.<String, Object>of(
                        "capability_binding", "stable", "input", Map.of("text", "hello"));
        String original = submit(key, "first", input, "1");
        completed(key, original);
        ok(
                admin(
                        "PUT",
                        path,
                        Map.of(
                                "expectedRevision",
                                1,
                                "capabilityId",
                                capability,
                                "capabilityVersion",
                                "2",
                                "enabled",
                                true),
                        login,
                        base()));
        assertEquals(original, submit(key, "first", input, "1"));
        String changed = submit(key, "second", input, "2");
        completed(key, changed);
        assertEquals(
                409,
                admin(
                                "PUT",
                                path,
                                Map.of(
                                        "expectedRevision",
                                        1,
                                        "capabilityId",
                                        capability,
                                        "capabilityVersion",
                                        "1",
                                        "enabled",
                                        true),
                                login,
                                base())
                        .statusCode());
        ok(
                admin(
                        "PUT",
                        path,
                        Map.of(
                                "expectedRevision",
                                2,
                                "capabilityId",
                                capability,
                                "capabilityVersion",
                                "1",
                                "enabled",
                                true),
                        login,
                        base()));
        String rolledBack = submit(key, "third", input, "1");
        completed(key, rolledBack);
        assertNotEquals(original, rolledBack);
        assertEquals(
                "2",
                ok(api("GET", "/api/v3/tasks/" + changed, key, null, null))
                        .path("capability_version")
                        .asText());
        assertEquals(
                3, ok(admin("GET", path + "/history", null, login, null)).path("items").size());
        var ambiguous = new LinkedHashMap<>(input);
        ambiguous.put("capability_id", capability);
        ambiguous.put("capability_version", "1");
        assertEquals(400, api("POST", "/api/v3/tasks", key, "ambiguous", ambiguous).statusCode());
        ok(
                admin(
                        "PUT",
                        path,
                        Map.of(
                                "expectedRevision",
                                3,
                                "capabilityId",
                                capability,
                                "capabilityVersion",
                                "1",
                                "enabled",
                                false),
                        login,
                        base()));
        assertEquals(original, submit(key, "first", input, "1"));
        assertEquals(0, ok(api("GET", "/api/v3/bindings", key, null, null)).path("items").size());
        assertNotEquals(202, api("POST", "/api/v3/tasks", key, "disabled", input).statusCode());
    }

    @Test
    void routingAdministrationEnforcesCsrfAndCanPreviewWithoutAnyExecution() throws Exception {
        var login = login();
        String client = "routing-admin-client", capability = "routing-admin-cap";
        var value = publication(capability, "1");
        ok(admin("POST", "/integrations/execution-definitions", value, login, base()));
        access.save(
                new ApiAccess.Client(
                        client,
                        client,
                        "test",
                        true,
                        0,
                        Set.of(capability + "@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        var issued =
                access.issue(
                        client,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "fixture");
        String root = "/integrations/clients/" + client + "/routing";
        var policy =
                Map.of(
                        "id",
                        "rules",
                        "version",
                        "1",
                        "rules",
                        List.of(
                                Map.of(
                                        "id",
                                        "command",
                                        "priority",
                                        100,
                                        "all",
                                        List.of(
                                                Map.of(
                                                        "pointer",
                                                        "/text",
                                                        "operator",
                                                        "COMMAND",
                                                        "value",
                                                        "/answer")),
                                        "target",
                                        Map.of("id", capability, "version", "1"))));
        assertEquals(401, admin("GET", root + "/policies", null, null, null).statusCode());
        assertEquals(
                403,
                admin("POST", root + "/policies", policy, new Login(login.cookie(), null), base())
                        .statusCode());
        assertEquals(
                403,
                admin("POST", root + "/policies", policy, login, "https://foreign.example")
                        .statusCode());
        assertEquals(403, admin("POST", root + "/policies", policy, login, base()).statusCode());
        ok(
                admin(
                        "PUT",
                        "/integrations/clients/" + client + "/execution-grants",
                        Map.of("expectedRevision", 0, "grants", List.of(capability + "@1")),
                        login,
                        base()));
        int runs = count("agent_run"),
                parents = count("agent_api_workflow"),
                modelCalls = CALLS.get();
        var published = ok(admin("POST", root + "/policies", policy, login, base()));
        assertEquals("rules", published.path("policy").path("id").asText());
        assertEquals(published, ok(admin("POST", root + "/policies", policy, login, base())));
        ok(
                admin(
                        "PUT",
                        root + "/binding",
                        Map.of(
                                "revision",
                                0,
                                "policyId",
                                "rules",
                                "policyVersion",
                                "1",
                                "mode",
                                "ACTIVE"),
                        login,
                        base()));
        assertEquals(
                409,
                admin(
                                "PUT",
                                root + "/binding",
                                Map.of(
                                        "revision",
                                        0,
                                        "policyId",
                                        "rules",
                                        "policyVersion",
                                        "1",
                                        "mode",
                                        "SHADOW"),
                                login,
                                base())
                        .statusCode());
        var preview =
                ok(
                        admin(
                                "POST",
                                root + "/preview",
                                Map.of(
                                        "keyId",
                                        issued.credential().id(),
                                        "request",
                                        Map.of("text", "/answer hello")),
                                login,
                                base()));
        assertEquals("SELECTED", preview.path("decision").path("outcome").asText());
        assertEquals(runs, count("agent_run"));
        assertEquals(parents, count("agent_api_workflow"));
        assertEquals(modelCalls, CALLS.get());
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_route_decision WHERE client_id=?",
                        Integer.class,
                        client));
        assertEquals(
                "rules",
                ok(admin("GET", root + "/policies", null, login, null))
                        .path("items")
                        .get(0)
                        .path("policy_id")
                        .asText());
        assertEquals(
                1,
                ok(admin("GET", root + "/binding/history", null, login, null))
                        .path("items")
                        .size());
        assertFalse(
                db.queryForList("SELECT details_json FROM agent_admin_audit", String.class)
                        .toString()
                        .contains("PRIVATE_GOVERNANCE_PROMPT"));
    }
}
