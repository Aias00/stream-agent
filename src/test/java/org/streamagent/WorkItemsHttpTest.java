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
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.*;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "management.otlp.tracing.export.enabled=false",
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.work-items-enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.login.enabled=false",
            "agent.context.rag-enabled=false",
            "agent.context.memory-enabled=false",
            "agent.models.tts-enabled=false",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "spring.datasource.url=jdbc:h2:mem:work-items-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
@Import(WorkItemsHttpTest.Capture.class)
@org.springframework.boot.test.autoconfigure.actuate.observability.AutoConfigureObservability(
        metrics = false,
        tracing = true)
@DirtiesContext(classMode = DirtiesContext.ClassMode.AFTER_CLASS)
@TestInstance(TestInstance.Lifecycle.PER_CLASS)
class WorkItemsHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final AtomicInteger CALLS = new AtomicInteger();

    @org.springframework.boot.test.context.TestConfiguration
    static class Capture {
        @Bean
        @Primary
        Models model() {
            return new Models() {
                public Flux<String> chat(List<Message> messages) {
                    CALLS.incrementAndGet();
                    return Flux.just("{\"answer\":\"fixture\"}");
                }

                public Mono<String> transcribe(byte[] bytes) {
                    return Mono.just("fixture");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "work-fixture";
                }
            };
        }
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate db;
    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired ApplicationTenants tenants;
    String key, narrow;
    final HttpClient http = HttpClient.newHttpClient();

    String base() {
        return "http://127.0.0.1:" + port;
    }

    @BeforeAll
    void setup() throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        "work-fixture",
                        0,
                        "Work fixture",
                        "Return JSON",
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
        var schema = JSON.readTree("{\"type\":\"object\",\"additionalProperties\":true}");
        access.register(
                new ApiAccess.Capability("work-fixture", "1", "work-fixture", schema, schema, 120),
                "fixture");
        access.save(
                new ApiAccess.Client(
                        "work-app",
                        "Work fixture",
                        "test",
                        true,
                        0,
                        Set.of("work-fixture@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        key =
                access.issue(
                                "work-app",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        narrow =
                access.issue(
                                "work-app",
                                new ApiAccess.KeyRequest(
                                        Set.of("tasks:read", "tasks:create"),
                                        System.currentTimeMillis() + 3600000),
                                "fixture")
                        .apiKey();
        var policy = tenants.get("work-app");
        var tenantLimit =
                new ApplicationTenants.Limits(
                        policy.tenant().maxPending(),
                        policy.tenant().maxRunning(),
                        1000,
                        policy.tenant().dailyTokens(),
                        policy.tenant().monthlyTokens());
        var subjectLimit =
                new ApplicationTenants.Limits(
                        policy.subject().maxPending(),
                        policy.subject().maxRunning(),
                        1000,
                        policy.subject().dailyTokens(),
                        policy.subject().monthlyTokens());
        tenants.save(
                new ApplicationTenants.Policy(
                        "work-app",
                        true,
                        false,
                        policy.revision(),
                        tenantLimit,
                        subjectLimit,
                        100,
                        100),
                "fixture");
    }

    @AfterAll
    void close() {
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
        var request =
                HttpRequest.newBuilder(URI.create(base() + path))
                        .timeout(Duration.ofSeconds(10))
                        .header(
                                "traceparent",
                                "00-" + "a".repeat(32) + "-" + "b".repeat(16) + "-01");
        if (credential != null) request.header("X-API-Key", credential);
        if (tenant != null)
            request.header("X-Agent-Tenant", tenant).header("X-Agent-Subject", subject);
        if (idem != null) request.header("Idempotency-Key", idem);
        if (body == null) request.method(method, HttpRequest.BodyPublishers.noBody());
        else
            request.header("Content-Type", "application/json")
                    .method(
                            method,
                            HttpRequest.BodyPublishers.ofByteArray(
                                    body instanceof byte[] bytes
                                            ? bytes
                                            : JSON.writeValueAsBytes(body)));
        return http.send(request.build(), HttpResponse.BodyHandlers.ofString());
    }

    JsonNode ok(String method, String path, String idem, Object body) throws Exception {
        var response = call(method, path, key, "family:A", "Alice", idem, body);
        assertEquals(200, response.statusCode(), response.body());
        return JSON.readTree(response.body());
    }

    long revision(String path) throws Exception {
        return ok("GET", path, null, null).path("revision").asLong();
    }

    @Test
    void realWorkerReportAttentionAndFollowupDoNotAutoExecute() throws Exception {
        String root = "/api/v1/work-items";
        int baseline = CALLS.get();
        var created = ok("POST", root, "create", Map.of("goal", "menu goal"));
        String path = root + "/" + created.path("id").asText();
        var input =
                ok(
                        "POST",
                        path + "/inputs",
                        "input",
                        Map.of("expected_revision", 1, "text", "less oil"));
        assertEquals(baseline, CALLS.get());
        String inputPath = path + "/inputs/" + input.path("input_id").asText();
        var request =
                Map.of(
                        "capability_id",
                        "work-fixture",
                        "capability_version",
                        "1",
                        "input",
                        Map.of("text", "explicit input"));
        var dispatch =
                ok(
                        "POST",
                        inputPath + "/execute",
                        null,
                        Map.of("expected_revision", 2, "task", request));
        String task = dispatch.path("task").path("id").asText();
        String parent =
                db.queryForObject(
                        "SELECT r.trace_parent FROM agent_run r JOIN agent_api_task t ON"
                                + " t.run_id=r.run_id WHERE t.task_id=?",
                        String.class,
                        task);
        assertTrue(parent.startsWith("00-" + "a".repeat(32) + "-"), parent);
        await().pollInterval(Duration.ofMillis(250))
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        ok("GET", path, null, null)
                                                .path("executions")
                                                .get(0)
                                                .path("run_status")
                                                .asText()));
        assertEquals(baseline + 1, CALLS.get());
        var report =
                ok(
                        "POST",
                        path + "/reports",
                        "question",
                        Map.of(
                                "expected_revision",
                                revision(path),
                                "attempt_id",
                                dispatch.path("attempt_id").asText(),
                                "kind",
                                "WAITING_INPUT",
                                "summary",
                                "Confirm preference"));
        assertEquals("WAITING_INPUT", ok("GET", path, null, null).path("stage").asText());
        var answer =
                ok(
                        "POST",
                        path + "/attention/" + report.path("attention_id").asText() + "/answer",
                        "answer",
                        Map.of("expected_revision", revision(path), "text", "vegetarian"));
        assertEquals(baseline + 1, CALLS.get());
        var next =
                ok(
                        "POST",
                        path + "/inputs/" + answer.path("input_id").asText() + "/execute",
                        null,
                        Map.of("expected_revision", revision(path), "task", request));
        assertNotEquals(task, next.path("task").path("id").asText());
        await().pollInterval(Duration.ofMillis(250))
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        ok("GET", path, null, null)
                                                .path("executions")
                                                .get(1)
                                                .path("run_status")
                                                .asText()));
        ok(
                "POST",
                path + "/reports",
                "ready",
                Map.of(
                        "expected_revision",
                        revision(path),
                        "attempt_id",
                        next.path("attempt_id").asText(),
                        "kind",
                        "READY",
                        "summary",
                        "validated"));
        ok(
                "POST",
                path + "/transitions",
                "end",
                Map.of(
                        "expected_revision",
                        revision(path),
                        "action",
                        "END",
                        "reason",
                        "backend accepted"));
        assertEquals("ENDED", ok("GET", path, null, null).path("status").asText());
        assertEquals(
                200,
                call(
                                "GET",
                                "/api/v1/tasks/" + task + "/result",
                                key,
                                "family:A",
                                "Alice",
                                null,
                                null)
                        .statusCode());
        assertEquals(baseline + 2, CALLS.get());
    }

    @Test
    void longClarificationSurvivesReportTransportAndCreatesFullAttention() throws Exception {
        var created =
                ok(
                        "POST",
                        "/api/v1/work-items",
                        "long-question-work",
                        Map.of("goal", "clarify a detailed request"));
        String path = "/api/v1/work-items/" + created.path("id").asText();
        var input =
                ok(
                        "POST",
                        path + "/inputs",
                        "long-question-input",
                        Map.of("expected_revision", revision(path), "text", "prepare answer"));
        var dispatch =
                ok(
                        "POST",
                        path + "/inputs/" + input.path("input_id").asText() + "/execute",
                        null,
                        Map.of(
                                "expected_revision",
                                revision(path),
                                "task",
                                Map.of(
                                        "capability_id",
                                        "work-fixture",
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "prepare answer"))));
        await().pollInterval(Duration.ofMillis(250))
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        ok("GET", path, null, null)
                                                .path("executions")
                                                .get(0)
                                                .path("run_status")
                                                .asText()));
        String question = "🙂".repeat(12000);
        var body =
                Map.of(
                        "expected_revision",
                        revision(path),
                        "attempt_id",
                        dispatch.path("attempt_id").asText(),
                        "kind",
                        "WAITING_INPUT",
                        "summary",
                        question);
        assertTrue(JSON.writeValueAsBytes(body).length > 32768);
        var receipt = ok("POST", path + "/reports", "long-question-report", body);
        assertEquals(receipt, ok("POST", path + "/reports", "long-question-report", body));
        var view = ok("GET", path, null, null);
        assertEquals("WAITING_INPUT", view.path("stage").asText());
        assertEquals(question, view.path("attention").get(0).path("question").asText());
        ok(
                "POST",
                path + "/transitions",
                "long-question-stop",
                Map.of(
                        "expected_revision",
                        revision(path),
                        "action",
                        "STOP",
                        "reason",
                        "fixture complete"));
    }

    @Test
    void recoveryEndpointReportsTechnicalWaitWithoutDispatchOrHumanAttention() throws Exception {
        int before = CALLS.get();
        var item =
                ok(
                        "POST",
                        "/api/v1/work-items",
                        "recovery-http",
                        Map.of("goal", "recover execution"));
        String path = "/api/v1/work-items/" + item.path("id").asText();
        var body =
                Map.of(
                        "expected_revision",
                        revision(path),
                        "status",
                        "RECOVERING",
                        "error_code",
                        "MODEL_UPSTREAM_ERROR",
                        "retry_at",
                        System.currentTimeMillis() + 60000,
                        "attempt_count",
                        1);
        var receipt = ok("POST", path + "/recovery", "recovery-state", body);
        assertEquals(receipt, ok("POST", path + "/recovery", "recovery-state", body));
        var view = ok("GET", path, null, null);
        assertEquals("RECOVERING", view.path("stage").asText());
        assertEquals(0, view.path("attention").size());
        assertEquals(before, CALLS.get());
        assertEquals(404, call("GET", path, key, "family:B", "Alice", null, null).statusCode());
        ok(
                "POST",
                path + "/recovery",
                "clear-recovery",
                Map.of(
                        "expected_revision",
                        revision(path),
                        "status",
                        "RESOLVED",
                        "error_code",
                        "NONE",
                        "retry_at",
                        0,
                        "attempt_count",
                        1));
        assertEquals("IDLE", ok("GET", path, null, null).path("stage").asText());
    }

    @Test
    void typedModelTimeoutRecoveryCodesRemainAuthorizedWithoutDispatch() throws Exception {
        int before = CALLS.get();
        var item =
                ok(
                        "POST",
                        "/api/v1/work-items",
                        "typed-timeout-recovery",
                        Map.of("goal", "wait for model recovery"));
        String path = "/api/v1/work-items/" + item.path("id").asText();
        for (String code : List.of("MODEL_FIRST_RESPONSE_TIMEOUT", "MODEL_IDLE_TIMEOUT")) {
            ok(
                    "POST",
                    path + "/recovery",
                    code,
                    Map.of(
                            "expected_revision",
                            revision(path),
                            "status",
                            "RECOVERING",
                            "error_code",
                            code,
                            "retry_at",
                            System.currentTimeMillis() + 60000,
                            "attempt_count",
                            1));
            assertEquals(
                    code, ok("GET", path, null, null).path("recovery").path("error_code").asText());
        }
        assertEquals(before, CALLS.get());
        ok(
                "POST",
                path + "/recovery",
                "clear-typed-timeout",
                Map.of(
                        "expected_revision",
                        revision(path),
                        "status",
                        "RESOLVED",
                        "error_code",
                        "NONE",
                        "retry_at",
                        0,
                        "attempt_count",
                        1));
    }

    @Test
    void scheduledFollowUpCreatesInputWithoutModelAndCancellationIsIdempotent() throws Exception {
        int before = CALLS.get();
        var item =
                ok(
                        "POST",
                        "/api/v1/work-items",
                        "timer-work",
                        Map.of("goal", "wait for a business event"));
        String path = "/api/v1/work-items/" + item.path("id").asText();
        var input =
                ok(
                        "POST",
                        path + "/inputs",
                        "timer-root",
                        Map.of("expected_revision", revision(path), "text", "initial request"));
        var task =
                ok(
                        "POST",
                        path + "/inputs/" + input.path("input_id").asText() + "/execute",
                        null,
                        Map.of(
                                "expected_revision",
                                revision(path),
                                "task",
                                Map.of(
                                        "capability_id",
                                        "work-fixture",
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "initial request"))));
        await().pollInterval(Duration.ofMillis(250))
                .atMost(Duration.ofSeconds(15))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "COMPLETED",
                                        ok(
                                                        "GET",
                                                        "/api/v1/tasks/"
                                                                + task.path("task")
                                                                        .path("id")
                                                                        .asText(),
                                                        null,
                                                        null)
                                                .path("status")
                                                .asText()));
        ok(
                "POST",
                path + "/reports",
                "timer-ready",
                Map.of(
                        "expected_revision",
                        revision(path),
                        "attempt_id",
                        task.path("attempt_id").asText(),
                        "kind",
                        "READY",
                        "summary",
                        "initial round complete"));
        var scheduled =
                ok(
                        "POST",
                        path + "/wakeups",
                        "timer-plan",
                        Map.of(
                                "expected_revision",
                                revision(path),
                                "key",
                                "external-check",
                                "source_input_id",
                                input.path("input_id").asText(),
                                "due_at",
                                System.currentTimeMillis() + 2000,
                                "about",
                                "Check external state"));
        assertEquals("WAITING_EVENT", ok("GET", path, null, null).path("stage").asText());
        assertEquals(before + 1, CALLS.get());
        await().pollInterval(Duration.ofMillis(250))
                .atMost(Duration.ofSeconds(10))
                .untilAsserted(
                        () ->
                                assertEquals(
                                        "FIRED",
                                        ok("GET", path, null, null)
                                                .path("wakeups")
                                                .get(0)
                                                .path("status")
                                                .asText()));
        var current = ok("GET", path, null, null);
        assertEquals(2, current.path("inputs").size());
        assertEquals(before + 1, CALLS.get(), "A due wakeup never dispatches a model");
        var follow = current.path("inputs").findValuesAsText("parent_input_id");
        assertTrue(follow.contains(input.path("input_id").asText()));
        var pending =
                ok(
                        "POST",
                        path + "/wakeups",
                        "cancel-plan",
                        Map.of(
                                "expected_revision",
                                revision(path),
                                "key",
                                "cancel-me",
                                "source_input_id",
                                input.path("input_id").asText(),
                                "due_at",
                                System.currentTimeMillis() + 60000,
                                "about",
                                "No longer needed"));
        long expected = revision(path);
        var body = Map.of("expected_revision", expected, "reason", "already resolved");
        var cancelled = ok("POST", path + "/wakeups/cancel-me/cancel", "cancel-timer", body);
        assertEquals(
                cancelled, ok("POST", path + "/wakeups/cancel-me/cancel", "cancel-timer", body));
        ok(
                "POST",
                path + "/transitions",
                "timer-stop",
                Map.of(
                        "expected_revision",
                        revision(path),
                        "action",
                        "STOP",
                        "reason",
                        "fixture complete"));
    }

    @Test
    void transportScopesStrictJsonAndBusinessIdentityRemainEnforced() throws Exception {
        String root = "/api/v1/work-items";
        assertEquals(
                401,
                call("POST", root, null, null, null, "none", Map.of("goal", "x")).statusCode());
        assertEquals(
                403,
                call("POST", root, narrow, null, null, "narrow", Map.of("goal", "x")).statusCode());
        assertEquals(
                400,
                call("POST", root, key, null, null, "utf8", new byte[] {(byte) 0xc3, 0x28})
                        .statusCode());
        assertEquals(
                400,
                call(
                                "POST",
                                root,
                                key,
                                null,
                                null,
                                "unknown",
                                Map.of("goal", "x", "authority", "admin"))
                        .statusCode());
        var created = ok("POST", root, "isolation", Map.of("goal", "private"));
        String path = root + "/" + created.path("id").asText();
        for (String[] identity :
                List.of(
                        new String[] {null, null},
                        new String[] {"family:a", "Alice"},
                        new String[] {"family:A", "Bob"}))
            assertEquals(
                    404, call("GET", path, key, identity[0], identity[1], null, null).statusCode());
        assertEquals(
                401,
                call(
                                "GET",
                                "/api/admin/console/integrations/clients/work-app/work-items",
                                key,
                                null,
                                null,
                                null,
                                null)
                        .statusCode());
    }

    @Test
    void adminSessionReadsWorkWithoutBusinessCredentialOrModelCalls() throws Exception {
        int baseline = CALLS.get();
        var item =
                ok("POST", "/api/v1/work-items", "admin-view", Map.of("goal", "admin projection"));
        var login =
                http.send(
                        HttpRequest.newBuilder(URI.create(base() + "/api/admin/console/login"))
                                .header("Origin", base())
                                .header("Content-Type", "application/json")
                                .POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                JSON.writeValueAsString(
                                                        Map.of(
                                                                "key",
                                                                AdminConsoleSecurityTest.KEY))))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(200, login.statusCode(), login.body());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        String root = "/api/admin/console/integrations/clients/work-app/work-items";
        for (String path : List.of(root, root + "/" + item.path("id").asText())) {
            var response =
                    http.send(
                            HttpRequest.newBuilder(URI.create(base() + path))
                                    .header("Cookie", cookie)
                                    .GET()
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, response.statusCode(), response.body());
            assertTrue(response.body().contains("admin projection"));
        }
        String missingTask =
                root + "/" + item.path("id").asText() + "/executions/" + UUID.randomUUID();
        assertEquals(401, call("GET", missingTask, key, null, null, null, null).statusCode());
        var missing =
                http.send(
                        HttpRequest.newBuilder(URI.create(base() + missingTask))
                                .header("Cookie", cookie)
                                .GET()
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
        assertEquals(404, missing.statusCode());
        assertEquals(baseline, CALLS.get());
    }
}
