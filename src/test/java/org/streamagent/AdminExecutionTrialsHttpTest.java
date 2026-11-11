package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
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
 * Admin-cookie trial admission still executes ordinary durable tasks against a real SSE provider.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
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
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.worker.max-active=2",
            "agent.models.mode=compatible",
            "agent.models.chat-model=trial-fixture",
            "agent.models.api-key=PRIVATE_TRIAL_PROVIDER_KEY",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.observability.ai.content-mode=off",
            "management.otlp.tracing.export.enabled=false",
            "spring.datasource.url=jdbc:h2:mem:admin-execution-trials-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class AdminExecutionTrialsHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String CONSOLE = "/api/admin/console";
    static final Map<String, List<JsonNode>> CALLS = new ConcurrentHashMap<>();
    static final Map<String, Sinks.Empty<Void>> GATES = new ConcurrentHashMap<>();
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
                                                                                                        "TRIAL_FIXTURE"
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
                                                                                result =
                                                                                        input.path(
                                                                                                                        "round")
                                                                                                                .asInt()
                                                                                                        == 1
                                                                                                ? Map
                                                                                                        .of(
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
                                                                                                                                                                        .asText()))))
                                                                                                : Map
                                                                                                        .of(
                                                                                                                "action",
                                                                                                                "finish",
                                                                                                                "result",
                                                                                                                Map
                                                                                                                        .of(
                                                                                                                                "answer",
                                                                                                                                input.path(
                                                                                                                                                "observations")
                                                                                                                                        .get(
                                                                                                                                                0)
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
                                                                            int split =
                                                                                    answer.length()
                                                                                            / 2;
                                                                            Flux<String> frames =
                                                                                    Flux.just(
                                                                                            frame(
                                                                                                    answer
                                                                                                            .substring(
                                                                                                                    0,
                                                                                                                    split)),
                                                                                            frame(
                                                                                                    answer
                                                                                                            .substring(
                                                                                                                    split)),
                                                                                            "data:"
                                                                                                + " {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
                                                                                            "data:"
                                                                                                + " {\"choices\":[],\"usage\":{\"prompt_tokens\":11,\"completion_tokens\":7}}\n\n",
                                                                                            "data:"
                                                                                                + " [DONE]\n\n");
                                                                            var gate =
                                                                                    GATES.get(
                                                                                            client);
                                                                            if (gate != null)
                                                                                frames =
                                                                                        frames
                                                                                                .delaySubscription(
                                                                                                        gate
                                                                                                                .asMono());
                                                                            return response.header(
                                                                                            "Content-Type",
                                                                                            "text/event-stream")
                                                                                    .sendString(
                                                                                            frames);
                                                                        } catch (
                                                                                Exception invalid) {
                                                                            return Flux.error(
                                                                                    invalid);
                                                                        }
                                                                    })))
                    .bindNow();

    static String frame(String content) throws Exception {
        return "data: "
                + JSON.writeValueAsString(
                        Map.of(
                                "choices",
                                List.of(Map.of("index", 0, "delta", Map.of("content", content)))))
                + "\n\n";
    }

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + PROVIDER.port() + "/v1");
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired ExecutionDefinitions definitions;
    @Autowired AgentConfiguration agents;
    @Autowired JdbcTemplate db;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    String cookie, csrf;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    @BeforeAll
    void login() throws Exception {
        var response =
                call(
                        "POST",
                        CONSOLE + "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        null,
                        null,
                        base(),
                        null,
                        Map.of());
        assertEquals(200, response.statusCode(), response.body());
        cookie = response.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        csrf = JSON.readTree(response.body()).path("csrfToken").asText();
        assertFalse(csrf.isBlank());
    }

    @AfterAll
    void close() {
        GATES.values().forEach(gate -> gate.tryEmitEmpty());
        PROVIDER.disposeNow();
        http.close();
    }

    record Fixture(
            String client,
            ExecutionDefinitions.Mode mode,
            ApiAccess.Issued issued,
            int expectedRuns) {
        String root() {
            return CONSOLE + "/integrations/clients/" + client + "/execution-trials";
        }

        String path(String suffix) {
            return root() + suffix + "?key_id=" + issued.credential().id();
        }

        Map<String, Object> body() {
            return Map.of(
                    "capability_id",
                    client,
                    "capability_version",
                    "1",
                    "input",
                    Map.of("text", "PRIVATE_TRIAL_INPUT"));
        }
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
                        "Trial fixture",
                        "TRIAL_FIXTURE " + client + " " + role + " PRIVATE_TRIAL_PROMPT",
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

    Fixture fixture(ExecutionDefinitions.Mode mode) {
        String client = "trial-" + UUID.randomUUID().toString().substring(0, 8);
        CALLS.put(client, new CopyOnWriteArrayList<>());
        var input = schema("text");
        var output = schema("answer");
        var member = leaf(client, "helper", input, output);
        var grants = new HashSet<>(Set.of(member.key()));
        var limits = new ExecutionDefinitions.Limits(192000, 120, 2, 3);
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
                                192000,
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
                                                "helper",
                                                "Read the requested information",
                                                member,
                                                "/answer")),
                                2);
                expected = 3;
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
        return new Fixture(client, mode, issue(client, ApiAccess.SCOPES), expected);
    }

    ApiAccess.Issued issue(String client, Set<String> scopes) {
        return access.issue(
                client,
                new ApiAccess.KeyRequest(scopes, System.currentTimeMillis() + 3600000),
                "fixture");
    }

    HttpResponse<String> call(
            String method,
            String path,
            Object body,
            String session,
            String token,
            String origin,
            String command,
            Map<String, String> extra)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(10));
        if (session != null) request.header("Cookie", session);
        if (token != null) request.header("X-CSRF-Token", token);
        if (origin != null) request.header("Origin", origin);
        if (command != null) request.header("Idempotency-Key", command);
        extra.forEach(request::header);
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else
            request.header("Content-Type", "application/json")
                    .method(
                            method,
                            HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    HttpResponse<String> admin(String method, String path, Object body, String command)
            throws Exception {
        return call(method, path, body, cookie, csrf, base(), command, Map.of());
    }

    JsonNode accepted(Fixture f, String command) throws Exception {
        var response = admin("POST", f.path(""), f.body(), command);
        assertEquals(202, response.statusCode(), response.body());
        var value = JSON.readTree(response.body());
        assertFalse(value.path("id").asText().isBlank());
        return value;
    }

    JsonNode completed(Fixture f, String id) throws Exception {
        await().atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(
                        () -> {
                            var response = admin("GET", f.path("/" + id), null, null);
                            assertEquals(200, response.statusCode(), response.body());
                            assertEquals(
                                    "COMPLETED",
                                    JSON.readTree(response.body()).path("status").asText(),
                                    response.body());
                        });
        return JSON.readTree(admin("GET", f.path("/" + id), null, null).body());
    }

    int parents(String client) {
        return db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_workflow WHERE client_id=?", Integer.class, client);
    }

    int keys(String client) {
        return db.queryForObject(
                "SELECT COUNT(*) FROM agent_api_key WHERE client_id=?", Integer.class, client);
    }

    @ParameterizedTest
    @EnumSource(ExecutionDefinitions.Mode.class)
    void allModesExecuteWithExistingCredentialsAndCanBeResumedFromHistory(
            ExecutionDefinitions.Mode mode) throws Exception {
        var f = fixture(mode);
        int originalKeys = keys(f.client());
        var catalog = admin("GET", f.path("/capabilities"), null, null);
        assertEquals(200, catalog.statusCode(), catalog.body());
        var items = JSON.readTree(catalog.body()).path("items");
        assertEquals(1, items.size());
        assertEquals(mode.name(), items.get(0).path("mode").asText());
        assertFalse(catalog.body().contains("PRIVATE_"));
        var task = accepted(f, "trial-first");
        String id = task.path("id").asText();
        assertEquals(mode.name(), task.path("mode").asText());
        var snapshot = completed(f, id);
        assertEquals(f.expectedRuns(), snapshot.path("nodes").size());
        assertEquals(f.expectedRuns(), CALLS.get(f.client()).size());
        var stream = admin("GET", f.path("/" + id + "/events"), null, null);
        assertEquals(200, stream.statusCode(), stream.body());
        assertTrue(stream.body().contains("PROCESSING"));
        assertTrue(stream.body().contains("Plan"));
        assertTrue(stream.body().contains("FINISHED"));
        if (mode == ExecutionDefinitions.Mode.MULTI_AGENT)
            assertTrue(stream.body().contains("SubAgentCall"));
        String node = snapshot.path("nodes").get(0).path("id").asText();
        var childStream = admin("GET", f.path("/" + id + "/nodes/" + node + "/events"), null, null);
        assertEquals(200, childStream.statusCode(), childStream.body());
        assertTrue(childStream.body().contains("PROCESSING"));
        assertEquals(
                404,
                admin("GET", f.path("/" + id + "/nodes/not-owned/events"), null, null)
                        .statusCode());
        assertEquals(
                401,
                call("GET", f.path("/" + id + "/events"), null, null, null, null, null, Map.of())
                        .statusCode());
        assertEquals(
                f.expectedRuns(),
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                                + " s.session_id=r.session_id WHERE s.tenant_id=?",
                        Integer.class,
                        ApiAccess.tenant(f.client())));
        var result = admin("GET", f.path("/" + id + "/result"), null, null);
        assertEquals(200, result.statusCode(), result.body());
        String expected =
                "PRIVATE_TRIAL_INPUT_member"
                        + (mode == ExecutionDefinitions.Mode.WORKFLOW ? "_member" : "");
        assertEquals(expected, JSON.readTree(result.body()).path("data").path("answer").asText());
        var restored = admin("GET", CONSOLE + "/session", null, null);
        assertEquals(200, restored.statusCode());
        var history = admin("GET", f.path("") + "&limit=1", null, null);
        assertEquals(200, history.statusCode(), history.body());
        assertEquals(id, JSON.readTree(history.body()).path("items").get(0).path("id").asText());
        assertEquals(id, accepted(f, "trial-first").path("id").asText());
        assertEquals(1, parents(f.client()));
        assertEquals(originalKeys, keys(f.client()));
        var audit =
                db
                        .queryForList(
                                "SELECT action_name,details_json FROM agent_admin_audit WHERE"
                                        + " details_json LIKE ?",
                                "%" + f.client() + "%")
                        .stream()
                        .filter(row -> row.get("action_name").toString().contains("trial"))
                        .toList();
        assertFalse(audit.isEmpty());
        assertTrue(audit.toString().contains(id));
        for (String secret :
                List.of(
                        "PRIVATE_TRIAL_INPUT",
                        expected,
                        "PRIVATE_TRIAL_PROMPT",
                        "PRIVATE_TRIAL_PROVIDER_KEY",
                        f.issued().apiKey(),
                        AdminConsoleSecurityTest.KEY))
            assertFalse(audit.toString().contains(secret));
    }

    @Test
    void browserAuthenticationOriginAndCsrfAreRequiredAndApiCredentialsCannotReplaceThem()
            throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        assertEquals(
                401, call("GET", f.path(""), null, null, null, null, null, Map.of()).statusCode());
        assertEquals(
                403,
                call("POST", f.path(""), f.body(), cookie, null, base(), "missing-csrf", Map.of())
                        .statusCode());
        assertEquals(
                403,
                call(
                                "POST",
                                f.path(""),
                                f.body(),
                                cookie,
                                csrf,
                                "https://foreign.example",
                                "foreign-origin",
                                Map.of())
                        .statusCode());
        assertEquals(
                403,
                call("POST", f.path(""), f.body(), cookie, csrf, null, "missing-origin", Map.of())
                        .statusCode());
        for (var credentials :
                List.of(
                        Map.of("X-API-Key", f.issued().apiKey()),
                        Map.of("Authorization", "Bearer " + f.issued().apiKey()))) {
            var noSession =
                    call(
                            "POST",
                            f.path(""),
                            f.body(),
                            null,
                            null,
                            base(),
                            "api-is-not-admin",
                            credentials);
            assertTrue(noSession.statusCode() >= 400 && noSession.statusCode() < 500);
            var ambiguous =
                    call(
                            "POST",
                            f.path(""),
                            f.body(),
                            cookie,
                            csrf,
                            base(),
                            "ambiguous-auth",
                            credentials);
            assertTrue(ambiguous.statusCode() >= 400 && ambiguous.statusCode() < 500);
        }
        assertEquals(0, parents(f.client()));
        assertEquals(1, keys(f.client()));
    }

    @Test
    void invalidApplicationCredentialsAndMissingScopesDoNotInvalidateTheAdminSession()
            throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        var other = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        var readOnly = issue(f.client(), Set.of("tasks:read", "capabilities:read"));
        for (String keyId :
                List.of(
                        other.issued().credential().id(),
                        readOnly.credential().id(),
                        UUID.randomUUID().toString())) {
            var denied = admin("POST", f.root() + "?key_id=" + keyId, f.body(), "denied");
            assertEquals(403, denied.statusCode(), denied.body());
        }
        var expired = issue(f.client(), ApiAccess.SCOPES);
        db.update(
                "UPDATE agent_api_key SET expires_at=1 WHERE key_id=?", expired.credential().id());
        assertEquals(
                403,
                admin(
                                "POST",
                                f.root() + "?key_id=" + expired.credential().id(),
                                f.body(),
                                "expired")
                        .statusCode());
        access.revoke(f.client(), f.issued().credential().id(), "fixture");
        assertEquals(403, admin("GET", f.path(""), null, null).statusCode());
        assertEquals(200, admin("GET", CONSOLE + "/session", null, null).statusCode());
        assertEquals(0, parents(f.client()));
        var original = access.client(other.client());
        access.save(
                new ApiAccess.Client(
                        original.id(),
                        original.name(),
                        original.environment(),
                        false,
                        original.revision(),
                        original.grants(),
                        original.scopes(),
                        original.maxPending(),
                        original.maxRunning(),
                        original.requestsPerMinute(),
                        original.dailyTokens(),
                        original.maxTaskSeconds()),
                "fixture");
        assertEquals(
                403, admin("POST", other.path(""), other.body(), "disabled-client").statusCode());
        assertEquals(0, parents(other.client()));
    }

    @Test
    void trialIdempotencyDoesNotCollideWithPublicTasksAndTrialRoutesCannotAccessThem()
            throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        String key = "same-command";
        var ordinary =
                call(
                        "POST",
                        "/api/v3/tasks",
                        f.body(),
                        null,
                        null,
                        null,
                        key,
                        Map.of("X-API-Key", f.issued().apiKey()));
        assertEquals(202, ordinary.statusCode(), ordinary.body());
        String publicId = JSON.readTree(ordinary.body()).path("id").asText();
        String trialId = accepted(f, key).path("id").asText();
        assertNotEquals(publicId, trialId);
        assertEquals(trialId, accepted(f, key).path("id").asText());
        assertEquals(2, parents(f.client()));
        var changed = new LinkedHashMap<>(f.body());
        changed.put("input", Map.of("text", "changed"));
        assertEquals(409, admin("POST", f.path(""), changed, key).statusCode());
        assertEquals(404, admin("GET", f.path("/" + publicId), null, null).statusCode());
        assertEquals(
                404, admin("GET", f.path("/" + publicId + "/result"), null, null).statusCode());
        assertEquals(
                404,
                admin(
                                "POST",
                                f.path("/" + publicId + "/cancel"),
                                Map.of("expected_revision", 0),
                                "ordinary-cancel")
                        .statusCode());
        var history = admin("GET", f.path(""), null, null);
        assertEquals(200, history.statusCode(), history.body());
        assertEquals(1, JSON.readTree(history.body()).path("items").size());
        assertFalse(history.body().contains(publicId));
        completed(f, trialId);
    }

    @Test
    void cancellationIsScopedCasProtectedAndReplayableAfterKeyRotation() throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        var other = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        var gate = Sinks.<Void>empty();
        GATES.put(f.client(), gate);
        try {
            String id = accepted(f, "blocked").path("id").asText();
            await().atMost(Duration.ofSeconds(10)).until(() -> !CALLS.get(f.client()).isEmpty());
            var running = admin("GET", f.path("/" + id), null, null);
            assertEquals(200, running.statusCode());
            long revision = JSON.readTree(running.body()).path("revision").asLong();
            assertEquals(404, admin("GET", other.path("/" + id), null, null).statusCode());
            assertEquals(
                    404,
                    admin(
                                    "POST",
                                    other.path("/" + id + "/cancel"),
                                    Map.of("expected_revision", revision),
                                    "cross-client")
                            .statusCode());
            var readOnly = issue(f.client(), Set.of("tasks:read"));
            assertEquals(
                    403,
                    admin(
                                    "POST",
                                    f.root()
                                            + "/"
                                            + id
                                            + "/cancel?key_id="
                                            + readOnly.credential().id(),
                                    Map.of("expected_revision", revision),
                                    "read-only-cancel")
                            .statusCode());
            assertEquals(
                    409,
                    admin(
                                    "POST",
                                    f.path("/" + id + "/cancel"),
                                    Map.of("expected_revision", revision + 100),
                                    "stale")
                            .statusCode());
            var replacement = issue(f.client(), ApiAccess.SCOPES);
            access.revoke(f.client(), f.issued().credential().id(), "fixture");
            String path = f.root() + "/" + id + "/cancel?key_id=" + replacement.credential().id();
            assertEquals(403, admin("GET", f.path("/" + id), null, null).statusCode());
            var cancel = admin("POST", path, Map.of("expected_revision", revision), "cancel-once");
            assertEquals(200, cancel.statusCode(), cancel.body());
            var receipt = JSON.readTree(cancel.body());
            assertEquals("CANCELLED", receipt.path("task").path("status").asText());
            var replay = admin("POST", path, Map.of("expected_revision", revision), "cancel-once");
            assertEquals(200, replay.statusCode(), replay.body());
            assertEquals(receipt, JSON.readTree(replay.body()));
            assertEquals(
                    409,
                    admin("POST", path, Map.of("expected_revision", revision + 1), "cancel-once")
                            .statusCode());
            var cancelled =
                    admin(
                            "GET",
                            f.root() + "/" + id + "?key_id=" + replacement.credential().id(),
                            null,
                            null);
            assertEquals(200, cancelled.statusCode());
            assertEquals("CANCELLED", JSON.readTree(cancelled.body()).path("status").asText());
            assertEquals(1, parents(f.client()));
            assertEquals(1, CALLS.get(f.client()).size());
        } finally {
            gate.tryEmitEmpty();
            GATES.remove(f.client());
        }
    }

    @Test
    void historyPaginationResumesOnlyThisApplicationsTrialsWithCurrentCredentials()
            throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        var other = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        String first = accepted(f, "history-a").path("id").asText(),
                second = accepted(f, "history-b").path("id").asText();
        completed(f, first);
        completed(f, second);
        var page = admin("GET", f.path("") + "&limit=1", null, null);
        assertEquals(200, page.statusCode(), page.body());
        var body = JSON.readTree(page.body());
        assertEquals(1, body.path("items").size());
        String cursor = body.path("nextCursor").asText();
        assertFalse(cursor.isBlank());
        var next = admin("GET", f.path("") + "&limit=1&cursor=" + cursor, null, null);
        assertEquals(200, next.statusCode(), next.body());
        var rest = JSON.readTree(next.body());
        assertEquals(1, rest.path("items").size());
        assertEquals(
                Set.of(first, second),
                Set.of(
                        body.path("items").get(0).path("id").asText(),
                        rest.path("items").get(0).path("id").asText()));
        assertTrue(rest.path("nextCursor").isNull());
        assertEquals(
                400,
                admin("GET", other.path("") + "&limit=1&cursor=" + cursor, null, null)
                        .statusCode());
        for (String id : List.of(first, second))
            assertEquals(200, admin("GET", f.path("/" + id + "/result"), null, null).statusCode());
    }
}
