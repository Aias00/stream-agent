package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.execution.ExecutionEngineSelection;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.*;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@EnabledIfEnvironmentVariable(named = "PI_TEST_CLI", matches = ".+")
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
            "agent.models.chat-model=test-model",
            "agent.models.api-key=fixture-provider-secret",
            "agent.models.tts-enabled=false",
            "agent.models.token-budget.mode=observe-only",
            "agent.login.enabled=false",
            "agent.resources.enabled=true",
            "agent.tools.enabled=true",
            "agent.tools.allowed=resource_read",
            "agent.execution.engines.enabled=true",
            "agent.execution.engines.allowed=pi@1.5.2",
            "agent.execution.pi.enabled=true",
            "agent.execution.pi.local-trials-enabled=true",
            "agent.execution.pi.resource-tools-enabled=true",
            "spring.datasource.url=jdbc:h2:mem:pi-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class PiHttpIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger calls = new AtomicInteger(), cancelled = new AtomicInteger();
    static volatile CountDownLatch waiting = new CountDownLatch(1);
    static final reactor.netty.DisposableServer upstream =
            HttpServer.create()
                    .host("127.0.0.1")
                    .port(0)
                    .handle(
                            (request, response) ->
                                    request.receive()
                                            .aggregate()
                                            .asString()
                                            .flatMap(
                                                    body -> {
                                                        calls.incrementAndGet();
                                                        if (body.contains("wait-cancel")
                                                                && !"true"
                                                                        .equals(
                                                                                System.getenv(
                                                                                        "PI_TEST_RESUME_CRASH"))) {
                                                            waiting.countDown();
                                                            return Mono.<Void>never()
                                                                    .doFinally(
                                                                            signal -> {
                                                                                if (signal
                                                                                        == reactor
                                                                                                .core
                                                                                                .publisher
                                                                                                .SignalType
                                                                                                .CANCEL)
                                                                                    cancelled
                                                                                            .incrementAndGet();
                                                                            });
                                                        }
                                                        try {
                                                            var chunk =
                                                                    JSON.createObjectNode()
                                                                            .put("id", "fixture")
                                                                            .put(
                                                                                    "object",
                                                                                    "chat.completion.chunk")
                                                                            .put(
                                                                                    "model",
                                                                                    "test-model");
                                                            chunk.putArray("choices")
                                                                    .addObject()
                                                                    .put("index", 0)
                                                                    .putObject("delta")
                                                                    .put("role", "assistant")
                                                                    .put(
                                                                            "content",
                                                                            "{\"answer\":\"http pi"
                                                                                    + " ok\"}");
                                                            var last =
                                                                    JSON.createObjectNode()
                                                                            .put("id", "fixture")
                                                                            .put(
                                                                                    "object",
                                                                                    "chat.completion.chunk")
                                                                            .put(
                                                                                    "model",
                                                                                    "test-model");
                                                            last.putArray("choices")
                                                                    .addObject()
                                                                    .put("index", 0)
                                                                    .put("finish_reason", "stop")
                                                                    .putObject("delta");
                                                            last.putObject("usage")
                                                                    .put("prompt_tokens", 10)
                                                                    .put("completion_tokens", 4)
                                                                    .put("total_tokens", 14);
                                                            if (body.contains(
                                                                    "qualification-burst")) {
                                                                var frames =
                                                                        new ArrayList<String>();
                                                                for (int i = 0; i < 2050; i++) {
                                                                    var part = chunk.deepCopy();
                                                                    ((com.fasterxml.jackson.databind
                                                                                            .node
                                                                                            .ObjectNode)
                                                                                    part.path(
                                                                                                    "choices")
                                                                                            .get(0)
                                                                                            .path(
                                                                                                    "delta"))
                                                                            .put(
                                                                                    "content",
                                                                                    i == 0
                                                                                            ? "{\"answer\":\""
                                                                                            : i
                                                                                                            == 2049
                                                                                                    ? "\"}"
                                                                                                    : "x");
                                                                    frames.add(
                                                                            "data: " + part
                                                                                    + "\n\n");
                                                                }
                                                                frames.add(
                                                                        "data: "
                                                                                + last
                                                                                + "\n\n"
                                                                                + "data:"
                                                                                + " [DONE]\n\n");
                                                                return response.header(
                                                                                "Content-Type",
                                                                                "text/event-stream")
                                                                        .sendString(
                                                                                reactor.core
                                                                                        .publisher
                                                                                        .Flux
                                                                                        .fromIterable(
                                                                                                frames))
                                                                        .then();
                                                            }
                                                            return response.header(
                                                                            "Content-Type",
                                                                            "text/event-stream")
                                                                    .sendString(
                                                                            Mono.just(
                                                                                    "data: "
                                                                                            + chunk
                                                                                            + "\n\n"
                                                                                            + "data:"
                                                                                            + " "
                                                                                            + last
                                                                                            + "\n\n"
                                                                                            + "data:"
                                                                                            + " [DONE]\n\n"))
                                                                    .then();
                                                        } catch (Exception failure) {
                                                            return Mono.error(failure);
                                                        }
                                                    }))
                    .bindNow();

    @DynamicPropertySource
    static void route(DynamicPropertyRegistry properties) {
        if (System.getenv("PI_TEST_DB_URL") != null) {
            properties.add("spring.datasource.url", () -> System.getenv("PI_TEST_DB_URL"));
            properties.add("spring.datasource.username", () -> "root");
            properties.add("spring.datasource.password", () -> "test-password");
        }
        properties.add(
                "agent.models.base-url", () -> "http://127.0.0.1:" + upstream.port() + "/v1");
        properties.add("agent.execution.pi.node", () -> System.getenv("PI_TEST_NODE"));
        properties.add("agent.execution.pi.cli", () -> System.getenv("PI_TEST_CLI"));
        properties.add(
                "agent.execution.pi.working-root",
                () ->
                        System.getenv("PI_TEST_WORKING_ROOT") == null
                                ? System.getProperty("java.io.tmpdir") + "/pi-http-config-trials"
                                : System.getenv("PI_TEST_WORKING_ROOT"));
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ToolRegistry tools;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

    record Client(String capability, String key) {}

    Client client() throws Exception {
        String name = "pi-http-" + UUID.randomUUID();
        agents.create(ApiAgentTaskAccessTest.agent(name, List.of("resource_read"), 0), "fixture");
        var definition = tools.snapshot().get("resource_read");
        assertNotNull(definition);
        access.registerAgentTask(
                new ApiAccess.Capability(
                        name,
                        "1",
                        name,
                        ApiAgentTaskAccessTest.INPUT,
                        ApiAgentTaskAccessTest.OUTPUT,
                        120,
                        null,
                        null,
                        null,
                        new ExecutionEngineSelection("pi", "1.5.2", null)),
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        "resource_read",
                                        definition.version(),
                                        definition.parameters(),
                                        definition.resultValidator().definition()))),
                "fixture");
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
                "fixture");
        var key =
                access.issue(
                        name,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "fixture");
        return new Client(name, key.apiKey());
    }

    HttpRequest request(Client client, String method, String path, String key, Object body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(15))
                        .header("X-API-Key", client.key());
        if (key != null) builder.header("Idempotency-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        return builder.method(
                        method,
                        body == null
                                ? HttpRequest.BodyPublishers.noBody()
                                : HttpRequest.BodyPublishers.ofString(
                                        JSON.writeValueAsString(body)))
                .build();
    }

    HttpResponse<String> send(Client client, String method, String path, String key, Object body)
            throws Exception {
        return http.send(
                request(client, method, path, key, body), HttpResponse.BodyHandlers.ofString());
    }

    String submit(Client client, String key, String text) throws Exception {
        var response =
                send(
                        client,
                        "POST",
                        "/api/v2/tasks",
                        key,
                        Map.of(
                                "capability_id",
                                client.capability(),
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", text)));
        assertEquals(202, response.statusCode(), response.body());
        return JSON.readTree(response.body()).path("id").asText();
    }

    @Test
    void realHttpSubmissionReconnectAndReplayDoNotCreateAnotherRun() throws Exception {
        var client = client();
        int before = calls.get();
        String id = submit(client, "same-input", "hello");
        var stream =
                http.send(
                        request(client, "GET", "/api/v2/tasks/" + id + "/events", null, null),
                        HttpResponse.BodyHandlers.ofInputStream());
        assertEquals(200, stream.statusCode());
        String cursor = null;
        try (var reader =
                new java.io.BufferedReader(
                        new java.io.InputStreamReader(
                                stream.body(), java.nio.charset.StandardCharsets.UTF_8))) {
            for (String line; (line = reader.readLine()) != null; ) {
                if (line.startsWith("id:")) {
                    cursor = line.substring(3).trim();
                    break;
                }
            }
        }
        assertNotNull(cursor);
        final String lastCursor = cursor;
        assertEquals(id, submit(client, "same-input", "hello"));
        var replayRequest =
                HttpRequest.newBuilder(
                                URI.create(
                                        "http://127.0.0.1:"
                                                + port
                                                + "/api/v2/tasks/"
                                                + id
                                                + "/events"))
                        .timeout(Duration.ofSeconds(15))
                        .header("X-API-Key", client.key())
                        .header("Last-Event-ID", cursor)
                        .GET()
                        .build();
        var replay = http.send(replayRequest, HttpResponse.BodyHandlers.ofString());
        assertEquals(200, replay.statusCode());
        assertTrue(replay.body().contains("task.completed"), replay.body());
        assertFalse(replay.body().lines().anyMatch(line -> line.equals("id: " + lastCursor)));
        var result = send(client, "GET", "/api/v2/tasks/" + id + "/result", null, null);
        assertEquals(200, result.statusCode(), result.body());
        assertEquals(
                "http pi ok", JSON.readTree(result.body()).path("data").path("answer").asText());
        assertEquals(before + 1, calls.get());
    }

    @Test
    void cancellationThroughHttpStopsPiAndItsUpstream() throws Exception {
        var client = client();
        waiting = new CountDownLatch(1);
        int before = cancelled.get();
        String id = submit(client, "slow-input", "wait-cancel");
        assertTrue(waiting.await(10, TimeUnit.SECONDS));
        long revision =
                JSON.readTree(send(client, "GET", "/api/v2/tasks/" + id, null, null).body())
                        .path("revision")
                        .asLong();
        var response =
                send(
                        client,
                        "POST",
                        "/api/v2/tasks/" + id + "/cancel",
                        "cancel",
                        Map.of("expected_revision", revision));
        assertTrue(response.statusCode() == 200 || response.statusCode() == 202, response.body());
        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(5))
                .until(
                        () -> {
                            try {
                                return JSON.readTree(
                                                send(
                                                                client,
                                                                "GET",
                                                                "/api/v2/tasks/" + id,
                                                                null,
                                                                null)
                                                        .body())
                                        .path("status")
                                        .asText()
                                        .equals("CANCELLED");
                            } catch (Exception failure) {
                                return false;
                            }
                        });
        org.awaitility.Awaitility.await()
                .atMost(Duration.ofSeconds(5))
                .until(() -> cancelled.get() > before);
    }

    @AfterAll
    static void closeUpstream() {
        upstream.disposeNow();
    }
}
