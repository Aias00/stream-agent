package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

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
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** Public HTTP delegation, actual human-node continuation, and protected administration. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:delegations-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.api.enabled=true",
            "agent.api.executions-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.login.enabled=false",
            "agent.models.mode=compatible",
            "agent.models.chat-model=delegation-fixture",
            "agent.models.api-key=fixture-key",
            "agent.tools.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.models.tts-enabled=false",
            "management.otlp.tracing.export.enabled=false"
        })
class DelegationsHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> MODEL_REQUESTS = new CopyOnWriteArrayList<>();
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
                                                                        MODEL_REQUESTS.add(body);
                                                                        return response.header(
                                                                                        "Content-Type",
                                                                                        "text/event-stream")
                                                                                .sendString(
                                                                                        reactor.core
                                                                                                .publisher
                                                                                                .Flux
                                                                                                .just(
                                                                                                        "data:"
                                                                                                            + " {\"choices\":[{\"delta\":{\"content\":\"{\\\"answer\\\":\\\"ok\\\"}\"}}]}\n\n",
                                                                                                        "data:"
                                                                                                            + " [DONE]\n\n"));
                                                                    })))
                    .bindNow();
    static final Path CATALOG = catalog();

    static Path catalog() {
        try {
            var path = Files.createTempFile("delegation-http-catalog-", ".json");
            Files.writeString(
                    path,
                    "{\"connectors\":[{\"id\":\"food\",\"endpoint\":\"https://private-food.invalid/api\",\"credentials\":{\"food-secret\":\"PRIVATE_FOOD_TOKEN_ENV\"},\"operations\":[\"menu:read\"]}]}");
            return path;
        } catch (Exception failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + MODEL.port() + "/v1");
        registry.add("agent.api.connection-catalog", CATALOG::toString);
        registry.add("PRIVATE_FOOD_TOKEN_ENV", () -> "PRIVATE_HTTP_TOKEN");
    }

    @AfterAll
    static void close() throws Exception {
        MODEL.disposeNow();
        Files.deleteIfExists(CATALOG);
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ExecutionDefinitions definitions;
    @Autowired ApplicationDelegations delegations;
    @Autowired JdbcTemplate db;

    record Fixture(String id, ApiAccess.Issued key) {}

    String base() {
        return "http://127.0.0.1:" + port;
    }

    JsonNode schema(String property) {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(property, Map.of("type", "string", "maxLength", 1000)),
                        "required",
                        List.of(property),
                        "additionalProperties",
                        false));
    }

    Fixture fixture() {
        String id = "delegation-" + UUID.randomUUID().toString().substring(0, 8);
        var input = schema("text");
        var output = schema("answer");
        agents.create(
                new AgentConfiguration.Configuration(
                        id,
                        0,
                        id,
                        "Return JSON.",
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
        access.register(new ApiAccess.Capability(id, "1", id, input, output, 120), "test");
        var human =
                new WorkflowPlan.Node(
                        "human",
                        null,
                        null,
                        JSON.valueToTree(Map.of("text", "review")),
                        List.of(),
                        List.of(),
                        null,
                        null,
                        null,
                        new WorkflowPlan.HumanInput("Review", input, 3600));
        var model =
                new WorkflowPlan.Node(
                        "model",
                        id,
                        "1",
                        JSON.createObjectNode(),
                        List.of(),
                        List.of(new WorkflowPlan.Binding("text", "human", "/text")));
        definitions.register(
                new ExecutionDefinitions.Publication(
                        id,
                        "1",
                        ExecutionDefinitions.Mode.WORKFLOW,
                        input,
                        output,
                        new ExecutionDefinitions.Limits(64000, 120, 1, 2, 3600),
                        null,
                        new ExecutionDefinitions.Workflow(
                                new WorkflowPlan(
                                        List.of(human, model), "model", 1, 64000, 120, null),
                                List.of()),
                        null),
                "test");
        access.save(
                new ApiAccess.Client(
                        id,
                        id,
                        "test",
                        true,
                        0,
                        Set.of(id + "@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        10000,
                        1000000,
                        120),
                "test");
        definitions.saveGrants(id, 0, Set.of(id + "@1"), "test");
        delegations.savePolicy(
                new ApplicationDelegations.Policy(
                        id,
                        true,
                        0,
                        7200,
                        Set.of(id + "@1"),
                        Set.of("tasks:create", "tasks:respond"),
                        Set.of(),
                        Set.of("household:PRIVATE_HTTP_FAMILY")),
                "test");
        return new Fixture(
                id,
                access.issue(
                        id,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 600000),
                        "test"));
    }

    HttpResponse<String> call(
            String method, String path, Map<String, String> headers, String command, Object body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(20));
        headers.forEach(builder::header);
        if (command != null) builder.header("Idempotency-Key", command);
        if (body != null) builder.header("Content-Type", "application/json");
        builder.method(
                method,
                body == null
                        ? HttpRequest.BodyPublishers.noBody()
                        : HttpRequest.BodyPublishers.ofString(
                                body instanceof String raw ? raw : JSON.writeValueAsString(body)));
        try (var client = HttpClient.newHttpClient()) {
            return client.send(builder.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    HttpResponse<String> app(Fixture f, String method, String path, String command, Object body)
            throws Exception {
        return call(method, path, Map.of("X-API-Key", f.key().apiKey()), command, body);
    }

    JsonNode expect(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals("no-store", response.headers().firstValue("cache-control").orElseThrow());
        return JSON.readTree(response.body());
    }

    Map<String, Object> grantBody(Fixture f) {
        return Map.of(
                "subject",
                "PRIVATE_HTTP_SUBJECT",
                "capabilities",
                List.of(f.id() + "@1"),
                "scopes",
                List.of("tasks:create", "tasks:respond"),
                "resources",
                List.of("household:PRIVATE_HTTP_FAMILY"),
                "connection_ids",
                List.of(),
                "expires_at",
                System.currentTimeMillis() + 3600000);
    }

    @Test
    void publicGrantDrivesHumanReplyAndWorkerWithoutSendingAuthorityToModel() throws Exception {
        var f = fixture();
        var body = grantBody(f);
        var created = expect(201, app(f, "POST", "/api/v3/delegations", "grant", body));
        String delegation = created.path("id").asText(),
                grantPath = "/api/v3/delegations/" + delegation;
        assertEquals(f.id(), created.path("delegation").path("client_id").asText());
        assertFalse(created.path("delegation").has("clientId"));
        assertEquals(created, expect(201, app(f, "POST", "/api/v3/delegations", "grant", body)));
        assertEquals(created.path("delegation"), expect(200, app(f, "GET", grantPath, null, null)));
        var taskBody =
                Map.of(
                        "capability_id",
                        f.id(),
                        "capability_version",
                        "1",
                        "input",
                        Map.of("text", "hello"),
                        "delegation_id",
                        delegation);
        var task = expect(202, app(f, "POST", "/api/v3/tasks", "task", taskBody));
        String path = "/api/v3/tasks/" + task.path("id").asText();
        assertEquals(delegation, task.path("delegation_id").asText());
        await().atMost(Duration.ofSeconds(15))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        1,
                                        expect(
                                                        200,
                                                        app(
                                                                f,
                                                                "GET",
                                                                path + "/interactions",
                                                                null,
                                                                null))
                                                .path("items")
                                                .size()));
        var interaction =
                expect(200, app(f, "GET", path + "/interactions", null, null)).path("items").get(0);
        String replyPath = path + "/interactions/" + interaction.path("id").asText() + "/responses";
        var reply = new LinkedHashMap<String, Object>();
        reply.put("expected_revision", 1);
        reply.put("request_hash", interaction.path("request_hash").asText());
        reply.put("response", Map.of("text", "approved"));
        assertEquals(
                "DELEGATION_MISMATCH",
                expect(403, app(f, "POST", replyPath, "reply-missing", reply))
                        .path("code")
                        .asText());
        reply.put("delegation_id", delegation);
        var receipt = expect(200, app(f, "POST", replyPath, "reply", reply));
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        expect(200, app(f, "GET", path, null, null))
                                                .path("status")
                                                .asText()));
        assertEquals(
                "ok",
                expect(200, app(f, "GET", path + "/result", null, null))
                        .path("data")
                        .path("answer")
                        .asText());
        expect(200, app(f, "DELETE", grantPath, null, null));
        assertTrue(expect(200, app(f, "GET", grantPath, null, null)).path("revoked").asBoolean());
        assertEquals(receipt, expect(200, app(f, "POST", replyPath, "reply", reply)));
        assertEquals(created, expect(201, app(f, "POST", "/api/v3/delegations", "grant", body)));
        assertFalse(MODEL_REQUESTS.isEmpty());
        for (String request : MODEL_REQUESTS)
            for (String secret :
                    List.of(
                            "PRIVATE_HTTP_SUBJECT",
                            "PRIVATE_HTTP_FAMILY",
                            "PRIVATE_HTTP_TOKEN",
                            delegation)) assertFalse(request.contains(secret));
        assertEquals(
                delegation,
                db.queryForObject(
                        "SELECT answer_delegation_id FROM agent_execution_interaction WHERE"
                                + " interaction_id=?",
                        String.class,
                        interaction.path("id").asText()));
    }

    @Test
    void publicBoundaryRequiresApplicationScopesAndRejectsUnknownOrDuplicateFields()
            throws Exception {
        var f = fixture();
        var body = grantBody(f);
        expect(401, call("POST", "/api/v3/delegations", Map.of(), "missing", body));
        expect(
                401,
                call(
                        "POST",
                        "/api/v3/delegations",
                        Map.of("X-API-Key", f.key().apiKey(), "Authorization", "Bearer untrusted"),
                        "mixed",
                        body));
        var narrow =
                access.issue(
                        f.id(),
                        new ApiAccess.KeyRequest(
                                Set.of("delegations:create"), System.currentTimeMillis() + 600000),
                        "test");
        expect(
                403,
                call(
                        "POST",
                        "/api/v3/delegations",
                        Map.of("X-API-Key", narrow.apiKey()),
                        "narrow",
                        body));
        var unknown = new LinkedHashMap<>(body);
        unknown.put("user_id", "forged");
        expect(400, app(f, "POST", "/api/v3/delegations", "unknown", unknown));
        String raw = JSON.writeValueAsString(body);
        expect(
                400,
                app(
                        f,
                        "POST",
                        "/api/v3/delegations",
                        "duplicate",
                        raw.substring(0, raw.length() - 1) + ",\"subject\":\"other\"}"));
        var duplicates = new LinkedHashMap<>(body);
        duplicates.put(
                "resources",
                List.of("household:PRIVATE_HTTP_FAMILY", "household:PRIVATE_HTTP_FAMILY"));
        expect(400, app(f, "POST", "/api/v3/delegations", "duplicate-set", duplicates));
        var replyOnly = new LinkedHashMap<>(body);
        replyOnly.put("scopes", List.of("tasks:respond"));
        expect(400, app(f, "POST", "/api/v3/delegations", "reply-only", replyOnly));
        var outside = new LinkedHashMap<>(body);
        outside.put("resources", List.of("household:outside"));
        expect(403, app(f, "POST", "/api/v3/delegations", "outside", outside));
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_application_delegation WHERE client_id=?",
                        Integer.class,
                        f.id()));
    }

    @Test
    void businessTenantPolicyRequiresAdminCsrfStrictTypesAndFreshRevision() throws Exception {
        var f = fixture();
        String path =
                "/api/admin/console/integrations/clients/" + f.id() + "/business-tenant-policy";
        expect(401, app(f, "GET", path, null, null));
        var login =
                call(
                        "POST",
                        "/api/admin/console/login",
                        Map.of("Origin", base()),
                        null,
                        Map.of("key", AdminConsoleSecurityTest.KEY));
        var session = expect(200, login);
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        var headers =
                Map.of(
                        "Cookie",
                        cookie,
                        "Origin",
                        base(),
                        "X-CSRF-Token",
                        session.path("csrfToken").asText());
        var initial =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        expect(200, call("GET", path, headers, null, null));
        assertFalse(initial.path("enabled").asBoolean());
        assertEquals(0, initial.path("revision").asLong());
        initial.put("enabled", true).put("required", true);
        expect(403, call("PUT", path, Map.of("Cookie", cookie, "Origin", base()), null, initial));
        var invalid = initial.deepCopy();
        invalid.put("enabled", "true");
        expect(400, call("PUT", path, headers, null, invalid));
        invalid = initial.deepCopy();
        invalid.remove("revision");
        expect(400, call("PUT", path, headers, null, invalid));
        invalid = initial.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) invalid.get("tenant"))
                .put("maxRunning", 1.5);
        expect(400, call("PUT", path, headers, null, invalid));
        invalid = initial.deepCopy();
        invalid.put("clientId", "other");
        expect(400, call("PUT", path, headers, null, invalid));
        invalid = initial.deepCopy();
        invalid.put("unknown", true);
        expect(400, call("PUT", path, headers, null, invalid));
        var saved = expect(200, call("PUT", path, headers, null, initial));
        assertEquals(1, saved.path("revision").asLong());
        assertTrue(saved.path("required").asBoolean());
        expect(409, call("PUT", path, headers, null, initial));
        assertEquals(saved, expect(200, call("GET", path, headers, null, null)));
    }

    @Test
    void adminPoliciesAndConnectionsRequireCsrfAndCasAndExposeOnlyDeploymentReferences()
            throws Exception {
        var f = fixture();
        String path = "/api/admin/console/integrations/clients/" + f.id();
        expect(401, app(f, "GET", path + "/delegation-policy", null, null));
        var login =
                call(
                        "POST",
                        "/api/admin/console/login",
                        Map.of("Origin", base()),
                        null,
                        Map.of("key", AdminConsoleSecurityTest.KEY));
        var session = expect(200, login);
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        var headers =
                Map.of(
                        "Cookie",
                        cookie,
                        "Origin",
                        base(),
                        "X-CSRF-Token",
                        session.path("csrfToken").asText());
        var policy = expect(200, call("GET", path + "/delegation-policy", headers, null, null));
        var changed = policy.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) changed).put("enabled", false);
        expect(
                403,
                call(
                        "PUT",
                        path + "/delegation-policy",
                        Map.of("Cookie", cookie, "Origin", base()),
                        null,
                        changed));
        expect(
                403,
                call(
                        "PUT",
                        path + "/delegation-policy",
                        Map.of(
                                "Cookie",
                                cookie,
                                "Origin",
                                "https://foreign.invalid",
                                "X-CSRF-Token",
                                session.path("csrfToken").asText()),
                        null,
                        changed));
        var unknown = changed.deepCopy();
        ((com.fasterxml.jackson.databind.node.ObjectNode) unknown)
                .put("endpoint", "https://injected.invalid");
        expect(400, call("PUT", path + "/delegation-policy", headers, null, unknown));
        for (var invalid :
                List.of(
                        Map.of("revision", 1.9),
                        Map.of("revision", "1"),
                        Map.of("enabled", "false"),
                        Map.of("maxTtlSeconds", "300"),
                        Map.of(
                                "resources",
                                List.of(
                                        "household:PRIVATE_HTTP_FAMILY",
                                        "household:PRIVATE_HTTP_FAMILY")),
                        Map.of(
                                "resources",
                                Collections.nCopies(65, "household:PRIVATE_HTTP_FAMILY")))) {
            var malformed = (com.fasterxml.jackson.databind.node.ObjectNode) changed.deepCopy();
            invalid.forEach((key, value) -> malformed.set(key, JSON.valueToTree(value)));
            expect(400, call("PUT", path + "/delegation-policy", headers, null, malformed));
        }
        var missing = (com.fasterxml.jackson.databind.node.ObjectNode) changed.deepCopy();
        missing.remove("revision");
        expect(400, call("PUT", path + "/delegation-policy", headers, null, missing));
        var saved = expect(200, call("PUT", path + "/delegation-policy", headers, null, changed));
        assertEquals(2, saved.path("revision").asInt());
        expect(409, call("PUT", path + "/delegation-policy", headers, null, changed));
        var catalog =
                expect(
                        200,
                        call(
                                "GET",
                                "/api/admin/console/integrations/connection-connectors",
                                headers,
                                null,
                                null));
        String encoded = catalog.toString();
        assertTrue(encoded.contains("food-secret"));
        for (String privateValue :
                List.of("private-food.invalid", "PRIVATE_FOOD_TOKEN_ENV", "PRIVATE_HTTP_TOKEN"))
            assertFalse(encoded.contains(privateValue));
        var connection = new LinkedHashMap<String, Object>();
        connection.put("clientId", f.id());
        connection.put("id", "food");
        connection.put("name", "Food");
        connection.put("enabled", true);
        connection.put("revision", 0);
        connection.put("connectorRef", "food");
        connection.put("credentialRef", "food-secret");
        connection.put("operations", List.of("menu:read"));
        connection.put("resources", List.of("household:PRIVATE_HTTP_FAMILY"));
        var injected = new LinkedHashMap<>(connection);
        injected.put("token", "should not be accepted");
        expect(400, call("PUT", path + "/connections/food", headers, null, injected));
        var result =
                expect(200, call("PUT", path + "/connections/food", headers, null, connection));
        assertEquals(1, result.path("revision").asInt());
        assertEquals(
                1,
                expect(200, call("GET", path + "/connections", headers, null, null))
                        .path("items")
                        .size());
        expect(409, call("PUT", path + "/connections/food", headers, null, connection));
        ((com.fasterxml.jackson.databind.node.ObjectNode) result).put("enabled", false);
        assertFalse(
                expect(200, call("PUT", path + "/connections/food", headers, null, result))
                        .path("enabled")
                        .asBoolean());
    }
}
