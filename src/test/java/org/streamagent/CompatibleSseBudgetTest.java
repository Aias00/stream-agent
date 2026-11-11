package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.streamagent.domain.model.*;
import org.streamagent.worker.model.CompatibleModels;

import reactor.core.publisher.*;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class CompatibleSseBudgetTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<Models.Message> MESSAGES = List.of(new Models.Message("user", "fixture"));

    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties(ModelSettings.class)
    static class Config {}

    static byte[] bytes(String value) {
        return value.getBytes(StandardCharsets.UTF_8);
    }

    static String frame(Object value) throws Exception {
        return "data: " + JSON.writeValueAsString(value) + "\n\n";
    }

    static final class Upstream implements AutoCloseable {
        final DisposableServer server;

        Upstream(Flux<byte[]> body) {
            this(body, "{\"text\":\"transcribed\",\"padding\":\"" + "x".repeat(20000) + "\"}");
        }

        Upstream(Flux<byte[]> body, String asr) {
            server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .route(
                                    routes -> {
                                        routes.post(
                                                "/v1/chat/completions",
                                                (request, response) ->
                                                        request.receive()
                                                                .then(
                                                                        response.header(
                                                                                        "Content-Type",
                                                                                        "text/event-stream")
                                                                                .sendByteArray(body)
                                                                                .then()));
                                        routes.post(
                                                "/v1/audio/transcriptions",
                                                (request, response) ->
                                                        request.receive()
                                                                .then(
                                                                        response.header(
                                                                                        "Content-Type",
                                                                                        "application/json")
                                                                                .sendString(
                                                                                        Mono.just(
                                                                                                asr))
                                                                                .then()));
                                    })
                            .bindNow();
        }

        ModelSettings settings(int limit) {
            var settings = new ModelSettings();
            settings.setMode("compatible");
            settings.setChatModel("fixture");
            settings.setAsrModel("fixture");
            settings.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
            settings.setMaxSseEventBytes(limit);
            return settings;
        }

        public void close() {
            server.disposeNow();
        }
    }

    static boolean limited(Throwable failure) {
        for (Throwable next = failure; next != null; next = next.getCause())
            if (next instanceof DataBufferLimitException) return true;
        return false;
    }

    @ParameterizedTest
    @ValueSource(ints = {-1, 0, 16383, 1048577})
    void invalidStreamBudgetFailsConfigurationAndDirectClientConstruction(int limit) {
        new ApplicationContextRunner()
                .withUserConfiguration(Config.class)
                .withPropertyValues("agent.models.max-sse-event-bytes=" + limit)
                .run(context -> assertNotNull(context.getStartupFailure()));
        var settings = new ModelSettings();
        settings.setChatModel("fixture");
        settings.setMaxSseEventBytes(limit);
        assertThrows(IllegalArgumentException.class, () -> new CompatibleModels(settings, JSON));
    }

    @Test
    void modelBindingPreservesTheOperatorStreamingLimit() {
        var settings = new ModelSettings();
        assertEquals(262144, settings.getMaxSseEventBytes());
        settings.setMode("compatible");
        settings.setMaxSseEventBytes(32768);
        var bound =
                settings.forBinding(
                        new ExecutionSelection.ModelBinding(
                                "fixture", 1, "Fixture", true, "default", "model"));
        assertEquals(32768, bound.getMaxSseEventBytes());
        bound.validateStreaming();
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void oversizedWireFrameIsRejectedBeforeJsonParsingAndCancelsHttp(boolean multiline)
            throws Exception {
        String data =
                multiline
                        ? "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"}}],\"padding\":[\""
                                + "中".repeat(3500)
                                + "\",\ndata: \""
                                + "中".repeat(3500)
                                + "\"]}\n\n"
                        : frame(
                                Map.of(
                                        "choices",
                                        List.of(Map.of("delta", Map.of("content", "ok"))),
                                        "padding",
                                        "x".repeat(20000)));
        var cancelled = new CountDownLatch(1);
        var mapper = spy(new ObjectMapper());
        var dropped = new java.util.concurrent.CopyOnWriteArrayList<Throwable>();
        Hooks.onErrorDropped(dropped::add);
        try {
            try (var upstream =
                    new Upstream(
                            Flux.concat(Flux.just(bytes(data)), Flux.<byte[]>never())
                                    .doOnCancel(cancelled::countDown))) {
                var model = new CompatibleModels(upstream.settings(16384), mapper);
                var failure =
                        assertThrows(
                                RuntimeException.class,
                                () ->
                                        model.chat(MESSAGES)
                                                .collectList()
                                                .block(Duration.ofSeconds(4)));
                assertTrue(limited(failure), failure.toString());
                verify(mapper, never()).readTree(anyString());
                assertTrue(
                        cancelled.await(2, TimeUnit.SECONDS),
                        "frame rejection must cancel the upstream HTTP response");
                Thread.sleep(50); // Observe the transport's post-onNext release on its event-loop
                // thread.
            }
            assertTrue(
                    dropped.isEmpty(),
                    () -> "oversized-frame cancellation dropped an error: " + dropped);
        } finally {
            Hooks.resetOnErrorDropped();
        }
    }

    @Test
    void rejectedBufferReleasesOnlyTheApplicationReferenceEvenWithCodecDiscardCleanup()
            throws Exception {
        var raw = io.netty.buffer.Unpooled.buffer().writeBytes(bytes("data: oversized"));
        var buffer =
                new org.springframework.core.io.buffer.NettyDataBufferFactory(
                                io.netty.buffer.UnpooledByteBufAllocator.DEFAULT)
                        .wrap(raw);
        org.springframework.core.io.buffer.DataBufferUtils.retain(
                buffer); // Transport and response decoder each own one reference.
        try {
            Flux<org.springframework.core.io.buffer.DataBuffer> guarded =
                    org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                            Class.forName("org.streamagent.worker.model.ChatHttpTransport"),
                            "limitSseFrames",
                            Flux.just(buffer),
                            8);
            assertNotNull(guarded);
            assertThrows(
                    DataBufferLimitException.class,
                    () ->
                            guarded.doOnDiscard(
                                            org.springframework.core.io.buffer.DataBuffer.class,
                                            org.springframework.core.io.buffer.DataBufferUtils
                                                    ::release)
                                    .blockLast(Duration.ofSeconds(1)));
            assertEquals(
                    1,
                    raw.refCnt(),
                    "the original transport reference must remain until Netty releases it");
            assertEquals(0, buffer.readPosition());
        } finally {
            if (raw.refCnt() > 0) raw.release(raw.refCnt());
        }
    }

    @Test
    void multipleFramesInOneNetworkWriteMayExceedThePerFrameLimitTogether() throws Exception {
        StringBuilder body = new StringBuilder();
        for (int i = 0; i < 4; i++)
            body.append(
                    frame(
                            Map.of(
                                    "choices",
                                    List.of(Map.of("delta", Map.of("content", "片"))),
                                    "padding",
                                    "中".repeat(2500))));
        body.append("data: [DONE]\n\n");
        assertTrue(bytes(body.toString()).length > 16384);
        try (var upstream = new Upstream(Flux.just(bytes(body.toString())))) {
            assertEquals(
                    List.of("片", "片", "片", "片"),
                    new CompatibleModels(upstream.settings(16384), JSON)
                            .chat(MESSAGES)
                            .collectList()
                            .block(Duration.ofSeconds(4)));
        }
    }

    @Test
    void defaultBudgetAllowsFourMaximumSizedToolArgumentsAndUsageFrames() throws Exception {
        String arguments = "{\"query\":\"" + "中".repeat(16372) + "\"}";
        assertEquals(16384, arguments.length());
        var calls = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < 4; i++)
            calls.add(
                    Map.of(
                            "index",
                            i,
                            "id",
                            "call_" + i,
                            "type",
                            "function",
                            "function",
                            Map.of("name", "lookup", "arguments", arguments)));
        String body =
                frame(
                                Map.of(
                                        "choices",
                                        List.of(
                                                Map.of(
                                                        "delta",
                                                        Map.of("tool_calls", calls),
                                                        "finish_reason",
                                                        "tool_calls"))))
                        + frame(
                                Map.of(
                                        "choices",
                                        List.of(),
                                        "usage",
                                        Map.of("prompt_tokens", 12, "completion_tokens", 34)))
                        + "data: [DONE]\n\n";
        assertTrue(bytes(body).length < 262144);
        try (var upstream = new Upstream(Flux.just(bytes(body)))) {
            var specs =
                    List.of(
                            new Models.ToolSpec(
                                    "function",
                                    new Models.FunctionSpec(
                                            "lookup",
                                            "Lookup",
                                            JSON.createObjectNode().put("type", "object"))));
            var chunks =
                    new CompatibleModels(upstream.settings(262144), JSON)
                            .chat(MESSAGES, specs)
                            .collectList()
                            .block(Duration.ofSeconds(4));
            assertNotNull(chunks);
            assertEquals(1, chunks.size());
            assertEquals(4, chunks.getFirst().calls().size());
            for (var call : chunks.getFirst().calls())
                assertEquals(arguments, call.function().arguments());
        }
    }

    @Test
    void tighteningChatFramesDoesNotChangeTheAsrResponseBudget() {
        try (var upstream = new Upstream(Flux.empty())) {
            assertEquals(
                    "transcribed",
                    new CompatibleModels(upstream.settings(16384), JSON)
                            .transcribe(new byte[] {0, 0})
                            .block(Duration.ofSeconds(4)));
        }
    }
}
