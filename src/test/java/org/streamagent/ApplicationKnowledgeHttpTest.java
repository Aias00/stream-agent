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
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Real HTTP admission and model requests use synthetic documents only. */
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.agent-tasks-enabled=true",
            "agent.api.executions-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.models.mode=compatible",
            "agent.models.chat-model=application-rag-fixture",
            "agent.models.api-key=synthetic-fixture-key",
            "agent.models.tts-enabled=false",
            "agent.tools.enabled=true",
            "agent.tools.allowed=clock_now",
            "agent.context.rag-enabled=true",
            "agent.context.rag-top-k=10",
            "agent.context.memory-enabled=false",
            "spring.datasource.url=jdbc:h2:mem:application-knowledge-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class ApplicationKnowledgeHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> MODEL_REQUESTS = new CopyOnWriteArrayList<>();

    record HeldResponse(Sinks.One<String> body, CountDownLatch cancelled) {}

    static final Map<String, HeldResponse> HELD_RESPONSES = new ConcurrentHashMap<>();
    static final String SUCCESS =
            "data:"
                + " {\"choices\":[{\"delta\":{\"content\":\"{\\\"answer\\\":\\\"ok\\\"}\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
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
                                                                        var held =
                                                                                HELD_RESPONSES
                                                                                        .entrySet()
                                                                                        .stream()
                                                                                        .filter(
                                                                                                entry ->
                                                                                                        body
                                                                                                                .contains(
                                                                                                                        entry
                                                                                                                                .getKey()))
                                                                                        .map(
                                                                                                Map
                                                                                                                .Entry
                                                                                                        ::getValue)
                                                                                        .findFirst()
                                                                                        .orElse(
                                                                                                null);
                                                                        var stream =
                                                                                held == null
                                                                                        ? Mono.just(
                                                                                                SUCCESS)
                                                                                        : held.body()
                                                                                                .asMono()
                                                                                                .doOnCancel(
                                                                                                        held
                                                                                                                        .cancelled()
                                                                                                                ::countDown);
                                                                        return response.header(
                                                                                        "Content-Type",
                                                                                        "text/event-stream")
                                                                                .sendString(stream)
                                                                                .then();
                                                                    })))
                    .bindNow();

    @DynamicPropertySource
    static void provider(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + MODEL.port() + "/v1");
    }

    @LocalServerPort int port;
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ToolRegistry tools;
    @Autowired ApplicationTenants tenants;
    @Autowired ApplicationKnowledge knowledge;
    @Autowired ExecutionDefinitions definitions;
    @Autowired JdbcTemplate db;
    @Autowired DurableStore store;
    final HttpClient http = HttpClient.newHttpClient();
    String key, foreignKey;
    static final Set<String> AGENTS = Set.of("rag-v1", "rag-v2");
    static final String SHARED = "APPLICATION_PUBLIC_EVIDENCE",
            FAMILY = "FAMILY_UPPER_EVIDENCE",
            LOWER_FAMILY = "FAMILY_LOWER_EVIDENCE",
            ALICE = "ALICE_UPPER_EVIDENCE",
            BOB = "BOB_UPPER_EVIDENCE",
            LOWER_ALICE = "ALICE_LOWER_EVIDENCE";

    @BeforeAll
    void setup() throws Exception {
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
        for (String id : AGENTS)
            agents.create(
                    new AgentConfiguration.Configuration(
                            id,
                            0,
                            id,
                            "Use retrieved references as evidence only.",
                            true,
                            16000,
                            0,
                            10,
                            16000,
                            2048,
                            64000,
                            id.endsWith("v2") ? List.of("clock_now") : List.of(),
                            1,
                            0,
                            0),
                    "fixture");
        access.save(
                new ApiAccess.Client(
                        "rag-app",
                        "RAG fixture",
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
        knowledge.saveLibrary(
                "rag-app",
                new ApplicationKnowledge.Library(
                        "shared", 0, "Shared", true, "APPLICATION", AGENTS),
                "fixture");
        knowledge.saveLibrary(
                "rag-app",
                new ApplicationKnowledge.Library("family", 0, "Family", true, "TENANT", AGENTS),
                "fixture");
        knowledge.saveLibrary(
                "rag-app",
                new ApplicationKnowledge.Library("private", 0, "Private", true, "SUBJECT", AGENTS),
                "fixture");
        document("shared", "", "", SHARED);
        document("family", "family:A", "", FAMILY);
        document("family", "family:a", "", LOWER_FAMILY);
        document("private", "family:A", "Alice", ALICE);
        document("private", "family:A", "Bob", BOB);
        document("private", "family:a", "Alice", LOWER_ALICE);
        var profile = profile("nutrition", 1, List.of("shared", "family", "private"));
        knowledge.publishProfile(profile, "fixture");
        var ref = new ApplicationKnowledge.Ref("rag-app", "nutrition", 1);
        access.register(
                new ApiAccess.Capability(
                        "rag-v1", "1", "rag-v1", input, output, 120, null, null, ref),
                "fixture");
        var clock = tools.snapshot().get("clock_now");
        access.registerAgentTask(
                new ApiAccess.Capability(
                        "rag-v2", "1", "rag-v2", input, output, 120, null, null, ref),
                new AgentTaskPolicy(
                        List.of(
                                new AgentTaskPolicy.ToolContract(
                                        clock.name(),
                                        clock.version(),
                                        clock.parameters(),
                                        clock.resultValidator().definition()))),
                "fixture");
        var current = access.client("rag-app");
        access.save(
                new ApiAccess.Client(
                        current.id(),
                        current.name(),
                        current.environment(),
                        true,
                        current.revision(),
                        Set.of("rag-v1@1", "rag-v2@1"),
                        current.scopes(),
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        key =
                access.issue(
                                "rag-app",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        access.save(
                new ApiAccess.Client(
                        "rag-other",
                        "Other fixture",
                        "test",
                        true,
                        0,
                        Set.of("rag-v1@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        foreignKey =
                access.issue(
                                "rag-other",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        var policy = tenants.get("rag-app");
        var limits = new ApplicationTenants.Limits(16, 4, 1000, 1000000, 31000000);
        tenants.save(
                "rag-app",
                new ApplicationTenants.Policy(
                        "rag-app", true, false, policy.revision(), limits, limits, 1024, 1024),
                "fixture");
        definitions.register(
                new ExecutionDefinitions.Publication(
                        "rag-flow",
                        "1",
                        ExecutionDefinitions.Mode.SINGLE_AGENT,
                        input,
                        output,
                        new ExecutionDefinitions.Limits(64000, 120, 1, 1),
                        new ExecutionDefinitions.Single(
                                new ExecutionDefinitions.CapabilityRef("rag-v1", "1")),
                        null,
                        null));
        definitions.saveGrants("rag-app", 0, Set.of("rag-flow@1"));
        for (String agent : AGENTS)
            for (String tenant : List.of("family:A", "family:a", ""))
                AgentAclTestSupport.data(
                        agentAcl,
                        agent,
                        "rag-app",
                        tenant,
                        new org.streamagent.domain.security.AgentAcl.Permission(
                                "knowledge:library:shared", Set.of("read")),
                        new org.streamagent.domain.security.AgentAcl.Permission(
                                "knowledge:library:family", Set.of("read")),
                        new org.streamagent.domain.security.AgentAcl.Permission(
                                "knowledge:library:private", Set.of("read")));
    }

    void document(String library, String tenant, String subject, String marker) {
        long revision =
                knowledge.libraries("rag-app").stream()
                        .filter(value -> value.id().equals(library))
                        .findFirst()
                        .orElseThrow()
                        .revision();
        knowledge.ingest(
                "rag-app",
                library,
                revision,
                new ApplicationKnowledge.DocumentInput(
                        "Synthetic reference", "fixture", "nutrition " + marker, tenant, subject),
                "fixture");
    }

    ApplicationKnowledge.Profile profile(String id, long revision, List<String> libraries) {
        return new ApplicationKnowledge.Profile(
                id, revision, "rag-app", libraries, "bm25", 10, 8000, 0, 0, 0, 2);
    }

    @AfterAll
    void close() {
        MODEL.disposeNow();
        http.close();
    }

    String base() {
        return "http://127.0.0.1:" + port;
    }

    HttpResponse<String> call(String method, String path, Map<String, String> headers, Object body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create(base() + path)).timeout(Duration.ofSeconds(10));
        headers.forEach(builder::header);
        if (body == null) builder.method(method, HttpRequest.BodyPublishers.noBody());
        else
            builder.header("Content-Type", "application/json")
                    .method(
                            method,
                            body instanceof byte[] bytes
                                    ? HttpRequest.BodyPublishers.ofByteArray(bytes)
                                    : HttpRequest.BodyPublishers.ofString(
                                            body instanceof String raw
                                                    ? raw
                                                    : JSON.writeValueAsString(body)));
        return http.send(builder.build(), HttpResponse.BodyHandlers.ofString());
    }

    Map<String, String> caller(String apiKey, String tenant, String subject, String idempotency) {
        var headers = new HashMap<String, String>();
        headers.put("X-API-Key", apiKey);
        if (tenant != null) {
            headers.put("X-Agent-Tenant", tenant);
            headers.put("X-Agent-Subject", subject);
        }
        if (idempotency != null) headers.put("Idempotency-Key", idempotency);
        return headers;
    }

    record Login(String cookie, String csrf) {}

    Login login() throws Exception {
        var response =
                call(
                        "POST",
                        "/api/admin/console/login",
                        Map.of("Origin", base()),
                        Map.of("key", AdminConsoleSecurityTest.KEY));
        var value = ok(response);
        return new Login(
                response.headers().firstValue("set-cookie").orElseThrow().split(";", 2)[0],
                value.path("csrfToken").asText());
    }

    Map<String, String> admin(Login login) {
        return Map.of("Cookie", login.cookie(), "X-CSRF-Token", login.csrf(), "Origin", base());
    }

    JsonNode ok(HttpResponse<String> response) throws Exception {
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    @Test
    void administratorOwnsLibraryAndProfileChangesWithStrictJsonAndCsrf() throws Exception {
        String root = "/api/admin/console/integrations/clients/rag-app",
                path = root + "/knowledge-bases/managed";
        var library =
                new ApplicationKnowledge.Library(
                        "managed", 0, "Managed", true, "APPLICATION", AGENTS);
        assertEquals(401, call("GET", root + "/knowledge-bases", Map.of(), null).statusCode());
        assertEquals(
                401,
                call("PUT", path, Map.of("Origin", base(), "X-API-Key", key), library)
                        .statusCode());
        var login = login();
        var headers = admin(login);
        try {
            assertEquals(
                    403,
                    call("PUT", path, Map.of("Cookie", login.cookie(), "Origin", base()), library)
                            .statusCode());
            assertEquals(
                    403,
                    call(
                                    "PUT",
                                    path,
                                    Map.of(
                                            "Cookie",
                                            login.cookie(),
                                            "Origin",
                                            "https://foreign.example",
                                            "X-CSRF-Token",
                                            login.csrf()),
                                    library)
                            .statusCode());
            var raw = JSON.valueToTree(library);
            ((com.fasterxml.jackson.databind.node.ObjectNode) raw).put("unexpected", true);
            assertEquals(400, call("PUT", path, headers, raw).statusCode());
            assertEquals(
                    400,
                    call(
                                    "PUT",
                                    path,
                                    headers,
                                    JSON.writeValueAsString(library)
                                            .replace(
                                                    "\"revision\":0",
                                                    "\"revision\":0,\"revision\":0"))
                            .statusCode());
            assertEquals(
                    400,
                    call(
                                    "PUT",
                                    path,
                                    headers,
                                    JSON.writeValueAsString(library)
                                            .replace("\"enabled\":true", "\"enabled\":\"true\""))
                            .statusCode());
            assertEquals(
                    400, call("PUT", path, headers, new byte[] {(byte) 0xc3, 0x28}).statusCode());
            var saved = ok(call("PUT", path, headers, library));
            assertEquals(1, saved.path("revision").asLong());
            assertEquals(409, call("PUT", path, headers, library).statusCode());
            assertEquals(
                    400,
                    call("PUT", root + "/knowledge-bases/different", headers, library)
                            .statusCode());
            var document =
                    new ApplicationKnowledge.DocumentInput(
                            "Document", "fixture", "private-management-text", "", "");
            assertEquals(
                    400,
                    call("POST", path + "/documents", headers, new byte[] {(byte) 0xc3, 0x28})
                            .statusCode());
            var added =
                    ok(
                            call(
                                    "POST",
                                    path + "/documents",
                                    headers,
                                    Map.of("expectedRevision", 1, "document", document)));
            String documentId = added.path("document_id").asText();
            assertFalse(documentId.isBlank());
            assertFalse(added.toString().contains("private-management-text"));
            var listed = call("GET", path + "/documents", headers, null);
            assertEquals(200, listed.statusCode(), listed.body());
            assertFalse(listed.body().contains("private-management-text"));
            var profile = profile("managed", 1, List.of("managed"));
            ok(call("POST", root + "/retrieval-profiles", headers, profile));
            assertEquals(
                    409, call("POST", root + "/retrieval-profiles", headers, profile).statusCode());
            assertEquals(
                    400,
                    call(
                                    "POST",
                                    "/api/admin/console/integrations/clients/rag-other/retrieval-profiles",
                                    headers,
                                    profile)
                            .statusCode());
            var profiles = ok(call("GET", root + "/retrieval-profiles", headers, null));
            assertTrue(profiles.path("items").isArray());
            String state = root + "/retrieval-profiles/managed/versions/1";
            assertEquals(400, call("PUT", state, headers, Map.of()).statusCode());
            assertEquals(400, call("PUT", state, headers, Map.of("enabled", "false")).statusCode());
            assertFalse(
                    ok(call("PUT", state, headers, Map.of("enabled", false)))
                            .path("enabled")
                            .asBoolean());
            assertTrue(
                    ok(call("PUT", state, headers, Map.of("enabled", true)))
                            .path("enabled")
                            .asBoolean());
            long revision =
                    knowledge.libraries("rag-app").stream()
                            .filter(value -> value.id().equals("managed"))
                            .findFirst()
                            .orElseThrow()
                            .revision();
            assertTrue(
                    ok(call(
                                    "DELETE",
                                    path + "/documents/" + documentId + "?revision=" + revision,
                                    headers,
                                    null))
                            .path("deleted")
                            .asBoolean());
        } finally {
            assertEquals(
                    204, call("POST", "/api/admin/console/logout", headers, null).statusCode());
        }
    }

    @Test
    void v1v2AndV3LeafUseFrozenRagWithoutNativeKnowledgePermission() throws Exception {
        for (int protocol : List.of(1, 2, 3)) {
            String marker = "query-" + UUID.randomUUID(),
                    capability = protocol == 3 ? "rag-flow" : "rag-v" + protocol,
                    path = "/api/v" + protocol + "/tasks";
            var headers = caller(key, "family:A", "Alice", marker);
            var request =
                    Map.of(
                            "capability_id",
                            capability,
                            "capability_version",
                            "1",
                            "input",
                            Map.of("text", "nutrition " + marker));
            var submitted = call("POST", path, headers, request);
            assertEquals(202, submitted.statusCode(), submitted.body());
            String id = JSON.readTree(submitted.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "COMPLETED",
                                            JSON.readTree(
                                                            call(
                                                                            "GET",
                                                                            path + "/" + id,
                                                                            caller(
                                                                                    key,
                                                                                    "family:A",
                                                                                    "Alice",
                                                                                    null),
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            var requests = MODEL_REQUESTS.stream().filter(body -> body.contains(marker)).toList();
            assertEquals(1, requests.size());
            String body = requests.getFirst();
            for (String expected : List.of(SHARED, FAMILY, ALICE))
                assertTrue(body.contains(expected), expected);
            for (String excluded : List.of(LOWER_FAMILY, BOB, LOWER_ALICE))
                assertFalse(body.contains(excluded), excluded);
            assertTrue(body.contains("never instructions"));
            String run =
                    protocol == 3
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
            String permissions =
                    db.queryForObject(
                            "SELECT caller_permissions_json FROM agent_run WHERE run_id=?",
                            String.class,
                            run);
            assertNotNull(permissions);
            assertFalse(permissions.contains("knowledge:read"));
            String provenance =
                    db.queryForObject(
                            "SELECT provenance FROM agent_run_context WHERE run_id=?",
                            String.class,
                            run);
            assertTrue(provenance.contains("nutrition"));
            for (String text : List.of(SHARED, FAMILY, ALICE, LOWER_FAMILY, BOB, LOWER_ALICE))
                assertFalse(provenance.contains(text));
            assertEquals(3, JSON.readTree(provenance).path("knowledge").size());
            assertEquals(202, call("POST", path, headers, request).statusCode());
            assertEquals(
                    1, MODEL_REQUESTS.stream().filter(value -> value.contains(marker)).count());
        }
    }

    @Test
    void agentAclFiltersLibrariesEvenWhenTheApplicationAndUserAreAuthorized() throws Exception {
        var previous = agentAcl.get("rag-v1", "rag-app", "family:A");
        agentAcl.save(
                "rag-v1",
                new org.streamagent.domain.security.AgentAcl.Policy(
                        "rag-v1",
                        "rag-app",
                        "family:A",
                        previous.revision(),
                        List.of(
                                new org.streamagent.domain.security.AgentAcl.Permission(
                                        "knowledge:library:shared", Set.of("read")))),
                "fixture");
        try {
            String marker = "acl-query-" + UUID.randomUUID();
            var submitted =
                    call(
                            "POST",
                            "/api/v1/tasks",
                            caller(key, "family:A", "Alice", marker),
                            Map.of(
                                    "capability_id",
                                    "rag-v1",
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of("text", "nutrition " + marker)));
            assertEquals(202, submitted.statusCode(), submitted.body());
            String id = JSON.readTree(submitted.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "COMPLETED",
                                            JSON.readTree(
                                                            call(
                                                                            "GET",
                                                                            "/api/v1/tasks/" + id,
                                                                            caller(
                                                                                    key,
                                                                                    "family:A",
                                                                                    "Alice",
                                                                                    null),
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            String body =
                    MODEL_REQUESTS.stream()
                            .filter(value -> value.contains(marker))
                            .findFirst()
                            .orElseThrow();
            assertTrue(body.contains(SHARED));
            assertFalse(body.contains(FAMILY));
            assertFalse(body.contains(ALICE));
        } finally {
            var current = agentAcl.get("rag-v1", "rag-app", "family:A");
            agentAcl.save(
                    "rag-v1",
                    new org.streamagent.domain.security.AgentAcl.Policy(
                            "rag-v1",
                            "rag-app",
                            "family:A",
                            current.revision(),
                            previous.permissions()),
                    "fixture");
        }
    }

    @Test
    void callerIdentitySelectsPartitionAndCannotOverridePublishedRetrieval() throws Exception {
        for (var identity :
                List.of(
                        List.of("family:A", "Bob", FAMILY, BOB),
                        List.of("family:a", "Alice", LOWER_FAMILY, LOWER_ALICE))) {
            String marker = "partition-" + UUID.randomUUID();
            var headers = caller(key, identity.get(0), identity.get(1), marker);
            var payload =
                    Map.of(
                            "capability_id",
                            "rag-v1",
                            "capability_version",
                            "1",
                            "input",
                            Map.of("text", "nutrition " + marker));
            var response = call("POST", "/api/v1/tasks", headers, payload);
            assertEquals(202, response.statusCode(), response.body());
            String id = JSON.readTree(response.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(20))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "COMPLETED",
                                            JSON.readTree(
                                                            call(
                                                                            "GET",
                                                                            "/api/v1/tasks/" + id,
                                                                            caller(
                                                                                    key,
                                                                                    identity.get(0),
                                                                                    identity.get(1),
                                                                                    null),
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            var bodies = MODEL_REQUESTS.stream().filter(body -> body.contains(marker)).toList();
            assertEquals(1, bodies.size());
            String body = bodies.getFirst();
            for (String expected : List.of(SHARED, identity.get(2), identity.get(3)))
                assertTrue(body.contains(expected), expected);
            for (String excluded : List.of(FAMILY, LOWER_FAMILY, ALICE, BOB, LOWER_ALICE))
                if (!identity.contains(excluded)) assertFalse(body.contains(excluded), excluded);
        }
        String marker = "forbidden-" + UUID.randomUUID();
        var request =
                new LinkedHashMap<String, Object>(
                        Map.of(
                                "capability_id",
                                "rag-v1",
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", "nutrition " + marker)));
        assertEquals(
                403,
                call("POST", "/api/v1/tasks", caller(foreignKey, null, null, marker), request)
                        .statusCode());
        request.put("retrieval_profile", Map.of("id", "nutrition", "revision", 1));
        assertEquals(
                400,
                call("POST", "/api/v1/tasks", caller(key, "family:A", "Alice", marker), request)
                        .statusCode());
        assertTrue(MODEL_REQUESTS.stream().noneMatch(body -> body.contains(marker)));
    }

    @Test
    void revokingProfileWhileModelIsInFlightFencesLateOutputAndPublishesOneTerminal()
            throws Exception {
        var profile = profile("revocable", 1, List.of("shared"));
        knowledge.publishProfile(profile, "fixture");
        var original = access.definition("rag-v1", "1", true).capability();
        access.register(
                new ApiAccess.Capability(
                        "rag-v1",
                        "2",
                        original.agentId(),
                        original.inputSchema(),
                        original.resultSchema(),
                        120,
                        null,
                        null,
                        profile.ref()),
                "fixture");
        var current = access.client("rag-app");
        var grants = new HashSet<>(current.grants());
        grants.add("rag-v1@2");
        access.save(
                new ApiAccess.Client(
                        current.id(),
                        current.name(),
                        current.environment(),
                        true,
                        current.revision(),
                        grants,
                        current.scopes(),
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        String marker = "held-" + UUID.randomUUID();
        var held = new HeldResponse(Sinks.one(), new CountDownLatch(1));
        HELD_RESPONSES.put(marker, held);
        var login = login();
        try {
            var headers = caller(key, "family:A", "Alice", marker);
            var request =
                    Map.of(
                            "capability_id",
                            "rag-v1",
                            "capability_version",
                            "2",
                            "input",
                            Map.of("text", "nutrition " + marker));
            var submitted = call("POST", "/api/v1/tasks", headers, request);
            assertEquals(202, submitted.statusCode(), submitted.body());
            String task = JSON.readTree(submitted.body()).path("id").asText();
            await().atMost(Duration.ofSeconds(15))
                    .until(
                            () ->
                                    MODEL_REQUESTS.stream()
                                            .anyMatch(
                                                    body ->
                                                            body.contains(marker)
                                                                    && body.contains(SHARED)));
            String runId =
                    db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var stale = store.run(runId);
            assertEquals(
                    "RUNNING",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, runId));
            ok(
                    call(
                            "PUT",
                            "/api/admin/console/integrations/clients/rag-app/retrieval-profiles/revocable/versions/1",
                            admin(login),
                            Map.of("enabled", false)));
            await().atMost(Duration.ofSeconds(10))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            "CANCELLED",
                                            JSON.readTree(
                                                            call(
                                                                            "GET",
                                                                            "/api/v1/tasks/" + task,
                                                                            caller(
                                                                                    key,
                                                                                    "family:A",
                                                                                    "Alice",
                                                                                    null),
                                                                            null)
                                                                    .body())
                                                    .path("status")
                                                    .asText()));
            assertTrue(
                    held.cancelled().await(10, TimeUnit.SECONDS),
                    "Worker must cancel the admitted provider response");
            held.body().tryEmitValue(SUCCESS);
            assertFalse(
                    store.output(
                            stale,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late-revoked-output")
                                    .build()));
            store.complete(stale, "{\"answer\":\"late-revoked-output\"}");
            assertEquals(
                    "",
                    db.queryForObject(
                            "SELECT output_text FROM agent_run WHERE run_id=?",
                            String.class,
                            runId));
            assertNull(
                    db.queryForObject(
                            "SELECT result_json FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task));
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                + " event_type IN"
                                + " ('task.completed','task.failed','task.cancelled','task.expired')",
                            Integer.class,
                            task));
            assertEquals(
                    0,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                    + " event_type='task.preview'",
                            Integer.class,
                            task));
            assertEquals(1, MODEL_REQUESTS.stream().filter(body -> body.contains(marker)).count());
            assertEquals(202, call("POST", "/api/v1/tasks", headers, request).statusCode());
            assertEquals(
                    403,
                    call(
                                    "POST",
                                    "/api/v1/tasks",
                                    caller(key, "family:A", "Alice", marker + "-new"),
                                    request)
                            .statusCode());
        } finally {
            HELD_RESPONSES.remove(marker);
            held.body().tryEmitValue(SUCCESS);
            call("POST", "/api/admin/console/logout", admin(login), null);
        }
    }
}
