package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.worker.tools.ToolRegistry;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

/** Real HTTP/model SSE/Worker/tool/event coverage using isolated deterministic providers. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.agent-tasks-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.models.mode=compatible",
            "agent.models.chat-model=p1-fixture",
            "agent.models.tts-enabled=false",
            "agent.login.enabled=false",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.tools.enabled=true",
            "agent.tools.allowed=nutrition_lookup,faq_lookup,clock_now,math_calculate,memory_search",
            "agent.tools.max-rounds=3",
            "spring.datasource.url=jdbc:h2:mem:agent-task-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
class AgentTaskHttpTest {
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> calls = new CopyOnWriteArrayList<>();
    static final reactor.netty.DisposableServer upstream =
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
                                                                            var input =
                                                                                    JSON.readTree(
                                                                                            body);
                                                                            boolean answered =
                                                                                    false;
                                                                            for (var message :
                                                                                    input.path(
                                                                                            "messages"))
                                                                                if ("tool"
                                                                                        .equals(
                                                                                                message.path(
                                                                                                                "role")
                                                                                                        .asText()))
                                                                                    answered = true;
                                                                            var frames =
                                                                                    new ArrayList<
                                                                                            String>();
                                                                            if (answered
                                                                                    || input.path(
                                                                                                    "tools")
                                                                                            .isMissingNode()) {
                                                                                String answer =
                                                                                        body
                                                                                                        .contains(
                                                                                                                "invalid-final")
                                                                                                ? "not-json"
                                                                                                : "{\"answer\":\"validated\"}";
                                                                                frames.add(
                                                                                        frame(
                                                                                                Map
                                                                                                        .of(
                                                                                                                "content",
                                                                                                                answer)));
                                                                            } else {
                                                                                String name =
                                                                                        body
                                                                                                        .contains(
                                                                                                                "ask-ungranted-tool")
                                                                                                ? "faq_lookup"
                                                                                                : input.path(
                                                                                                                "tools")
                                                                                                        .get(
                                                                                                                0)
                                                                                                        .path(
                                                                                                                "function")
                                                                                                        .path(
                                                                                                                "name")
                                                                                                        .asText();
                                                                                frames.add(
                                                                                        frame(
                                                                                                Map
                                                                                                        .of(
                                                                                                                "content",
                                                                                                                "Checking"
                                                                                                                    + " the available"
                                                                                                                    + " data."
                                                                                                                    + " ")));
                                                                                frames.add(
                                                                                        frame(
                                                                                                Map
                                                                                                        .of(
                                                                                                                "tool_calls",
                                                                                                                List
                                                                                                                        .of(
                                                                                                                                Map
                                                                                                                                        .of(
                                                                                                                                                "index",
                                                                                                                                                0,
                                                                                                                                                "id",
                                                                                                                                                "call_fixture",
                                                                                                                                                "type",
                                                                                                                                                "function",
                                                                                                                                                "function",
                                                                                                                                                Map
                                                                                                                                                        .of(
                                                                                                                                                                "name",
                                                                                                                                                                name,
                                                                                                                                                                "arguments",
                                                                                                                                                                "{\"query\":\"private-fixture-input\"}"))))));
                                                                            }
                                                                            frames.add(
                                                                                    "data: "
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
                                                                                                                                                                    .of(),
                                                                                                                                                            "finish_reason",
                                                                                                                                                            answered
                                                                                                                                                                            || input.path(
                                                                                                                                                                                            "tools")
                                                                                                                                                                                    .isMissingNode()
                                                                                                                                                                    ? "stop"
                                                                                                                                                                    : "tool_calls"))))
                                                                                            + "\n\n");
                                                                            frames.add(
                                                                                    "data:"
                                                                                        + " [DONE]\n\n");
                                                                            return response.header(
                                                                                            "Content-Type",
                                                                                            "text/event-stream")
                                                                                    .sendString(
                                                                                            reactor
                                                                                                    .core
                                                                                                    .publisher
                                                                                                    .Flux
                                                                                                    .fromIterable(
                                                                                                            frames)
                                                                                                    .delayElements(
                                                                                                            Duration
                                                                                                                    .ofMillis(
                                                                                                                            50)));
                                                                        } catch (
                                                                                Exception failure) {
                                                                            throw new IllegalStateException(
                                                                                    failure);
                                                                        }
                                                                    })))
                    .bindNow();

    static String frame(Object delta) throws Exception {
        return "data: "
                + JSON.writeValueAsString(Map.of("choices", List.of(Map.of("delta", delta))))
                + "\n\n";
    }

    @org.springframework.test.context.DynamicPropertySource
    static void properties(org.springframework.test.context.DynamicPropertyRegistry r) {
        r.add("agent.models.base-url", () -> "http://127.0.0.1:" + upstream.port() + "/v1");
    }

    @AfterAll
    static void shutdown() {
        upstream.disposeNow();
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired ApiTasks tasks;
    @Autowired AgentConfiguration agents;
    @Autowired ToolRegistry tools;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;

    static JsonNode parameters() throws Exception {
        return JSON.readTree(
                "{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"query\"],\"properties\":{\"query\":{\"type\":\"string\",\"maxLength\":100}}}");
    }

    static JsonNode toolResult() throws Exception {
        return JSON.readTree(
                "{\"type\":\"object\",\"additionalProperties\":false,\"required\":[\"value\"],\"properties\":{\"value\":{\"type\":\"string\"}}}");
    }

    @BeforeAll
    static void register(@Autowired ToolRegistry registry) throws Exception {
        for (String name : List.of("nutrition_lookup", "faq_lookup"))
            registry.registerServiceReadOnly(
                    name,
                    "1",
                    "Service scoped read fixture",
                    parameters(),
                    toolResult(),
                    (context, args) -> {
                        context.checkActive();
                        calls.add(context.tenantId() + ":" + name);
                        return Map.of("value", "private-tool-result");
                    });
    }

    record Client(String id, String capability, ApiAccess.Issued credential) {}

    Client client(String name, String tool) throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        name,
                        0,
                        name,
                        "Use the authorized read tool, then return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(tool),
                        4,
                        0,
                        0),
                "test");
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"required\":[\"text\"],\"properties\":{\"text\":{\"type\":\"string\",\"maxLength\":100}},\"additionalProperties\":false}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"required\":[\"answer\"],\"properties\":{\"answer\":{\"type\":\"string\"}},\"additionalProperties\":false}");
        var policy =
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        tool, "1", parameters(), toolResult())));
        var login = admin("/login", Map.of("key", AdminConsoleSecurityTest.KEY), null, null);
        assertEquals(200, login.statusCode(), login.body());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var publication =
                admin(
                        "/integrations/agent-capabilities",
                        Map.of(
                                "capability",
                                new ApiAccess.Capability(name, "1", name, input, output, 120),
                                "agentTaskPolicy",
                                policy),
                        cookie,
                        csrf);
        assertEquals(200, publication.statusCode(), publication.body());
        assertEquals(
                policy.tools().getFirst().contractHash(),
                JSON.readTree(publication.body())
                        .path("agentTaskPolicy")
                        .path("tools")
                        .get(0)
                        .path("contractHash")
                        .asText());
        access.save(
                new ApiAccess.Client(
                        name,
                        name,
                        "test",
                        true,
                        0,
                        Set.of(name + "@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test");
        AgentAclTestSupport.grant(agentAcl, name, name, "", List.of(tool));
        return new Client(
                name,
                name,
                access.issue(
                        name,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test"));
    }

    Map<String, Object> requestBody(Client client, String text) {
        return Map.of(
                "capability_id",
                client.capability(),
                "capability_version",
                "1",
                "input",
                Map.of("text", text),
                "required_features",
                List.of("read_only_tools", "tool_progress"));
    }

    HttpResponse<String> admin(String path, Object body, String cookie, String csrf)
            throws Exception {
        String origin = "http://127.0.0.1:" + port;
        var builder =
                HttpRequest.newBuilder(URI.create(origin + "/api/admin/console" + path))
                        .timeout(Duration.ofSeconds(15))
                        .header("Origin", origin)
                        .header("Content-Type", "application/json");
        if (cookie != null) builder.header("Cookie", cookie);
        if (csrf != null) builder.header("X-CSRF-Token", csrf);
        return HttpClient.newHttpClient()
                .send(
                        builder.POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                JSON.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> request(
            String method, String path, String key, String idempotency, Object body)
            throws Exception {
        return requestRaw(
                method,
                path,
                key,
                idempotency,
                body == null ? null : JSON.writeValueAsString(body));
    }

    HttpResponse<String> requestRaw(
            String method, String path, String key, String idempotency, String body)
            throws Exception {
        var b =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(15));
        if (key != null) b.header("X-API-Key", key);
        if (idempotency != null) b.header("Idempotency-Key", idempotency);
        if (body != null) b.header("Content-Type", "application/json");
        return HttpClient.newHttpClient()
                .send(
                        b.method(
                                        method,
                                        body == null
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    List<org.springframework.http.codec.ServerSentEvent<JsonNode>> events(
            Client client, String id, String cursor) throws Exception {
        return events(client, id, cursor, null);
    }

    List<org.springframework.http.codec.ServerSentEvent<JsonNode>> events(
            Client client, String id, String cursor, String consumer) throws Exception {
        var r =
                org.springframework.web.reactive.function.client.WebClient.create(
                                "http://127.0.0.1:" + port)
                        .get()
                        .uri(
                                "/api/v2/tasks/"
                                        + id
                                        + "/events?preview=true"
                                        + (consumer == null ? "" : "&consumer=" + consumer))
                        .header("X-API-Key", client.credential().apiKey())
                        .accept(org.springframework.http.MediaType.TEXT_EVENT_STREAM);
        if (cursor != null) r.header("Last-Event-ID", cursor);
        return r.retrieve()
                .bodyToFlux(
                        new org.springframework.core.ParameterizedTypeReference<
                                org.springframework.http.codec.ServerSentEvent<JsonNode>>() {})
                .filter(e -> e.data() != null)
                .collectList()
                .block(Duration.ofSeconds(20));
    }

    @Test
    void v2ConsumerAcknowledgementRetainsProtocolAndApplicationIsolation() throws Exception {
        var client = client("consumer-v2-http", "nutrition_lookup");
        String id = submit(client, "consumer-submit", "normal"), key = client.credential().apiKey();
        String checkpoint = "/api/v2/tasks/" + id + "/consumers/business";
        var frames = events(client, id, null, "business");
        var journal = frames.stream().filter(e -> e.id() != null).toList();
        assertFalse(journal.isEmpty());
        String last = journal.getLast().id();
        var replay = events(client, id, last, "business");
        assertEquals(
                journal.getFirst().id(),
                replay.stream().filter(e -> e.id() != null).findFirst().orElseThrow().id());
        var ack = request("POST", checkpoint + "/ack", key, null, Map.of("event_id", last));
        assertEquals(200, ack.statusCode(), ack.body());
        var state = JSON.readTree(ack.body());
        assertEquals("business", state.path("consumer_id").asText());
        assertTrue(state.path("last_ack_seq").isTextual());
        assertEquals(last, state.path("last_ack_event_id").asText());
        assertEquals(200, request("GET", checkpoint, key, null, null).statusCode());
        assertEquals(
                404,
                request("GET", checkpoint.replace("/v2/", "/v1/"), key, null, null).statusCode());
        assertEquals(
                404,
                request(
                                "POST",
                                checkpoint.replace("/v2/", "/v1/") + "/ack",
                                key,
                                null,
                                Map.of("event_id", last))
                        .statusCode());
        var other = client("consumer-other-http", "faq_lookup");
        assertEquals(
                404,
                request("GET", checkpoint, other.credential().apiKey(), null, null).statusCode());
        assertEquals(
                404,
                request(
                                "POST",
                                checkpoint + "/ack",
                                other.credential().apiKey(),
                                null,
                                Map.of("event_id", last))
                        .statusCode());
        assertProblem(
                requestRaw(
                        "POST",
                        checkpoint + "/ack",
                        key,
                        null,
                        "{\"event_id\":\"" + last + "\",\"event_id\":\"" + last + "\"}"),
                400,
                "INVALID_EVENT_ACK");
        var snapshot = events(client, id, null, "business");
        assertEquals(1, snapshot.size());
        assertEquals("task.snapshot", snapshot.getFirst().event());
    }

    String submit(Client client, String key, String text) throws Exception {
        var r =
                request(
                        "POST",
                        "/api/v2/tasks",
                        client.credential().apiKey(),
                        key,
                        requestBody(client, text));
        assertEquals(202, r.statusCode(), r.body());
        var body = JSON.readTree(r.body());
        assertEquals("2", body.path("protocol_version").asText());
        assertTrue(r.headers().firstValue("Location").orElseThrow().startsWith("/api/v2/tasks/"));
        return body.path("id").asText();
    }

    @Test
    void twoApplicationsUseTheirOwnToolsWithFinalJsonAndSanitizedReplay() throws Exception {
        var a = client("nutrition-http", "nutrition_lookup");
        var b = client("faq-http", "faq_lookup");
        for (var c : List.of(a, b)) {
            String id = submit(c, "same-command", "normal");
            var frames = events(c, id, null);
            assertNotNull(frames);
            assertTrue(
                    frames.stream().anyMatch(f -> "tool.started".equals(f.event())),
                    frames.toString());
            assertTrue(frames.stream().anyMatch(f -> "tool.completed".equals(f.event())));
            assertEquals("task.completed", frames.getLast().event(), frames.toString());
            long prior = 0;
            for (var frame : frames)
                if (frame.id() != null) {
                    var data = frame.data();
                    assertEquals("2", data.path("protocol_version").asText());
                    assertTrue(data.path("sequence").isTextual());
                    long seq = Long.parseLong(data.path("sequence").asText());
                    assertTrue(seq > prior);
                    prior = seq;
                    assertEquals(frame.id(), data.path("event_id").asText());
                }
            var result =
                    request(
                            "GET",
                            "/api/v2/tasks/" + id + "/result",
                            c.credential().apiKey(),
                            null,
                            null);
            assertEquals(200, result.statusCode(), result.body());
            assertEquals(
                    "validated", JSON.readTree(result.body()).path("data").path("answer").asText());
            assertFalse(result.body().contains("Checking"));
            assertFalse(frames.toString().contains("private-fixture-input"));
            assertFalse(frames.toString().contains("private-tool-result"));
            assertEquals(id, submit(c, "same-command", "normal"));
            var tool =
                    frames.stream()
                            .filter(e -> "tool.started".equals(e.event()))
                            .findFirst()
                            .orElseThrow();
            var replay = events(c, id, tool.id());
            assertNotNull(replay);
            assertTrue(replay.stream().noneMatch(e -> tool.id().equals(e.id())));
            assertEquals("task.completed", replay.getLast().event());
            assertEquals(
                    404,
                    request("GET", "/api/v1/tasks/" + id, c.credential().apiKey(), null, null)
                            .statusCode());
            var other = c == a ? b : a;
            assertEquals(
                    404,
                    request("GET", "/api/v2/tasks/" + id, other.credential().apiKey(), null, null)
                            .statusCode());
            var v1 = request("GET", "/api/v1/capabilities", c.credential().apiKey(), null, null);
            assertEquals(0, JSON.readTree(v1.body()).path("items").size());
        }
        assertTrue(calls.contains("api:nutrition-http:nutrition_lookup"));
        assertTrue(calls.contains("api:faq-http:faq_lookup"));
        assertFalse(calls.contains("api:nutrition-http:faq_lookup"));
        assertFalse(calls.contains("api:faq-http:nutrition_lookup"));
    }

    @Test
    void unsupportedFeaturesAndInteractionsAreRejectedWithoutCreatingTasks() throws Exception {
        var c = client("features-http", "nutrition_lookup");
        int before =
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        c.id());
        for (var extra :
                List.of(
                        Map.<String, Object>of("required_features", List.of("write_tools")),
                        Map.<String, Object>of("accepts_interactions", List.of("APPROVAL")),
                        Map.<String, Object>of("connection_ids", List.of("arbitrary")))) {
            var body = new LinkedHashMap<>(requestBody(c, "normal"));
            body.putAll(extra);
            var r = request("POST", "/api/v2/tasks", c.credential().apiKey(), "invalid", body);
            assertTrue(Set.of(400, 422).contains(r.statusCode()), r.body());
        }
        assertEquals(
                before,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        c.id()));
        var legacy =
                request(
                        "POST",
                        "/api/v1/tasks",
                        c.credential().apiKey(),
                        "invalid",
                        requestBody(c, "normal"));
        assertEquals(400, legacy.statusCode());
    }

    @Test
    void modelCannotInvokeAnotherApplicationsToolAndInvalidFinalOutputFails() throws Exception {
        var c = client("denied-tool-http", "nutrition_lookup");
        String id = submit(c, "ungranted", "ask-ungranted-tool");
        events(c, id, null);
        assertFalse(calls.contains("api:" + c.id() + ":faq_lookup"));
        String invalid = submit(c, "invalid", "invalid-final");
        var events = events(c, invalid, null);
        assertEquals("task.failed", events.getLast().event());
        var result =
                request(
                        "GET",
                        "/api/v2/tasks/" + invalid + "/result",
                        c.credential().apiKey(),
                        null,
                        null);
        assertEquals(409, result.statusCode());
        assertFalse(result.body().contains("not-json"));
    }

    @Test
    void malformedJsonAndInvalidCancellationReturnBoundedProblemResponses() throws Exception {
        var c = client("strict-json-http", "nutrition_lookup");
        String valid = JSON.writeValueAsString(requestBody(c, "normal"));
        for (String body :
                List.of(
                        valid + " {}",
                        valid.substring(0, valid.length() - 1) + ",\"input\":{}}",
                        "{\"input\":" + "[".repeat(30) + "0" + "]".repeat(30) + "}")) {
            var response =
                    requestRaw("POST", "/api/v2/tasks", c.credential().apiKey(), "malformed", body);
            assertProblem(response, 400, "INVALID_REQUEST");
        }
        assertProblem(
                requestRaw(
                        "POST",
                        "/api/v2/tasks",
                        c.credential().apiKey(),
                        "oversized",
                        "{\"input\":\"" + "中".repeat(6000) + "\"}"),
                413,
                "INPUT_TOO_LARGE");
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        c.id()));
        String id = submit(c, "valid", "normal");
        events(c, id, null);
        for (Object revision : List.of(-1, 9007199254740992L, "1", 1.5))
            assertProblem(
                    request(
                            "POST",
                            "/api/v2/tasks/" + id + "/cancel",
                            c.credential().apiKey(),
                            "cancel",
                            Map.of("expected_revision", revision)),
                    400,
                    "INVALID_REQUEST");
        assertProblem(
                request(
                        "POST",
                        "/api/v2/tasks/" + id + "/cancel",
                        c.credential().apiKey(),
                        null,
                        Map.of("expected_revision", 1)),
                400,
                "INVALID_IDEMPOTENCY_KEY");
        assertProblem(
                request("GET", "/api/v2/tasks/" + id, null, null, null), 401, "INVALID_API_KEY");
    }

    void assertProblem(HttpResponse<String> response, int status, String code) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        assertEquals(code, JSON.readTree(response.body()).path("code").asText());
        assertTrue(
                response.headers()
                        .firstValue("Content-Type")
                        .orElse("")
                        .contains("application/problem+json"));
        assertFalse(response.body().contains("stackTrace"));
    }
}
