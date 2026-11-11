package org.streamagent.gateway.api;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.tools.ToolRegistry;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Real public HTTP, stream handshakes and durable journals. Runs are completed explicitly so these
 * assertions exercise authorization and scope propagation independently of model output.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.agent-tasks-enabled=true",
            "agent.api.workflows-enabled=true",
            "agent.api.executions-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.admin.console-enabled=false",
            "agent.models.mode=fake",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=true",
            "agent.tools.allowed=business_scope_echo",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "management.otlp.tracing.export.enabled=false",
            "spring.datasource.url=jdbc:h2:mem:application-business-scope-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ApplicationBusinessScopeHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    record Scope(String tenant, String subject) {}

    private static final Scope ALICE = new Scope("household:A", "user:Alice"),
            BOB = new Scope("household:A", "user:Bob"),
            OTHER = new Scope("household:B", "user:Alice");

    record App(String id, String key, String v1, String v2, String execution) {}

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired ApplicationTenants tenants;
    @Autowired ApplicationDelegations delegations;
    @Autowired AgentConfiguration agents;
    @Autowired ExecutionDefinitions definitions;
    @Autowired ApiWorkflows workflows;
    @Autowired JdbcTemplate db;
    @Autowired DurableStore store;
    @MockitoBean RunWorker worker;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();

    @AfterEach
    void closeClient() {
        http.close();
    }

    static JsonNode schema(String key) {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(key, Map.of("type", "string", "maxLength", 1000)),
                        "required",
                        List.of(key),
                        "additionalProperties",
                        false));
    }

    @BeforeAll
    static void tool(@Autowired ToolRegistry registry) {
        registry.registerServiceReadOnly(
                "business_scope_echo",
                "1",
                "Scope fixture",
                schema("text"),
                schema("answer"),
                (context, args) -> Map.of("answer", "fixture"));
    }

    App app() {
        String id = "scope-" + UUID.randomUUID().toString().substring(0, 8),
                v1 = id + "-basic",
                v2 = id + "-tools",
                execution = id + "-single";
        for (String cap : List.of(v1, v2))
            agents.create(
                    new AgentConfiguration.Configuration(
                            cap,
                            0,
                            cap,
                            "Return JSON.",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            cap.equals(v2) ? List.of("business_scope_echo") : List.of(),
                            1,
                            0,
                            0),
                    "fixture");
        access.register(
                new ApiAccess.Capability(v1, "1", v1, schema("text"), schema("answer"), 120),
                "fixture");
        access.registerAgentTask(
                new ApiAccess.Capability(v2, "1", v2, schema("text"), schema("answer"), 120),
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        "business_scope_echo",
                                        "1",
                                        schema("text"),
                                        schema("answer")))),
                "fixture");
        definitions.register(
                definitions.request(
                        JSON.valueToTree(
                                Map.of(
                                        "id",
                                        execution,
                                        "version",
                                        "1",
                                        "mode",
                                        "SINGLE_AGENT",
                                        "inputSchema",
                                        schema("text"),
                                        "resultSchema",
                                        schema("answer"),
                                        "limits",
                                        Map.of(
                                                "maxTokens",
                                                64000,
                                                "deadlineSeconds",
                                                120,
                                                "maxParallel",
                                                1,
                                                "maxSteps",
                                                1),
                                        "single",
                                        Map.of("capability", Map.of("id", v1, "version", "1"))))),
                "fixture");
        access.save(
                new ApiAccess.Client(
                        id,
                        id,
                        "test",
                        true,
                        0,
                        Set.of(v1 + "@1", v2 + "@1"),
                        ApiAccess.SCOPES,
                        64,
                        16,
                        10000,
                        1000000,
                        120),
                "fixture");
        definitions.saveGrants(id, 0, Set.of(execution + "@1"), "fixture");
        var limits = new ApplicationTenants.Limits(32, 8, 10000, 1000000, 31000000);
        tenants.save(
                id,
                new ApplicationTenants.Policy(id, true, false, 0, limits, limits, 64, 64),
                "fixture");
        return new App(
                id,
                access.issue(
                                id,
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 600000),
                                "fixture")
                        .apiKey(),
                v1,
                v2,
                execution);
    }

    URI uri(String path) {
        return URI.create("http://127.0.0.1:" + port + path);
    }

    HttpResponse<String> request(
            App app, Scope scope, String method, String path, String key, Object body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(uri(path))
                        .timeout(Duration.ofSeconds(12))
                        .header("X-API-Key", app.key());
        if (scope != null)
            builder.header("X-Agent-Tenant", scope.tenant())
                    .header("X-Agent-Subject", scope.subject());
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

    JsonNode expect(int status, HttpResponse<String> response) throws Exception {
        assertEquals(status, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    Map<String, Object> body(String capability) {
        return Map.of(
                "capability_id",
                capability,
                "capability_version",
                "1",
                "input",
                Map.of("text", "private-input"));
    }

    String create(App app, Scope scope, int protocol, String key) throws Exception {
        return expect(
                        202,
                        request(
                                app,
                                scope,
                                "POST",
                                "/api/v" + protocol + "/tasks",
                                key,
                                body(
                                        protocol == 1
                                                ? app.v1()
                                                : protocol == 2 ? app.v2() : app.execution())))
                .path("id")
                .asText();
    }

    void complete(String id) {
        String run =
                db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id);
        var claim = store.claim(run, "business-scope-fixture", 120000);
        assertNotNull(claim);
        store.complete(claim, "{\"answer\":\"private-result\"}");
    }

    void websocket(App app, Scope scope, String path, int expected) throws Exception {
        var done = new CompletableFuture<Integer>();
        var frames = new CopyOnWriteArrayList<String>();
        var buffer = new StringBuilder();
        var builder =
                http.newWebSocketBuilder()
                        .connectTimeout(Duration.ofSeconds(5))
                        .header("X-API-Key", app.key());
        if (scope != null)
            builder.header("X-Agent-Tenant", scope.tenant())
                    .header("X-Agent-Subject", scope.subject());
        var future =
                builder.buildAsync(
                        URI.create(uri(path).toString().replace("http:", "ws:")),
                        new WebSocket.Listener() {
                            public void onOpen(WebSocket socket) {
                                socket.request(1);
                            }

                            public CompletionStage<?> onText(
                                    WebSocket socket, CharSequence data, boolean last) {
                                buffer.append(data);
                                if (last) {
                                    frames.add(buffer.toString());
                                    buffer.setLength(0);
                                }
                                socket.request(1);
                                return null;
                            }

                            public CompletionStage<?> onClose(
                                    WebSocket socket, int code, String reason) {
                                done.complete(code);
                                return null;
                            }

                            public void onError(WebSocket socket, Throwable cause) {
                                done.completeExceptionally(cause);
                            }
                        });
        if (expected != 101) {
            var failure =
                    assertThrows(ExecutionException.class, () -> future.get(10, TimeUnit.SECONDS));
            assertInstanceOf(WebSocketHandshakeException.class, failure.getCause());
            assertEquals(
                    expected,
                    ((WebSocketHandshakeException) failure.getCause()).getResponse().statusCode());
        } else {
            var socket = future.get(10, TimeUnit.SECONDS);
            try {
                assertEquals(1000, done.get(10, TimeUnit.SECONDS));
                assertTrue(frames.stream().anyMatch(frame -> frame.contains("task.completed")));
            } finally {
                socket.abort();
            }
        }
    }

    @Test
    void basicAndAgentTasksIsolateUsersFamiliesLegacyIdempotencyAndBothStreamTransports()
            throws Exception {
        var app = app();
        for (int protocol : List.of(1, 2)) {
            var scopes = Arrays.asList(ALICE, BOB, OTHER, null);
            var ids = new ArrayList<String>();
            for (var scope : scopes) {
                String id = create(app, scope, protocol, "same-create-command");
                ids.add(id);
                assertEquals(id, create(app, scope, protocol, "same-create-command"));
                complete(id);
            }
            assertEquals(4, new HashSet<>(ids).size());
            String path = "/api/v" + protocol + "/tasks/" + ids.getFirst();
            for (var foreign :
                    Arrays.asList(BOB, OTHER, new Scope("household:a", "user:Alice"), null)) {
                for (String suffix : List.of("", "/result", "/events", "/consumers/food"))
                    expect(404, request(app, foreign, "GET", path + suffix, null, null));
                expect(
                        404,
                        request(
                                app,
                                foreign,
                                "POST",
                                path + "/cancel",
                                "cancel",
                                protocol == 1 ? null : Map.of("expected_revision", 0)));
                expect(
                        404,
                        request(
                                app,
                                foreign,
                                "POST",
                                path + "/consumers/food/ack",
                                null,
                                Map.of("event_id", ids.getFirst() + ":1")));
                websocket(app, foreign, path + "/events/ws", 404);
            }
            expect(
                    404,
                    request(
                            app,
                            ALICE,
                            "GET",
                            "/api/v" + protocol + "/tasks/" + ids.getLast(),
                            null,
                            null));
            assertEquals(
                    "private-result",
                    expect(200, request(app, ALICE, "GET", path + "/result", null, null))
                            .path("data")
                            .path("answer")
                            .asText());
            var events = request(app, ALICE, "GET", path + "/events?consumer=food", null, null);
            assertEquals(200, events.statusCode(), events.body());
            assertTrue(events.body().contains("task.completed"));
            long sequence =
                    db.queryForObject(
                            "SELECT event_seq FROM agent_api_task WHERE task_id=?",
                            Long.class,
                            ids.getFirst());
            expect(
                    200,
                    request(
                            app,
                            ALICE,
                            "POST",
                            path + "/consumers/food/ack",
                            null,
                            Map.of("event_id", ids.getFirst() + ":" + sequence)));
            websocket(app, ALICE, path + "/events/ws", 101);
        }
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_stream_lease WHERE client_id=?",
                        Integer.class,
                        app.id()));
    }

    @Test
    void malformedScopeHeadersNeverDowngradeToLegacyAuthentication() throws Exception {
        var app = app();
        for (var headers :
                List.of(
                        Map.of("X-Agent-Tenant", List.of("household:A")),
                        Map.of("X-Agent-Subject", List.of("user:Alice")),
                        Map.of(
                                "X-Agent-Tenant",
                                List.of("household:A", "household:B"),
                                "X-Agent-Subject",
                                List.of("user:Alice")),
                        Map.of(
                                "X-Agent-Tenant",
                                List.of("household:A"),
                                "X-Agent-Subject",
                                List.of("user:Alice", "user:Bob")),
                        Map.of(
                                "X-Agent-Tenant",
                                List.of("household:A"),
                                "X-Agent-Subject",
                                List.of("")),
                        Map.of(
                                "X-Agent-Tenant",
                                List.of("a".repeat(129)),
                                "X-Agent-Subject",
                                List.of("user:Alice")))) {
            var builder =
                    HttpRequest.newBuilder(uri("/api/v1/tasks"))
                            .header("X-API-Key", app.key())
                            .header("Idempotency-Key", "malformed")
                            .header("Content-Type", "application/json");
            headers.forEach((name, values) -> values.forEach(value -> builder.header(name, value)));
            expect(
                    400,
                    http.send(
                            builder.POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    JSON.writeValueAsString(body(app.v1()))))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString()));
        }
        assertEquals(
                0,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        app.id()));
    }

    String awaitChild(String parent) {
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            workflows.scan();
                            assertEquals(
                                    1,
                                    db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_api_workflow_node WHERE"
                                                    + " workflow_id=? AND task_id IS NOT NULL",
                                            Integer.class,
                                            parent));
                        });
        return db.queryForObject(
                "SELECT task_id FROM agent_api_workflow_node WHERE workflow_id=?",
                String.class,
                parent);
    }

    @Test
    void workflowParentsAndDerivedLeavesRetainScopeAcrossReplayCoordinationAndCompletion()
            throws Exception {
        var app = app();
        var plan =
                Map.of(
                        "nodes",
                        List.of(
                                Map.of(
                                        "id",
                                        "result",
                                        "capability_id",
                                        app.v1(),
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "private-input"))),
                        "result_node",
                        "result",
                        "max_parallel",
                        1,
                        "max_tokens",
                        64000,
                        "deadline_seconds",
                        120);
        for (int protocol : List.of(2, 3)) {
            String collection = protocol == 2 ? "/api/v2/workflows" : "/api/v3/tasks";
            Object body = protocol == 2 ? plan : body(app.execution());
            var a = expect(202, request(app, ALICE, "POST", collection, "same-parent", body));
            var b = expect(202, request(app, OTHER, "POST", collection, "same-parent", body));
            String id = a.path("id").asText();
            assertNotEquals(id, b.path("id").asText());
            assertEquals(
                    id,
                    expect(202, request(app, ALICE, "POST", collection, "same-parent", body))
                            .path("id")
                            .asText());
            String child = awaitChild(id), path = collection + "/" + id;
            complete(child);
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(
                            () -> {
                                workflows.scan();
                                assertEquals(
                                        "COMPLETED",
                                        expect(200, request(app, ALICE, "GET", path, null, null))
                                                .path("status")
                                                .asText());
                            });
            for (var foreign : Arrays.asList(BOB, OTHER, null)) {
                expect(404, request(app, foreign, "GET", path, null, null));
                expect(404, request(app, foreign, "GET", path + "/result", null, null));
                expect(
                        404,
                        request(
                                app,
                                foreign,
                                "POST",
                                path + "/cancel",
                                "cancel-parent",
                                Map.of("expected_revision", 0)));
                expect(404, request(app, foreign, "GET", "/api/v1/tasks/" + child, null, null));
                if (protocol == 3) {
                    expect(404, request(app, foreign, "GET", path + "/events", null, null));
                    websocket(app, foreign, path + "/events/ws", 404);
                    expect(
                            404,
                            request(
                                    app,
                                    foreign,
                                    "POST",
                                    path + "/consumers/food/ack",
                                    null,
                                    Map.of("event_id", id + ":1")));
                }
            }
            expect(
                    200,
                    request(app, ALICE, "GET", "/api/v1/tasks/" + child + "/result", null, null));
            expect(200, request(app, ALICE, "GET", path + "/result", null, null));
            if (protocol == 3) {
                assertEquals(
                        200,
                        request(app, ALICE, "GET", path + "/events?consumer=food", null, null)
                                .statusCode());
                websocket(app, ALICE, path + "/events/ws", 101);
            }
            String otherPath = collection + "/" + b.path("id").asText();
            var state = expect(200, request(app, OTHER, "GET", otherPath, null, null));
            expect(
                    200,
                    request(
                            app,
                            OTHER,
                            "POST",
                            otherPath + "/cancel",
                            "cleanup",
                            Map.of("expected_revision", state.path("revision").asLong())));
        }
    }

    @Test
    void delegationReferencesAndIdempotentReceiptsCannotCrossScopeOrAttestADifferentSubject()
            throws Exception {
        var app = app();
        delegations.savePolicy(
                new ApplicationDelegations.Policy(
                        app.id(),
                        true,
                        0,
                        3600,
                        Set.of(app.execution() + "@1"),
                        Set.of("tasks:create"),
                        Set.of(),
                        Set.of()),
                "fixture");
        var body =
                Map.of(
                        "subject",
                        ALICE.subject(),
                        "capabilities",
                        List.of(app.execution() + "@1"),
                        "scopes",
                        List.of("tasks:create"),
                        "resources",
                        List.of(),
                        "connection_ids",
                        List.of(),
                        "expires_at",
                        store.now() + 600000);
        String path = "/api/v3/delegations",
                id =
                        expect(201, request(app, ALICE, "POST", path, "grant", body))
                                .path("id")
                                .asText();
        assertEquals(
                id,
                expect(201, request(app, ALICE, "POST", path, "grant", body)).path("id").asText());
        assertNotEquals(
                id,
                expect(201, request(app, OTHER, "POST", path, "grant", body)).path("id").asText());
        expect(403, request(app, BOB, "POST", path, "grant", body));
        for (var foreign : Arrays.asList(BOB, OTHER, null)) {
            expect(404, request(app, foreign, "GET", path + "/" + id, null, null));
            expect(404, request(app, foreign, "DELETE", path + "/" + id, null, null));
            var taskBody = new LinkedHashMap<String, Object>(body(app.execution()));
            taskBody.put("delegation_id", id);
            expect(404, request(app, foreign, "POST", "/api/v3/tasks", "borrow-grant", taskBody));
        }
        var delegatedBody = new LinkedHashMap<String, Object>(body(app.execution()));
        delegatedBody.put("delegation_id", id);
        String parent =
                expect(
                                202,
                                request(
                                        app,
                                        ALICE,
                                        "POST",
                                        "/api/v3/tasks",
                                        "use-grant",
                                        delegatedBody))
                        .path("id")
                        .asText();
        String child = awaitChild(parent);
        expect(404, request(app, OTHER, "GET", "/api/v1/tasks/" + child, null, null));
        complete(child);
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            workflows.scan();
                            assertEquals(
                                    "COMPLETED",
                                    expect(
                                                    200,
                                                    request(
                                                            app,
                                                            ALICE,
                                                            "GET",
                                                            "/api/v3/tasks/" + parent,
                                                            null,
                                                            null))
                                            .path("status")
                                            .asText());
                        });
        assertEquals(
                "private-result",
                expect(
                                200,
                                request(
                                        app,
                                        ALICE,
                                        "GET",
                                        "/api/v3/tasks/" + parent + "/result",
                                        null,
                                        null))
                        .path("data")
                        .path("answer")
                        .asText());
        expect(200, request(app, ALICE, "DELETE", path + "/" + id, null, null));
        expect(201, request(app, ALICE, "POST", path, "grant", body));
    }

    @Test
    void humanRepliesAndTheirCommittedReceiptsRemainPrivateToTheOriginalScope() throws Exception {
        var app = app();
        String definition = app.id() + "-human";
        var node =
                Map.of(
                        "id",
                        "review",
                        "input",
                        Map.of(),
                        "humanInput",
                        Map.of(
                                "title",
                                "Private review",
                                "responseSchema",
                                schema("text"),
                                "timeoutSeconds",
                                3600));
        var model =
                Map.of(
                        "id",
                        "model",
                        "capabilityId",
                        app.v1(),
                        "capabilityVersion",
                        "1",
                        "input",
                        Map.of(),
                        "bindings",
                        List.of(
                                Map.of(
                                        "inputKey",
                                        "text",
                                        "fromNode",
                                        "review",
                                        "resultPointer",
                                        "/text")));
        var template =
                Map.of(
                        "nodes",
                        List.of(node, model),
                        "resultNode",
                        "model",
                        "maxParallel",
                        1,
                        "maxTokens",
                        64000,
                        "deadlineSeconds",
                        120);
        var publication =
                Map.of(
                        "id",
                        definition,
                        "version",
                        "1",
                        "mode",
                        "WORKFLOW",
                        "inputSchema",
                        schema("text"),
                        "resultSchema",
                        schema("answer"),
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
                                                "review",
                                                "inputKey",
                                                "text",
                                                "inputPointer",
                                                "/text"))));
        definitions.register(definitions.request(JSON.valueToTree(publication)), "fixture");
        var grants = definitions.grants(app.id());
        definitions.saveGrants(
                app.id(),
                grants.revision(),
                Set.of(app.execution() + "@1", definition + "@1"),
                "fixture");
        String
                id =
                        expect(
                                        202,
                                        request(
                                                app,
                                                ALICE,
                                                "POST",
                                                "/api/v3/tasks",
                                                "human",
                                                body(definition)))
                                .path("id")
                                .asText(),
                path = "/api/v3/tasks/" + id;
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            workflows.scan();
                            assertEquals(
                                    1,
                                    expect(
                                                    200,
                                                    request(
                                                            app,
                                                            ALICE,
                                                            "GET",
                                                            path + "/interactions",
                                                            null,
                                                            null))
                                            .path("items")
                                            .size());
                        });
        var detail =
                expect(200, request(app, ALICE, "GET", path + "/interactions", null, null))
                        .path("items")
                        .get(0);
        String interaction = path + "/interactions/" + detail.path("id").asText();
        var answer =
                Map.of(
                        "expected_revision",
                        detail.path("revision").asLong(),
                        "request_hash",
                        detail.path("request_hash").asText(),
                        "response",
                        Map.of("text", "private-human-answer"));
        for (var foreign : Arrays.asList(BOB, OTHER, null)) {
            expect(404, request(app, foreign, "GET", path + "/interactions", null, null));
            expect(404, request(app, foreign, "GET", interaction, null, null));
            expect(
                    404,
                    request(app, foreign, "POST", interaction + "/responses", "answer", answer));
        }
        var receipt =
                expect(
                        200,
                        request(app, ALICE, "POST", interaction + "/responses", "answer", answer));
        assertEquals(
                receipt,
                expect(
                        200,
                        request(app, ALICE, "POST", interaction + "/responses", "answer", answer)));
        expect(404, request(app, BOB, "POST", interaction + "/responses", "answer", answer));
        complete(awaitModelChild(id));
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            workflows.scan();
                            assertEquals(
                                    "COMPLETED",
                                    expect(200, request(app, ALICE, "GET", path, null, null))
                                            .path("status")
                                            .asText());
                        });
        assertEquals(
                "private-result",
                expect(200, request(app, ALICE, "GET", path + "/result", null, null))
                        .path("data")
                        .path("answer")
                        .asText());
        assertEquals(
                1,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_api_task WHERE client_id=?",
                        Integer.class,
                        app.id()));
    }

    private String awaitModelChild(String id) {
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            workflows.scan();
                            assertEquals(
                                    1,
                                    db.queryForObject(
                                            "SELECT COUNT(*) FROM agent_api_workflow_node WHERE"
                                                    + " workflow_id=? AND source_path='model' AND"
                                                    + " task_id IS NOT NULL",
                                            Integer.class,
                                            id),
                                    () ->
                                            db.queryForMap(
                                                            "SELECT status,error_code FROM"
                                                                    + " agent_api_workflow WHERE"
                                                                    + " workflow_id=?",
                                                            id)
                                                    .toString());
                        });
        return db.queryForObject(
                "SELECT task_id FROM agent_api_workflow_node WHERE workflow_id=? AND"
                        + " source_path='model'",
                String.class,
                id);
    }

    @Test
    void disablingNewBusinessAdmissionLetsAnAcceptedHumanWorkflowContinueWithItsFrozenScope()
            throws Exception {
        var app = app();
        String definition = app.id() + "-continue";
        expect(200, request(app, BOB, "GET", "/api/v1/capabilities", null, null));
        var human =
                Map.of(
                        "id",
                        "review",
                        "input",
                        Map.of(),
                        "humanInput",
                        Map.of(
                                "title",
                                "Review before model",
                                "responseSchema",
                                schema("text"),
                                "timeoutSeconds",
                                3600));
        var model =
                Map.of(
                        "id",
                        "model",
                        "capabilityId",
                        app.v1(),
                        "capabilityVersion",
                        "1",
                        "input",
                        Map.of(),
                        "bindings",
                        List.of(
                                Map.of(
                                        "inputKey",
                                        "text",
                                        "fromNode",
                                        "review",
                                        "resultPointer",
                                        "/text")));
        var template =
                Map.of(
                        "nodes",
                        List.of(human, model),
                        "resultNode",
                        "model",
                        "maxParallel",
                        1,
                        "maxTokens",
                        64000,
                        "deadlineSeconds",
                        120);
        var publication =
                Map.of(
                        "id",
                        definition,
                        "version",
                        "1",
                        "mode",
                        "WORKFLOW",
                        "inputSchema",
                        schema("text"),
                        "resultSchema",
                        schema("answer"),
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
                                                "review",
                                                "inputKey",
                                                "text",
                                                "inputPointer",
                                                "/text"))));
        definitions.register(definitions.request(JSON.valueToTree(publication)), "fixture");
        var grants = definitions.grants(app.id());
        definitions.saveGrants(
                app.id(),
                grants.revision(),
                Set.of(app.execution() + "@1", definition + "@1"),
                "fixture");
        String
                id =
                        expect(
                                        202,
                                        request(
                                                app,
                                                ALICE,
                                                "POST",
                                                "/api/v3/tasks",
                                                "accepted-before-disable",
                                                body(definition)))
                                .path("id")
                                .asText(),
                path = "/api/v3/tasks/" + id;
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            workflows.scan();
                            assertEquals(
                                    1,
                                    expect(
                                                    200,
                                                    request(
                                                            app,
                                                            ALICE,
                                                            "GET",
                                                            path + "/interactions",
                                                            null,
                                                            null))
                                            .path("items")
                                            .size());
                        });
        var detail =
                expect(200, request(app, ALICE, "GET", path + "/interactions", null, null))
                        .path("items")
                        .get(0);
        var policy = tenants.get(app.id());
        tenants.save(
                app.id(),
                new ApplicationTenants.Policy(
                        app.id(),
                        false,
                        policy.required(),
                        policy.revision(),
                        policy.tenant(),
                        policy.subject(),
                        policy.maxTenants(),
                        policy.maxSubjectsPerTenant()),
                "fixture");
        expect(
                403,
                request(
                        app,
                        ALICE,
                        "POST",
                        "/api/v3/tasks",
                        "new-after-disable",
                        body(definition)));
        assertEquals(
                id,
                expect(
                                202,
                                request(
                                        app,
                                        ALICE,
                                        "POST",
                                        "/api/v3/tasks",
                                        "accepted-before-disable",
                                        body(definition)))
                        .path("id")
                        .asText());
        var answer =
                Map.of(
                        "expected_revision",
                        detail.path("revision").asLong(),
                        "request_hash",
                        detail.path("request_hash").asText(),
                        "response",
                        Map.of("text", "approved-before-continuation"));
        expect(
                200,
                request(
                        app,
                        ALICE,
                        "POST",
                        path + "/interactions/" + detail.path("id").asText() + "/responses",
                        "continue",
                        answer));
        String child = awaitModelChild(id);
        expect(200, request(app, ALICE, "GET", "/api/v1/tasks/" + child, null, null));
        expect(404, request(app, BOB, "GET", "/api/v1/tasks/" + child, null, null));
        complete(child);
        await().atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () -> {
                            workflows.scan();
                            assertEquals(
                                    "COMPLETED",
                                    expect(200, request(app, ALICE, "GET", path, null, null))
                                            .path("status")
                                            .asText());
                        });
        assertEquals(
                "private-result",
                expect(200, request(app, ALICE, "GET", path + "/result", null, null))
                        .path("data")
                        .path("answer")
                        .asText());
    }
}
