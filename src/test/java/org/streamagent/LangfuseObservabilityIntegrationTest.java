package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.opentelemetry.api.common.AttributeKey;
import io.opentelemetry.context.Context;
import io.opentelemetry.sdk.trace.*;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.streamagent.domain.model.AiContentSanitizer;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.worker.model-turn-retries=0",
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:langfuse-observations;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.models.mode=compatible",
            "agent.models.chat-model=fixture-chat",
            "agent.models.asr-model=fixture-asr",
            "agent.models.tts-model=fixture-tts",
            "agent.models.tts-enabled=true",
            "agent.models.provider=fixture-provider",
            "agent.tools.enabled=true",
            "agent.tools.allowed=clock_now",
            "agent.observability.ai.content-mode=redacted",
            "agent.observability.ai.max-content-characters=256"
        })
@Import(LangfuseObservabilityIntegrationTest.Configuration.class)
class LangfuseObservabilityIntegrationTest {
    static com.sun.net.httpserver.HttpServer provider;
    static final java.util.concurrent.atomic.AtomicBoolean failChat =
            new java.util.concurrent.atomic.AtomicBoolean();
    static final java.util.concurrent.atomic.AtomicBoolean holdChat =
            new java.util.concurrent.atomic.AtomicBoolean();
    static final java.util.concurrent.atomic.AtomicBoolean toolChat =
            new java.util.concurrent.atomic.AtomicBoolean();
    static final CountDownLatch requestEntered = new CountDownLatch(1),
            releaseRequest = new CountDownLatch(1);
    static final ExecutorService providerThreads = Executors.newVirtualThreadPerTaskExecutor();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry properties) throws Exception {
        provider =
                com.sun.net.httpserver.HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        provider.setExecutor(providerThreads);
        provider.createContext(
                "/v1/chat/completions",
                exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    if (holdChat.getAndSet(false)) {
                        requestEntered.countDown();
                        try {
                            releaseRequest.await(15, TimeUnit.SECONDS);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                        } finally {
                            exchange.close();
                        }
                        return;
                    }
                    if (failChat.getAndSet(false)) {
                        byte[] error = "PRIVATE_UPSTREAM_ERROR".getBytes(StandardCharsets.UTF_8);
                        exchange.sendResponseHeaders(500, error.length);
                        try (var output = exchange.getResponseBody()) {
                            output.write(error);
                        } finally {
                            exchange.close();
                        }
                        return;
                    }
                    String response =
                            toolChat.getAndSet(false)
                                    ? "data:"
                                          + " {\"choices\":[{\"index\":0,\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"fixture_call\",\"type\":\"function\",\"function\":{\"name\":\"clock_now\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                                          + "data: [DONE]\n\n"
                                    : "data:"
                                          + " {\"choices\":[{\"index\":0,\"delta\":{\"content\":\"PRIVATE_PROVIDER_ANSWER。\"},\"finish_reason\":\"stop\"}]}\n\n"
                                          + "data:"
                                          + " {\"choices\":[],\"usage\":{\"prompt_tokens\":12,\"completion_tokens\":7}}\n\n"
                                          + "data: [DONE]\n\n";
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    byte[] bytes = response.getBytes(StandardCharsets.UTF_8);
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(bytes);
                    } finally {
                        exchange.close();
                    }
                });
        provider.createContext(
                "/v1/audio/transcriptions",
                exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    byte[] bytes =
                            "{\"text\":\"PRIVATE_TRANSCRIPT\"}".getBytes(StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, bytes.length);
                    try (var output = exchange.getResponseBody()) {
                        output.write(bytes);
                    } finally {
                        exchange.close();
                    }
                });
        provider.createContext(
                "/v1/audio/speech",
                exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, 480);
                    try (var output = exchange.getResponseBody()) {
                        output.write(new byte[480]);
                    } finally {
                        exchange.close();
                    }
                });
        provider.start();
        properties.add(
                "agent.models.base-url",
                () -> "http://127.0.0.1:" + provider.getAddress().getPort() + "/v1");
    }

    @AfterAll
    static void close() {
        releaseRequest.countDown();
        if (provider != null) provider.stop(0);
        providerThreads.shutdownNow();
    }

    @TestConfiguration
    static class Configuration {
        @Bean
        Collector collectedSpans() {
            return new Collector();
        }

        @Bean
        AiContentSanitizer contentSanitizer() {
            return (direction, content) -> "[REDACTED]";
        }
    }

    static class Collector implements SpanProcessor {
        final Queue<SpanData> spans = new ConcurrentLinkedQueue<>();

        public void onStart(Context parent, ReadWriteSpan span) {}

        public boolean isStartRequired() {
            return false;
        }

        public void onEnd(ReadableSpan span) {
            spans.add(span.toSpanData());
        }

        public boolean isEndRequired() {
            return true;
        }
    }

    @LocalServerPort int port;
    @org.springframework.beans.factory.annotation.Autowired Collector collector;

    static String attribute(SpanData span, String key) {
        return span.getAttributes().get(AttributeKey.stringKey(key));
    }

    @Test
    void chatAsrAndAsyncTtsKeepRunIdentityAndExportOnlySanitizedContent() throws Exception {
        try (var peer = new WirePeer(port)) {
            peer.audio(new byte[640]);
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(
                            () ->
                                    assertEquals(
                                            3,
                                            collector.spans.stream()
                                                    .filter(
                                                            span ->
                                                                    span.getName()
                                                                                    .equals(
                                                                                            "agent.model.request")
                                                                            && run.equals(
                                                                                    attribute(
                                                                                            span,
                                                                                            "run.id")))
                                                    .count()));
            await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                var root =
                                        collector.spans.stream()
                                                .filter(
                                                        span ->
                                                                run.equals(
                                                                                attribute(
                                                                                        span,
                                                                                        "run.id"))
                                                                        && "agent"
                                                                                .equals(
                                                                                        attribute(
                                                                                                span,
                                                                                                "langfuse.observation.type")))
                                                .findFirst()
                                                .orElseThrow();
                                assertEquals(
                                        "[REDACTED]",
                                        attribute(root, "langfuse.observation.output"));
                            });
            var generations =
                    collector.spans.stream()
                            .filter(
                                    span ->
                                            span.getName().equals("agent.model.request")
                                                    && run.equals(attribute(span, "run.id")))
                            .toList();
            assertEquals(
                    Set.of("chat", "transcription", "speech"),
                    new HashSet<>(
                            generations.stream()
                                    .map(span -> attribute(span, "gen_ai.operation.name"))
                                    .toList()));
            assertEquals(
                    1,
                    new HashSet<>(generations.stream().map(SpanData::getTraceId).toList()).size());
            for (var span : generations) {
                assertEquals("generation", attribute(span, "langfuse.observation.type"));
                assertNull(
                        attribute(span, "langfuse.observation.status_message"),
                        "Successful provider completion must not be labeled cancelled");
                assertEquals(
                        peer.credentials.path("session_id").asText(),
                        attribute(span, "session.id"));
                assertEquals("1", attribute(span, "execution.epoch"));
                assertNotNull(attribute(span, "langfuse.observation.completion_start_time"));
                assertFalse(span.getAttributes().toString().contains("PRIVATE_"));
            }
            var chat =
                    generations.stream()
                            .filter(span -> "chat".equals(attribute(span, "gen_ai.operation.name")))
                            .findFirst()
                            .orElseThrow();
            assertEquals("fixture-chat", attribute(chat, "langfuse.observation.model.name"));
            assertEquals(
                    "{\"input\":12,\"output\":7}",
                    attribute(chat, "langfuse.observation.usage_details"));
            assertEquals("[REDACTED]", attribute(chat, "langfuse.observation.input"));
            assertEquals("[REDACTED]", attribute(chat, "langfuse.observation.output"));
            assertTrue(
                    collector.spans.stream()
                            .anyMatch(
                                    span ->
                                            span.getName().equals("agent.run")
                                                    && "agent"
                                                            .equals(
                                                                    attribute(
                                                                            span,
                                                                            "langfuse.observation.type"))));
        }
    }

    @Test
    void upstreamFailureRecordsErrorWithoutExportingProviderErrorBody() throws Exception {
        try (var peer = new WirePeer(port)) {
            failChat.set(true);
            peer.text("PRIVATE_INPUT");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.failed");
            await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                var generation =
                                        collector.spans.stream()
                                                .filter(
                                                        span ->
                                                                span.getName()
                                                                                .equals(
                                                                                        "agent.model.request")
                                                                        && run.equals(
                                                                                attribute(
                                                                                        span,
                                                                                        "run.id")))
                                                .findFirst()
                                                .orElse(null);
                                assertNotNull(generation);
                                assertEquals(
                                        "ERROR",
                                        attribute(generation, "langfuse.observation.level"));
                                assertFalse(
                                        generation.getAttributes().toString().contains("PRIVATE_"));
                                assertNull(
                                        attribute(
                                                generation, "langfuse.observation.usage_details"));
                            });
        }
    }

    @org.springframework.beans.factory.annotation.Autowired
    org.streamagent.domain.security.AgentAcl agentAcl;

    @Test
    void toolTurnHasTwoGenerationsAndOneToolObservation() throws Exception {
        AgentAclTestSupport.grant(agentAcl, "default", "", "", java.util.List.of("clock_now"));
        try (var peer = new WirePeer(port)) {
            toolChat.set(true);
            peer.text("use the clock");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                assertEquals(
                                        2,
                                        collector.spans.stream()
                                                .filter(
                                                        span ->
                                                                span.getName()
                                                                                .equals(
                                                                                        "agent.model.request")
                                                                        && "chat"
                                                                                .equals(
                                                                                        attribute(
                                                                                                span,
                                                                                                "gen_ai.operation.name"))
                                                                        && run.equals(
                                                                                attribute(
                                                                                        span,
                                                                                        "run.id")))
                                                .count());
                                var tool =
                                        collector.spans.stream()
                                                .filter(
                                                        span ->
                                                                span.getName()
                                                                                .equals(
                                                                                        "agent.tool.call")
                                                                        && run.equals(
                                                                                attribute(
                                                                                        span,
                                                                                        "run.id")))
                                                .findFirst()
                                                .orElse(null);
                                assertNotNull(tool);
                                assertEquals("tool", attribute(tool, "langfuse.observation.type"));
                                assertEquals("COMPLETED", attribute(tool, "tool.status"));
                                assertNull(attribute(tool, "langfuse.observation.input"));
                                assertNull(attribute(tool, "langfuse.observation.output"));
                            });
        }
    }

    @Test
    void cancellingInFlightRequestClosesGenerationAsCancelled() throws Exception {
        try (var peer = new WirePeer(port)) {
            holdChat.set(true);
            peer.text("cancel me");
            String run = peer.await("generation.started").path("run_id").asText();
            assertTrue(requestEntered.await(5, TimeUnit.SECONDS));
            peer.interrupt(run);
            peer.await("generation.cancelled");
            await().atMost(java.time.Duration.ofSeconds(5))
                    .untilAsserted(
                            () -> {
                                var generation =
                                        collector.spans.stream()
                                                .filter(
                                                        span ->
                                                                span.getName()
                                                                                .equals(
                                                                                        "agent.model.request")
                                                                        && run.equals(
                                                                                attribute(
                                                                                        span,
                                                                                        "run.id")))
                                                .findFirst()
                                                .orElse(null);
                                assertNotNull(generation);
                                assertEquals(
                                        "WARNING",
                                        attribute(generation, "langfuse.observation.level"));
                                assertEquals(
                                        "Model request cancelled",
                                        attribute(
                                                generation, "langfuse.observation.status_message"));
                            });
        } finally {
            releaseRequest.countDown();
        }
    }
}
