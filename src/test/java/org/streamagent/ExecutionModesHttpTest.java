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
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.*;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;

import reactor.core.publisher.Flux;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Real HTTP, Worker and upstream SSE for all strategies, with legacy raw workflows disabled. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.routing.enabled=true",
            "agent.api.enabled=true",
            "agent.api.executions-enabled=true",
            "agent.api.multi-agent-enabled=true",
            "agent.api.workflows-enabled=false",
            "agent.api.agent-tasks-enabled=false",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.worker.max-active=2",
            "agent.models.mode=compatible",
            "agent.models.chat-model=execution-fixture",
            "agent.models.api-key=PRIVATE_PROVIDER_KEY",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.observability.ai.content-mode=off",
            "management.otlp.tracing.export.enabled=false",
            "management.tracing.sampling.probability=1.0",
            "spring.datasource.url=jdbc:h2:mem:execution-modes-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@Import(ExecutionModesHttpTest.Configuration.class)
@AutoConfigureObservability(metrics = false, tracing = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ExecutionModesHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Map<String, List<JsonNode>> CALLS = new ConcurrentHashMap<>();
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
                                                                        try {
                                                                            JsonNode input = null;
                                                                            String client = null;
                                                                            for (var message :
                                                                                    JSON.readTree(
                                                                                                    body)
                                                                                            .path(
                                                                                                    "messages")) {
                                                                                if (message.path(
                                                                                                "role")
                                                                                        .asText()
                                                                                        .equals(
                                                                                                "user"))
                                                                                    input =
                                                                                            JSON
                                                                                                    .readTree(
                                                                                                            message.path(
                                                                                                                            "content")
                                                                                                                    .asText());
                                                                                if (message.path(
                                                                                                "role")
                                                                                        .asText()
                                                                                        .equals(
                                                                                                "system"))
                                                                                    for (String id :
                                                                                            CALLS
                                                                                                    .keySet())
                                                                                        if (message.path(
                                                                                                        "content")
                                                                                                .asText()
                                                                                                .contains(
                                                                                                        "FIXTURE"
                                                                                                            + " "
                                                                                                                + id
                                                                                                                + " "))
                                                                                            client =
                                                                                                    id;
                                                                            }
                                                                            if (input == null
                                                                                    || client
                                                                                            == null)
                                                                                throw new IllegalArgumentException(
                                                                                        "fixture"
                                                                                            + " context"
                                                                                            + " missing");
                                                                            CALLS.get(client)
                                                                                    .add(
                                                                                            input
                                                                                                    .deepCopy());
                                                                            Object result;
                                                                            if (input.has(
                                                                                    "observations")) {
                                                                                int round =
                                                                                        input.path(
                                                                                                        "round")
                                                                                                .asInt();
                                                                                var observations =
                                                                                        input.path(
                                                                                                "observations");
                                                                                if (round == 1)
                                                                                    result =
                                                                                            Map.of(
                                                                                                    "action",
                                                                                                    "delegate",
                                                                                                    "calls",
                                                                                                    List
                                                                                                            .of(
                                                                                                                    Map
                                                                                                                            .of(
                                                                                                                                    "member",
                                                                                                                                    "helper",
                                                                                                                                    "input",
                                                                                                                                    Map
                                                                                                                                            .of(
                                                                                                                                                    "text",
                                                                                                                                                    input.path(
                                                                                                                                                                    "input")
                                                                                                                                                            .path(
                                                                                                                                                                    "text")
                                                                                                                                                            .asText()))));
                                                                                else if (round == 2)
                                                                                    result =
                                                                                            Map.of(
                                                                                                    "action",
                                                                                                    "delegate",
                                                                                                    "calls",
                                                                                                    List
                                                                                                            .of(
                                                                                                                    Map
                                                                                                                            .of(
                                                                                                                                    "member",
                                                                                                                                    "helper",
                                                                                                                                    "input",
                                                                                                                                    Map
                                                                                                                                            .of(
                                                                                                                                                    "text",
                                                                                                                                                    observations
                                                                                                                                                                    .get(
                                                                                                                                                                            0)
                                                                                                                                                                    .path(
                                                                                                                                                                            "result")
                                                                                                                                                                    .asText()
                                                                                                                                                            + "_refined"))));
                                                                                else
                                                                                    result =
                                                                                            Map.of(
                                                                                                    "action",
                                                                                                    "finish",
                                                                                                    "result",
                                                                                                    Map
                                                                                                            .of(
                                                                                                                    "answer",
                                                                                                                    observations
                                                                                                                            .get(
                                                                                                                                    1)
                                                                                                                            .path(
                                                                                                                                    "result")
                                                                                                                            .asText()));
                                                                            } else
                                                                                result =
                                                                                        Map.of(
                                                                                                "answer",
                                                                                                input.path(
                                                                                                                        "text")
                                                                                                                .asText()
                                                                                                        + "_member");
                                                                            String answer =
                                                                                    JSON
                                                                                            .writeValueAsString(
                                                                                                    result);
                                                                            int half =
                                                                                    answer.length()
                                                                                            / 2;
                                                                            var frames =
                                                                                    List.of(
                                                                                            frame(
                                                                                                    answer
                                                                                                            .substring(
                                                                                                                    0,
                                                                                                                    half)),
                                                                                            frame(
                                                                                                    answer
                                                                                                            .substring(
                                                                                                                    half)),
                                                                                            "data:"
                                                                                                + " {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
                                                                                            "data:"
                                                                                                + " {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7}}\n\n",
                                                                                            "data:"
                                                                                                + " [DONE]\n\n");
                                                                            return response.header(
                                                                                            "Content-Type",
                                                                                            "text/event-stream")
                                                                                    .sendString(
                                                                                            Flux
                                                                                                    .fromIterable(
                                                                                                            frames)
                                                                                                    .delayElements(
                                                                                                            Duration
                                                                                                                    .ofMillis(
                                                                                                                            5)));
                                                                        } catch (
                                                                                Exception invalid) {
                                                                            return Flux.error(
                                                                                    invalid);
                                                                        }
                                                                    })))
                    .bindNow();

    static String frame(String text) throws Exception {
        return "data: "
                + JSON.writeValueAsString(
                        Map.of(
                                "choices",
                                List.of(Map.of("index", 0, "delta", Map.of("content", text)))))
                + "\n\n";
    }

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + PROVIDER.port() + "/v1");
    }

    @TestConfiguration
    static class Configuration {
        @Bean
        Collector executionModeSpans() {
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
    @Autowired ExecutionDefinitions definitions;
    @Autowired AgentConfiguration agents;
    @Autowired JdbcTemplate db;
    @Autowired Collector collector;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @AfterAll
    void close() {
        PROVIDER.disposeNow();
        http.close();
    }

    JsonNode schema(String field) {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(field, Map.of("type", "string", "maxLength", 1000)),
                        "required",
                        List.of(field),
                        "additionalProperties",
                        false));
    }

    ExecutionDefinitions.CapabilityRef leaf(
            String client, String role, JsonNode input, JsonNode output) {
        String id = client + "-" + role;
        agents.create(
                new AgentConfiguration.Configuration(
                        id,
                        0,
                        "Execution fixture",
                        "FIXTURE " + client + " " + role + " PRIVATE_SYSTEM_PROMPT",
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
        access.register(new ApiAccess.Capability(id, "1", id, input, output, 120), "fixture");
        return new ExecutionDefinitions.CapabilityRef(id, "1");
    }

    HttpResponse<String> request(
            String method, String path, String key, String command, Object body, String trace)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("X-API-Key", key);
        if (command != null) builder.header("Idempotency-Key", command);
        if (trace != null) builder.header("traceparent", "00-" + trace + "-1111111111111111-01");
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else
            builder.header("Content-Type", "application/json")
                    .method(
                            method,
                            HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    List<JsonNode> websocket(String path, String key) throws Exception {
        var messages = new CopyOnWriteArrayList<JsonNode>();
        var closed = new CompletableFuture<Integer>();
        var listener =
                new WebSocket.Listener() {
                    final StringBuilder partial = new StringBuilder();

                    @Override
                    public void onOpen(WebSocket socket) {
                        socket.request(1);
                    }

                    @Override
                    public CompletionStage<?> onText(
                            WebSocket socket, CharSequence text, boolean last) {
                        partial.append(text);
                        if (last)
                            try {
                                messages.add(JSON.readTree(partial.toString()));
                                partial.setLength(0);
                            } catch (Exception malformed) {
                                closed.completeExceptionally(malformed);
                                socket.abort();
                            }
                        socket.request(1);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
                        closed.complete(status);
                        return CompletableFuture.completedFuture(null);
                    }

                    @Override
                    public void onError(WebSocket socket, Throwable error) {
                        closed.completeExceptionally(error);
                    }
                };
        var socket =
                http.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .header("X-API-Key", key)
                        .buildAsync(URI.create("ws://127.0.0.1:" + port + path), listener)
                        .get(5, TimeUnit.SECONDS);
        try {
            assertEquals(1000, closed.get(5, TimeUnit.SECONDS));
            return List.copyOf(messages);
        } finally {
            socket.abort();
        }
    }

    @ParameterizedTest
    @EnumSource(ExecutionDefinitions.Mode.class)
    void publishedModesReachValidatedResultsThroughOnePublicContract(ExecutionDefinitions.Mode mode)
            throws Exception {
        exercise(mode, false);
    }

    @Autowired TaskRouting routing;

    @ParameterizedTest
    @EnumSource(ExecutionDefinitions.Mode.class)
    void routedModesReachResultsAndReuseTheSameSseWebSocketAndTraceContract(
            ExecutionDefinitions.Mode mode) throws Exception {
        exercise(mode, true);
    }

    private void exercise(ExecutionDefinitions.Mode mode, boolean routed) throws Exception {
        String client = "mode-" + UUID.randomUUID().toString().substring(0, 8),
                trace = UUID.randomUUID().toString().replace("-", "");
        CALLS.put(client, new CopyOnWriteArrayList<>());
        var input = schema("text");
        var output = schema("answer");
        var member = leaf(client, "helper", input, output);
        var grants = new HashSet<>(Set.of(member.key()));
        var limits = new ExecutionDefinitions.Limits(320000, 120, 2, 5);
        ExecutionDefinitions.Single single = null;
        ExecutionDefinitions.Workflow workflow = null;
        ExecutionDefinitions.MultiAgent multi = null;
        int expected;
        switch (mode) {
            case SINGLE_AGENT -> {
                single = new ExecutionDefinitions.Single(member);
                expected = 1;
            }
            case WORKFLOW -> {
                var plan =
                        new WorkflowPlan(
                                List.of(
                                        new WorkflowPlan.Node(
                                                "first",
                                                member.id(),
                                                "1",
                                                JSON.createObjectNode(),
                                                List.of(),
                                                List.of()),
                                        new WorkflowPlan.Node(
                                                "last",
                                                member.id(),
                                                "1",
                                                JSON.createObjectNode(),
                                                List.of(),
                                                List.of(
                                                        new WorkflowPlan.Binding(
                                                                "text", "first", "/answer")))),
                                "last",
                                2,
                                320000,
                                120,
                                null);
                workflow =
                        new ExecutionDefinitions.Workflow(
                                plan,
                                List.of(
                                        new ExecutionDefinitions.InputBinding(
                                                "first", "text", "/text")));
                expected = 2;
            }
            case MULTI_AGENT -> {
                var planner =
                        leaf(
                                client,
                                "planner",
                                DynamicProtocol.inputSchema(),
                                DynamicProtocol.decisionSchema());
                grants.add(planner.key());
                multi =
                        new ExecutionDefinitions.MultiAgent(
                                planner,
                                List.of(
                                        new ExecutionDefinitions.Member(
                                                "helper", "Read and refine", member, "/answer")),
                                3);
                expected = 5;
            }
            default -> throw new AssertionError();
        }
        definitions.register(
                new ExecutionDefinitions.Publication(
                        client, "1", mode, input, output, limits, single, workflow, multi));
        access.save(
                new ApiAccess.Client(
                        client,
                        client,
                        "test",
                        true,
                        0,
                        grants,
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        definitions.saveGrants(client, 0, Set.of(client + "@1"));
        String key =
                access.issue(
                                client,
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        var body =
                Map.of(
                        "capability_id",
                        client,
                        "capability_version",
                        "1",
                        "input",
                        Map.of("text", "PRIVATE_INPUT"),
                        "business_reference",
                        Map.of("request_id", "PRIVATE_REFERENCE"));
        if (routed) {
            var target = new org.streamagent.domain.routing.RuleRouter.Target(client, "1");
            routing.publish(
                    client,
                    new org.streamagent.domain.routing.RuleRouter.Policy(
                            "router",
                            "1",
                            List.of(
                                    new org.streamagent.domain.routing.RuleRouter.Rule(
                                            "typed",
                                            100,
                                            List.of(
                                                    new org.streamagent.domain.routing.RuleRouter
                                                            .Condition(
                                                            "/task_type",
                                                            org.streamagent.domain.routing
                                                                    .RuleRouter.Operator.EQUALS,
                                                            JSON.valueToTree("exercise"))),
                                            target)),
                            null),
                    "fixture");
            routing.bind(
                    client,
                    new TaskRouting.Binding(0, "router", "1", TaskRouting.Mode.ACTIVE),
                    "fixture");
        }
        var requestBody =
                routed
                        ? Map.of(
                                "task_type",
                                "exercise",
                                "input",
                                Map.of("text", "PRIVATE_INPUT"),
                                "business_reference",
                                Map.of("request_id", "PRIVATE_REFERENCE"))
                        : body;
        String submitPath = routed ? "/api/v3/routes/dispatch" : "/api/v3/tasks";
        var accepted = request("POST", submitPath, key, "same-command", requestBody, trace);
        assertEquals(202, accepted.statusCode(), accepted.body());
        var receipt = JSON.readTree(accepted.body());
        String id = receipt.path(routed ? "task_id" : "id").asText();
        var submitted =
                routed
                        ? JSON.readTree(
                                request("GET", "/api/v3/tasks/" + id, key, null, null, null).body())
                        : receipt;
        assertEquals(mode.name(), submitted.path("mode").asText());
        assertEquals(
                routed
                        ? "/api/v3/routes/decisions/" + receipt.path("id").asText()
                        : "/api/v3/tasks/" + id,
                accepted.headers().firstValue("Location").orElseThrow());
        await().atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(
                        () -> {
                            var status =
                                    request("GET", "/api/v3/tasks/" + id, key, null, null, null);
                            assertEquals(200, status.statusCode(), status.body());
                            assertEquals(
                                    "COMPLETED",
                                    JSON.readTree(status.body()).path("status").asText(),
                                    status.body());
                        });
        var response = request("GET", "/api/v3/tasks/" + id + "/result", key, null, null, null);
        assertEquals(200, response.statusCode(), response.body());
        var result = JSON.readTree(response.body());
        assertEquals(mode.name(), result.path("mode").asText());
        String answer =
                switch (mode) {
                    case SINGLE_AGENT -> "PRIVATE_INPUT_member";
                    case WORKFLOW -> "PRIVATE_INPUT_member_member";
                    case MULTI_AGENT -> "PRIVATE_INPUT_member_refined_member";
                };
        assertEquals(answer, result.path("data").path("answer").asText());
        assertEquals(expected, CALLS.get(client).size());
        assertEquals(
                expected,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                                + " s.session_id=r.session_id WHERE s.tenant_id=?",
                        Integer.class,
                        ApiAccess.tenant(client)));
        if (mode == ExecutionDefinitions.Mode.MULTI_AGENT) {
            var planners =
                    CALLS.get(client).stream().filter(call -> call.has("observations")).toList();
            assertEquals(3, planners.size());
            assertEquals(0, planners.get(0).path("observations").size());
            assertEquals(1, planners.get(1).path("observations").size());
            assertEquals(2, planners.get(2).path("observations").size());
        }
        var replay = request("POST", submitPath, key, "same-command", requestBody, trace);
        assertEquals(202, replay.statusCode(), replay.body());
        assertEquals(id, JSON.readTree(replay.body()).path(routed ? "task_id" : "id").asText());
        assertEquals(expected, CALLS.get(client).size());
        var catalog = request("GET", "/api/v3/capabilities", key, null, null, null);
        assertEquals(200, catalog.statusCode());
        assertFalse(catalog.body().contains("systemPrompt"));
        assertFalse(catalog.body().contains("PRIVATE_"));
        var snapshot =
                JSON.readTree(request("GET", "/api/v3/tasks/" + id, key, null, null, null).body());
        assertEquals(expected, snapshot.path("nodes").size());
        for (var node : snapshot.path("nodes")) {
            assertTrue(node.path("links").path("events").asText().startsWith("/api/v1/tasks/"));
            assertEquals("COMPLETED", node.path("status").asText());
        }
        String eventsPath = "/api/v3/tasks/" + id + "/events";
        assertEquals(eventsPath, snapshot.path("links").path("events").asText());
        assertEquals(eventsPath + "/ws", snapshot.path("links").path("websocket_events").asText());
        var delivered =
                request("GET", eventsPath + "?consumer=mode-observer", key, null, null, null);
        assertEquals(200, delivered.statusCode(), delivered.body());
        assertTrue(
                delivered
                        .headers()
                        .firstValue("Content-Type")
                        .orElse("")
                        .startsWith("text/event-stream"));
        assertFalse(
                delivered.body().contains("PRIVATE_"),
                "parent progress must not copy model results, inputs, prompts or business"
                        + " references");
        var journal = new ArrayList<JsonNode>();
        for (String line : delivered.body().split("\\R"))
            if (line.startsWith("data:")) {
                var event = JSON.readTree(line.substring(5).strip());
                if (event.has("event_id")) journal.add(event);
            }
        assertFalse(journal.isEmpty());
        assertEquals("task.accepted", journal.getFirst().path("type").asText());
        assertEquals("task.completed", journal.getLast().path("type").asText());
        assertEquals(
                expected,
                journal.stream()
                        .filter(event -> event.path("type").asText().equals("node.completed"))
                        .count());
        long sequence = 0;
        for (var event : journal) {
            assertEquals("3", event.path("protocol_version").asText());
            assertEquals(id, event.path("task_id").asText());
            assertEquals(++sequence, Long.parseLong(event.path("sequence").asText()));
            assertEquals(id + ":" + sequence, event.path("event_id").asText());
        }
        String finalEvent = id + ":" + sequence;
        assertEquals(finalEvent, snapshot.path("last_event_id").asText());
        var acknowledgement =
                request(
                        "POST",
                        "/api/v3/tasks/" + id + "/consumers/mode-observer/ack",
                        key,
                        null,
                        Map.of("event_id", finalEvent),
                        null);
        assertEquals(200, acknowledgement.statusCode(), acknowledgement.body());
        assertEquals(
                finalEvent,
                JSON.readTree(acknowledgement.body()).path("last_ack_event_id").asText());
        var resumed = request("GET", eventsPath + "?consumer=mode-observer", key, null, null, null);
        assertEquals(200, resumed.statusCode(), resumed.body());
        assertTrue(resumed.body().contains("event:task.snapshot"));
        assertFalse(
                resumed.body().lines().anyMatch(line -> line.startsWith("id:")),
                "acknowledged journal events must not be delivered again");
        var socketFrames = websocket(eventsPath + "/ws", key);
        assertFalse(socketFrames.toString().contains("PRIVATE_"));
        var socketJournal =
                socketFrames.stream()
                        .filter(frame -> frame.has("id"))
                        .map(frame -> frame.path("data"))
                        .toList();
        assertTrue(
                journal.equals(socketJournal),
                () ->
                        "SSE and production WebSocket journals differ; socket frames="
                                + socketFrames);
        assertEquals(
                expected,
                CALLS.get(client).size(),
                "observing and acknowledging never execute another model request");
        await().atMost(Duration.ofSeconds(5))
                .untilAsserted(
                        () -> {
                            var spans =
                                    collector.spans.stream()
                                            .filter(
                                                    span ->
                                                            id.equals(
                                                                    span.getAttributes()
                                                                            .get(
                                                                                    AttributeKey
                                                                                            .stringKey(
                                                                                                    "workflow.id"))))
                                            .toList();
                            assertTrue(
                                    spans.stream()
                                            .anyMatch(
                                                    span ->
                                                            span.getName()
                                                                    .equals(
                                                                            "agent.execution.submit")));
                            if (routed)
                                assertTrue(
                                        spans.stream()
                                                .anyMatch(
                                                        span ->
                                                                span.getName()
                                                                        .equals("agent.routing")));
                            assertEquals(
                                    expected,
                                    spans.stream()
                                            .filter(
                                                    span ->
                                                            span.getName()
                                                                    .equals("agent.model.request"))
                                            .count());
                            assertEquals(
                                    Set.of(trace),
                                    new HashSet<>(
                                            spans.stream().map(SpanData::getTraceId).toList()));
                            for (var span : spans)
                                assertFalse(span.getAttributes().toString().contains("PRIVATE_"));
                            for (var span :
                                    spans.stream()
                                            .filter(
                                                    span ->
                                                            span.getName()
                                                                    .equals("agent.model.request"))
                                            .toList())
                                assertEquals(
                                        mode.name(),
                                        span.getAttributes()
                                                .get(AttributeKey.stringKey("execution.mode")));
                        });
    }
}
