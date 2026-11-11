package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.SandboxPolicyCatalog;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Real HTTP, authorization, durable coordination and Worker tool loop; container invocation is an
 * explicit test double.
 */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.agent-tasks-enabled=true",
            "agent.api.executions-enabled=true",
            "agent.api.multi-agent-enabled=true",
            "agent.api.workflows-enabled=false",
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
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=true",
            "agent.tools.allow-writes=true",
            "agent.tools.allowed=sandbox_execute,math_calculate",
            "agent.sandbox.enabled=true",
            "agent.sandbox.application-enabled=true",
            "agent.sandbox.image=python@sha256:aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "management.otlp.tracing.export.enabled=false",
            "spring.datasource.url=jdbc:h2:mem:sandbox-application-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@Import(SandboxApplicationHttpTest.Adapter.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class SandboxApplicationHttpTest {
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    static final ObjectMapper JSON = new ObjectMapper();
    static final String CONSOLE = "/api/admin/console", INTEGRATIONS = CONSOLE + "/integrations";
    static final Map<String, AtomicInteger> CALLS = new ConcurrentHashMap<>(),
            EXITS = new ConcurrentHashMap<>();
    static final Map<String, CountDownLatch> GATES = new ConcurrentHashMap<>();
    static final Set<String> UNCONFIRMED = ConcurrentHashMap.newKeySet();
    @MockitoBean SandboxTools containerAdapter;

    @MockitoBean(reset = org.springframework.test.context.bean.override.mockito.MockReset.NONE)
    SandboxBackend sandboxBackend;

    @TestConfiguration
    static class Adapter {
        @Bean
        Object sandboxFixtureRegistration(ToolRegistry registry, SandboxPolicyCatalog policies) {
            ToolRegistry.Invoker fixture =
                    (context, args) -> {
                        context.checkActive();
                        assertEquals("print(6 * 7)", args.path("code").asText());
                        String tenant = context.tenantId();
                        CALLS.computeIfAbsent(tenant, key -> new AtomicInteger()).incrementAndGet();
                        try {
                            var gate = GATES.get(tenant);
                            while (gate != null && !gate.await(20, TimeUnit.MILLISECONDS))
                                context.checkActive();
                            context.checkActive();
                            if (UNCONFIRMED.contains(tenant))
                                throw new ToolFailure("sandbox_cleanup_failed", true);
                            return Map.of("exit_code", 0, "stdout", "42\n", "isolated", true);
                        } finally {
                            EXITS.computeIfAbsent(tenant, key -> new AtomicInteger())
                                    .incrementAndGet();
                        }
                    };
            ReflectionTestUtils.invokeMethod(
                    registry, "registerSandbox", policies.policies().getFirst(), fixture);
            return new Object();
        }

        @Bean
        @Primary
        Models sandboxModel() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    assertEquals(
                            List.of("sandbox_execute"),
                            tools.stream().map(tool -> tool.function().name()).toList());
                    var result =
                            messages.stream()
                                    .filter(message -> message.role().equals("tool"))
                                    .findFirst();
                    if (result.isPresent()) {
                        assertTrue(result.get().content().contains("42"), result.get().content());
                        return Flux.just(new ChatChunk("{\"answer\":\"42\"}", List.of()));
                    }
                    return Flux.just(
                            new ChatChunk(
                                    "",
                                    List.of(
                                            new ToolCall(
                                                    "python-call",
                                                    "function",
                                                    new FunctionCall(
                                                            "sandbox_execute",
                                                            "{\"code\":\"print(6 * 7)\"}")))));
                }

                public Flux<String> chat(List<Message> messages) {
                    try {
                        var input =
                                JSON.readTree(
                                        messages.stream()
                                                .filter(message -> message.role().equals("user"))
                                                .reduce((a, b) -> b)
                                                .orElseThrow()
                                                .content());
                        assertTrue(
                                input.has("round"),
                                "Only the coordinator planner should have no tools");
                        Object value =
                                input.path("round").asInt() == 1
                                        ? Map.of(
                                                "action",
                                                "delegate",
                                                "calls",
                                                List.of(
                                                        Map.of(
                                                                "member",
                                                                "calculator",
                                                                "input",
                                                                Map.of("text", "calculate"))))
                                        : Map.of(
                                                "action",
                                                "finish",
                                                "result",
                                                Map.of(
                                                        "answer",
                                                        input.path("observations")
                                                                .get(0)
                                                                .path("result")
                                                                .asText()));
                        return Flux.just(JSON.writeValueAsString(value));
                    } catch (Exception invalid) {
                        return Flux.error(invalid);
                    }
                }

                public Mono<String> transcribe(byte[] bytes) {
                    return Mono.just("calculate");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "sandbox-test-double";
                }
            };
        }
    }

    @Autowired ApiAccess access;
    @Autowired ExecutionDefinitions definitions;
    @Autowired AgentConfiguration agents;
    @Autowired SandboxPolicyCatalog policies;
    @Autowired JdbcTemplate db;
    @Autowired ToolRegistry registry;
    @LocalServerPort int port;
    final HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build();
    String cookie, csrf;

    String base() {
        return "http://127.0.0.1:" + port;
    }

    @BeforeAll
    void login() throws Exception {
        org.mockito.Mockito.when(sandboxBackend.ready()).thenReturn(true);
        var response =
                request(
                        "POST",
                        CONSOLE + "/login",
                        Map.of("key", AdminConsoleSecurityTest.KEY),
                        false,
                        null,
                        null);
        assertEquals(200, response.statusCode(), response.body());
        cookie = response.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0];
        csrf = JSON.readTree(response.body()).path("csrfToken").asText();
    }

    @AfterAll
    void close() {
        GATES.values().forEach(CountDownLatch::countDown);
        http.close();
    }

    HttpResponse<String> request(
            String method,
            String path,
            Object body,
            boolean administrator,
            String key,
            String command)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(10));
        if (path.equals(CONSOLE + "/login")) builder.header("Origin", base());
        if (administrator)
            builder.header("Cookie", cookie).header("X-CSRF-Token", csrf).header("Origin", base());
        else if (key != null) builder.header("X-API-Key", key);
        if (command != null) builder.header("Idempotency-Key", command);
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else
            builder.header("Content-Type", "application/json")
                    .method(
                            method,
                            HttpRequest.BodyPublishers.ofString(JSON.writeValueAsString(body)));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode schema(String field) {
        return JSON.valueToTree(
                Map.of(
                        "type",
                        "object",
                        "properties",
                        Map.of(field, Map.of("type", "string", "maxLength", 200)),
                        "required",
                        List.of(field),
                        "additionalProperties",
                        false));
    }

    record Fixture(String client, ApiAccess.Issued key, String member) {
        String trial() {
            return INTEGRATIONS + "/clients/" + client + "/execution-trials";
        }

        String trialPath(String suffix) {
            return trial() + suffix + "?key_id=" + key.credential().id();
        }

        Map<String, Object> body() {
            return Map.of(
                    "capability_id",
                    client,
                    "capability_version",
                    "1",
                    "input",
                    Map.of("text", "calculate"));
        }
    }

    Fixture fixture(ExecutionDefinitions.Mode mode) throws Exception {
        String client = "sandbox-" + UUID.randomUUID().toString().substring(0, 8),
                member = client + "-member";
        var input = schema("text");
        var output = schema("answer");
        agents.create(
                new AgentConfiguration.Configuration(
                        member,
                        0,
                        member,
                        "Calculate with the Sandbox tool.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of("sandbox_execute"),
                        2,
                        0,
                        0),
                "fixture");
        var publication =
                request(
                        "POST",
                        INTEGRATIONS + "/agent-capabilities",
                        Map.of(
                                "capability",
                                new ApiAccess.Capability(member, "1", member, input, output, 120),
                                "agentTaskPolicy",
                                new AgentTaskPolicy(
                                        List.of(
                                                policies.contract(
                                                        policies.policies().getFirst())))),
                        true,
                        null,
                        null);
        assertEquals(200, publication.statusCode(), publication.body());
        var ref = new ExecutionDefinitions.CapabilityRef(member, "1");
        var grants = new HashSet<>(Set.of(ref.key()));
        ExecutionDefinitions.Single single = null;
        ExecutionDefinitions.Workflow workflow = null;
        ExecutionDefinitions.MultiAgent multi = null;
        switch (mode) {
            case SINGLE_AGENT -> single = new ExecutionDefinitions.Single(ref);
            case WORKFLOW -> {
                var plan =
                        new WorkflowPlan(
                                List.of(
                                        new WorkflowPlan.Node(
                                                "calculate",
                                                member,
                                                "1",
                                                JSON.createObjectNode(),
                                                List.of(),
                                                List.of())),
                                "calculate",
                                1,
                                192000,
                                120,
                                null);
                workflow =
                        new ExecutionDefinitions.Workflow(
                                plan,
                                List.of(
                                        new ExecutionDefinitions.InputBinding(
                                                "calculate", "text", "/text")));
            }
            case MULTI_AGENT -> {
                String planner = client + "-planner";
                agents.create(
                        new AgentConfiguration.Configuration(
                                planner,
                                0,
                                planner,
                                "Delegate once and finish with the result.",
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
                access.register(
                        new ApiAccess.Capability(
                                planner,
                                "1",
                                planner,
                                DynamicProtocol.inputSchema(),
                                DynamicProtocol.decisionSchema(),
                                120),
                        "fixture");
                grants.add(planner + "@1");
                multi =
                        new ExecutionDefinitions.MultiAgent(
                                new ExecutionDefinitions.CapabilityRef(planner, "1"),
                                List.of(
                                        new ExecutionDefinitions.Member(
                                                "calculator",
                                                "Calculate using isolated Python",
                                                ref,
                                                "/answer")),
                                2);
            }
        }
        definitions.register(
                new ExecutionDefinitions.Publication(
                        client,
                        "1",
                        mode,
                        input,
                        output,
                        new ExecutionDefinitions.Limits(192000, 120, 1, 3),
                        single,
                        workflow,
                        multi));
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
        AgentAclTestSupport.grant(agentAcl, member, client, "", List.of("sandbox_execute"));
        return new Fixture(
                client,
                access.issue(
                        client,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "fixture"),
                member);
    }

    JsonNode finish(Fixture f, String path, boolean admin) throws Exception {
        await().atMost(Duration.ofSeconds(20))
                .pollInterval(Duration.ofMillis(50))
                .untilAsserted(
                        () -> {
                            var response =
                                    request("GET", path, null, admin, f.key().apiKey(), null);
                            assertEquals(200, response.statusCode(), response.body());
                            assertEquals(
                                    "COMPLETED",
                                    JSON.readTree(response.body()).path("status").asText(),
                                    response.body());
                        });
        return JSON.readTree(request("GET", path, null, admin, f.key().apiKey(), null).body());
    }

    @ParameterizedTest
    @EnumSource(ExecutionDefinitions.Mode.class)
    void publicAndAdminExecutionsUseTheSameSandboxContract(ExecutionDefinitions.Mode mode)
            throws Exception {
        var f = fixture(mode);
        var catalog =
                request(
                        "GET",
                        "/api/v2/capabilities/" + f.member() + "?version=1",
                        null,
                        false,
                        f.key().apiKey(),
                        null);
        assertEquals(200, catalog.statusCode(), catalog.body());
        var description = JSON.readTree(catalog.body());
        assertEquals("sandbox", description.path("tool_policy").path("mode").asText());
        assertTrue(description.path("features").toString().contains("sandbox_execution"));
        assertFalse(catalog.body().contains("sha256"));
        var response =
                request("POST", "/api/v3/tasks", f.body(), false, f.key().apiKey(), "public-first");
        assertEquals(202, response.statusCode(), response.body());
        String id = JSON.readTree(response.body()).path("id").asText();
        finish(f, "/api/v3/tasks/" + id, false);
        var result =
                request(
                        "GET",
                        "/api/v3/tasks/" + id + "/result",
                        null,
                        false,
                        f.key().apiKey(),
                        null);
        assertEquals("42", JSON.readTree(result.body()).path("data").path("answer").asText());
        response = request("POST", f.trialPath(""), f.body(), true, null, "trial-first");
        assertEquals(202, response.statusCode(), response.body());
        id = JSON.readTree(response.body()).path("id").asText();
        finish(f, f.trialPath("/" + id), true);
        result = request("GET", f.trialPath("/" + id + "/result"), null, true, null, null);
        assertEquals("42", JSON.readTree(result.body()).path("data").path("answer").asText());
        assertEquals(2, CALLS.get(ApiAccess.tenant(f.client())).get());
        assertEquals(
                2,
                db.queryForObject(
                        "SELECT COUNT(*) FROM agent_tool_call t JOIN agent_session s ON"
                                + " s.session_id=t.session_id WHERE s.tenant_id=? AND"
                                + " t.tool_name='sandbox_execute' AND t.is_write=1 AND"
                                + " t.status='COMPLETED'",
                        Integer.class,
                        ApiAccess.tenant(f.client())));
    }

    @Test
    void managementPolicyCatalogNeedsAdministratorAndMatchesPublishedContract() throws Exception {
        assertEquals(
                401,
                request("GET", INTEGRATIONS + "/sandbox-policies", null, false, null, null)
                        .statusCode());
        var response = request("GET", INTEGRATIONS + "/sandbox-policies", null, true, null, null);
        assertEquals(200, response.statusCode(), response.body());
        var item = JSON.readTree(response.body()).path("items").get(0);
        assertEquals(
                policies.policies().getFirst(),
                JSON.treeToValue(
                        item.path("policy"), org.streamagent.domain.tools.SandboxPolicy.class));
        assertEquals(item.path("policy"), item.path("toolContract").path("sandboxPolicy"));
    }

    @Test
    void directV2NegotiatesActualToolFeaturesAndReplaysSandboxProgress() throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        var body =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "capability_id",
                                f.member(),
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", "calculate"),
                                "required_features",
                                List.of("read_only_tools")));
        var denied =
                request(
                        "POST",
                        "/api/v2/tasks",
                        body,
                        false,
                        f.key().apiKey(),
                        "unsupported-read-feature");
        assertEquals(422, denied.statusCode());
        assertTrue(denied.body().contains("FEATURE_UNSUPPORTED"));
        assertFalse(CALLS.containsKey(ApiAccess.tenant(f.client())));
        body.put("required_features", List.of("sandbox_execution", "tool_progress"));
        var accepted =
                request("POST", "/api/v2/tasks", body, false, f.key().apiKey(), "direct-sandbox");
        assertEquals(202, accepted.statusCode(), accepted.body());
        String id = JSON.readTree(accepted.body()).path("id").asText();
        finish(f, "/api/v2/tasks/" + id, false);
        var replay =
                request("POST", "/api/v2/tasks", body, false, f.key().apiKey(), "direct-sandbox");
        assertEquals(id, JSON.readTree(replay.body()).path("id").asText());
        assertEquals(1, CALLS.get(ApiAccess.tenant(f.client())).get());
        var events =
                request(
                        "GET",
                        "/api/v2/tasks/" + id + "/events",
                        null,
                        false,
                        f.key().apiKey(),
                        null);
        assertEquals(200, events.statusCode(), events.body());
        assertTrue(events.body().contains("tool.started"), events.body());
        assertTrue(events.body().contains("tool.completed"), events.body());
        assertFalse(events.body().contains("print(6 * 7)"));
        assertFalse(events.body().contains("sha256"));
        String reader = f.client() + "-reader";
        var registered = registry.snapshot().get("math_calculate");
        agents.create(
                new AgentConfiguration.Configuration(
                        reader,
                        0,
                        reader,
                        "Read-only calculator",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of("math_calculate"),
                        1,
                        0,
                        0),
                "fixture");
        access.registerAgentTask(
                new ApiAccess.Capability(
                        reader, "1", reader, schema("text"), schema("answer"), 120),
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        registered.name(),
                                        registered.version(),
                                        registered.parameters(),
                                        registered.resultValidator().definition()))),
                "fixture");
        var client = access.client(f.client());
        var grants = new HashSet<>(client.grants());
        grants.add(reader + "@1");
        access.save(
                new ApiAccess.Client(
                        client.id(),
                        client.name(),
                        client.environment(),
                        true,
                        client.revision(),
                        grants,
                        client.scopes(),
                        client.maxPending(),
                        client.maxRunning(),
                        client.requestsPerMinute(),
                        client.dailyTokens(),
                        client.maxTaskSeconds()),
                "fixture");
        body.put("capability_id", reader);
        denied =
                request(
                        "POST",
                        "/api/v2/tasks",
                        body,
                        false,
                        f.key().apiKey(),
                        "unsupported-sandbox-feature");
        assertEquals(422, denied.statusCode());
        assertTrue(denied.body().contains("FEATURE_UNSUPPORTED"));
        assertEquals(1, CALLS.get(ApiAccess.tenant(f.client())).get());
    }

    @Test
    void uncertainSandboxCleanupStopsExecutionAndPublishesSanitizedUncertainty() throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        String tenant = ApiAccess.tenant(f.client());
        UNCONFIRMED.add(tenant);
        try {
            var response =
                    request(
                            "POST",
                            "/api/v2/tasks",
                            Map.of(
                                    "capability_id",
                                    f.member(),
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "calculate"),
                                    "required_features",
                                    List.of("sandbox_execution")),
                            false,
                            f.key().apiKey(),
                            "uncertain-cleanup");
            assertEquals(202, response.statusCode(), response.body());
            String id = JSON.readTree(response.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "FAILED",
                                            JSON.readTree(
                                                            request(
                                                                            "GET",
                                                                            "/api/v2/tasks/" + id,
                                                                            null,
                                                                            false,
                                                                            f.key().apiKey(),
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            var events =
                    request(
                            "GET",
                            "/api/v2/tasks/" + id + "/events",
                            null,
                            false,
                            f.key().apiKey(),
                            null);
            assertEquals(200, events.statusCode());
            assertTrue(events.body().contains("tool.failed"), events.body());
            assertTrue(events.body().contains("TOOL_OUTCOME_UNCERTAIN"), events.body());
            assertTrue(events.body().contains("UNKNOWN"));
            assertTrue(events.body().contains("outcome_uncertain"));
            assertFalse(events.body().contains("print(6 * 7)"));
            assertFalse(events.body().contains("sandbox_cleanup_failed"));
            assertFalse(events.body().contains("sha256"));
            assertEquals(1, CALLS.get(tenant).get());
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call t JOIN agent_session s ON"
                                    + " s.session_id=t.session_id WHERE s.tenant_id=? AND"
                                    + " t.status='UNKNOWN'",
                            Integer.class,
                            tenant));
        } finally {
            UNCONFIRMED.remove(tenant);
        }
    }

    @Test
    void cancellingParentStopsAnExecutingSandboxToolAndReleasesItsSharedPermit() throws Exception {
        var f = fixture(ExecutionDefinitions.Mode.SINGLE_AGENT);
        String tenant = ApiAccess.tenant(f.client());
        GATES.put(tenant, new CountDownLatch(1));
        try {
            var response = request("POST", f.trialPath(""), f.body(), true, null, "cancel-create");
            assertEquals(202, response.statusCode(), response.body());
            String id = JSON.readTree(response.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(10)).until(() -> CALLS.containsKey(tenant));
            var task =
                    JSON.readTree(
                            request("GET", f.trialPath("/" + id), null, true, null, null).body());
            response =
                    request(
                            "POST",
                            f.trialPath("/" + id + "/cancel"),
                            Map.of("expected_revision", task.path("revision").asLong()),
                            true,
                            null,
                            "cancel-tool");
            assertEquals(200, response.statusCode(), response.body());
            await().atMost(Duration.ofSeconds(5)).until(() -> EXITS.containsKey(tenant));
            task =
                    JSON.readTree(
                            request("GET", f.trialPath("/" + id), null, true, null, null).body());
            assertEquals("CANCELLED", task.path("status").asText());
            assertEquals(1, CALLS.get(tenant).get());
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call t JOIN agent_session s ON"
                                    + " s.session_id=t.session_id WHERE s.tenant_id=? AND"
                                    + " t.status='COMPLETED'",
                            Integer.class,
                            tenant));
            await().atMost(Duration.ofSeconds(5))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            0,
                                            db.queryForObject(
                                                    "SELECT COUNT(*) FROM agent_tool_permit WHERE"
                                                            + " tenant_key=?",
                                                    Integer.class,
                                                    ApiAccess.hash(tenant))));
        } finally {
            GATES.remove(tenant).countDown();
        }
    }
}
