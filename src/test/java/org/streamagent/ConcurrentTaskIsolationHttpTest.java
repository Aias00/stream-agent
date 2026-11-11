package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.core.ParameterizedTypeReference;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.web.reactive.function.client.WebClient;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Bounded isolation regression, not a throughput benchmark: real HTTP, Workers, tools and both SSE
 * hops.
 */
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
            "agent.login.enabled=false",
            "agent.worker.max-active=8",
            "agent.models.mode=compatible",
            "agent.models.chat-model=isolation-fixture",
            "agent.models.api-key=isolated-test-key",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=true",
            "agent.tools.allowed=isolation_echo",
            "agent.tools.max-rounds=3",
            "agent.tools.budget-ms=60000",
            "agent.tools.concurrency.max-tenant-concurrent=8",
            "agent.tools.concurrency.max-tool-concurrent=8",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "management.otlp.tracing.export.enabled=false",
            "spring.datasource.hikari.maximum-pool-size=24",
            "spring.datasource.hikari.connection-timeout=10000",
            "spring.datasource.url=jdbc:h2:mem:concurrent-task-isolation;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ConcurrentTaskIsolationHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int TASKS = 24;
    private static final String AGENT = "concurrent-isolation",
            TOOL = "isolation_echo",
            PROVIDER_CALL = "same_provider_call_id";
    private static final Map<String, Scenario> SCENARIOS = new ConcurrentHashMap<>();
    private static final List<ProviderCall> PROVIDER_CALLS = new CopyOnWriteArrayList<>();
    private static final List<Emission> EMISSIONS = new CopyOnWriteArrayList<>();
    private static final List<ToolCall> TOOL_CALLS = new CopyOnWriteArrayList<>();
    private static final Sinks.Empty<Void> START = Sinks.empty();
    private static final CountDownLatch TOOL_RELEASE = new CountDownLatch(1);
    private static final AtomicInteger ACTIVE_MODELS = new AtomicInteger(),
            PEAK_MODELS = new AtomicInteger(),
            ACTIVE_TOOLS = new AtomicInteger(),
            PEAK_TOOLS = new AtomicInteger();
    private static final ParameterizedTypeReference<ServerSentEvent<JsonNode>> SSE =
            new ParameterizedTypeReference<>() {};

    private record ProviderCall(String marker, boolean finalTurn, JsonNode request) {}

    private record Emission(String marker, boolean finalTurn) {}

    private record ToolCall(
            String marker, String tenant, String session, String run, String callId) {}

    private static final class Scenario {
        final String marker;
        final boolean cancel;
        final Sinks.Empty<Void> tail = Sinks.empty();
        final AtomicBoolean finalTurn = new AtomicBoolean();

        Scenario(String marker, boolean cancel) {
            this.marker = marker;
            this.cancel = cancel;
        }
    }

    private static final reactor.netty.DisposableServer PROVIDER =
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
                                                                            var value =
                                                                                    JSON.readTree(
                                                                                            body);
                                                                            JsonNode input = null,
                                                                                    tool = null;
                                                                            for (var message :
                                                                                    value.path(
                                                                                            "messages")) {
                                                                                if ("user"
                                                                                        .equals(
                                                                                                message.path(
                                                                                                                "role")
                                                                                                        .asText()))
                                                                                    input =
                                                                                            JSON
                                                                                                    .readTree(
                                                                                                            message.path(
                                                                                                                            "content")
                                                                                                                    .asText());
                                                                                if ("tool"
                                                                                        .equals(
                                                                                                message.path(
                                                                                                                "role")
                                                                                                        .asText()))
                                                                                    tool =
                                                                                            JSON
                                                                                                    .readTree(
                                                                                                            message.path(
                                                                                                                            "content")
                                                                                                                    .asText());
                                                                            }
                                                                            if (input == null)
                                                                                throw new IllegalStateException(
                                                                                        "missing"
                                                                                            + " fixture"
                                                                                            + " input");
                                                                            String marker =
                                                                                    input.path(
                                                                                                    "marker")
                                                                                            .asText();
                                                                            var scenario =
                                                                                    SCENARIOS.get(
                                                                                            marker);
                                                                            if (scenario == null)
                                                                                throw new IllegalStateException(
                                                                                        "unknown"
                                                                                            + " fixture"
                                                                                            + " marker");
                                                                            boolean finalTurn =
                                                                                    tool != null;
                                                                            PROVIDER_CALLS.add(
                                                                                    new ProviderCall(
                                                                                            marker,
                                                                                            finalTurn,
                                                                                            value
                                                                                                    .deepCopy()));
                                                                            Flux<String> frames;
                                                                            if (tool == null) {
                                                                                var deltas =
                                                                                        List.of(
                                                                                                frame(
                                                                                                        Map
                                                                                                                .of(
                                                                                                                        "content",
                                                                                                                        "preview:"
                                                                                                                                + marker
                                                                                                                                + ". ")),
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
                                                                                                                                                        PROVIDER_CALL,
                                                                                                                                                        "type",
                                                                                                                                                        "function",
                                                                                                                                                        "function",
                                                                                                                                                        Map
                                                                                                                                                                .of(
                                                                                                                                                                        "name",
                                                                                                                                                                        TOOL,
                                                                                                                                                                        "arguments",
                                                                                                                                                                        JSON
                                                                                                                                                                                .writeValueAsString(
                                                                                                                                                                                        Map
                                                                                                                                                                                                .of(
                                                                                                                                                                                                        "marker",
                                                                                                                                                                                                        marker))))))),
                                                                                                finish(
                                                                                                        "tool_calls"),
                                                                                                "data:"
                                                                                                    + " [DONE]\n\n");
                                                                                frames =
                                                                                        START.asMono()
                                                                                                .thenMany(
                                                                                                        Flux
                                                                                                                .fromIterable(
                                                                                                                        deltas)
                                                                                                                .delayElements(
                                                                                                                        Duration
                                                                                                                                .ofMillis(
                                                                                                                                        20)));
                                                                            } else {
                                                                                scenario.finalTurn
                                                                                        .set(true);
                                                                                // Use the actual
                                                                                // tool result. An
                                                                                // incorrect result
                                                                                // will propagate
                                                                                // into the final
                                                                                // candidate and
                                                                                // fail the
                                                                                // assertions.
                                                                                String echoed =
                                                                                        tool.path(
                                                                                                        "value")
                                                                                                .path(
                                                                                                        "echo")
                                                                                                .asText(
                                                                                                        "MISSING_TOOL_RESULT");
                                                                                String prefix =
                                                                                        "{\"answer\":\""
                                                                                                + marker
                                                                                                + "::";
                                                                                var remaining =
                                                                                        Flux
                                                                                                .fromIterable(
                                                                                                        List
                                                                                                                .of(
                                                                                                                        frame(
                                                                                                                                Map
                                                                                                                                        .of(
                                                                                                                                                "content",
                                                                                                                                                "TOOL_"
                                                                                                                                                        + echoed
                                                                                                                                                        + "\"}")),
                                                                                                                        finish(
                                                                                                                                "stop"),
                                                                                                                        "data:"
                                                                                                                            + " [DONE]\n\n"))
                                                                                                .delayElements(
                                                                                                        Duration
                                                                                                                .ofMillis(
                                                                                                                        20));
                                                                                frames =
                                                                                        Flux.concat(
                                                                                                Mono
                                                                                                        .just(
                                                                                                                frame(
                                                                                                                        Map
                                                                                                                                .of(
                                                                                                                                        "content",
                                                                                                                                        prefix))),
                                                                                                scenario.cancel
                                                                                                        ? scenario.tail
                                                                                                                .asMono()
                                                                                                                .thenMany(
                                                                                                                        remaining)
                                                                                                        : remaining);
                                                                            }
                                                                            return response.header(
                                                                                            "Content-Type",
                                                                                            "text/event-stream")
                                                                                    .sendString(
                                                                                            frames.doOnSubscribe(
                                                                                                            ignored ->
                                                                                                                    PEAK_MODELS
                                                                                                                            .accumulateAndGet(
                                                                                                                                    ACTIVE_MODELS
                                                                                                                                            .incrementAndGet(),
                                                                                                                                    Math
                                                                                                                                            ::max))
                                                                                                    .doOnNext(
                                                                                                            ignored ->
                                                                                                                    EMISSIONS
                                                                                                                            .add(
                                                                                                                                    new Emission(
                                                                                                                                            marker,
                                                                                                                                            finalTurn)))
                                                                                                    .doFinally(
                                                                                                            ignored ->
                                                                                                                    ACTIVE_MODELS
                                                                                                                            .decrementAndGet()));
                                                                        } catch (
                                                                                Exception invalid) {
                                                                            return Flux.error(
                                                                                    invalid);
                                                                        }
                                                                    })))
                    .bindNow();

    private static String frame(Object delta) throws Exception {
        return "data: "
                + JSON.writeValueAsString(
                        Map.of("choices", List.of(Map.of("index", 0, "delta", delta))))
                + "\n\n";
    }

    private static String finish(String reason) throws Exception {
        return "data: "
                + JSON.writeValueAsString(
                        Map.of(
                                "choices",
                                List.of(
                                        Map.of(
                                                "index",
                                                0,
                                                "delta",
                                                Map.of(),
                                                "finish_reason",
                                                reason))))
                + "\n\n";
    }

    @DynamicPropertySource
    static void model(DynamicPropertyRegistry properties) {
        properties.add(
                "agent.models.base-url", () -> "http://127.0.0.1:" + PROVIDER.port() + "/v1");
    }

    @LocalServerPort int port;
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ToolRegistry registry;
    @Autowired JdbcTemplate db;
    @Autowired DurableStore store;
    private final HttpClient http =
            HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    private final List<CompletableFuture<?>> operations = new CopyOnWriteArrayList<>();

    private record Client(String id, String key) {}

    private record Task(Client client, Scenario scenario, String id, String session, String run) {}

    private record Replay(
            List<ServerSentEvent<JsonNode>> prefix, List<ServerSentEvent<JsonNode>> suffix) {}

    private static JsonNode schema(String... fields) {
        var properties = JSON.createObjectNode();
        for (String field : fields)
            properties.set(field, JSON.valueToTree(Map.of("type", "string", "maxLength", 256)));
        var schema =
                JSON.createObjectNode().put("type", "object").put("additionalProperties", false);
        schema.set("properties", properties);
        schema.set("required", JSON.valueToTree(fields));
        return schema;
    }

    @BeforeAll
    void configure() {
        registry.registerServiceReadOnly(
                TOOL,
                "1",
                "Concurrent isolated echo fixture",
                schema("marker"),
                schema("echo", "tenant", "session", "run"),
                (context, args) -> {
                    context.checkActive();
                    String marker = args.path("marker").asText();
                    if (!SCENARIOS.containsKey(marker))
                        throw new IllegalArgumentException("unknown tool marker");
                    TOOL_CALLS.add(
                            new ToolCall(
                                    marker,
                                    context.tenantId(),
                                    context.run().sessionId(),
                                    context.run().id(),
                                    context.callId()));
                    PEAK_TOOLS.accumulateAndGet(ACTIVE_TOOLS.incrementAndGet(), Math::max);
                    try {
                        if (!TOOL_RELEASE.await(30, TimeUnit.SECONDS))
                            throw new IllegalStateException("fixture tool barrier timed out");
                        context.checkActive();
                        return Map.of(
                                "echo",
                                marker,
                                "tenant",
                                context.tenantId(),
                                "session",
                                context.run().sessionId(),
                                "run",
                                context.run().id());
                    } finally {
                        ACTIVE_TOOLS.decrementAndGet();
                    }
                });
        agents.create(
                new AgentConfiguration.Configuration(
                        AGENT,
                        0,
                        AGENT,
                        "Use the configured echo tool, then return the requested JSON object.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(TOOL),
                        4,
                        0,
                        0),
                "fixture");
        access.registerAgentTask(
                new ApiAccess.Capability(
                        AGENT, "1", AGENT, schema("marker"), schema("answer"), 120),
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        TOOL,
                                        "1",
                                        schema("marker"),
                                        schema("echo", "tenant", "session", "run")))),
                "fixture");
    }

    @AfterAll
    void close() {
        START.tryEmitEmpty();
        TOOL_RELEASE.countDown();
        SCENARIOS.values().forEach(s -> s.tail.tryEmitEmpty());
        operations.forEach(f -> f.cancel(true));
        PROVIDER.disposeNow();
        http.close();
    }

    private String base() {
        return "http://127.0.0.1:" + port;
    }

    private Client client(int index) {
        String id = "isolation-app-" + index;
        access.save(
                new ApiAccess.Client(
                        id,
                        id,
                        "test",
                        true,
                        0,
                        Set.of(AGENT + "@1"),
                        ApiAccess.SCOPES,
                        32,
                        8,
                        1000,
                        10000000,
                        120),
                "fixture");
        AgentAclTestSupport.grant(agentAcl, AGENT, id, "", List.of(TOOL));
        return new Client(
                id,
                access.issue(
                                id,
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey());
    }

    private HttpResponse<String> request(
            String method,
            String path,
            Client client,
            String key,
            Object body,
            Map<String, String> headers)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base() + path))
                        .timeout(Duration.ofSeconds(20))
                        .header("X-API-Key", client.key());
        headers.forEach(builder::header);
        if (key != null) builder.header("Idempotency-Key", key);
        if (body != null) builder.header("Content-Type", "application/json");
        return http.send(
                builder.method(
                                method,
                                body == null
                                        ? HttpRequest.BodyPublishers.noBody()
                                        : HttpRequest.BodyPublishers.ofString(
                                                JSON.writeValueAsString(body)))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private JsonNode expected(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    private Task submit(Client client, Scenario scenario) throws Exception {
        var body =
                Map.of(
                        "capability_id",
                        AGENT,
                        "capability_version",
                        "1",
                        "input",
                        Map.of("marker", scenario.marker),
                        "required_features",
                        List.of("read_only_tools", "tool_progress"));
        String id =
                expected(
                                202,
                                request(
                                        "POST",
                                        "/api/v2/tasks",
                                        client,
                                        scenario.marker,
                                        body,
                                        Map.of()))
                        .path("id")
                        .asText();
        var row =
                db.queryForMap("SELECT session_id,run_id FROM agent_api_task WHERE task_id=?", id);
        return new Task(
                client, scenario, id, (String) row.get("session_id"), (String) row.get("run_id"));
    }

    private Flux<ServerSentEvent<JsonNode>> events(Task task, String cursor) {
        var request =
                WebClient.create(base())
                        .get()
                        .uri("/api/v2/tasks/" + task.id() + "/events?preview=true")
                        .header("X-API-Key", task.client().key())
                        .accept(MediaType.TEXT_EVENT_STREAM);
        if (cursor != null) request.header("Last-Event-ID", cursor);
        return request.retrieve()
                .bodyToFlux(SSE)
                .filter(e -> e.data() != null)
                .timeout(Duration.ofSeconds(45));
    }

    private CompletableFuture<Replay> reconnect(Task task, AtomicInteger disconnected) {
        var prefix =
                events(task, null)
                        .takeUntil(e -> "task.preview".equals(e.event()))
                        .collectList()
                        .toFuture();
        operations.add(prefix);
        var result =
                prefix.thenCompose(
                        frames -> {
                            assertFalse(frames.isEmpty());
                            assertEquals("task.preview", frames.getLast().event());
                            disconnected.incrementAndGet();
                            var suffix =
                                    events(task, frames.getLast().id()).collectList().toFuture();
                            operations.add(suffix);
                            return suffix.thenApply(
                                    rest -> new Replay(List.copyOf(frames), List.copyOf(rest)));
                        });
        operations.add(result);
        return result;
    }

    private void cancelAfterFinalPrefix(Task task) throws Exception {
        await().atMost(Duration.ofSeconds(40))
                .until(
                        () ->
                                task.scenario().finalTurn.get()
                                        && store.events(task.session(), 0, 100).stream()
                                                .anyMatch(
                                                        e ->
                                                                e.getType().equals("text.delta")
                                                                        && e.getText()
                                                                                .contains(
                                                                                        "{\"answer\":\""
                                                                                                + task
                                                                                                        .scenario()
                                                                                                        .marker)));
        var stale = store.run(task.run());
        assertEquals("RUNNING", stale.status());
        var view =
                expected(
                        200,
                        request(
                                "GET",
                                "/api/v2/tasks/" + task.id(),
                                task.client(),
                                null,
                                null,
                                Map.of()));
        expected(
                200,
                request(
                        "POST",
                        "/api/v2/tasks/" + task.id() + "/cancel",
                        task.client(),
                        "cancel-" + task.scenario().marker,
                        Map.of("expected_revision", view.path("revision").asLong()),
                        Map.of()));
        long afterCancel =
                db.queryForObject(
                        "SELECT server_seq FROM agent_session WHERE session_id=?",
                        Long.class,
                        task.session());
        // Release genuine buffered provider data after HTTP cancellation; also exercise the same
        // persistence guard used by a late callback.
        task.scenario().tail.tryEmitEmpty();
        assertFalse(
                store.output(
                        stale,
                        ServerEvent.newBuilder()
                                .setType("text.delta")
                                .setText("FORBIDDEN_LATE_" + task.scenario().marker)
                                .build()));
        assertEquals(
                afterCancel,
                db.queryForObject(
                        "SELECT server_seq FROM agent_session WHERE session_id=?",
                        Long.class,
                        task.session()));
    }

    @Test
    void twentyFourInterleavedToolTasksKeepContextOutputsAndReplayIsolatedWhileFourCancel()
            throws Exception {
        var clients = new ArrayList<Client>();
        for (int i = 0; i < 6; i++) clients.add(client(i));
        var scenarios = new ArrayList<Scenario>();
        for (int i = 0; i < TASKS; i++) {
            var scenario =
                    new Scenario(
                            "ISOLATION_MARKER_" + String.format(Locale.ROOT, "%02d", i) + "_END",
                            i < 4);
            scenarios.add(scenario);
            SCENARIOS.put(scenario.marker, scenario);
        }
        var tasks = new ArrayList<Task>();
        var replays = new LinkedHashMap<Task, CompletableFuture<Replay>>();
        var disconnected = new AtomicInteger();
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var submissions = new ArrayList<Future<Task>>();
            for (int i = 0; i < TASKS; i++) {
                var scenario = scenarios.get(i);
                var client = clients.get(i % clients.size());
                submissions.add(executor.submit(() -> submit(client, scenario)));
            }
            for (var submission : submissions) tasks.add(submission.get(30, TimeUnit.SECONDS));
            for (var task : tasks) replays.put(task, reconnect(task, disconnected));
            await().atMost(Duration.ofSeconds(20))
                    .until(() -> PROVIDER_CALLS.size() >= 8 && PEAK_MODELS.get() >= 8);
            assertEquals(
                    8,
                    ACTIVE_MODELS.get(),
                    "all Worker slots must overlap at the actual upstream SSE barrier");
            START.tryEmitEmpty();
            await().atMost(Duration.ofSeconds(20))
                    .until(
                            () ->
                                    TOOL_CALLS.size() >= 4
                                            && PEAK_TOOLS.get() >= 4
                                            && disconnected.get() >= 2);
            // Before releasing any tool, some actual client connections have already closed after a
            // persisted preview.
            assertTrue(tasks.stream().anyMatch(t -> !replays.get(t).isDone()));
            TOOL_RELEASE.countDown();
            var cancellations = new ArrayList<Future<?>>();
            for (var task : tasks)
                if (task.scenario().cancel)
                    cancellations.add(
                            executor.submit(
                                    () -> {
                                        cancelAfterFinalPrefix(task);
                                        return null;
                                    }));
            for (var cancellation : cancellations) cancellation.get(45, TimeUnit.SECONDS);
            for (var entry : replays.entrySet())
                assertTask(entry.getKey(), entry.getValue().get(45, TimeUnit.SECONDS), scenarios);
        } finally {
            START.tryEmitEmpty();
            TOOL_RELEASE.countDown();
            scenarios.forEach(s -> s.tail.tryEmitEmpty());
            operations.forEach(f -> f.cancel(true));
        }
        assertEquals(TASKS, disconnected.get());
        assertEquals(TASKS, TOOL_CALLS.size());
        assertEquals(TASKS * 2, PROVIDER_CALLS.size());
        assertEquals(TASKS, tasks.stream().map(Task::session).distinct().count());
        assertEquals(TASKS, tasks.stream().map(Task::run).distinct().count());
        assertTrue(PEAK_MODELS.get() >= 8);
        assertTrue(PEAK_TOOLS.get() >= 4);
        var firstTurnFrames =
                EMISSIONS.stream()
                        .filter(frame -> !frame.finalTurn())
                        .map(Emission::marker)
                        .toList();
        assertTrue(
                scenarios.stream()
                        .anyMatch(
                                s -> {
                                    int first = firstTurnFrames.indexOf(s.marker),
                                            last = firstTurnFrames.lastIndexOf(s.marker);
                                    return first >= 0
                                            && last > first
                                            && firstTurnFrames.subList(first, last).stream()
                                                    .anyMatch(marker -> !marker.equals(s.marker));
                                }),
                "SSE chunks from distinct first-turn responses must interleave before either"
                        + " response completes");
        assertEquals(
                TASKS,
                TOOL_CALLS.stream().map(ToolCall::callId).distinct().count(),
                "repeated provider tool-call IDs must not share durable ledger IDs");
        for (var call : PROVIDER_CALLS) {
            assertOnlyMarker(call.request().toString(), call.marker(), scenarios);
            assertEquals(
                    1,
                    java.util.stream.StreamSupport.stream(
                                    call.request().path("messages").spliterator(), false)
                            .filter(m -> "user".equals(m.path("role").asText()))
                            .count());
            var matching =
                    tasks.stream()
                            .filter(t -> t.scenario().marker.equals(call.marker()))
                            .findFirst()
                            .orElseThrow();
            // Input markers alone cannot detect a wrong tenant profile in an otherwise correct
            // prompt.
            String modelRequest = call.request().toString();
            assertTrue(modelRequest.contains(matching.client().id()));
            for (var client : clients)
                if (!client.id().equals(matching.client().id()))
                    assertFalse(
                            modelRequest.contains(client.id()),
                            "foreign application identity in model context");
            var toolMessages =
                    java.util.stream.StreamSupport.stream(
                                    call.request().path("messages").spliterator(), false)
                            .filter(m -> "tool".equals(m.path("role").asText()))
                            .toList();
            assertEquals(call.finalTurn() ? 1 : 0, toolMessages.size());
            if (call.finalTurn()) {
                assertEquals(PROVIDER_CALL, toolMessages.getFirst().path("tool_call_id").asText());
                var result =
                        JSON.readTree(toolMessages.getFirst().path("content").asText())
                                .path("value");
                assertEquals(call.marker(), result.path("echo").asText());
                assertEquals(matching.run(), result.path("run").asText());
                assertEquals(matching.session(), result.path("session").asText());
                assertEquals("api:" + matching.client().id(), result.path("tenant").asText());
            }
        }
        await().atMost(Duration.ofSeconds(10))
                .until(
                        () ->
                                db.queryForObject(
                                                "SELECT COUNT(*) FROM agent_api_stream_lease",
                                                Integer.class)
                                        == 0);
        var first = tasks.getFirst();
        var sameApplication = tasks.get(6);
        assertEquals(first.client(), sameApplication.client());
        String foreignCursor = sameApplication.id() + ":1";
        assertEquals(
                "INVALID_EVENT_CURSOR",
                expected(
                                400,
                                request(
                                        "GET",
                                        "/api/v2/tasks/" + first.id() + "/events?preview=true",
                                        first.client(),
                                        null,
                                        null,
                                        Map.of("Last-Event-ID", foreignCursor)))
                        .path("code")
                        .asText());
        expected(
                404,
                request(
                        "GET",
                        "/api/v2/tasks/" + first.id(),
                        tasks.get(1).client(),
                        null,
                        null,
                        Map.of()));
    }

    private void assertTask(Task task, Replay replay, List<Scenario> scenarios) throws Exception {
        var frames = new ArrayList<>(replay.prefix());
        frames.addAll(replay.suffix());
        var journal = frames.stream().filter(e -> e.id() != null).toList();
        for (var frame : frames) {
            assertNotEquals("stream.error", frame.event(), frame.data().toString());
            assertOnlyMarker(frame.data().toString(), task.scenario().marker, scenarios);
        }
        var actual = new ArrayList<String>();
        long sequence = 0;
        for (var event : journal) {
            assertEquals(task.id(), event.data().path("task_id").asText());
            assertEquals("2", event.data().path("protocol_version").asText());
            assertEquals(task.id() + ":" + (++sequence), event.id());
            assertEquals(Long.toString(sequence), event.data().path("sequence").asText());
            assertEquals(event.id(), event.data().path("event_id").asText());
            assertOnlyMarker(event.data().toString(), task.scenario().marker, scenarios);
            actual.add(event.id());
        }
        var persisted =
                db.queryForList(
                        "SELECT event_seq,event_type,data_json FROM agent_api_task_event WHERE"
                                + " task_id=? ORDER BY event_seq",
                        task.id());
        assertEquals(
                persisted.stream().map(row -> task.id() + ":" + row.get("event_seq")).toList(),
                actual,
                "disconnected prefix + resumed suffix must equal the exact durable journal without"
                        + " duplication or gaps");
        for (int i = 0; i < persisted.size(); i++) {
            var row = persisted.get(i);
            var event = journal.get(i);
            assertEquals(row.get("event_type"), event.event());
            assertEquals(
                    JSON.readTree((String) row.get("data_json")),
                    event.data(),
                    "wire payload must equal its task's persisted event");
        }
        assertTrue(journal.stream().anyMatch(e -> "tool.started".equals(e.event())));
        assertTrue(journal.stream().anyMatch(e -> "tool.completed".equals(e.event())));
        String terminal = task.scenario().cancel ? "CANCELLED" : "COMPLETED";
        assertEquals(
                terminal,
                expected(
                                200,
                                request(
                                        "GET",
                                        "/api/v2/tasks/" + task.id(),
                                        task.client(),
                                        null,
                                        null,
                                        Map.of()))
                        .path("status")
                        .asText());
        assertTrue(
                journal.stream()
                        .anyMatch(
                                e ->
                                        (task.scenario().cancel
                                                        ? "task.cancelled"
                                                        : "task.completed")
                                                .equals(e.event())));
        assertFalse(journal.stream().anyMatch(e -> "task.failed".equals(e.event())));
        var result =
                request(
                        "GET",
                        "/api/v2/tasks/" + task.id() + "/result",
                        task.client(),
                        null,
                        null,
                        Map.of());
        if (task.scenario().cancel) {
            assertEquals(409, result.statusCode());
            assertTrue(journal.stream().noneMatch(e -> "task.completed".equals(e.event())));
            assertEquals("", store.run(task.run()).output());
        } else
            assertEquals(
                    task.scenario().marker + "::TOOL_" + task.scenario().marker,
                    expected(200, result).path("data").path("answer").asText());
        for (var event : store.events(task.session(), 0, 100)) {
            assertEquals(task.session(), event.getSessionId());
            if (!event.getGenerationId().isEmpty())
                assertEquals(task.run(), event.getGenerationId());
            assertOnlyMarker(event.getText(), task.scenario().marker, scenarios);
            assertFalse(event.getText().contains("FORBIDDEN_LATE_"));
        }
        assertOnlyMarker(store.run(task.run()).text(), task.scenario().marker, scenarios);
        var context =
                db.queryForMap(
                        "SELECT session_id,provenance FROM agent_run_context WHERE run_id=?",
                        task.run());
        assertEquals(task.session(), context.get("session_id"));
        var provenance = JSON.readTree((String) context.get("provenance"));
        assertEquals(0, provenance.path("history_messages").asInt());
        assertEquals(AGENT, provenance.path("agent_id").asText());
        var ledger = db.queryForList("SELECT * FROM agent_tool_call WHERE run_id=?", task.run());
        assertEquals(1, ledger.size());
        var call = ledger.getFirst();
        assertEquals(task.session(), call.get("session_id"));
        assertEquals(PROVIDER_CALL, call.get("provider_call_id"));
        assertEquals("COMPLETED", call.get("status"));
        var value = JSON.readTree((String) call.get("result_json")).path("value");
        assertEquals(task.scenario().marker, value.path("echo").asText());
        assertEquals(task.run(), value.path("run").asText());
        assertEquals(task.session(), value.path("session").asText());
        assertEquals("api:" + task.client().id(), value.path("tenant").asText());
        assertOnlyMarker(value.toString(), task.scenario().marker, scenarios);
    }

    private static void assertOnlyMarker(String value, String own, List<Scenario> scenarios) {
        for (var other : scenarios)
            if (!other.marker.equals(own))
                assertFalse(
                        value.contains(other.marker),
                        "foreign task marker " + other.marker + " reached " + own);
    }
}
