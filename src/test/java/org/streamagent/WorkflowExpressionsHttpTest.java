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
import java.util.concurrent.atomic.AtomicInteger;

/** Real HTTP, nested frozen definitions, conditional dispatch, model SSE and public replay. */
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:workflow-expressions-http;MODE=MySQL;DB_CLOSE_DELAY=-1",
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
            "agent.models.chat-model=workflow-fixture",
            "agent.models.api-key=fixture-key",
            "agent.tools.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.models.tts-enabled=false",
            "management.otlp.tracing.export.enabled=false"
        })
class WorkflowExpressionsHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger CALLS = new AtomicInteger();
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
                                                                            CALLS.incrementAndGet();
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
    @Autowired ExecutionDefinitions definitions;
    @Autowired JdbcTemplate db;

    record Fixture(String id, String key) {}

    String base() {
        return "http://127.0.0.1:" + port;
    }

    static Map<String, Object> limits(int leaves) {
        return Map.of(
                "maxTokens",
                64000L * leaves,
                "deadlineSeconds",
                120,
                "maxParallel",
                1,
                "maxSteps",
                leaves);
    }

    static Map<String, Object> ref(String id) {
        return Map.of("id", id, "version", "1");
    }

    static Map<String, Object> inputBinding(String node, String key, String pointer) {
        return Map.of("nodeId", node, "inputKey", key, "inputPointer", pointer);
    }

    static Map<String, Object> binding(String key, String node) {
        return Map.of("inputKey", key, "fromNode", node, "resultPointer", "/answer");
    }

    Map<String, Object> publication(
            String id, String mode, JsonNode input, JsonNode output, int count, Object body) {
        return Map.of(
                "id",
                id,
                "version",
                "1",
                "mode",
                mode,
                "inputSchema",
                input,
                "resultSchema",
                output,
                "limits",
                limits(count),
                mode.equals("SINGLE_AGENT") ? "single" : "workflow",
                body);
    }

    Map<String, Object> workflow(
            List<Map<String, Object>> nodes, List<Map<String, Object>> bindings, String result) {
        return Map.of(
                "template",
                Map.of(
                        "nodes",
                        nodes,
                        "resultNode",
                        result,
                        "maxParallel",
                        1,
                        "maxTokens",
                        64000L * nodes.size(),
                        "deadlineSeconds",
                        120),
                "inputBindings",
                bindings);
    }

    Fixture fixture() throws Exception {
        String id = "wf-" + UUID.randomUUID().toString().substring(0, 8);
        agents.create(
                new AgentConfiguration.Configuration(
                        id,
                        0,
                        id,
                        "PRIVATE_WORKFLOW_SYSTEM: Return JSON.",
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
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"},\"enabled\":{\"type\":\"boolean\"}},\"required\":[\"text\",\"enabled\"],\"additionalProperties\":false}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
        var payload =
                JSON.valueToTree(
                        Map.of(
                                "type",
                                "object",
                                "properties",
                                Map.of("payload", input),
                                "required",
                                List.of("payload"),
                                "additionalProperties",
                                false));
        access.register(new ApiAccess.Capability(id, "1", id, input, output, 120), "test");
        access.register(
                new ApiAccess.Capability(id + "-payload", "1", id, payload, output, 120), "test");
        definitions.register(
                definitions.request(
                        JSON.valueToTree(
                                publication(
                                        id + "-single",
                                        "SINGLE_AGENT",
                                        payload,
                                        output,
                                        1,
                                        Map.of("capability", ref(id + "-payload"))))),
                "test");
        var inner =
                Map.<String, Object>of(
                        "id", "inner", "subflow", ref(id + "-single"), "input", Map.of());
        definitions.register(
                definitions.request(
                        JSON.valueToTree(
                                publication(
                                        id + "-nested",
                                        "WORKFLOW",
                                        input,
                                        output,
                                        1,
                                        workflow(
                                                List.of(inner),
                                                List.of(inputBinding("inner", "payload", "")),
                                                "inner")))),
                "test");
        var first =
                Map.<String, Object>of(
                        "id",
                        "first",
                        "capabilityId",
                        id,
                        "capabilityVersion",
                        "1",
                        "input",
                        Map.of("enabled", true));
        var nested =
                Map.<String, Object>of(
                        "id",
                        "nested",
                        "subflow",
                        ref(id + "-nested"),
                        "input",
                        Map.of("enabled", true),
                        "bindings",
                        List.of(binding("text", "first")));
        var result =
                Map.<String, Object>of(
                        "id",
                        "result",
                        "capabilityId",
                        id,
                        "capabilityVersion",
                        "1",
                        "input",
                        Map.of(),
                        "bindings",
                        List.of(binding("text", "nested")),
                        "when",
                        Map.of("inputPointer", "/enabled", "operator", "EQ", "value", true),
                        "skippedResult",
                        Map.of("answer", "PRIVATE_SKIPPED_RESULT"));
        definitions.register(
                definitions.request(
                        JSON.valueToTree(
                                publication(
                                        id,
                                        "WORKFLOW",
                                        input,
                                        output,
                                        3,
                                        workflow(
                                                List.of(first, nested, result),
                                                List.of(
                                                        inputBinding("first", "text", "/text"),
                                                        inputBinding(
                                                                "result", "enabled", "/enabled")),
                                                "result")))),
                "test");
        access.save(
                new ApiAccess.Client(
                        id,
                        id,
                        "test",
                        true,
                        0,
                        Set.of(id + "@1", id + "-payload@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        10000,
                        1000000,
                        120),
                "test");
        definitions.saveGrants(
                id, 0, Set.of(id + "@1", id + "-single@1", id + "-nested@1"), "test");
        return new Fixture(
                id,
                access.issue(
                                id,
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 600000),
                                "test")
                        .apiKey());
    }

    HttpResponse<String> request(
            String method, String path, String key, String command, Object body) throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base() + path))
                        .timeout(Duration.ofSeconds(15))
                        .header("X-API-Key", key);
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

    JsonNode ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    String start(Fixture f, boolean enabled, String key) throws Exception {
        var response =
                request(
                        "POST",
                        "/api/v3/tasks",
                        f.key(),
                        key,
                        Map.of(
                                "capability_id",
                                f.id(),
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", "PRIVATE_WORKFLOW_INPUT", "enabled", enabled)));
        assertEquals(202, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("id").asText();
    }

    JsonNode completed(Fixture f, String id) {
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        ok(request(
                                                        "GET",
                                                        "/api/v3/tasks/" + id,
                                                        f.key(),
                                                        null,
                                                        null))
                                                .path("status")
                                                .asText()));
        try {
            return ok(request("GET", "/api/v3/tasks/" + id, f.key(), null, null));
        } catch (Exception failure) {
            throw new IllegalStateException(failure);
        }
    }

    @Test
    void nestedSubflowsShareOneParentAndConditionFalsePersistsFallbackWithoutAnotherModelCall()
            throws Exception {
        var f = fixture();
        int before = CALLS.get(), inputStart = INPUTS.size();
        String id = start(f, false, "one-operation"), path = "/api/v3/tasks/" + id;
        var task = completed(f, id);
        assertEquals(3, task.path("nodes").size());
        assertEquals(before + 2, CALLS.get());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_workflow WHERE client_id=?",
                        Integer.class,
                        f.id()));
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        f.id()));
        var skipped = new ArrayList<JsonNode>();
        for (var node : task.path("nodes"))
            if (node.path("status").asText().equals("SKIPPED")) skipped.add(node);
        assertEquals(1, skipped.size());
        assertEquals("CONDITION_FALSE", skipped.getFirst().path("skip_reason").asText());
        assertTrue(skipped.getFirst().path("task_id").isNull());
        assertTrue(task.path("nodes").toString().contains("nested/inner"));
        assertEquals(
                "PRIVATE_SKIPPED_RESULT",
                ok(request("GET", path + "/result", f.key(), null, null))
                        .path("data")
                        .path("answer")
                        .asText());
        assertTrue(
                INPUTS.subList(inputStart, INPUTS.size()).stream()
                        .anyMatch(
                                input ->
                                        input.path("payload")
                                                        .path("text")
                                                        .asText()
                                                        .equals("generated")
                                                && input.path("payload")
                                                        .path("enabled")
                                                        .asBoolean()));
        assertEquals(id, start(f, false, "one-operation"));
        assertEquals(before + 2, CALLS.get());
        var events = request("GET", path + "/events?consumer=business", f.key(), null, null);
        assertEquals(200, events.statusCode());
        assertTrue(events.body().contains("node.skipped"));
        assertTrue(events.body().contains("CONDITION_FALSE"));
        assertTrue(events.body().contains("source_path"));
        assertTrue(
                events.body().lastIndexOf("task.completed")
                        > events.body().lastIndexOf("node.skipped"));
        for (String secret :
                List.of(
                        "PRIVATE_SKIPPED_RESULT",
                        "PRIVATE_WORKFLOW_INPUT",
                        "PRIVATE_WORKFLOW_SYSTEM")) assertFalse(events.body().contains(secret));
        task = ok(request("GET", path, f.key(), null, null));
        ok(
                request(
                        "POST",
                        path + "/consumers/business/ack",
                        f.key(),
                        null,
                        Map.of("event_id", task.path("last_event_id").asText())));
        var received = new CopyOnWriteArrayList<String>();
        var closed = new CompletableFuture<Integer>();
        var buffer = new StringBuilder();
        try (var client = HttpClient.newHttpClient()) {
            var socket =
                    client.newWebSocketBuilder()
                            .header("X-API-Key", f.key())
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
                                        frame.contains("node.skipped")
                                                && frame.contains("CONDITION_FALSE")));
        assertTrue(received.stream().anyMatch(frame -> frame.contains("source_path")));
        assertTrue(received.stream().noneMatch(frame -> frame.contains("PRIVATE_SKIPPED_RESULT")));
    }

    @Test
    void trueConditionExecutesLeafAndTransitiveSubflowRevocationRejectsNewAdmission()
            throws Exception {
        var f = fixture();
        int before = CALLS.get();
        String id = start(f, true, "true-branch");
        var task = completed(f, id);
        assertEquals(before + 3, CALLS.get());
        for (var node : task.path("nodes")) assertEquals("COMPLETED", node.path("status").asText());
        assertEquals(
                "generated",
                ok(request("GET", "/api/v3/tasks/" + id + "/result", f.key(), null, null))
                        .path("data")
                        .path("answer")
                        .asText());
        var grants = definitions.grants(f.id());
        definitions.saveGrants(
                f.id(), grants.revision(), Set.of(f.id() + "@1", f.id() + "-nested@1"), "test");
        assertEquals(id, start(f, true, "true-branch"));
        assertEquals(
                403,
                request(
                                "POST",
                                "/api/v3/tasks",
                                f.key(),
                                "revoked",
                                Map.of(
                                        "capability_id",
                                        f.id(),
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "x", "enabled", true)))
                        .statusCode());
        assertEquals(
                0,
                ok(request("GET", "/api/v3/capabilities", f.key(), null, null))
                        .path("items")
                        .size());
        assertEquals(before + 3, CALLS.get());
    }
}
