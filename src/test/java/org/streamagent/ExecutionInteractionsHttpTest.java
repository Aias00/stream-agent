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
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Real public/admin HTTP, durable human input, model SSE, and private event replay. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:execution-interactions-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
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
            "agent.models.chat-model=interaction-fixture",
            "agent.models.api-key=fixture-key",
            "agent.tools.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.models.tts-enabled=false",
            "management.otlp.tracing.export.enabled=false"
        })
class ExecutionInteractionsHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<JsonNode> INPUTS = new CopyOnWriteArrayList<>();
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
                                                                        try {
                                                                            for (var message :
                                                                                    JSON.readTree(
                                                                                                    body)
                                                                                            .path(
                                                                                                    "messages"))
                                                                                if ("user"
                                                                                        .equals(
                                                                                                message.path(
                                                                                                                "role")
                                                                                                        .asText()))
                                                                                    INPUTS.add(
                                                                                            JSON
                                                                                                    .readTree(
                                                                                                            message.path(
                                                                                                                            "content")
                                                                                                                    .asText()));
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
                                                                                                                                                                                                    "{\"answer\":\"PRIVATE_MODEL_RESULT\"}")))))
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
    @Autowired ExecutionDefinitions definitions;
    @Autowired JdbcTemplate db;

    record Fixture(String id, ApiAccess.Issued key) {
        String admin(String task, String suffix) {
            return "/api/admin/console/integrations/clients/"
                    + id
                    + "/execution-trials"
                    + (task == null ? "" : "/" + task)
                    + suffix
                    + "?key_id="
                    + key.credential().id();
        }

        Map<String, Object> body() {
            return Map.of(
                    "capability_id",
                    id,
                    "capability_version",
                    "1",
                    "input",
                    Map.of("text", "PRIVATE_REQUEST"));
        }
    }

    String base() {
        return "http://127.0.0.1:" + port;
    }

    JsonNode schema(String name) {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(name, Map.of("type", "string", "maxLength", 1000)),
                        "required",
                        List.of(name),
                        "additionalProperties",
                        false));
    }

    Fixture fixture(boolean lastHuman) {
        String id = "input-" + UUID.randomUUID().toString().substring(0, 8);
        agents.create(
                new AgentConfiguration.Configuration(
                        id,
                        0,
                        id,
                        "PRIVATE_SYSTEM Return JSON.",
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
        var input = schema("text");
        var output = schema("answer");
        access.register(new ApiAccess.Capability(id, "1", id, input, output, 120), "test");
        var human = new LinkedHashMap<String, Object>();
        human.put("id", "human");
        human.put("input", Map.of());
        human.put(
                "humanInput",
                Map.of("title", "PRIVATE_TITLE", "responseSchema", input, "timeoutSeconds", 3600));
        var model = new LinkedHashMap<String, Object>();
        model.put("id", "model");
        model.put("capabilityId", id);
        model.put("capabilityVersion", "1");
        model.put("input", Map.of());
        var bound = lastHuman ? human : model;
        bound.put(
                "bindings",
                List.of(
                        Map.of(
                                "inputKey",
                                "text",
                                "fromNode",
                                lastHuman ? "model" : "human",
                                "resultPointer",
                                lastHuman ? "/answer" : "/text")));
        var template =
                Map.of(
                        "nodes",
                        lastHuman ? List.of(model, human) : List.of(human, model),
                        "resultNode",
                        lastHuman ? "human" : "model",
                        "maxParallel",
                        1,
                        "maxTokens",
                        64000,
                        "deadlineSeconds",
                        120);
        var publication =
                Map.of(
                        "id",
                        id,
                        "version",
                        "1",
                        "mode",
                        "WORKFLOW",
                        "inputSchema",
                        input,
                        "resultSchema",
                        lastHuman ? input : output,
                        "limits",
                        Map.of(
                                "maxTokens",
                                64000,
                                "deadlineSeconds",
                                120,
                                "maxParallel",
                                1,
                                "maxSteps",
                                2,
                                "maxWaitSeconds",
                                3600),
                        "workflow",
                        Map.of(
                                "template",
                                template,
                                "inputBindings",
                                List.of(
                                        Map.of(
                                                "nodeId",
                                                lastHuman ? "model" : "human",
                                                "inputKey",
                                                "text",
                                                "inputPointer",
                                                "/text"))));
        definitions.register(definitions.request(JSON.valueToTree(publication)), "test");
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
        return new Fixture(id, issue(id, ApiAccess.SCOPES));
    }

    ApiAccess.Issued issue(String id, Set<String> scopes) {
        return access.issue(
                id, new ApiAccess.KeyRequest(scopes, System.currentTimeMillis() + 600000), "test");
    }

    HttpResponse<String> call(
            String method, String path, Map<String, String> headers, String command, Object body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(15));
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

    HttpResponse<String> request(
            String method, String path, String key, String command, Object body) throws Exception {
        return call(method, path, Map.of("X-API-Key", key), command, body);
    }

    JsonNode ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    String start(Fixture f) throws Exception {
        var r =
                request(
                        "POST",
                        "/api/v3/tasks",
                        f.key().apiKey(),
                        UUID.randomUUID().toString(),
                        f.body());
        assertEquals(202, r.statusCode(), r.body());
        return JSON.readTree(r.body()).path("id").asText();
    }

    JsonNode waiting(Fixture f, String id) throws Exception {
        await().atMost(Duration.ofSeconds(15))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        1,
                                        ok(request(
                                                        "GET",
                                                        "/api/v3/tasks/" + id + "/interactions",
                                                        f.key().apiKey(),
                                                        null,
                                                        null))
                                                .path("items")
                                                .size()));
        var detail =
                ok(request(
                                "GET",
                                "/api/v3/tasks/" + id + "/interactions",
                                f.key().apiKey(),
                                null,
                                null))
                        .path("items")
                        .get(0);
        assertEquals("PENDING", detail.path("state").asText());
        return detail;
    }

    Map<String, Object> answer(JsonNode detail, String text) {
        return Map.of(
                "expected_revision",
                detail.path("revision").asLong(),
                "request_hash",
                detail.path("request_hash").asText(),
                "response",
                Map.of("text", text));
    }

    void completed(Fixture f, String id) {
        await().atMost(Duration.ofSeconds(15))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        ok(request(
                                                        "GET",
                                                        "/api/v3/tasks/" + id,
                                                        f.key().apiKey(),
                                                        null,
                                                        null))
                                                .path("status")
                                                .asText()));
    }

    @Test
    void waitingCreatesNoRunAndAnswersSurviveKeyRotationAndReplayWithoutLeakingIntoEvents()
            throws Exception {
        var f = fixture(false);
        String id = start(f), path = "/api/v3/tasks/" + id;
        var detail = waiting(f, id);
        assertEquals("PRIVATE_REQUEST", detail.path("request").path("text").asText());
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        f.id()));
        var snapshot = ok(request("GET", path, f.key().apiKey(), null, null));
        assertTrue(snapshot.path("waiting_since").asLong() > 0);
        assertTrue(snapshot.path("execution_deadline").isNull());
        assertFalse(snapshot.toString().contains("PRIVATE_REQUEST"));
        assertTrue(snapshot.toString().contains("AWAITING_INPUT"));
        String target = path + "/interactions/" + detail.path("id").asText() + "/responses";
        var response = answer(detail, "PRIVATE_ANSWER");
        var readOnly = issue(f.id(), Set.of("tasks:read"));
        assertEquals(
                403,
                request("POST", target, readOnly.apiKey(), "read-denied", response).statusCode());
        var other = fixture(false);
        assertEquals(
                404,
                request("POST", target, other.key().apiKey(), "cross-client", response)
                        .statusCode());
        var bad = new LinkedHashMap<>(response);
        bad.put("request_hash", "0".repeat(64));
        assertEquals(
                409, request("POST", target, f.key().apiKey(), "wrong-hash", bad).statusCode());
        bad = new LinkedHashMap<>(response);
        bad.put("response", Map.of("wrong", true));
        assertEquals(
                422, request("POST", target, f.key().apiKey(), "wrong-schema", bad).statusCode());
        var rotated = issue(f.id(), ApiAccess.SCOPES);
        access.revoke(f.id(), f.key().credential().id(), "test");
        assertEquals(
                401, request("POST", target, f.key().apiKey(), "old-key", response).statusCode());
        f = new Fixture(f.id(), rotated);
        var receipt = ok(request("POST", target, f.key().apiKey(), "answer-once", response));
        completed(f, id);
        assertEquals(
                receipt, ok(request("POST", target, f.key().apiKey(), "answer-once", response)));
        assertEquals(
                409,
                request("POST", target, f.key().apiKey(), "answer-once", answer(detail, "CHANGED"))
                        .statusCode());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        f.id()));
        assertTrue(
                INPUTS.stream()
                        .anyMatch(value -> value.path("text").asText().equals("PRIVATE_ANSWER")));
        assertEquals(
                "PRIVATE_MODEL_RESULT",
                ok(request("GET", path + "/result", f.key().apiKey(), null, null))
                        .path("data")
                        .path("answer")
                        .asText());
        var events =
                request("GET", path + "/events?consumer=business", f.key().apiKey(), null, null);
        assertEquals(200, events.statusCode());
        assertTrue(events.body().contains("node.awaiting_input"));
        for (String privateValue :
                List.of(
                        "PRIVATE_REQUEST",
                        "PRIVATE_ANSWER",
                        "PRIVATE_TITLE",
                        "PRIVATE_MODEL_RESULT",
                        "PRIVATE_SYSTEM")) assertFalse(events.body().contains(privateValue));
        snapshot = ok(request("GET", path, f.key().apiKey(), null, null));
        ok(
                request(
                        "POST",
                        path + "/consumers/business/ack",
                        f.key().apiKey(),
                        null,
                        Map.of("event_id", snapshot.path("last_event_id").asText())));
        assertWebSocket(f, path);
    }

    void assertWebSocket(Fixture f, String path) throws Exception {
        var received = new CopyOnWriteArrayList<String>();
        var closed = new CompletableFuture<Integer>();
        var buffer = new StringBuilder();
        try (var client = HttpClient.newHttpClient()) {
            var socket =
                    client.newWebSocketBuilder()
                            .header("X-API-Key", f.key().apiKey())
                            .buildAsync(
                                    URI.create(
                                            base().replace("http:", "ws:") + path + "/events/ws"),
                                    new WebSocket.Listener() {
                                        public void onOpen(WebSocket ws) {
                                            ws.request(1);
                                        }

                                        public CompletionStage<?> onText(
                                                WebSocket ws, CharSequence data, boolean last) {
                                            buffer.append(data);
                                            if (last) {
                                                received.add(buffer.toString());
                                                buffer.setLength(0);
                                            }
                                            ws.request(1);
                                            return null;
                                        }

                                        public CompletionStage<?> onClose(
                                                WebSocket ws, int code, String reason) {
                                            closed.complete(code);
                                            return null;
                                        }

                                        public void onError(WebSocket ws, Throwable error) {
                                            closed.completeExceptionally(error);
                                        }
                                    })
                            .get(10, TimeUnit.SECONDS);
            try {
                assertEquals(1000, closed.get(10, TimeUnit.SECONDS));
            } finally {
                socket.abort();
            }
        }
        assertTrue(
                received.stream()
                        .anyMatch(
                                frame ->
                                        frame.contains("node.awaiting_input")
                                                && frame.contains("interaction_id")));
        assertTrue(received.stream().noneMatch(frame -> frame.contains("PRIVATE_")));
    }

    @Test
    void humanAnswerCanBeFinalResultWithoutSecondModelExecution() throws Exception {
        var f = fixture(true);
        String id = start(f);
        var detail = waiting(f, id);
        assertEquals("PRIVATE_MODEL_RESULT", detail.path("request").path("text").asText());
        ok(
                request(
                        "POST",
                        "/api/v3/tasks/"
                                + id
                                + "/interactions/"
                                + detail.path("id").asText()
                                + "/responses",
                        f.key().apiKey(),
                        "edit",
                        answer(detail, "FINAL_EDIT")));
        completed(f, id);
        assertEquals(
                "FINAL_EDIT",
                ok(request("GET", "/api/v3/tasks/" + id + "/result", f.key().apiKey(), null, null))
                        .path("data")
                        .path("text")
                        .asText());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        f.id()));
    }

    @Test
    void adminRepliesRequireCsrfScopeAndTrialOwnershipAndAuditOnlyOnce() throws Exception {
        var f = fixture(false);
        var login =
                call(
                        "POST",
                        "/api/admin/console/login",
                        Map.of("Origin", base()),
                        null,
                        Map.of("key", AdminConsoleSecurityTest.KEY));
        var session = ok(login);
        String cookie = login.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                csrf = session.path("csrfToken").asText();
        var headers = Map.of("Cookie", cookie, "X-CSRF-Token", csrf, "Origin", base());
        String ordinary = start(f);
        var publicInteraction = waiting(f, ordinary);
        assertEquals(
                404,
                call(
                                "GET",
                                f.admin(
                                        ordinary,
                                        "/interactions/" + publicInteraction.path("id").asText()),
                                headers,
                                null,
                                null)
                        .statusCode());
        var created = call("POST", f.admin(null, ""), headers, "trial", f.body());
        assertEquals(202, created.statusCode(), created.body());
        String id = JSON.readTree(created.body()).path("id").asText();
        var detail = waiting(f, id);
        String suffix = "/interactions/" + detail.path("id").asText();
        assertEquals(detail, ok(call("GET", f.admin(id, suffix), headers, null, null)));
        var response = answer(detail, "ADMIN_ANSWER");
        assertEquals(
                403,
                call(
                                "POST",
                                f.admin(id, suffix + "/responses"),
                                Map.of("Cookie", cookie, "Origin", base()),
                                "answer",
                                response)
                        .statusCode());
        var noRespond = issue(f.id(), Set.of("tasks:read"));
        String readPath =
                f.admin(id, suffix + "/responses")
                        .replace(f.key().credential().id(), noRespond.credential().id());
        assertEquals(403, call("POST", readPath, headers, "answer", response).statusCode());
        var receipt =
                ok(call("POST", f.admin(id, suffix + "/responses"), headers, "answer", response));
        completed(f, id);
        assertEquals(
                receipt,
                ok(call("POST", f.admin(id, suffix + "/responses"), headers, "answer", response)));
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_admin_audit WHERE tenant_id=? AND"
                                + " action_name='execution_trial_responded'",
                        Integer.class,
                        ApiAccess.tenant(f.id())));
        var state = ok(request("GET", "/api/v3/tasks/" + ordinary, f.key().apiKey(), null, null));
        ok(
                request(
                        "POST",
                        "/api/v3/tasks/" + ordinary + "/cancel",
                        f.key().apiKey(),
                        "cleanup",
                        Map.of("expected_revision", state.path("revision").asLong())));
    }
}
