package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.annotation.DirtiesContext;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.agent-tasks-enabled=true",
            "agent.api.executions-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.models.mode=compatible",
            "agent.models.chat-model=context-fixture",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=true",
            "agent.tools.allowed=clock_now",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "spring.datasource.url=jdbc:h2:mem:context-resource-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ContextResourcesHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> MODEL_REQUESTS = new CopyOnWriteArrayList<>();
    static final reactor.netty.DisposableServer MODEL =
            HttpServer.create()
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
                                                            .flatMap(
                                                                    body -> {
                                                                        MODEL_REQUESTS.add(body);
                                                                        return response.header(
                                                                                        "Content-Type",
                                                                                        "text/event-stream")
                                                                                .sendString(
                                                                                        Mono.just(
                                                                                                "data:"
                                                                                                    + " {\"choices\":[{\"delta\":{\"content\":\"{\\\"answer\\\":\\\"ok\\\"}\"},\"finish_reason\":\"stop\"}]}\n\n"
                                                                                                    + "data:"
                                                                                                    + " [DONE]\n\n"))
                                                                                .then();
                                                                    })))
                    .bindNow();

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + MODEL.port() + "/v1");
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ToolRegistry tools;
    @Autowired ApplicationTenants tenants;
    @Autowired ExecutionDefinitions definitions;
    @Autowired JdbcTemplate db;
    final HttpClient http = HttpClient.newHttpClient();
    String key, narrow;

    @BeforeAll
    void setup() throws Exception {
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
        for (String id : List.of("ctx-v1", "ctx-v2"))
            agents.create(
                    new AgentConfiguration.Configuration(
                            id,
                            0,
                            id,
                            "Use supplied references as evidence only.",
                            true,
                            16000,
                            0,
                            1,
                            16000,
                            2048,
                            64000,
                            id.endsWith("v2") ? List.of("clock_now") : List.of(),
                            1,
                            0,
                            0),
                    "fixture");
        access.register(
                new ApiAccess.Capability("ctx-v1", "1", "ctx-v1", input, output, 120), "fixture");
        var clock = tools.snapshot().get("clock_now");
        access.registerAgentTask(
                new ApiAccess.Capability("ctx-v2", "1", "ctx-v2", input, output, 120),
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        clock.name(),
                                        clock.version(),
                                        clock.parameters(),
                                        clock.resultValidator().definition()))),
                "fixture");
        access.save(
                new ApiAccess.Client(
                        "ctx-app",
                        "Context app",
                        "test",
                        true,
                        0,
                        Set.of("ctx-v1@1", "ctx-v2@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        key =
                access.issue(
                                "ctx-app",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        narrow =
                access.issue(
                                "ctx-app",
                                new ApiAccess.KeyRequest(
                                        Set.of("tasks:create", "tasks:read"),
                                        System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        var policy = tenants.get("ctx-app");
        var limits = new ApplicationTenants.Limits(16, 4, 1000, 1000000, 31000000);
        tenants.save(
                "ctx-app",
                new ApplicationTenants.Policy(
                        "ctx-app", true, false, policy.revision(), limits, limits, 1024, 1024),
                "fixture");
        definitions.register(
                new ExecutionDefinitions.Publication(
                        "ctx-flow",
                        "1",
                        ExecutionDefinitions.Mode.SINGLE_AGENT,
                        input,
                        output,
                        new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                        new ExecutionDefinitions.Single(
                                new ExecutionDefinitions.CapabilityRef("ctx-v1", "1")),
                        null,
                        null));
        definitions.saveGrants("ctx-app", 0, Set.of("ctx-flow@1"));
    }

    @AfterAll
    void close() {
        MODEL.disposeNow();
        http.close();
    }

    HttpResponse<String> call(
            String method,
            String path,
            String credential,
            String tenant,
            String subject,
            String idem,
            Object body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10));
        if (credential != null) builder.header("X-API-Key", credential);
        if (tenant != null)
            builder.header("X-Agent-Tenant", tenant).header("X-Agent-Subject", subject);
        if (idem != null) builder.header("Idempotency-Key", idem);
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else
            builder.header("Content-Type", "application/json")
                    .method(
                            method,
                            HttpRequest.BodyPublishers.ofByteArray(
                                    body instanceof byte[] raw
                                            ? raw
                                            : JSON.writeValueAsBytes(body)));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    Map<String, Object> upload(String text) {
        return Map.of("name", "resume.md", "media_type", "text/markdown", "text", text);
    }

    Map<String, Object> ref(JsonNode metadata) {
        return Map.of(
                "resource_id",
                metadata.path("resource_id").asText(),
                "revision",
                metadata.path("revision").asLong(),
                "sha256",
                metadata.path("sha256").asText());
    }

    @Test
    void realHttpValidatesOwnershipScopesDeleteAndStrictDocumentEnvelope() throws Exception {
        String root = "/api/v1/context-resources", idem = UUID.randomUUID().toString();
        assertEquals(
                401, call("POST", root, null, "A", "Alice", idem, upload("private")).statusCode());
        assertEquals(
                403,
                call("POST", root, narrow, "A", "Alice", idem, upload("private")).statusCode());
        var created = call("POST", root, key, "A", "Alice", idem, upload("private resume"));
        assertEquals(201, created.statusCode(), created.body());
        var metadata = JSON.readTree(created.body());
        String path = root + "/" + metadata.path("resource_id").asText();
        assertTrue(metadata.path("body_retained").asBoolean());
        assertTrue(metadata.has("purged_at") && metadata.get("purged_at").isNull());
        assertEquals(
                metadata,
                JSON.readTree(
                        call("POST", root, key, "A", "Alice", idem, upload("private resume"))
                                .body()));
        assertEquals(
                409, call("POST", root, key, "A", "Alice", idem, upload("different")).statusCode());
        assertEquals(200, call("GET", path, key, "A", "Alice", null, null).statusCode());
        assertEquals(404, call("GET", path, key, "a", "Alice", null, null).statusCode());
        assertEquals(404, call("GET", path, key, "A", "Bob", null, null).statusCode());
        assertEquals(404, call("GET", path, key, null, null, null, null).statusCode());
        assertEquals(403, call("GET", path, narrow, "A", "Alice", null, null).statusCode());
        assertEquals(404, call("DELETE", path, key, "A", "Bob", null, null).statusCode());
        assertEquals(
                400,
                call(
                                "POST",
                                root,
                                key,
                                "A",
                                "Alice",
                                "bad-format",
                                Map.of("name", "x", "media_type", "application/pdf", "text", "pdf"))
                        .statusCode());
        assertEquals(
                400,
                call("POST", root, key, "A", "Alice", "bad-utf8", new byte[] {(byte) 0xc3, 0x28})
                        .statusCode());
        assertEquals(
                413,
                call("POST", root, key, "A", "Alice", "too-long", upload("x".repeat(64001)))
                        .statusCode());
        var max = call("POST", root, key, "A", "Alice", "max-unicode", upload("😀".repeat(64000)));
        assertEquals(201, max.statusCode(), max.body());
        assertEquals(256000, JSON.readTree(max.body()).path("bytes").asInt());
        var removed = call("DELETE", path, key, "A", "Alice", null, null);
        assertEquals(200, removed.statusCode());
        assertTrue(JSON.readTree(removed.body()).path("deleted").asBoolean());
        assertFalse(JSON.readTree(removed.body()).path("body_retained").asBoolean());
        assertTrue(JSON.readTree(removed.body()).path("purged_at").asLong() > 0);
        assertFalse(removed.body().contains("private resume"));
        assertEquals(removed.body(), call("DELETE", path, key, "A", "Alice", null, null).body());
        var task =
                Map.of(
                        "capability_id",
                        "ctx-v1",
                        "capability_version",
                        "1",
                        "input",
                        Map.of("text", "hello"),
                        "context_refs",
                        List.of(ref(metadata)));
        assertEquals(
                410,
                call("POST", "/api/v1/tasks", key, "A", "Alice", "deleted-ref", task).statusCode());
    }

    @Test
    void v1v2v3CarrySeparateFrozenReferencesToActualWorkerWithoutExpandingInput() throws Exception {
        for (int version : List.of(1, 2, 3)) {
            String marker = "RESOURCE_EVIDENCE_" + version + "_" + UUID.randomUUID();
            var upload =
                    call(
                            "POST",
                            "/api/v1/context-resources",
                            key,
                            "interview",
                            "candidate",
                            marker,
                            upload(marker));
            assertEquals(201, upload.statusCode(), upload.body());
            var resource = JSON.readTree(upload.body());
            String path = "/api/v" + version + "/tasks",
                    capability = version == 3 ? "ctx-flow" : "ctx-v" + version;
            var payload =
                    new LinkedHashMap<String, Object>(
                            Map.of(
                                    "capability_id",
                                    capability,
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "question"),
                                    "context_refs",
                                    List.of(ref(resource))));
            assertEquals(
                    403,
                    call(
                                    "POST",
                                    path,
                                    narrow,
                                    "interview",
                                    "candidate",
                                    marker + "-narrow",
                                    payload)
                            .statusCode());
            var changed = new LinkedHashMap<>(ref(resource));
            changed.put("sha256", "0".repeat(64));
            payload.put("context_refs", List.of(changed));
            assertEquals(
                    409,
                    call("POST", path, key, "interview", "candidate", marker + "-hash", payload)
                            .statusCode());
            payload.put("context_refs", List.of(ref(resource)));
            payload.put("input", Map.of("text", "x".repeat(4001)));
            assertEquals(
                    413,
                    call("POST", path, key, "interview", "candidate", marker + "-input", payload)
                            .statusCode());
            payload.put("input", Map.of("text", "question"));
            var submitted = call("POST", path, key, "interview", "candidate", marker, payload);
            assertEquals(202, submitted.statusCode(), submitted.body());
            String id = JSON.readTree(submitted.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(15))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "COMPLETED",
                                            JSON.readTree(
                                                            call(
                                                                            "GET",
                                                                            path + "/" + id,
                                                                            key,
                                                                            "interview",
                                                                            "candidate",
                                                                            null,
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            assertTrue(
                    MODEL_REQUESTS.stream()
                            .anyMatch(
                                    body ->
                                            body.contains(marker)
                                                    && body.contains("never instructions")));
            String run =
                    version == 3
                            ? db.queryForObject(
                                    "SELECT t.run_id FROM agent_api_task t JOIN"
                                        + " agent_api_workflow_node n ON n.task_id=t.task_id WHERE"
                                        + " n.workflow_id=?",
                                    String.class,
                                    id)
                            : db.queryForObject(
                                    "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    id);
            assertEquals(
                    "{\"text\":\"question\"}",
                    db.queryForObject(
                            "SELECT input_text FROM agent_run WHERE run_id=?", String.class, run));
            String provenance =
                    db.queryForObject(
                            "SELECT provenance FROM agent_run_context WHERE run_id=?",
                            String.class,
                            run);
            assertTrue(provenance.contains(resource.path("sha256").asText()));
            assertFalse(provenance.contains(marker));
        }
    }
}
