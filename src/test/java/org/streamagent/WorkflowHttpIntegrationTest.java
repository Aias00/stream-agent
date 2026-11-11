package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.*;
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

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * HTTP plan -> parallel real Workers/provider SSE -> validated bindings -> aggregate task, tracing
 * and ACK.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.workflows-enabled=true",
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
            "agent.models.chat-model=workflow-fixture",
            "agent.models.api-key=PRIVATE_PROVIDER_KEY",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.observability.ai.content-mode=off",
            "management.otlp.tracing.export.enabled=false",
            "management.tracing.sampling.probability=1.0",
            "spring.datasource.url=jdbc:h2:mem:workflow-http-integration;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@Import(WorkflowHttpIntegrationTest.Configuration.class)
@AutoConfigureObservability(metrics = false, tracing = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkflowHttpIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Map<String, Scenario> SCENARIOS = new ConcurrentHashMap<>();

    record ProviderCall(String stage, JsonNode input, List<String> systemPrompts) {}

    static final class Scenario {
        final boolean fail;
        final Sinks.Empty<Void> release = Sinks.empty();
        final List<ProviderCall> calls = new CopyOnWriteArrayList<>();

        Scenario(boolean fail) {
            this.fail = fail;
        }

        long count(String stage) {
            return calls.stream().filter(call -> call.stage().equals(stage)).count();
        }
    }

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
                                                                            var messages =
                                                                                    JSON.readTree(
                                                                                                    body)
                                                                                            .path(
                                                                                                    "messages");
                                                                            JsonNode input = null;
                                                                            var system =
                                                                                    new ArrayList<
                                                                                            String>();
                                                                            for (var message :
                                                                                    messages) {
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
                                                                                    system.add(
                                                                                            message.path(
                                                                                                            "content")
                                                                                                    .asText());
                                                                            }
                                                                            if (input == null)
                                                                                throw new IllegalArgumentException(
                                                                                        "fixture"
                                                                                            + " input"
                                                                                            + " missing");
                                                                            var scenario =
                                                                                    SCENARIOS.get(
                                                                                            input.path(
                                                                                                            "scenario")
                                                                                                    .asText());
                                                                            if (scenario == null)
                                                                                throw new IllegalArgumentException(
                                                                                        "unknown"
                                                                                            + " fixture");
                                                                            String stage =
                                                                                    input.path(
                                                                                                    "stage")
                                                                                            .asText();
                                                                            scenario.calls.add(
                                                                                    new ProviderCall(
                                                                                            stage,
                                                                                            input
                                                                                                    .deepCopy(),
                                                                                            List
                                                                                                    .copyOf(
                                                                                                            system)));
                                                                            if (scenario.fail
                                                                                    && stage.equals(
                                                                                            "left"))
                                                                                return scenario.release
                                                                                        .asMono()
                                                                                        .thenMany(
                                                                                                response.status(
                                                                                                                502)
                                                                                                        .sendString(
                                                                                                                Mono
                                                                                                                        .just(
                                                                                                                                "PRIVATE_PROVIDER_ERROR")));
                                                                            String value =
                                                                                    switch (stage) {
                                                                                        case "left" ->
                                                                                                "PRIVATE_LEFT_RESULT";
                                                                                        case "right" ->
                                                                                                "PRIVATE_RIGHT_RESULT";
                                                                                        case "merge" ->
                                                                                                input.path(
                                                                                                                        "left")
                                                                                                                .asText()
                                                                                                        + " + "
                                                                                                        + input.path(
                                                                                                                        "right")
                                                                                                                .asText();
                                                                                        default ->
                                                                                                throw new IllegalArgumentException(
                                                                                                        "unknown"
                                                                                                            + " stage");
                                                                                    };
                                                                            String answer =
                                                                                    JSON
                                                                                            .writeValueAsString(
                                                                                                    Map
                                                                                                            .of(
                                                                                                                    stage
                                                                                                                                    .equals(
                                                                                                                                            "merge")
                                                                                                                            ? "answer"
                                                                                                                            : "value",
                                                                                                                    value));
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
                                                                                            scenario.release
                                                                                                    .asMono()
                                                                                                    .thenMany(
                                                                                                            Flux
                                                                                                                    .fromIterable(
                                                                                                                            frames)
                                                                                                                    .delayElements(
                                                                                                                            Duration
                                                                                                                                    .ofMillis(
                                                                                                                                            20))));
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
        Collector workflowSpans() {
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
    @Autowired JdbcTemplate db;
    @Autowired Collector collector;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @AfterAll
    void close() {
        SCENARIOS.values().forEach(s -> s.release.tryEmitEmpty());
        PROVIDER.disposeNow();
        http.close();
    }

    record Workflow(
            String id,
            String client,
            String key,
            String command,
            String trace,
            Map<String, Object> plan,
            Scenario scenario) {}

    Workflow submit(boolean fail) throws Exception {
        String client = "wf-http-" + UUID.randomUUID().toString().substring(0, 8),
                trace = UUID.randomUUID().toString().replace("-", ""),
                command = "PRIVATE_COMMAND_" + UUID.randomUUID();
        var scenario = new Scenario(fail);
        SCENARIOS.put(client, scenario);
        var grants = new HashSet<String>();
        for (String stage : List.of("left", "right", "merge")) {
            String agent = client + "-" + stage;
            grants.add(agent + "@1");
            agents.create(
                    new AgentConfiguration.Configuration(
                            agent,
                            0,
                            "Workflow " + stage,
                            "PRIVATE_ROLE_" + stage.toUpperCase(Locale.ROOT),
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
            var properties = new LinkedHashMap<String, Object>();
            properties.put("scenario", Map.of("type", "string"));
            properties.put("stage", Map.of("type", "string"));
            if (stage.equals("merge")) {
                properties.put("left", Map.of("type", "string"));
                properties.put("right", Map.of("type", "string"));
            } else properties.put("text", Map.of("type", "string"));
            var input =
                    JSON.valueToTree(
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    properties,
                                    "required",
                                    new ArrayList<>(properties.keySet()),
                                    "additionalProperties",
                                    false));
            String field = stage.equals("merge") ? "answer" : "value";
            var result =
                    JSON.valueToTree(
                            Map.of(
                                    "type",
                                    "object",
                                    "properties",
                                    Map.of(field, Map.of("type", "string")),
                                    "required",
                                    List.of(field),
                                    "additionalProperties",
                                    false));
            access.register(
                    new ApiAccess.Capability(agent, "1", agent, input, result, 120), "fixture");
        }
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
        String key = key(client, ApiAccess.SCOPES);
        var plan = new LinkedHashMap<String, Object>();
        plan.put(
                "nodes",
                List.of(
                        Map.of(
                                "id",
                                "left",
                                "capability_id",
                                client + "-left",
                                "capability_version",
                                "1",
                                "input",
                                Map.of(
                                        "scenario",
                                        client,
                                        "stage",
                                        "left",
                                        "text",
                                        "PRIVATE_LEFT_INPUT")),
                        Map.of(
                                "id",
                                "right",
                                "capability_id",
                                client + "-right",
                                "capability_version",
                                "1",
                                "input",
                                Map.of(
                                        "scenario",
                                        client,
                                        "stage",
                                        "right",
                                        "text",
                                        "PRIVATE_RIGHT_INPUT")),
                        Map.of(
                                "id",
                                "merge",
                                "capability_id",
                                client + "-merge",
                                "capability_version",
                                "1",
                                "input",
                                Map.of("scenario", client, "stage", "merge"),
                                "bindings",
                                List.of(
                                        Map.of(
                                                "input_key",
                                                "left",
                                                "from_node",
                                                "left",
                                                "result_pointer",
                                                "/value"),
                                        Map.of(
                                                "input_key",
                                                "right",
                                                "from_node",
                                                "right",
                                                "result_pointer",
                                                "/value")))));
        plan.put("result_node", "merge");
        plan.put("max_parallel", 2);
        plan.put("max_tokens", 192000);
        plan.put("deadline_seconds", 60);
        plan.put("business_reference", Map.of("private", "PRIVATE_BUSINESS_REFERENCE"));
        var response = request("POST", "/api/v2/workflows", key, command, plan, trace);
        assertEquals(202, response.statusCode(), response.body());
        String id = JSON.readTree(response.body()).path("id").asText();
        assertEquals(
                "/api/v2/workflows/" + id, response.headers().firstValue("Location").orElseThrow());
        return new Workflow(id, client, key, command, trace, plan, scenario);
    }

    String key(String client, Set<String> scopes) {
        return access.issue(
                        client,
                        new ApiAccess.KeyRequest(scopes, System.currentTimeMillis() + 3600000),
                        "fixture")
                .apiKey();
    }

    HttpResponse<String> request(
            String method, String path, String key, String command, Object body, String trace)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10));
        if (key != null) builder.header("X-API-Key", key);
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

    JsonNode read(Workflow workflow) throws Exception {
        var response =
                request(
                        "GET",
                        "/api/v2/workflows/" + workflow.id(),
                        workflow.key(),
                        null,
                        null,
                        null);
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    JsonNode terminal(Workflow workflow, String status) {
        var found = new java.util.concurrent.atomic.AtomicReference<JsonNode>();
        await().atMost(Duration.ofSeconds(15))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(
                        () -> {
                            var view = read(workflow);
                            assertEquals(status, view.path("status").asText(), view.toString());
                            found.set(view);
                        });
        return found.get();
    }

    JsonNode node(JsonNode view, String id) {
        for (var value : view.path("nodes")) if (value.path("id").asText().equals(id)) return value;
        throw new AssertionError("missing node " + id);
    }

    List<Map<String, Object>> children(Workflow workflow) {
        return db.queryForList(
                "SELECT"
                    + " n.node_id,t.task_id,t.run_id,t.result_status,r.started_at,r.finished_at,r.trace_parent,s.agent_id"
                    + " FROM agent_api_workflow_node n JOIN agent_api_task t ON t.task_id=n.task_id"
                    + " JOIN agent_run r ON r.run_id=t.run_id JOIN agent_session s ON"
                    + " s.session_id=t.session_id WHERE n.workflow_id=? ORDER BY n.ordinal",
                workflow.id());
    }

    List<ServerSentEvent<JsonNode>> events(Workflow workflow, String task, String cursor) {
        var request =
                org.springframework.web.reactive.function.client.WebClient.create(
                                "http://127.0.0.1:" + port)
                        .get()
                        .uri(
                                "/api/v1/tasks/"
                                        + task
                                        + "/events?preview=true&consumer=workflow-check")
                        .header("X-API-Key", workflow.key());
        if (cursor != null) request.header("Last-Event-ID", cursor);
        return request.retrieve()
                .bodyToFlux(
                        new org.springframework.core.ParameterizedTypeReference<
                                ServerSentEvent<JsonNode>>() {})
                .filter(e -> e.id() != null)
                .collectList()
                .block(Duration.ofSeconds(15));
    }

    static String tag(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    @Test
    void parallelAgentsFeedValidatedResultsToAnIndependentAggregatorAndKeepTaskProtocolsAndTracing()
            throws Exception {
        var workflow = submit(false);
        try {
            // Both upstream requests must arrive before either may finish, with only two
            // worker slots available. A parent implemented as a waiting Run would block this.
            await().atMost(Duration.ofSeconds(10))
                    .until(
                            () ->
                                    workflow.scenario().count("left") == 1
                                            && workflow.scenario().count("right") == 1);
            assertEquals(0, workflow.scenario().count("merge"));
            assertEquals(2, children(workflow).size());
            var waiting = read(workflow);
            assertEquals("RUNNING", waiting.path("status").asText());
            assertEquals("WAITING", node(waiting, "merge").path("status").asText());
            workflow.scenario().release.tryEmitEmpty();
            var completed = terminal(workflow, "COMPLETED");
            var result =
                    request(
                            "GET",
                            "/api/v2/workflows/" + workflow.id() + "/result",
                            workflow.key(),
                            null,
                            null,
                            null);
            assertEquals(200, result.statusCode(), result.body());
            assertEquals(
                    "PRIVATE_LEFT_RESULT + PRIVATE_RIGHT_RESULT",
                    JSON.readTree(result.body()).path("data").path("answer").asText());
            var calls = workflow.scenario().calls;
            assertEquals(3, calls.size());
            var merge =
                    calls.stream()
                            .filter(call -> call.stage().equals("merge"))
                            .findFirst()
                            .orElseThrow();
            assertEquals("PRIVATE_LEFT_RESULT", merge.input().path("left").asText());
            assertEquals("PRIVATE_RIGHT_RESULT", merge.input().path("right").asText());
            for (var call : calls)
                assertTrue(
                        call.systemPrompts().stream()
                                .anyMatch(
                                        prompt ->
                                                prompt.contains(
                                                        "PRIVATE_ROLE_"
                                                                + call.stage()
                                                                        .toUpperCase(
                                                                                Locale.ROOT))));
            var children = children(workflow);
            assertEquals(3, children.size());
            assertEquals(3, children.stream().map(row -> row.get("agent_id")).distinct().count());
            assertEquals(
                    3,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                                    + " s.session_id=r.session_id WHERE s.tenant_id=?",
                            Integer.class,
                            ApiAccess.tenant(workflow.client())));
            long branchesFinished =
                    children.stream()
                            .filter(row -> !row.get("node_id").equals("merge"))
                            .mapToLong(row -> ((Number) row.get("finished_at")).longValue())
                            .max()
                            .orElseThrow();
            assertTrue(
                    children.stream()
                                    .filter(row -> row.get("node_id").equals("merge"))
                                    .mapToLong(row -> ((Number) row.get("started_at")).longValue())
                                    .findFirst()
                                    .orElseThrow()
                            >= branchesFinished);
            for (var child : children) {
                assertEquals("VALIDATED", child.get("result_status"));
                assertEquals(
                        workflow.trace(), ((String) child.get("trace_parent")).substring(3, 35));
            }
            var replay =
                    request(
                            "POST",
                            "/api/v2/workflows",
                            workflow.key(),
                            workflow.command(),
                            workflow.plan(),
                            UUID.randomUUID().toString().replace("-", ""));
            assertEquals(202, replay.statusCode(), replay.body());
            assertEquals(workflow.id(), JSON.readTree(replay.body()).path("id").asText());
            assertEquals(3, children(workflow).size());
            assertEquals(3, workflow.scenario().calls.size());

            String aggregate = node(completed, "merge").path("task_id").asText();
            assertEquals(1, node(completed, "merge").path("protocol_version").asInt());
            var first = events(workflow, aggregate, null);
            assertNotNull(first);
            assertFalse(first.isEmpty());
            assertEquals("task.completed", first.getLast().event());
            assertTrue(first.stream().anyMatch(event -> "task.preview".equals(event.event())));
            String last = first.getLast().id();
            var unacknowledged = events(workflow, aggregate, last);
            assertNotNull(unacknowledged);
            assertEquals(first.getFirst().id(), unacknowledged.getFirst().id());
            var ack =
                    request(
                            "POST",
                            "/api/v1/tasks/" + aggregate + "/consumers/workflow-check/ack",
                            key(workflow.client(), Set.of("tasks:read")),
                            null,
                            Map.of("event_id", last),
                            null);
            assertEquals(200, ack.statusCode(), ack.body());
            assertEquals(last, JSON.readTree(ack.body()).path("last_ack_event_id").asText());

            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                for (var child : children) {
                                    var spans =
                                            collector.spans.stream()
                                                    .filter(
                                                            span ->
                                                                    child.get("task_id")
                                                                            .equals(
                                                                                    tag(
                                                                                            span,
                                                                                            "api.task_id")))
                                                    .toList();
                                    assertTrue(
                                            spans.stream()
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
                                                                    "agent.workflow.dispatch",
                                                                    "agent.task.queue",
                                                                    "agent.run",
                                                                    "agent.model.request",
                                                                    "agent.task.complete")));
                                    assertEquals(
                                            Set.of(workflow.trace()),
                                            new HashSet<>(
                                                    spans.stream()
                                                            .map(SpanData::getTraceId)
                                                            .toList()));
                                    for (var span : spans) {
                                        assertEquals(workflow.id(), tag(span, "workflow.id"));
                                        assertEquals(
                                                child.get("node_id"),
                                                tag(span, "workflow.node_id"));
                                        assertFalse(
                                                span.getAttributes()
                                                        .toString()
                                                        .contains("PRIVATE_"));
                                    }
                                    for (var name : List.of("agent.run", "agent.model.request")) {
                                        var span =
                                                spans.stream()
                                                        .filter(
                                                                s ->
                                                                        s.getName().equals(name)
                                                                                || name.equals(
                                                                                        tag(
                                                                                                s,
                                                                                                "agent.operation.name")))
                                                        .findFirst()
                                                        .orElseThrow();
                                        assertEquals(
                                                workflow.id(),
                                                tag(
                                                        span,
                                                        "langfuse.observation.metadata.workflow_id"));
                                        assertEquals(
                                                child.get("node_id"),
                                                tag(
                                                        span,
                                                        "langfuse.observation.metadata.workflow_node_id"));
                                    }
                                }
                                var subscribed =
                                        collector.spans.stream()
                                                .filter(
                                                        span ->
                                                                aggregate.equals(
                                                                        tag(span, "api.task_id")))
                                                .map(SpanData::getName)
                                                .toList();
                                assertTrue(
                                        subscribed.containsAll(
                                                List.of("agent.api.events", "agent.api.ack")));
                            });
        } finally {
            workflow.scenario().release.tryEmitEmpty();
        }
    }

    @Test
    void upstreamFailureTerminatesTheWorkflowWithoutCallingTheDependentAgent() throws Exception {
        var workflow = submit(true);
        try {
            await().atMost(Duration.ofSeconds(10))
                    .until(
                            () ->
                                    workflow.scenario().count("left") == 1
                                            && workflow.scenario().count("right") == 1);
            workflow.scenario().release.tryEmitEmpty();
            var failed = terminal(workflow, "FAILED");
            assertEquals("CHILD_TASK_FAILED", failed.path("error").asText());
            assertEquals("FAILED", node(failed, "left").path("status").asText());
            assertEquals("SKIPPED", node(failed, "merge").path("status").asText());
            assertTrue(node(failed, "merge").path("task_id").isNull());
            assertEquals(0, workflow.scenario().count("merge"));
            assertEquals(2, children(workflow).size());
            var result =
                    request(
                            "GET",
                            "/api/v2/workflows/" + workflow.id() + "/result",
                            workflow.key(),
                            null,
                            null,
                            null);
            assertEquals(409, result.statusCode(), result.body());
            assertTrue(result.body().contains("WORKFLOW_HAS_NO_RESULT"));
            String left = node(failed, "left").path("task_id").asText();
            var frames = events(workflow, left, null);
            assertNotNull(frames);
            assertEquals("task.failed", frames.getLast().event());
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                var model =
                                        collector.spans.stream()
                                                .filter(
                                                        span ->
                                                                left.equals(
                                                                                tag(
                                                                                        span,
                                                                                        "api.task_id"))
                                                                        && span.getName()
                                                                                .equals(
                                                                                        "agent.model.request"))
                                                .findFirst()
                                                .orElseThrow();
                                assertEquals(workflow.trace(), model.getTraceId());
                                assertEquals("ERROR", tag(model, "langfuse.observation.level"));
                                assertFalse(model.getAttributes().toString().contains("PRIVATE_"));
                            });
        } finally {
            workflow.scenario().release.tryEmitEmpty();
        }
    }

    @Test
    void workflowAndChildOwnershipAndScopesRemainEnforcedOverHttp() throws Exception {
        var workflow = submit(false);
        try {
            String other = workflow.client() + "-other";
            access.save(
                    new ApiAccess.Client(
                            other,
                            other,
                            "test",
                            true,
                            0,
                            Set.of(),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
            String otherKey = key(other, ApiAccess.SCOPES),
                    readOnly = key(workflow.client(), Set.of("tasks:read")),
                    createOnly = key(workflow.client(), Set.of("tasks:create"));
            String path = "/api/v2/workflows/" + workflow.id();
            assertEquals(404, request("GET", path, otherKey, null, null, null).statusCode());
            assertEquals(
                    404, request("GET", path + "/result", otherKey, null, null, null).statusCode());
            assertEquals(
                    404,
                    request(
                                    "POST",
                                    path + "/cancel",
                                    otherKey,
                                    "other-cancel",
                                    Map.of("expected_revision", 1),
                                    null)
                            .statusCode());
            assertEquals(
                    403,
                    request(
                                    "POST",
                                    "/api/v2/workflows",
                                    otherKey,
                                    "other-create",
                                    workflow.plan(),
                                    null)
                            .statusCode());
            assertEquals(
                    403,
                    request(
                                    "POST",
                                    "/api/v2/workflows",
                                    readOnly,
                                    "read-only-create",
                                    workflow.plan(),
                                    null)
                            .statusCode());
            assertEquals(403, request("GET", path, createOnly, null, null, null).statusCode());
            assertEquals(
                    403,
                    request(
                                    "POST",
                                    path + "/cancel",
                                    readOnly,
                                    "read-only-cancel",
                                    Map.of("expected_revision", 1),
                                    null)
                            .statusCode());
            assertEquals(401, request("GET", path, null, null, null, null).statusCode());
            await().atMost(Duration.ofSeconds(10)).until(() -> children(workflow).size() == 2);
            String child = (String) children(workflow).getFirst().get("task_id");
            assertEquals(
                    404,
                    request("GET", "/api/v1/tasks/" + child, otherKey, null, null, null)
                            .statusCode());
            assertEquals(
                    403,
                    request("GET", "/api/v1/tasks/" + child, createOnly, null, null, null)
                            .statusCode());
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_workflow WHERE client_id=?",
                            Integer.class,
                            workflow.client()));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_workflow WHERE client_id=?",
                            Integer.class,
                            other));
            workflow.scenario().release.tryEmitEmpty();
            terminal(workflow, "COMPLETED");
        } finally {
            workflow.scenario().release.tryEmitEmpty();
        }
    }

    @Test
    void capacityEndpointUsesApplicationIdentityAndNeverCreatesTasks() throws Exception {
        String id = "capacity-" + UUID.randomUUID().toString().substring(0, 8);
        access.save(
                new ApiAccess.Client(
                        id,
                        id,
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test");
        var key =
                access.issue(
                        id,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test");
        var response =
                http.send(
                        HttpRequest.newBuilder(
                                        URI.create("http://127.0.0.1:" + port + "/api/v1/capacity"))
                                .header("X-API-Key", key.apiKey())
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, response.statusCode());
        var body = JSON.readTree(response.body());
        assertTrue(body.path("advisory").asBoolean());
        assertEquals(4, body.path("dispatch_available").asInt());
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        id));
        assertFalse(response.body().contains(key.apiKey()));
    }
}
