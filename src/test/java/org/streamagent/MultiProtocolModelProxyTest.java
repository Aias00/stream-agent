package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.TokenBudgetPolicy;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ModelUsageRetries;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.model.*;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

/** End-to-end verification of multi-protocol RunModelProxy and ProxyUsageParser normalization. */
class MultiProtocolModelProxyTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ExecutionContext context(DurableStore.Run run) {
        return new ExecutionContext(
                run.id(),
                run.sessionId(),
                run.epoch(),
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                () -> {});
    }

    private static ExecutionContext simpleContext() {
        return new ExecutionContext(
                "run-multi",
                "session-multi",
                1,
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                () -> {});
    }

    private static ProxyUsageParser feed(ProxyProtocol protocol, String sse) {
        var parser = new ProxyUsageParser(JSON, protocol);
        for (byte b : sse.getBytes(StandardCharsets.UTF_8))
            parser.accept(ByteBuffer.wrap(new byte[] {b}));
        return parser;
    }

    @Test
    void usageParserNormalizesFinishReasonsAndUsageAcrossAllFourProtocols() {
        // 1. OpenAI Responses: completed with cached tokens & tool_calls vs incomplete
        // max_output_tokens.
        var respStop =
                feed(
                        ProxyProtocol.OPENAI_RESPONSES,
                        "event: response.completed\n"
                            + "data:"
                            + " {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"message\"}],\"usage\":{\"input_tokens\":120,\"output_tokens\":45,\"input_tokens_details\":{\"cached_tokens\":30}}}}\n\n");
        assertTrue(respStop.finish().valid());
        assertTrue(respStop.finish().done());
        assertEquals(120L, respStop.finish().input());
        assertEquals(45L, respStop.finish().output());
        assertEquals(30L, respStop.finish().cacheRead());
        assertEquals("stop", respStop.observation().finishReason());

        var respTool =
                feed(
                        ProxyProtocol.OPENAI_RESPONSES,
                        "data:"
                            + " {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"function_call\",\"name\":\"resource_read\"}]}}\n\n");
        assertEquals("tool_calls", respTool.observation().finishReason());

        var respLength =
                feed(
                        ProxyProtocol.OPENAI_RESPONSES,
                        "data:"
                            + " {\"type\":\"response.incomplete\",\"response\":{\"status\":\"incomplete\",\"incomplete_details\":{\"reason\":\"max_output_tokens\"}}}\n\n");
        assertEquals("length", respLength.observation().finishReason());

        // 2. Anthropic Messages: total input = base + cache_read + cache_creation; stop_reason
        // normalization.
        var claudeStop =
                feed(
                        ProxyProtocol.ANTHROPIC_MESSAGES,
                        "event: message_start\n"
                            + "data:"
                            + " {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":100,\"cache_read_input_tokens\":40,\"cache_creation_input_tokens\":20,\"output_tokens\":1}}}\n\n"
                            + "event: message_delta\n"
                            + "data:"
                            + " {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":55}}\n\n"
                            + "event: message_stop\n"
                            + "data: {\"type\":\"message_stop\"}\n\n");
        assertTrue(claudeStop.finish().valid());
        assertTrue(claudeStop.finish().done());
        assertEquals(160L, claudeStop.finish().input());
        assertEquals(55L, claudeStop.finish().output());
        assertEquals(40L, claudeStop.finish().cacheRead());
        assertEquals(20L, claudeStop.finish().cacheWrite());
        assertEquals("stop", claudeStop.observation().finishReason());

        var claudeTool =
                feed(
                        ProxyProtocol.ANTHROPIC_MESSAGES,
                        "data: {\"type\":\"message_start\",\"message\":{}}\n\n"
                            + "data:"
                            + " {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"tool_use\"}}\n\n"
                            + "data: {\"type\":\"message_stop\"}\n\n");
        assertEquals("tool_calls", claudeTool.observation().finishReason());

        var claudeLength =
                feed(
                        ProxyProtocol.ANTHROPIC_MESSAGES,
                        "data: {\"type\":\"message_start\",\"message\":{}}\n\n"
                            + "data:"
                            + " {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"max_tokens\"}}\n\n"
                            + "data: {\"type\":\"message_stop\"}\n\n");
        assertEquals("length", claudeLength.observation().finishReason());

        // 3. Gemini Generate: STOP + functionCall -> tool_calls; candidatesTokenCount +
        // thoughtsTokenCount.
        var geminiStop =
                feed(
                        ProxyProtocol.GEMINI_GENERATE,
                        "data:"
                            + " {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"hi\"}]}}],\"usageMetadata\":{\"promptTokenCount\":200,\"candidatesTokenCount\":10}}\n\n"
                            + "data:"
                            + " {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"!\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":200,\"candidatesTokenCount\":35,\"thoughtsTokenCount\":15,\"cachedContentTokenCount\":80}}\n\n");
        assertTrue(geminiStop.finish().valid());
        assertTrue(geminiStop.finish().done());
        assertEquals(200L, geminiStop.finish().input());
        assertEquals(50L, geminiStop.finish().output());
        assertEquals(80L, geminiStop.finish().cacheRead());
        assertEquals("stop", geminiStop.observation().finishReason());

        var geminiTool =
                feed(
                        ProxyProtocol.GEMINI_GENERATE,
                        "data:"
                            + " {\"candidates\":[{\"content\":{\"parts\":[{\"functionCall\":{\"name\":\"resource_read\"}}]},\"finishReason\":\"STOP\"}]}\n\n");
        assertEquals("tool_calls", geminiTool.observation().finishReason());

        var geminiSafety =
                feed(
                        ProxyProtocol.GEMINI_GENERATE,
                        "data: {\"candidates\":[{\"finishReason\":\"SAFETY\"}]}\n\n");
        assertEquals("content_filter", geminiSafety.observation().finishReason());
    }

    @Test
    void openaiResponsesAnthropicAndGeminiProxyEndToEndWithAccountingAndTamperBlocking()
            throws Exception {
        var seenAuth = new AtomicReference<String>();
        var seenApiKey = new AtomicReference<String>();
        var seenAnthropicVersion = new AtomicReference<String>();
        var seenGoogKey = new AtomicReference<String>();
        var upstreamCalls = new AtomicInteger();

        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                        "/v1/responses",
                                                        (req, res) -> {
                                                            upstreamCalls.incrementAndGet();
                                                            seenAuth.set(
                                                                    req.requestHeaders()
                                                                            .get("Authorization"));
                                                            return res.status(200)
                                                                    .header(
                                                                            "Content-Type",
                                                                            "text/event-stream")
                                                                    .sendString(
                                                                            Mono.just(
                                                                                    "event:"
                                                                                        + " response.completed\n"
                                                                                        + "data:"
                                                                                        + " {\"type\":\"response.completed\",\"response\":{\"status\":\"completed\",\"output\":[{\"type\":\"message\"}],\"usage\":{\"input_tokens\":50,\"output_tokens\":20,\"input_tokens_details\":{\"cached_tokens\":10}}}}\n\n"))
                                                                    .then();
                                                        })
                                                .post(
                                                        "/v1/messages",
                                                        (req, res) -> {
                                                            upstreamCalls.incrementAndGet();
                                                            seenApiKey.set(
                                                                    req.requestHeaders()
                                                                            .get("x-api-key"));
                                                            seenAnthropicVersion.set(
                                                                    req.requestHeaders()
                                                                            .get(
                                                                                    "anthropic-version"));
                                                            return res.status(200)
                                                                    .header(
                                                                            "Content-Type",
                                                                            "text/event-stream")
                                                                    .sendString(
                                                                            Mono.just(
                                                                                    "event:"
                                                                                        + " message_start\n"
                                                                                        + "data:"
                                                                                        + " {\"type\":\"message_start\",\"message\":{\"usage\":{\"input_tokens\":80,\"cache_read_input_tokens\":20,\"cache_creation_input_tokens\":10,\"output_tokens\":1}}}\n\n"
                                                                                        + "event:"
                                                                                        + " message_delta\n"
                                                                                        + "data:"
                                                                                        + " {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":40}}\n\n"
                                                                                        + "event:"
                                                                                        + " message_stop\n"
                                                                                        + "data:"
                                                                                        + " {\"type\":\"message_stop\"}\n\n"))
                                                                    .then();
                                                        })
                                                .post(
                                                        "/v1beta/models/gemini-2.5-pro:streamGenerateContent",
                                                        (req, res) -> {
                                                            upstreamCalls.incrementAndGet();
                                                            seenGoogKey.set(
                                                                    req.requestHeaders()
                                                                            .get("x-goog-api-key"));
                                                            return res.status(200)
                                                                    .header(
                                                                            "Content-Type",
                                                                            "text/event-stream")
                                                                    .sendString(
                                                                            Mono.just(
                                                                                    "data:"
                                                                                        + " {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"part1\"}]}}],\"usageMetadata\":{\"promptTokenCount\":90,\"candidatesTokenCount\":5}}\n\n"
                                                                                        + "data:"
                                                                                        + " {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"part2\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":90,\"candidatesTokenCount\":25,\"cachedContentTokenCount\":30}}\n\n"))
                                                                    .then();
                                                        }))
                        .bindNow();

        var meters = new SimpleMeterRegistry();
        try (var dbFixture = new DurableStoreTest.Fixture("h2");
                var retries = new ModelUsageRetries(dbFixture.db, meters)) {
            var binding = DurableStoreTest.bind(dbFixture.store);
            var run =
                    dbFixture.store.claim(
                            dbFixture
                                    .store
                                    .accept(binding, DurableStoreTest.command(1, "multi-proxy"))
                                    .runId(),
                            "worker",
                            60000);
            var capSettings = new ModelCapacitySettings();
            capSettings.setEnabled(false);
            var models = new ModelSettings();
            models.setMode("compatible");
            var capacity =
                    new ModelCapacity(
                            dbFixture.db,
                            dbFixture.store,
                            capSettings,
                            models,
                            new ExecutionTelemetry(Tracer.NOOP, meters));
            var accounting =
                    new ProxyModelAccounting(
                            dbFixture.db,
                            dbFixture.store,
                            capacity,
                            new TokenBudgetPolicy(dbFixture.db, "", "", "observe-only"),
                            retries);

            var allowedTools =
                    Map.of(
                            "knowledge_search",
                            new EngineToolCalls.Definition(
                                    "Search", JSON.createObjectNode().put("type", "object")));

            try (var proxy =
                            new RunModelProxy(
                                    JSON, accounting, EngineToolPolicy.readOnlyRegistered());
                    var http = HttpClient.newHttpClient()) {
                // --- 1. OpenAI Responses ---
                try (var grant =
                        proxy.grant(
                                context(run),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/responses"),
                                        "secret-openai-resp",
                                        "gpt-5-codex",
                                        ProxyProtocol.OPENAI_RESPONSES),
                                allowedTools)) {
                    // Reject built-in web_search_preview tool.
                    var badTool =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(grant.baseUrl() + "/responses"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("Authorization", "Bearer " + grant.token())
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"model\":\"gpt-5-codex\",\"stream\":true,"
                                                                + "\"tools\":[{\"type\":\"web_search_preview\"}]}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(400, badTool.statusCode());
                    assertEquals(0, upstreamCalls.get());

                    // Valid Responses request with allowed function tool.
                    var ok =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(grant.baseUrl() + "/responses"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("Authorization", "Bearer " + grant.token())
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"model\":\"gpt-5-codex\",\"stream\":true,"
                                                                + "\"tools\":[{\"type\":\"function\",\"name\":\"knowledge_search\"}]}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, ok.statusCode());
                    assertEquals("Bearer secret-openai-resp", seenAuth.get());
                    var diag = grant.diagnostics();
                    assertEquals("openai-responses", diag.get("protocol"));
                    assertEquals("stop", diag.get("finishReason"));
                    assertEquals(true, diag.get("sseDoneSeen"));
                    assertEquals(1L, ((Number) diag.get("failedRequests")).longValue());
                    var row =
                            dbFixture.db.queryForMap(
                                    "SELECT * FROM agent_model_usage WHERE call_id=?",
                                    diag.get("accountingCallId"));
                    assertEquals(50L, ((Number) row.get("actual_input_tokens")).longValue());
                    assertEquals(20L, ((Number) row.get("actual_output_tokens")).longValue());
                    assertEquals(10L, ((Number) row.get("cached_input_tokens")).longValue());
                }

                // --- 2. Anthropic Messages ---
                try (var grant =
                        proxy.grant(
                                context(run),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/messages"),
                                        "secret-anthropic",
                                        "claude-sonnet-4-5",
                                        ProxyProtocol.ANTHROPIC_MESSAGES),
                                allowedTools)) {
                    // Reject cross-protocol call to /v1/chat/completions.
                    var wrongRoute =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            grant.baseUrl() + "/chat/completions"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("Authorization", "Bearer " + grant.token())
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"model\":\"claude-sonnet-4-5\",\"stream\":true,\"messages\":[]}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(400, wrongRoute.statusCode());
                    assertTrue(wrongRoute.body().contains("model_protocol_mismatch"));

                    // Reject built-in Anthropic server tool.
                    var badTool =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(grant.baseUrl() + "/messages"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("x-api-key", grant.token())
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"model\":\"claude-sonnet-4-5\",\"stream\":true,"
                                                                + "\"tools\":[{\"type\":\"web_search_20250305\",\"name\":\"web_search\"}]}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(400, badTool.statusCode());

                    // Valid Anthropic request using x-api-key and whitelisted anthropic-version.
                    var ok =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(grant.baseUrl() + "/messages"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("x-api-key", grant.token())
                                            .header("anthropic-version", "2023-06-01")
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"model\":\"claude-sonnet-4-5\",\"stream\":true,"
                                                                + "\"tools\":[{\"name\":\"knowledge_search\",\"input_schema\":{\"type\":\"object\"}}]}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, ok.statusCode());
                    assertEquals("secret-anthropic", seenApiKey.get());
                    assertEquals("2023-06-01", seenAnthropicVersion.get());
                    var diag = grant.diagnostics();
                    assertEquals("anthropic", diag.get("protocol"));
                    assertEquals("stop", diag.get("finishReason"));
                    assertEquals(true, diag.get("sseDoneSeen"));
                    var row =
                            dbFixture.db.queryForMap(
                                    "SELECT * FROM agent_model_usage WHERE call_id=?",
                                    diag.get("accountingCallId"));
                    assertEquals(110L, ((Number) row.get("actual_input_tokens")).longValue());
                    assertEquals(40L, ((Number) row.get("actual_output_tokens")).longValue());
                    assertEquals(20L, ((Number) row.get("cached_input_tokens")).longValue());
                    assertEquals(10L, ((Number) row.get("cache_write_input_tokens")).longValue());
                    assertEquals("COMPLETE", row.get("cache_usage_status"));
                }

                // --- 3. Gemini Generate ---
                try (var grant =
                        proxy.grant(
                                context(run),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"),
                                        "secret-gemini",
                                        "gemini-2.5-pro",
                                        ProxyProtocol.GEMINI_GENERATE),
                                allowedTools)) {
                    assertTrue(grant.baseUrl().endsWith("/v1beta"));

                    // Reject query-param credential smuggling (?key=).
                    var queryKey =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            grant.baseUrl()
                                                                    + "/models/gemini-2.5-pro:streamGenerateContent?alt=sse&key="
                                                                    + grant.token()))
                                            .timeout(Duration.ofSeconds(5))
                                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(401, queryKey.statusCode());

                    // Reject wrong model in URL path.
                    var wrongModel =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            grant.baseUrl()
                                                                    + "/models/gemini-2.5-flash:streamGenerateContent?alt=sse"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("x-goog-api-key", grant.token())
                                            .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(400, wrongModel.statusCode());

                    // Reject built-in googleSearch tool.
                    var badTool =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            grant.baseUrl()
                                                                    + "/models/gemini-2.5-pro:streamGenerateContent?alt=sse"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("x-goog-api-key", grant.token())
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"tools\":[{\"googleSearch\":{}}]}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(400, badTool.statusCode());

                    // Valid Gemini request with allowed functionDeclaration.
                    var ok =
                            http.send(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            grant.baseUrl()
                                                                    + "/models/gemini-2.5-pro:streamGenerateContent?alt=sse"))
                                            .timeout(Duration.ofSeconds(5))
                                            .header("x-goog-api-key", grant.token())
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"contents\":[],\"tools\":[{\"functionDeclarations\":[{\"name\":\"knowledge_search\"}]}]}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
                    assertEquals(200, ok.statusCode());
                    assertEquals("secret-gemini", seenGoogKey.get());
                    var diag = grant.diagnostics();
                    assertEquals("gemini", diag.get("protocol"));
                    assertEquals("stop", diag.get("finishReason"));
                    assertEquals(true, diag.get("sseDoneSeen"));
                    var row =
                            dbFixture.db.queryForMap(
                                    "SELECT * FROM agent_model_usage WHERE call_id=?",
                                    diag.get("accountingCallId"));
                    assertEquals(90L, ((Number) row.get("actual_input_tokens")).longValue());
                    assertEquals(25L, ((Number) row.get("actual_output_tokens")).longValue());
                    assertEquals(30L, ((Number) row.get("cached_input_tokens")).longValue());
                }

                // Exactly 3 valid upstream requests reached the mock server.
                assertEquals(3, upstreamCalls.get());
            }
        } finally {
            upstream.disposeNow();
            meters.close();
        }
    }

    @Test
    void targetValidationEnforcesPerProtocolPathAndRejectsUnsafeDestinations() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RunModelProxy.Target(
                                URI.create("https://api.anthropic.com/v1/chat/completions"),
                                "key",
                                "claude-sonnet-4-5",
                                ProxyProtocol.ANTHROPIC_MESSAGES));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RunModelProxy.Target(
                                URI.create(
                                        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:generateContent"),
                                "key",
                                "gemini-2.5-pro",
                                ProxyProtocol.GEMINI_GENERATE));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RunModelProxy.Target(
                                URI.create("http://public.example/v1/messages"),
                                "key",
                                "claude-sonnet-4-5",
                                ProxyProtocol.ANTHROPIC_MESSAGES));
        assertDoesNotThrow(
                () ->
                        new RunModelProxy.Target(
                                URI.create("https://api.anthropic.com/v1/messages"),
                                "key",
                                "claude-sonnet-4-5",
                                ProxyProtocol.ANTHROPIC_MESSAGES));
        assertDoesNotThrow(
                () ->
                        new RunModelProxy.Target(
                                URI.create("https://api.openai.com/v1/responses"),
                                "key",
                                "gpt-5-codex",
                                ProxyProtocol.OPENAI_RESPONSES));
        assertDoesNotThrow(
                () ->
                        new RunModelProxy.Target(
                                URI.create(
                                        "https://generativelanguage.googleapis.com/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"),
                                "key",
                                "gemini-2.5-pro",
                                ProxyProtocol.GEMINI_GENERATE));
        assertNotNull(simpleContext());
    }
}
