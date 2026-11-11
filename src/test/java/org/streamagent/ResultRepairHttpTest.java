package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.*;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;

import java.net.*;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "management.otlp.tracing.export.enabled=false",
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.models.mode=compatible",
            "agent.models.chat-model=repair-fixture",
            "agent.models.tts-enabled=false",
            "agent.results.repair.clients=repair-app",
            "agent.results.repair.max-attempts=1",
            "spring.datasource.url=jdbc:h2:mem:repair-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ResultRepairHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static com.sun.net.httpserver.HttpServer provider;
    static final AtomicInteger business = new AtomicInteger(), repairs = new AtomicInteger();
    static final AtomicBoolean changeFact = new AtomicBoolean();
    static final AtomicBoolean violateLength = new AtomicBoolean();
    static final List<JsonNode> requests = new CopyOnWriteArrayList<>();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) throws Exception {
        provider =
                com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.setExecutor(Executors.newVirtualThreadPerTaskExecutor());
        provider.createContext(
                "/v1/chat/completions",
                e -> {
                    JsonNode request = JSON.readTree(e.getRequestBody().readAllBytes());
                    requests.add(request);
                    boolean repair =
                            request.path("messages")
                                    .get(0)
                                    .path("content")
                                    .asText()
                                    .startsWith("Repair only");
                    if (repair) repairs.incrementAndGet();
                    else business.incrementAndGet();
                    String result =
                            repair
                                    ? (changeFact.get()
                                            ? "{\"answer\":\"invented\"}"
                                            : "{\"answer\":\"ok\"}")
                                    : (violateLength.get()
                                            ? JSON.writeValueAsString(
                                                    Map.of("answer", "x".repeat(100)))
                                            : changeFact.get()
                                                    ? "{\"answer\":7}"
                                                    : "{\"answer\":\"ok\",\"extra\":true}");
                    String content =
                            JSON.writeValueAsString(
                                    Map.of(
                                            "choices",
                                            List.of(
                                                    Map.of(
                                                            "index",
                                                            0,
                                                            "delta",
                                                            Map.of("content", result)))));
                    String data =
                            "data: "
                                    + content
                                    + "\n\n"
                                    + "data:"
                                    + " {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                    + "data:"
                                    + " {\"choices\":[],\"usage\":{\"prompt_tokens\":17,\"completion_tokens\":5}}\n\n"
                                    + "data: [DONE]\n\n";
                    byte[] bytes = data.getBytes(StandardCharsets.UTF_8);
                    e.getResponseHeaders().add("Content-Type", "text/event-stream");
                    e.sendResponseHeaders(200, bytes.length);
                    try (var out = e.getResponseBody()) {
                        out.write(bytes);
                    } finally {
                        e.close();
                    }
                });
        provider.start();
        properties.add(
                "agent.models.base-url",
                () -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1");
    }

    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @LocalServerPort int port;
    String key;
    final HttpClient http = HttpClient.newHttpClient();

    @BeforeAll
    void setup() throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        "repair-agent",
                        0,
                        "Repair",
                        "Return JSON",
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
                "fixture");
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"additionalProperties\":false,\"properties\":{\"answer\":{\"type\":\"string\",\"maxLength\":8}},\"required\":[\"answer\"]}");
        access.register(
                new ApiAccess.Capability("repair", "1", "repair-agent", input, output, 120),
                "fixture");
        access.save(
                new ApiAccess.Client(
                        "repair-app",
                        "Repair",
                        "test",
                        true,
                        0,
                        Set.of("repair@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        key =
                access.issue(
                                "repair-app",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
    }

    JsonNode request(String method, String path, Object body, String idem) throws Exception {
        var r =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .header("X-API-Key", key)
                        .timeout(Duration.ofSeconds(10));
        if (idem != null) r.header("Idempotency-Key", idem);
        if (body == null) r.GET();
        else
            r.header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        var result = http.send(r.build(), HttpResponse.BodyHandlers.ofString());
        assertTrue(result.statusCode() == 200 || result.statusCode() == 202, result.body());
        return JSON.readTree(result.body());
    }

    @BeforeEach
    void reset() {
        changeFact.set(false);
        violateLength.set(false);
    }

    @AfterAll
    void close() {
        provider.stop(0);
        http.close();
    }

    @Test
    void repairsOutputLocallyWithoutExtraProviderCall() throws Exception {
        changeFact.set(false);
        int before = business.get(), prior = repairs.get();
        String task =
                request(
                                "POST",
                                "/api/v1/tasks",
                                Map.of(
                                        "capability_id",
                                        "repair",
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "do business once")),
                                "valid-repair")
                        .path("id")
                        .asText();
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        request("GET", "/api/v1/tasks/" + task, null, null)
                                                .path("status")
                                                .asText()));
        assertEquals(before + 1, business.get());
        assertEquals(prior, repairs.get());
        assertEquals(
                "ok",
                request("GET", "/api/v1/tasks/" + task + "/result", null, null)
                        .path("data")
                        .path("answer")
                        .asText());
        var usage = request("GET", "/api/v1/tasks/" + task + "/usage", null, null);
        assertEquals(1, usage.path("model_calls").asInt());
        assertEquals(22, usage.path("total_tokens").asInt());
        assertTrue(usage.path("complete").asBoolean());
        assertEquals(
                "VALIDATED",
                request("GET", "/api/v1/tasks/" + task, null, null)
                        .path("result_repair")
                        .path("status")
                        .asText());
        assertEquals(
                "{\"answer\":\"ok\",\"extra\":true}",
                db.queryForObject(
                        "SELECT o.candidate_text FROM agent_result_original o JOIN agent_api_task t"
                                + " ON t.run_id=o.run_id WHERE t.task_id=?",
                        String.class,
                        task));
        assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_tool_call", Integer.class));
        for (var r : requests)
            if (r.path("messages").get(0).path("content").asText().startsWith("Repair only")) {
                assertFalse(r.has("tools"));
                assertEquals(2, r.path("messages").size());
            }
    }

    @Test
    void overlongBusinessFieldsFailImmediatelyWithoutModelCompression() throws Exception {
        violateLength.set(true);
        int before = business.get(), prior = repairs.get();
        String task =
                request(
                                "POST",
                                "/api/v1/tasks",
                                Map.of(
                                        "capability_id",
                                        "repair",
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "preserve long fact")),
                                "overlong-repair")
                        .path("id")
                        .asText();
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "FAILED",
                                        request("GET", "/api/v1/tasks/" + task, null, null)
                                                .path("status")
                                                .asText()));
        assertEquals(before + 1, business.get());
        assertEquals(prior, repairs.get());
        var result = request("GET", "/api/v1/tasks/" + task, null, null);
        assertEquals("UNREPAIRABLE", result.path("result_repair").path("mode").asText());
        assertEquals(
                "RESULT_REPAIR_VALUE_CONSTRAINT",
                result.path("result_repair").path("error_code").asText());
        var usage = request("GET", "/api/v1/tasks/" + task + "/usage", null, null);
        assertEquals(1, usage.path("model_calls").asInt());
    }

    @Test
    void changedBusinessFactsAreRejectedAndOriginalRemainsFailed() throws Exception {
        changeFact.set(true);
        int before = business.get();
        String task =
                request(
                                "POST",
                                "/api/v1/tasks",
                                Map.of(
                                        "capability_id",
                                        "repair",
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "preserve facts")),
                                "invalid-repair")
                        .path("id")
                        .asText();
        await().atMost(Duration.ofSeconds(20))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "FAILED",
                                        request("GET", "/api/v1/tasks/" + task, null, null)
                                                .path("status")
                                                .asText()));
        assertEquals(before + 1, business.get());
        var result = request("GET", "/api/v1/tasks/" + task, null, null);
        assertEquals("RESULT_SCHEMA_INVALID", result.path("error").asText());
        assertEquals("INVALID", result.path("result_repair").path("status").asText());
    }
}
