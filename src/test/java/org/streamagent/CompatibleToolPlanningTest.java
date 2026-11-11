package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.*;
import org.streamagent.infrastructure.persistence.ToolLedger;

import reactor.core.publisher.*;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:compatible-tools;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.models.mode=compatible",
            "agent.models.chat-model=fixture-tools",
            "agent.tools.enabled=true",
            "agent.tools.allowed=math_calculate",
            "agent.tools.budget-ms=15000"
        })
class CompatibleToolPlanningTest {
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    @Autowired org.streamagent.domain.tools.ToolSettings aclToolSettings;

    @org.junit.jupiter.api.BeforeEach
    void authorizeAclFixture() {
        AgentAclTestSupport.grant(agentAcl, "default", "", "", aclToolSettings.allowed());
    }

    static final ObjectMapper JSON = new ObjectMapper();
    static final List<JsonNode> REQUESTS = new CopyOnWriteArrayList<>();
    static final AtomicInteger exhaustedAttempts = new AtomicInteger(),
            waitAttempts = new AtomicInteger(),
            rateAttempts = new AtomicInteger(),
            afterToolAttempts = new AtomicInteger(),
            authAttempts = new AtomicInteger();
    static final AtomicInteger planningCancelled = new AtomicInteger();
    static volatile Sinks.Empty<Void> finishPlain = Sinks.empty();
    static final AtomicInteger fragmentStarted = new AtomicInteger();

    static String frame(Map<String, Object> delta, String reason) {
        try {
            var choice = new LinkedHashMap<String, Object>();
            choice.put("index", 0);
            choice.put("delta", delta);
            choice.put("finish_reason", reason);
            return "data: " + JSON.writeValueAsString(Map.of("choices", List.of(choice))) + "\n\n";
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    static String tool(int index, String id, String name, String arguments) {
        var call = new LinkedHashMap<String, Object>();
        call.put("index", index);
        if (id != null) {
            call.put("id", id);
            call.put("type", "function");
        }
        var function = new LinkedHashMap<String, Object>();
        if (name != null) function.put("name", name);
        if (arguments != null) function.put("arguments", arguments);
        call.put("function", function);
        return frame(Map.of("tool_calls", List.of(call)), null);
    }

    static Flux<String> ending(String reason) {
        return Flux.just(
                frame(Map.of(), reason),
                "data:"
                    + " {\"choices\":[],\"usage\":{\"prompt_tokens\":100,\"completion_tokens\":2}}\n\n",
                "data: [DONE]\n\n");
    }

    static final DisposableServer SERVER =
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
                                                            .flatMapMany(
                                                                    body -> {
                                                                        try {
                                                                            JsonNode value =
                                                                                    JSON.readTree(
                                                                                            body);
                                                                            REQUESTS.add(value);
                                                                            if (!value.path(
                                                                                            "stream")
                                                                                    .asBoolean())
                                                                                return response.status(
                                                                                                400)
                                                                                        .send();
                                                                            if (body.contains(
                                                                                    "recover-exhausted")) {
                                                                                exhaustedAttempts
                                                                                        .incrementAndGet();
                                                                                return response.status(
                                                                                                429)
                                                                                        .send();
                                                                            }
                                                                            if (body.contains(
                                                                                    "recover-wait")) {
                                                                                waitAttempts
                                                                                        .incrementAndGet();
                                                                                return response.status(
                                                                                                429)
                                                                                        .header(
                                                                                                "Retry-After",
                                                                                                "5")
                                                                                        .send();
                                                                            }
                                                                            if (body.contains(
                                                                                    "recover-rate")) {
                                                                                if (rateAttempts
                                                                                                .incrementAndGet()
                                                                                        == 1)
                                                                                    return response.status(
                                                                                                    429)
                                                                                            .header(
                                                                                                    "Retry-After",
                                                                                                    "1")
                                                                                            .send();
                                                                            }
                                                                            if (body.contains(
                                                                                    "recover-auth")) {
                                                                                authAttempts
                                                                                        .incrementAndGet();
                                                                                return response.status(
                                                                                                401)
                                                                                        .send();
                                                                            }
                                                                            boolean toolReceipt =
                                                                                    false;
                                                                            for (var m :
                                                                                    value.path(
                                                                                            "messages"))
                                                                                if (m.path("role")
                                                                                        .asText()
                                                                                        .equals(
                                                                                                "tool"))
                                                                                    toolReceipt =
                                                                                            true;
                                                                            if (body.contains(
                                                                                            "recover-after-tool")
                                                                                    && toolReceipt
                                                                                    && afterToolAttempts
                                                                                                    .incrementAndGet()
                                                                                            == 1)
                                                                                return response.status(
                                                                                                503)
                                                                                        .send();
                                                                            response.header(
                                                                                    "Content-Type",
                                                                                    "text/event-stream");
                                                                            Flux<String> answer =
                                                                                    Flux.just(
                                                                                                    frame(
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "content",
                                                                                                                            "42"),
                                                                                                            null))
                                                                                            .concatWith(
                                                                                                    ending(
                                                                                                            "stop"));
                                                                            if (value.has(
                                                                                            "response_format")
                                                                                    || value.path(
                                                                                                    "tool_choice")
                                                                                            .asText()
                                                                                            .equals(
                                                                                                    "none"))
                                                                                return response
                                                                                        .sendString(
                                                                                                answer);
                                                                            if (body.contains(
                                                                                    "plain-hello"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                frame(
                                                                                                                        Map
                                                                                                                                .of(
                                                                                                                                        "content",
                                                                                                                                        "42"),
                                                                                                                        null))
                                                                                                        .concatWith(
                                                                                                                finishPlain
                                                                                                                        .asMono()
                                                                                                                        .thenMany(
                                                                                                                                ending(
                                                                                                                                        "stop"))));
                                                                            if (body.contains(
                                                                                    "delayed-plan"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Mono
                                                                                                        .delay(
                                                                                                                Duration
                                                                                                                        .ofSeconds(
                                                                                                                                11))
                                                                                                        .thenMany(
                                                                                                                answer));
                                                                            if (body.contains(
                                                                                    "budget-timeout-plan"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .<String>
                                                                                                                never()
                                                                                                        .doOnCancel(
                                                                                                                planningCancelled
                                                                                                                        ::incrementAndGet));
                                                                            String first =
                                                                                    tool(
                                                                                            0,
                                                                                            "call_calc",
                                                                                            "math_calculate",
                                                                                            "{\"expression\":\"6"
                                                                                                + " ");
                                                                            if (body.contains(
                                                                                    "cancel-fragment"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                first)
                                                                                                        .doOnNext(
                                                                                                                ignored ->
                                                                                                                        fragmentStarted
                                                                                                                                .incrementAndGet())
                                                                                                        .concatWith(
                                                                                                                Flux
                                                                                                                        .<String>
                                                                                                                                never())
                                                                                                        .doOnCancel(
                                                                                                                planningCancelled
                                                                                                                        ::incrementAndGet));
                                                                            if (body.contains(
                                                                                    "incomplete-plan"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                first,
                                                                                                                frame(
                                                                                                                        Map
                                                                                                                                .of(),
                                                                                                                        "length"),
                                                                                                                "data:"
                                                                                                                    + " [DONE]\n\n"));
                                                                            if (body.contains(
                                                                                    "truncated-tool"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                first));
                                                                            if (body.contains(
                                                                                    "missing-tool-finish"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                first,
                                                                                                                "data:"
                                                                                                                    + " [DONE]\n\n"));
                                                                            if (body.contains(
                                                                                    "oversized-tool"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                tool(
                                                                                                                        0,
                                                                                                                        "call_calc",
                                                                                                                        "math_calculate",
                                                                                                                        "x"
                                                                                                                                .repeat(
                                                                                                                                        16385)))
                                                                                                        .concatWith(
                                                                                                                ending(
                                                                                                                        "tool_calls")));
                                                                            if (body.contains(
                                                                                    "invalid-index"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                tool(
                                                                                                                        -1,
                                                                                                                        "call_calc",
                                                                                                                        "math_calculate",
                                                                                                                        "{}"))
                                                                                                        .concatWith(
                                                                                                                ending(
                                                                                                                        "tool_calls")));
                                                                            if (body.contains(
                                                                                    "duplicate-id"))
                                                                                return response
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                tool(
                                                                                                                        0,
                                                                                                                        "same",
                                                                                                                        "math_calculate",
                                                                                                                        "{}"),
                                                                                                                tool(
                                                                                                                        1,
                                                                                                                        "same",
                                                                                                                        "math_calculate",
                                                                                                                        "{}"))
                                                                                                        .concatWith(
                                                                                                                ending(
                                                                                                                        "tool_calls")));
                                                                            boolean hasResult =
                                                                                    false;
                                                                            for (var message :
                                                                                    value.path(
                                                                                            "messages"))
                                                                                if (message.path(
                                                                                                "role")
                                                                                        .asText()
                                                                                        .equals(
                                                                                                "tool"))
                                                                                    hasResult =
                                                                                            true;
                                                                            if (hasResult)
                                                                                return response
                                                                                        .sendString(
                                                                                                answer);
                                                                            return response
                                                                                    .sendString(
                                                                                            Flux
                                                                                                    .just(
                                                                                                            tool(
                                                                                                                    0,
                                                                                                                    "call_calc",
                                                                                                                    "math_",
                                                                                                                    "{\"expression\":"),
                                                                                                            tool(
                                                                                                                    0,
                                                                                                                    null,
                                                                                                                    "calculate",
                                                                                                                    "\"6 *"
                                                                                                                        + " 7\"}"))
                                                                                                    .concatWith(
                                                                                                            ending(
                                                                                                                    "tool_calls")));
                                                                        } catch (Exception ex) {
                                                                            return response.status(
                                                                                            500)
                                                                                    .send();
                                                                        }
                                                                    })))
                    .bindNow();

    @DynamicPropertySource
    static void configure(DynamicPropertyRegistry properties) {
        properties.add("agent.models.base-url", () -> "http://127.0.0.1:" + SERVER.port() + "/v1");
    }

    @AfterAll
    static void stop() {
        SERVER.disposeNow();
    }

    @LocalServerPort int port;
    @Autowired ToolLedger ledger;
    @Autowired org.streamagent.domain.model.Models models;

    @Test
    void rateLimitRecoversWithinSameRun() throws Exception {
        rateAttempts.set(0);
        try (var peer = new WirePeer(port)) {
            peer.text("recover-rate");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            assertEquals(
                    "COMPLETED",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run));
            assertTrue(rateAttempts.get() >= 2);
            assertEquals(1, ledger.calls(peer.credentials.path("session_id").asText(), run).size());
            assertEquals(
                    3,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run),
                    "include failed admission and successful model turns");
        }
    }

    @Test
    void modelRetryAfterToolKeepsReceiptAndDoesNotExecuteToolTwice() throws Exception {
        afterToolAttempts.set(0);
        try (var peer = new WirePeer(port)) {
            peer.text("recover-after-tool");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            assertEquals(2, afterToolAttempts.get());
            assertEquals(1, ledger.calls(peer.credentials.path("session_id").asText(), run).size());
        }
    }

    @Test
    void cancellationDuringBackoffPreventsAnotherRequest() throws Exception {
        waitAttempts.set(0);
        try (var peer = new WirePeer(port)) {
            peer.text("recover-wait");
            String run = peer.await("generation.started").path("run_id").asText();
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(5))
                    .until(() -> waitAttempts.get() == 1);
            peer.interrupt(run);
            peer.await("generation.cancelled");
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(2))
                    .until(
                            () ->
                                    !db.queryForObject(
                                                    "SELECT status FROM agent_run WHERE run_id=?",
                                                    String.class,
                                                    run)
                                            .equals("RUNNING"));
            assertEquals(1, waitAttempts.get());
            assertTrue(ledger.calls(peer.credentials.path("session_id").asText(), run).isEmpty());
        }
    }

    @Test
    void repeatedRateLimitStopsAtConfiguredAttemptLimit() throws Exception {
        exhaustedAttempts.set(0);
        try (var peer = new WirePeer(port)) {
            peer.text("recover-exhausted");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.failed");
            assertEquals(3, exhaustedAttempts.get());
            assertTrue(ledger.calls(peer.credentials.path("session_id").asText(), run).isEmpty());
            assertEquals(
                    3,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run));
        }
    }

    @Test
    void authorizationFailureIsNotRetried() throws Exception {
        authAttempts.set(0);
        try (var peer = new WirePeer(port)) {
            peer.text("recover-auth");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.failed");
            assertEquals(1, authAttempts.get());
            assertTrue(ledger.calls(peer.credentials.path("session_id").asText(), run).isEmpty());
        }
    }

    @Test
    void resultContractReachesWireOnlyDuringFinalGeneration() throws Exception {
        var settings = new org.streamagent.domain.model.ModelSettings();
        settings.setMode("compatible");
        settings.setChatModel("fixture");
        settings.setBaseUrl("http://127.0.0.1:" + SERVER.port() + "/v1");
        settings.setStructuredOutput("json_object");
        var compatible = new org.streamagent.worker.model.CompatibleModels(settings, JSON);
        try (var scope =
                org.streamagent.domain.model.ResultOutput.open(
                        JSON.readTree("{\"type\":\"object\"}"))) {
            compatible
                    .finalAnswer(
                            List.of(
                                    new org.streamagent.domain.model.Models.Message(
                                            "user", "final-only")),
                            List.of())
                    .blockLast();
            assertEquals(
                    "json_object",
                    REQUESTS.getLast().path("response_format").path("type").asText());
        }
    }

    @Test
    void forcedFinalAnswerExplicitlyDisablesTools() {
        var tool =
                new org.streamagent.domain.model.Models.ToolSpec(
                        "function",
                        new org.streamagent.domain.model.Models.FunctionSpec(
                                "math_calculate",
                                "calculate",
                                JSON.createObjectNode().put("type", "object")));
        var chunks =
                models.finalAnswer(
                                List.of(
                                        new org.streamagent.domain.model.Models.Message(
                                                "user", "final-only")),
                                List.of(tool))
                        .collectList()
                        .block(Duration.ofSeconds(10));
        assertNotNull(chunks);
        assertEquals(
                "42",
                chunks.stream()
                        .map(org.streamagent.domain.model.Models.ChatChunk::content)
                        .reduce("", String::concat));
        assertTrue(
                REQUESTS.stream()
                        .anyMatch(
                                r ->
                                        r.path("tool_choice").asText().equals("none")
                                                && r.path("tools").size() == 1));
    }

    @Autowired org.springframework.jdbc.core.JdbcTemplate db;

    @Test
    void ordinaryChatWithAvailableToolsUsesOneStreamingRequest() throws Exception {
        REQUESTS.clear();
        finishPlain = Sinks.empty();
        try (var peer = new WirePeer(port)) {
            peer.text("plain-hello");
            String run = peer.await("generation.started").path("run_id").asText();
            assertEquals(
                    "42",
                    peer.await("text.delta").path("text").asText(),
                    "text must arrive before the upstream stream completes");
            assertEquals(
                    1, REQUESTS.size(), "ordinary chat must not pay for a separate planning call");
            assertTrue(REQUESTS.getFirst().path("stream").asBoolean());
            assertTrue(REQUESTS.getFirst().has("tools"));
            assertEquals(
                    "RUNNING",
                    db.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?", String.class, run));
            finishPlain.tryEmitEmpty();
            peer.await("generation.completed");
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run));
            assertTrue(ledger.calls(peer.credentials.path("session_id").asText(), run).isEmpty());
        } finally {
            finishPlain.tryEmitEmpty();
        }
    }

    @Test
    void slowPlanningUsesConfiguredBudgetInsteadOfFixedTenSeconds() throws Exception {
        try (var peer = new WirePeer(port)) {
            peer.text("delayed-plan");
            String run = peer.await("generation.started").path("run_id").asText();
            long deadline = System.nanoTime() + Duration.ofSeconds(20).toNanos();
            String status;
            do {
                status =
                        db.queryForObject(
                                "SELECT status FROM agent_run WHERE run_id=?", String.class, run);
                if (Set.of("COMPLETED", "FAILED").contains(status)) break;
                Thread.sleep(50);
            } while (System.nanoTime() < deadline);
            assertEquals(
                    "COMPLETED",
                    status,
                    "a plan arriving after 11 seconds is still inside the 15-second budget");
            assertEquals(
                    "42",
                    db.queryForObject(
                            "SELECT output_text FROM agent_run WHERE run_id=?", String.class, run));
        }
    }

    @Test
    void planningBudgetStillCancelsAnUnresponsiveUpstream() throws Exception {
        int before = planningCancelled.get();
        try (var peer = new WirePeer(port)) {
            peer.text("budget-timeout-plan");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.failed", 20);
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (planningCancelled.get() == before && System.nanoTime() < deadline)
                Thread.sleep(20);
            assertTrue(
                    planningCancelled.get() > before, "budget expiry must cancel the HTTP request");
            assertTrue(ledger.calls(peer.credentials.path("session_id").asText(), run).isEmpty());
        }
    }

    @Test
    void usesChatCompletionsToolsAndStreamsFinalAnswer() throws Exception {
        REQUESTS.clear();
        try (var peer = new WirePeer(port)) {
            peer.text("calculate");
            String run = peer.await("generation.started").path("run_id").asText();
            assertEquals("42", peer.await("text.final").path("text").asText());
            peer.await("generation.completed");
            assertEquals(2, REQUESTS.size());
            assertTrue(REQUESTS.get(0).path("stream").asBoolean());
            assertFalse(REQUESTS.get(0).path("parallel_tool_calls").asBoolean());
            assertEquals(
                    "math_calculate",
                    REQUESTS.get(0).path("tools").get(0).path("function").path("name").asText());
            assertTrue(
                    REQUESTS.stream()
                            .allMatch(r -> r.path("max_completion_tokens").asInt() == 2048));
            assertEquals(
                    2,
                    db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run));
            assertEquals(
                    200,
                    db.queryForObject(
                            "SELECT SUM(actual_input_tokens) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run));
            var last = REQUESTS.getLast();
            assertTrue(last.path("stream_options").path("include_usage").asBoolean());
            assertTrue(last.path("stream").asBoolean());
            assertTrue(last.has("tools"));
            assertTrue(
                    java.util.stream.StreamSupport.stream(
                                    last.path("messages").spliterator(), false)
                            .anyMatch(
                                    m ->
                                            m.path("role").asText().equals("tool")
                                                    && m.path("tool_call_id")
                                                            .asText()
                                                            .equals("call_calc")
                                                    && m.path("content").asText().contains("42")));
            assertEquals(
                    "COMPLETED",
                    ledger.calls(peer.credentials.path("session_id").asText(), run)
                            .getFirst()
                            .get("status"));
        }
    }

    @Test
    void rejectsIncompleteOrInvalidStreamedCallsBeforeAnyToolExecutes() throws Exception {
        for (String query :
                List.of(
                        "incomplete-plan",
                        "truncated-tool",
                        "missing-tool-finish",
                        "oversized-tool",
                        "invalid-index",
                        "duplicate-id")) {
            try (var peer = new WirePeer(port)) {
                peer.text(query);
                String run = peer.await("generation.started").path("run_id").asText();
                peer.await("generation.failed");
                assertTrue(
                        ledger.calls(peer.credentials.path("session_id").asText(), run).isEmpty(),
                        query);
            }
        }
    }

    @Test
    void cancellationStopsAnIncompleteToolStreamBeforeAnyToolExecutes() throws Exception {
        int started = fragmentStarted.get(), cancelled = planningCancelled.get();
        try (var peer = new WirePeer(port)) {
            peer.text("cancel-fragment");
            String run = peer.await("generation.started").path("run_id").asText();
            long deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (fragmentStarted.get() == started && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertTrue(fragmentStarted.get() > started);
            peer.interrupt(run);
            peer.await("generation.cancelled");
            deadline = System.nanoTime() + Duration.ofSeconds(3).toNanos();
            while (planningCancelled.get() == cancelled && System.nanoTime() < deadline)
                Thread.sleep(10);
            assertTrue(planningCancelled.get() > cancelled);
            assertTrue(ledger.calls(peer.credentials.path("session_id").asText(), run).isEmpty());
        }
    }
}
