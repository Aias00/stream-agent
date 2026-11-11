package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.worker.tools.ToolRegistry;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Real HTTP admission -> durable handoff -> Worker/model/tool -> replay and business ACK. */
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
            "agent.models.chat-model=trace-fixture",
            "agent.models.api-key=PRIVATE_PROVIDER_KEY",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=true",
            "agent.tools.allowed=trace_lookup",
            "agent.tools.max-rounds=3",
            "agent.observability.ai.content-mode=off",
            "agent.login.enabled=false",
            "management.otlp.tracing.export.enabled=false",
            "management.tracing.sampling.probability=1.0",
            "spring.datasource.url=jdbc:h2:mem:api-task-observability;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@Import(ApiTaskObservabilityIntegrationTest.Configuration.class)
@AutoConfigureObservability(metrics = false, tracing = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApiTaskObservabilityIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final reactor.netty.DisposableServer PROVIDER =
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
                                                                        if (body.contains(
                                                                                "PRIVATE_FAIL"))
                                                                            return response.status(
                                                                                            502)
                                                                                    .sendString(
                                                                                            reactor
                                                                                                    .core
                                                                                                    .publisher
                                                                                                    .Mono
                                                                                                    .just(
                                                                                                            "PRIVATE_PROVIDER_ERROR"));
                                                                        try {
                                                                            JsonNode input =
                                                                                    JSON.readTree(
                                                                                            body);
                                                                            boolean toolReply =
                                                                                    false;
                                                                            for (var message :
                                                                                    input.path(
                                                                                            "messages"))
                                                                                if (message.path(
                                                                                                "role")
                                                                                        .asText()
                                                                                        .equals(
                                                                                                "tool"))
                                                                                    toolReply =
                                                                                            true;
                                                                            boolean call =
                                                                                    input.has(
                                                                                                    "tools")
                                                                                            && !toolReply;
                                                                            var frames =
                                                                                    new ArrayList<
                                                                                            String>();
                                                                            if (call)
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
                                                                                                                                                "trace_call",
                                                                                                                                                "type",
                                                                                                                                                "function",
                                                                                                                                                "function",
                                                                                                                                                Map
                                                                                                                                                        .of(
                                                                                                                                                                "name",
                                                                                                                                                                "trace_lookup",
                                                                                                                                                                "arguments",
                                                                                                                                                                "{}"))))));
                                                                            else
                                                                                for (String part :
                                                                                        body
                                                                                                        .contains(
                                                                                                                "PRIVATE_INVALID")
                                                                                                ? List
                                                                                                        .of(
                                                                                                                "not-json")
                                                                                                : List
                                                                                                        .of(
                                                                                                                "{\"answer\":",
                                                                                                                "\"PRIVATE_RESULT\"",
                                                                                                                "}"))
                                                                                    frames.add(
                                                                                            frame(
                                                                                                    Map
                                                                                                            .of(
                                                                                                                    "content",
                                                                                                                    part)));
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
                                                                                                                                                            "index",
                                                                                                                                                            0,
                                                                                                                                                            "delta",
                                                                                                                                                            Map
                                                                                                                                                                    .of(),
                                                                                                                                                            "finish_reason",
                                                                                                                                                            call
                                                                                                                                                                    ? "tool_calls"
                                                                                                                                                                    : "stop"))))
                                                                                            + "\n\n");
                                                                            frames.add(
                                                                                    "data:"
                                                                                        + " {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7}}\n\n");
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
                                                                                                                            20)));
                                                                        } catch (
                                                                                Exception invalid) {
                                                                            return reactor.core
                                                                                    .publisher.Flux
                                                                                    .error(invalid);
                                                                        }
                                                                    })))
                    .bindNow();

    static String frame(Object delta) throws Exception {
        return "data: "
                + JSON.writeValueAsString(
                        Map.of("choices", List.of(Map.of("index", 0, "delta", delta))))
                + "\n\n";
    }

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + PROVIDER.port() + "/v1");
    }

    @AfterAll
    static void stopProvider() {
        PROVIDER.disposeNow();
    }

    @TestConfiguration
    static class Configuration {
        @Bean
        Collector collectedTaskSpans() {
            return new Collector();
        }
    }

    static class Collector implements SpanProcessor {
        final Queue<SpanData> spans = new ConcurrentLinkedQueue<>();

        public void onStart(Context parent, ReadWriteSpan span) {}

        public boolean isStartRequired() {
            return false;
        }

        public void onEnd(ReadableSpan span) {
            spans.add(span.toSpanData());
        }

        public boolean isEndRequired() {
            return true;
        }
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ToolRegistry tools;
    @Autowired JdbcTemplate db;
    @Autowired Collector collector;

    static String tag(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    static JsonNode schema() {
        return JSON.valueToTree(Map.of("type", "object", "additionalProperties", true));
    }

    @BeforeAll
    void registerTool() {
        tools.registerServiceReadOnly(
                "trace_lookup",
                "1",
                "Read a fixture",
                schema(),
                schema(),
                (ctx, args) -> Map.of("value", "PRIVATE_TOOL_RESULT"));
    }

    record Task(
            String id, String key, String client, String traceId, String command, int protocol) {}

    Task submit(int protocol, String input) throws Exception {
        String client = "trace-" + UUID.randomUUID().toString().substring(0, 8),
                trace = UUID.randomUUID().toString().replace("-", ""),
                command = "PRIVATE_IDEMPOTENCY_" + UUID.randomUUID();
        var allowed = protocol == 1 ? List.<String>of() : List.of("trace_lookup");
        agents.create(
                new AgentConfiguration.Configuration(
                        client,
                        0,
                        "Trace fixture",
                        "PRIVATE_SYSTEM",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        allowed,
                        3,
                        0,
                        0),
                "fixture");
        var cap = new ApiAccess.Capability(client, "1", client, schema(), schema(), 120);
        if (protocol == 1) access.register(cap, "fixture");
        else
            access.registerAgentTask(
                    cap,
                    new AgentTaskPolicy(
                            List.of(
                                    new AgentTaskPolicy.ToolContract(
                                            "trace_lookup", "1", schema(), schema()))),
                    "fixture");
        access.save(
                new ApiAccess.Client(
                        client,
                        client,
                        "test",
                        true,
                        0,
                        Set.of(client + "@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        String key =
                access.issue(
                                client,
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        var response =
                request(
                        "POST",
                        "/api/v" + protocol + "/tasks",
                        key,
                        command,
                        Map.of(
                                "capability_id",
                                client,
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", input),
                                "business_reference",
                                Map.of("private", "PRIVATE_BUSINESS_REFERENCE")),
                        trace);
        assertEquals(202, response.statusCode(), response.body());
        return new Task(
                JSON.readTree(response.body()).path("id").asText(),
                key,
                client,
                trace,
                command,
                protocol);
    }

    HttpResponse<String> request(
            String method, String path, String key, String command, Object body, String trace)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("X-API-Key", key);
        if (command != null) request.header("Idempotency-Key", command);
        if (trace != null) request.header("traceparent", "00-" + trace + "-1111111111111111-01");
        if (body != null)
            request.header("Content-Type", "application/json")
                    .method(
                            method,
                            HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        else request.method(method, HttpRequest.BodyPublishers.noBody());
        try (var http = HttpClient.newHttpClient()) {
            return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }
    }

    List<ServerSentEvent<JsonNode>> events(Task task, String cursor) {
        var request =
                org.springframework.web.reactive.function.client.WebClient.create(
                                "http://127.0.0.1:" + port)
                        .get()
                        .uri(
                                "/api/v"
                                        + task.protocol()
                                        + "/tasks/"
                                        + task.id()
                                        + "/events?preview=true&consumer=trace-check")
                        .header("X-API-Key", task.key());
        if (cursor != null) request.header("Last-Event-ID", cursor);
        return request.retrieve()
                .bodyToFlux(
                        new org.springframework.core.ParameterizedTypeReference<
                                ServerSentEvent<JsonNode>>() {})
                .filter(e -> e.id() != null)
                .collectList()
                .block(Duration.ofSeconds(20));
    }

    List<SpanData> spans(Task task) {
        return collector.spans.stream()
                .filter(s -> task.id().equals(tag(s, "api.task_id")))
                .toList();
    }

    SpanData span(Task task, String name) {
        return spans(task).stream()
                .filter(
                        s ->
                                s.getName().equals(name)
                                        || name.equals(tag(s, "agent.operation.name")))
                .findFirst()
                .orElseThrow();
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2})
    void submissionExecutionReplayAndAckShareOneDurableTrace(int protocol) throws Exception {
        var task = submit(protocol, "PRIVATE_INPUT");
        var first = events(task, null);
        assertNotNull(first);
        assertFalse(first.isEmpty());
        String end = first.getLast().id();
        assertEquals("task.completed", first.getLast().event());
        var replay = events(task, end);
        assertEquals(first.getFirst().id(), replay.getFirst().id());
        var ack =
                request(
                        "POST",
                        "/api/v" + protocol + "/tasks/" + task.id() + "/consumers/trace-check/ack",
                        task.key(),
                        null,
                        Map.of("event_id", end),
                        null);
        assertEquals(200, ack.statusCode(), ack.body());
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(
                        () ->
                                assertTrue(
                                        spans(task).stream()
                                                .map(
                                                        s ->
                                                                Objects.toString(
                                                                        tag(
                                                                                s,
                                                                                "agent.operation.name"),
                                                                        s.getName()))
                                                .toList()
                                                .containsAll(
                                                        List.of(
                                                                "agent.api.submit",
                                                                "agent.task.queue",
                                                                "agent.run",
                                                                "agent.model.request",
                                                                "agent.task.output",
                                                                "agent.task.complete",
                                                                "agent.api.events",
                                                                "agent.api.ack"))));
        var observed = spans(task);
        assertEquals(
                Set.of(task.traceId()),
                new HashSet<>(observed.stream().map(SpanData::getTraceId).toList()));
        var submit = span(task, "agent.api.submit");
        var run = span(task, "agent.run");
        var queue = span(task, "agent.task.queue");
        assertEquals(submit.getSpanId(), run.getParentSpanId());
        assertEquals(submit.getSpanId(), queue.getParentSpanId());
        assertNotEquals(
                "1111111111111111",
                submit.getParentSpanId(),
                "Admission must inherit the server HTTP observation, not bypass it with the remote"
                        + " header");
        await().atMost(Duration.ofSeconds(3))
                .until(
                        () ->
                                collector.spans.stream()
                                        .anyMatch(
                                                s ->
                                                        s.getSpanId()
                                                                .equals(submit.getParentSpanId())));
        String runId =
                db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?",
                        String.class,
                        task.id());
        assertEquals(
                "00-" + task.traceId() + "-" + submit.getSpanId() + "-01",
                db.queryForObject(
                        "SELECT trace_parent FROM agent_run WHERE run_id=?", String.class, runId));
        long
                queued =
                        db.queryForObject(
                                "SELECT MAX(occurred_at) FROM agent_run_transition WHERE run_id=?"
                                        + " AND kind='RUN' AND to_status='CREATED'",
                                Long.class,
                                runId),
                started =
                        db.queryForObject(
                                "SELECT started_at FROM agent_run WHERE run_id=?",
                                Long.class,
                                runId);
        assertEquals(queued * 1000000, queue.getStartEpochNanos());
        assertEquals(started * 1000000, queue.getEndEpochNanos());
        assertEquals(
                1,
                observed.stream().filter(s -> s.getName().equals("agent.task.output")).count(),
                "Output tracing must aggregate chunks");
        assertEquals("publisher", tag(span(task, "agent.api.events"), "delivery_boundary"));
        assertEquals("committed", tag(span(task, "agent.api.ack"), "ack.outcome"));
        assertEquals(
                protocol == 1 ? 1 : 2,
                observed.stream().filter(s -> s.getName().equals("agent.model.request")).count());
        if (protocol == 2)
            assertEquals(
                    1,
                    observed.stream().filter(s -> s.getName().equals("agent.tool.call")).count());
        for (var s : observed) {
            assertEquals(task.client(), tag(s, "api.client_id"));
            assertEquals(task.id(), tag(s, "langfuse.observation.metadata.task_id"));
            String attrs = s.getAttributes().toString();
            assertFalse(attrs.contains("PRIVATE_"));
            assertFalse(attrs.contains(task.key()));
        }
    }

    @Test
    void providerFailureAndInvalidResultAreVisibleWithoutExportingPrivateContent()
            throws Exception {
        for (String input : List.of("PRIVATE_FAIL", "PRIVATE_INVALID")) {
            var task = submit(1, input);
            var events = events(task, null);
            assertEquals("task.failed", events.getLast().event());
            String expected =
                    input.equals("PRIVATE_FAIL") ? "agent.task.fail" : "agent.task.complete";
            await().atMost(Duration.ofSeconds(5))
                    .until(() -> spans(task).stream().anyMatch(s -> s.getName().equals(expected)));
            assertEquals(
                    Set.of(task.traceId()),
                    new HashSet<>(spans(task).stream().map(SpanData::getTraceId).toList()));
            if (input.equals("PRIVATE_FAIL"))
                assertEquals(
                        "ERROR",
                        tag(span(task, "agent.model.request"), "langfuse.observation.level"));
            else
                assertEquals(
                        "ERROR",
                        tag(span(task, "agent.task.complete"), "langfuse.observation.level"));
            assertTrue(
                    spans(task).stream()
                            .noneMatch(s -> s.getAttributes().toString().contains("PRIVATE_")));
        }
    }
}
