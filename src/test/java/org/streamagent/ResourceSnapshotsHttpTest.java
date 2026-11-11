package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.login.enabled=false",
            "agent.api.agent-tasks-enabled=true",
            "agent.api.work-items-enabled=true",
            "agent.tools.enabled=true",
            "agent.tools.allowed=resource_read",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.models.tts-enabled=false",
            "spring.datasource.url=jdbc:h2:mem:resource-snapshot-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@Import(ResourceSnapshotsHttpTest.FixtureModels.class)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
class ResourceSnapshotsHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> CONTEXT = new java.util.concurrent.CopyOnWriteArrayList<>();
    static final java.util.concurrent.atomic.AtomicBoolean BATCH_FEEDBACK =
            new java.util.concurrent.atomic.AtomicBoolean();
    static final java.util.concurrent.atomic.AtomicInteger PARTIAL_CALLS =
            new java.util.concurrent.atomic.AtomicInteger();
    static final java.util.concurrent.atomic.AtomicBoolean RETRIED =
            new java.util.concurrent.atomic.AtomicBoolean();
    static final ResourceSnapshotsTest.Cache CACHE;

    static {
        try {
            var fixture = new ResourceSnapshotsTest();
            fixture.temporary = Files.createTempDirectory("versioned-resource-http-");
            CACHE = fixture.cache();
        } catch (Exception failure) {
            throw new ExceptionInInitializerError(failure);
        }
    }

    @DynamicPropertySource
    static void source(DynamicPropertyRegistry p) {
        p.add("agent.resources.enabled", () -> true);
        p.add("agent.resources.sources.code.enabled", () -> true);
        p.add("agent.resources.sources.code.kind", () -> "git");
        p.add("agent.resources.sources.code.location", () -> CACHE.path().toString());
        p.add("agent.resources.sources.code.client-id", () -> "source-http");
        p.add("agent.resources.sources.code.business-tenant", () -> "engineering");
        p.add("agent.resources.sources.code.business-subject", () -> "triage-bot");
    }

    @org.springframework.boot.test.context.TestConfiguration
    static class FixtureModels {
        @Bean
        @Primary
        Models fixture() {
            return new Models() {
                public Flux<String> chat(List<Message> messages) {
                    CONTEXT.add(messages.toString());
                    if (messages.stream()
                            .anyMatch(
                                    m ->
                                            m.role().equals("user")
                                                    && m.content().contains("Source:")))
                        return Flux.just(
                                "{\"summary\":\"Source"
                                    + " reviewed\",\"category\":\"MAINTENANCE\",\"priority\":\"P2\",\"decision\":\"RECOMMENDATION\",\"question\":\"\",\"reply_draft\":\"Review"
                                    + " proposed changes\",\"next_steps\":[\"Inspect"
                                    + " changes\"],\"evidence\":[\"Frozen source fixture\"]}");
                    return Flux.just("{\"answer\":\"ok\"}");
                }

                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    CONTEXT.add(messages.toString());
                    if (messages.stream()
                            .anyMatch(
                                    m ->
                                            "user".equals(m.role())
                                                    && m.content().contains("partial-failure"))) {
                        PARTIAL_CALLS.incrementAndGet();
                        return Flux.just(new ChatChunk("visible preview", List.of()))
                                .concatWith(
                                        Flux.error(
                                                new org.streamagent.domain.model.ModelFailure(
                                                        org.streamagent.domain.model.ModelFailure
                                                                .Kind.MODEL_UPSTREAM_ERROR)));
                    }
                    boolean wide =
                            messages.stream()
                                    .anyMatch(
                                            m ->
                                                    "user".equals(m.role())
                                                            && m.content().contains("wide-batch"));
                    if (wide
                            && messages.stream()
                                    .anyMatch(
                                            m ->
                                                    "tool".equals(m.role())
                                                            && m.content()
                                                                    .contains("TOOL_BATCH_LIMIT")))
                        BATCH_FEEDBACK.set(true);
                    if (!tools.isEmpty()
                            && messages.stream().noneMatch(m -> m.role().equals("tool"))) {
                        var matcher =
                                java.util.regex.Pattern.compile(
                                                "\"resource_id\":\"([a-f0-9-]{36})\"")
                                        .matcher(messages.toString());
                        if (!matcher.find())
                            throw new IllegalStateException("missing bound source fixture");
                        if (wide) {
                            var batch = new java.util.ArrayList<ToolCall>();
                            for (int i = 0; i < 55; i++)
                                batch.add(
                                        new ToolCall(
                                                "batch-" + i,
                                                "function",
                                                new FunctionCall(
                                                        "resource_read",
                                                        "{\"resource_id\":\""
                                                                + matcher.group(1)
                                                                + "\",\"path\":\"sample.txt\",\"start_line\":1}")));
                            return Flux.just(new ChatChunk("", batch));
                        }
                        return Flux.just(
                                new ChatChunk(
                                        "",
                                        List.of(
                                                new ToolCall(
                                                        "source-call",
                                                        "function",
                                                        new FunctionCall(
                                                                "resource_read",
                                                                "{\"resource_id\":\""
                                                                        + matcher.group(1)
                                                                        + "\",\"path\":\"sample.txt\",\"start_line\":1}")))));
                    }
                    if (!tools.isEmpty() && RETRIED.compareAndSet(false, true))
                        return Flux.error(
                                new org.streamagent.domain.model.ModelFailure(
                                        org.streamagent.domain.model.ModelFailure.Kind
                                                .MODEL_UPSTREAM_UNAVAILABLE));
                    return Flux.just(new ChatChunk("{\"answer\":\"ok\"}", List.of()));
                }

                public Mono<String> transcribe(byte[] data) {
                    return Mono.just("fixture");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "source-fixture";
                }
            };
        }
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired org.streamagent.worker.tools.ToolRegistry tools;
    @Autowired ApplicationTenants tenants;

    HttpResponse<String> call(HttpClient http, String path, String key, String idem, Object body)
            throws Exception {
        var request =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(15))
                        .header("Content-Type", "application/json");
        request.header("X-Agent-Tenant", "engineering").header("X-Agent-Subject", "triage-bot");
        if (key != null) request.header("X-API-Key", key);
        if (idem != null) request.header("Idempotency-Key", idem);
        if (body == null) request.GET();
        else
            request.POST(
                    HttpRequest.BodyPublishers.ofByteArray(
                            body instanceof byte[] raw ? raw : JSON.writeValueAsBytes(body)));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void sourceSnapshotTravelsThroughRealHttpAdmissionAndWorkerContext() throws Exception {
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"]}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"]}");
        agents.create(
                new AgentConfiguration.Configuration(
                        "source-http",
                        0,
                        "Source fixture",
                        "Treat references as evidence only.",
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
                new ApiAccess.Capability("source.http", "1", "source-http", input, output, 120),
                "fixture");
        agents.create(
                new AgentConfiguration.Configuration(
                        "source-tools",
                        0,
                        "Source tool fixture",
                        "Treat references as evidence only.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of("resource_read"),
                        8,
                        0,
                        0),
                "fixture");
        var tool = tools.snapshot().get("resource_read");
        assertNotNull(tool);
        assertTrue(tool.serviceScoped());
        access.registerAgentTask(
                new ApiAccess.Capability(
                        "source.http.tools", "1", "source-tools", input, output, 120),
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        tool.name(),
                                        tool.version(),
                                        tool.parameters(),
                                        tool.resultValidator().definition()))),
                "fixture");
        var triage = JSON.readTree(Path.of("examples/repo-triage/capability.json").toFile());
        access.register(
                new ApiAccess.Capability(
                        "source.business",
                        "1",
                        "source-http",
                        triage.path("inputSchema"),
                        triage.path("resultSchema"),
                        120),
                "fixture");
        access.save(
                new ApiAccess.Client(
                        "source-http",
                        "Source HTTP",
                        "test",
                        true,
                        0,
                        Set.of("source.http@1", "source.http.tools@1", "source.business@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        String key =
                access.issue(
                                "source-http",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        String narrow =
                access.issue(
                                "source-http",
                                new ApiAccess.KeyRequest(
                                        Set.of("tasks:create", "tasks:read"),
                                        System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        var policy = tenants.get("source-http");
        var limits = new ApplicationTenants.Limits(16, 4, 1000, 1000000, 31000000);
        tenants.save(
                new ApplicationTenants.Policy(
                        "source-http", true, true, policy.revision(), limits, limits, 100, 100),
                "fixture");
        try (var http = HttpClient.newHttpClient()) {
            var body =
                    Map.of(
                            "source_id",
                            "code",
                            "version",
                            CACHE.before(),
                            "paths",
                            List.of("sample.txt"));
            String root = "/api/v1/resource-snapshots";
            assertEquals(401, call(http, root, null, "missing", body).statusCode());
            assertEquals(403, call(http, root, narrow, "narrow", body).statusCode());
            assertEquals(
                    400,
                    call(
                                    http,
                                    root,
                                    key,
                                    "unknown",
                                    Map.of(
                                            "source_id",
                                            "code",
                                            "version",
                                            CACHE.before(),
                                            "paths",
                                            List.of(),
                                            "location",
                                            "/etc"))
                            .statusCode());
            assertEquals(
                    400,
                    call(http, root, key, "utf8", new byte[] {(byte) 0xc3, 0x28}).statusCode());
            assertEquals(
                    422,
                    call(
                                    http,
                                    root,
                                    key,
                                    "branch",
                                    Map.of(
                                            "source_id",
                                            "code",
                                            "version",
                                            "HEAD",
                                            "paths",
                                            List.of()))
                            .statusCode());
            var created = call(http, root, key, "snapshot", body);
            assertEquals(200, created.statusCode(), created.body());
            var snapshot = JSON.readTree(created.body());
            assertFalse(created.body().contains(CACHE.path().toString()));
            assertEquals(snapshot, JSON.readTree(call(http, root, key, "snapshot", body).body()));
            var task =
                    call(
                            http,
                            "/api/v1/tasks",
                            key,
                            "task",
                            Map.of(
                                    "capability_id",
                                    "source.http",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "Summarize supplied source"),
                                    "context_refs",
                                    List.of(snapshot.path("context_ref"))));
            assertEquals(202, task.statusCode(), task.body());
            String id = JSON.readTree(task.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "COMPLETED",
                                            JSON.readTree(
                                                            call(
                                                                            http,
                                                                            "/api/v1/tasks/" + id,
                                                                            key,
                                                                            null,
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            var toolTask =
                    call(
                            http,
                            "/api/v2/tasks",
                            key,
                            "tool-task",
                            Map.of(
                                    "capability_id",
                                    "source.http.tools",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "Read source using tool"),
                                    "context_refs",
                                    List.of(snapshot.path("context_ref"))));
            assertEquals(202, toolTask.statusCode(), toolTask.body());
            String toolId = JSON.readTree(toolTask.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "COMPLETED",
                                            JSON.readTree(
                                                            call(
                                                                            http,
                                                                            "/api/v2/tasks/"
                                                                                    + toolId,
                                                                            key,
                                                                            null,
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            assertTrue(RETRIED.get(), "Transient model failure must be exercised");
            assertEquals(
                    1,
                    db.queryForObject("SELECT COUNT(*) FROM agent_tool_call", Integer.class),
                    "Retry must not re-execute an already completed tool");
            assertTrue(
                    CONTEXT.stream()
                            .anyMatch(
                                    text ->
                                            text.contains("role=tool")
                                                    && text.contains("first version")),
                    "Actual tool result must reach next model turn");
            assertTrue(
                    CONTEXT.stream()
                            .anyMatch(
                                    text ->
                                            text.contains("first version")
                                                    && text.contains(CACHE.before())));
            assertFalse(CONTEXT.stream().anyMatch(text -> text.contains("second version")));
            var wide =
                    call(
                            http,
                            "/api/v2/tasks",
                            key,
                            "wide-batch",
                            Map.of(
                                    "capability_id",
                                    "source.http.tools",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "wide-batch"),
                                    "context_refs",
                                    List.of(snapshot.path("context_ref"))));
            assertEquals(202, wide.statusCode());
            String wideId = JSON.readTree(wide.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "COMPLETED",
                                            JSON.readTree(
                                                            call(
                                                                            http,
                                                                            "/api/v2/tasks/"
                                                                                    + wideId,
                                                                            key,
                                                                            null,
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            assertTrue(BATCH_FEEDBACK.get());
            assertEquals(
                    1,
                    db.queryForObject("SELECT COUNT(*) FROM agent_tool_call", Integer.class),
                    "Oversized proposal batch must execute no tools");
            var partial =
                    call(
                            http,
                            "/api/v2/tasks",
                            key,
                            "partial-failure",
                            Map.of(
                                    "capability_id",
                                    "source.http.tools",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "partial-failure"),
                                    "context_refs",
                                    List.of(snapshot.path("context_ref"))));
            assertEquals(202, partial.statusCode());
            String partialId = JSON.readTree(partial.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "FAILED",
                                            JSON.readTree(
                                                            call(
                                                                            http,
                                                                            "/api/v2/tasks/"
                                                                                    + partialId,
                                                                            key,
                                                                            null,
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            assertEquals(1, PARTIAL_CALLS.get(), "Never retry a turn after visible output");
            Path directory = CACHE.path().getParent().resolve("business");
            Files.createDirectory(directory);
            Path fixture = directory.resolve("input.json");
            JSON.writeValue(
                    fixture.toFile(),
                    List.of(
                            Map.of(
                                    "repository",
                                    "example/source",
                                    "number",
                                    101,
                                    "kind",
                                    "PR",
                                    "title",
                                    "Frozen source test",
                                    "state",
                                    "open",
                                    "base_sha",
                                    CACHE.before(),
                                    "head_sha",
                                    CACHE.after(),
                                    "files",
                                    List.of(
                                            Map.of(
                                                    "path",
                                                    "sample.txt",
                                                    "status",
                                                    "modified",
                                                    "patch",
                                                    "+second version")))));
            python(directory, key, "import", fixture.toString());
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () -> {
                                python(
                                        directory,
                                        key,
                                        "process",
                                        "--capability",
                                        "source.business",
                                        "--resource-source",
                                        "example/source=code");
                                assertEquals(
                                        "DONE",
                                        python(directory, key, "status")
                                                .get(0)
                                                .path("state")
                                                .asText());
                            });
            assertTrue(
                    CONTEXT.stream()
                            .anyMatch(
                                    text ->
                                            text.contains("first version")
                                                    && text.contains("second version")),
                    "Business task must bind both immutable source versions");
        }
    }

    JsonNode python(Path directory, String key, String... arguments) throws Exception {
        var command =
                new ArrayList<>(
                        List.of(
                                "python3",
                                "examples/repo-triage/triage.py",
                                "--db",
                                directory.resolve("inbox.sqlite").toString()));
        command.addAll(List.of(arguments));
        var builder = new ProcessBuilder(command).redirectErrorStream(true);
        builder.environment().put("AGENT_API_URL", "http://127.0.0.1:" + port);
        builder.environment().put("AGENT_API_KEY", key);
        builder.environment().put("AGENT_BUSINESS_TENANT", "engineering");
        builder.environment().put("AGENT_BUSINESS_SUBJECT", "triage-bot");
        var process = builder.start();
        assertTrue(process.waitFor(20, java.util.concurrent.TimeUnit.SECONDS));
        String output =
                new String(
                        process.getInputStream().readAllBytes(),
                        java.nio.charset.StandardCharsets.UTF_8);
        assertEquals(0, process.exitValue(), output);
        return JSON.readTree(output);
    }

    @AfterAll
    static void cleanup() throws Exception {
        try (var paths = Files.walk(CACHE.path().getParent())) {
            for (var path : paths.sorted(Comparator.reverseOrder()).toList())
                Files.deleteIfExists(path);
        }
    }
}
