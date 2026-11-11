package org.streamagent.worker.model;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.handler.codec.http.HttpHeaders;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.OutputBatching;

import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Function;

/** Real HTTP contracts: provider conversion must preserve the worker's execution boundaries. */
class ConnectModelTransportTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final Duration WAIT = Duration.ofSeconds(5);
    static final List<Models.Message> MESSAGES =
            List.of(new Models.Message("user", "fixture question"));
    static final List<Models.ToolSpec> TOOLS =
            List.of(
                    new Models.ToolSpec(
                            "function",
                            new Models.FunctionSpec(
                                    "lookup",
                                    "Read a public fixture",
                                    JSON.createObjectNode()
                                            .put("type", "object")
                                            .set(
                                                    "properties",
                                                    JSON.createObjectNode()
                                                            .set(
                                                                    "query",
                                                                    JSON.createObjectNode()
                                                                            .put(
                                                                                    "type",
                                                                                    "string"))))));

    record Request(String uri, HttpHeaders headers, JsonNode body) {}

    static final class Upstream implements AutoCloseable {
        final BlockingQueue<Request> requests = new LinkedBlockingQueue<>();
        final DisposableServer server;

        Upstream(Function<Request, Flux<String>> answer) {
            server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .handle(
                                    (request, response) ->
                                            request.receive()
                                                    .aggregate()
                                                    .asString(StandardCharsets.UTF_8)
                                                    .flatMapMany(
                                                            body -> {
                                                                try {
                                                                    var captured =
                                                                            new Request(
                                                                                    request.uri(),
                                                                                    request.requestHeaders()
                                                                                            .copy(),
                                                                                    JSON.readTree(
                                                                                            body));
                                                                    requests.add(captured);
                                                                    return response.header(
                                                                                    "Content-Type",
                                                                                    "text/event-stream")
                                                                            .sendString(
                                                                                    answer.apply(
                                                                                            captured));
                                                                } catch (Exception failure) {
                                                                    return Mono.error(failure);
                                                                }
                                                            }))
                            .bindNow();
        }

        ModelSettings settings(String protocol) {
            var result = new ModelSettings();
            result.setMode("compatible");
            result.setProtocol(protocol);
            result.setChatModel("fixture-model");
            result.setBaseUrl("http://127.0.0.1:" + server.port() + "/fixture/provider/v1");
            result.setApiKey("fixture-key");
            return result;
        }

        Request request() throws InterruptedException {
            var value = requests.poll(5, TimeUnit.SECONDS);
            assertNotNull(value, "provider received no request");
            return value;
        }

        @Override
        public void close() {
            server.disposeNow();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void nativeTextPreservesEndpointCredentialsModelAndUsage(String protocol) throws Exception {
        var observations = mock(ModelObservations.class);
        var generation = mock(ModelObservations.Generation.class);
        when(observations.capture()).thenReturn(new ModelObservations.Context("", "", 0, ""));
        when(observations.start(any(), eq("chat"), anyString(), anyString(), any(), anyMap()))
                .thenReturn(generation);
        try (var upstream =
                new Upstream(ignored -> Flux.fromIterable(textTurn(protocol, "Hello 世界")))) {
            var output =
                    new CompatibleModels(upstream.settings(protocol), JSON, observations)
                            .chat(MESSAGES)
                            .collectList()
                            .block(WAIT);
            assertNotNull(output);
            assertEquals("Hello 世界", String.join("", output));
            Request request = upstream.request();
            assertEndpointAndCredentials(protocol, request);
            assertTrue(request.body().toString().contains("fixture question"));
            if (protocol.equals("gemini")) {
                assertTrue(request.body().path("contents").isArray());
                assertEquals(
                        2048,
                        request.body().path("generationConfig").path("maxOutputTokens").asInt());
            } else {
                assertEquals("fixture-model", request.body().path("model").asText());
                assertTrue(request.body().path("stream").asBoolean());
                assertEquals(
                        2048,
                        request.body()
                                .path(
                                        protocol.equals("anthropic")
                                                ? "max_tokens"
                                                : "max_output_tokens")
                                .asInt());
            }
            verify(generation, atLeastOnce())
                    .usage(
                            argThat(
                                    value ->
                                            value != null
                                                    && value.path("prompt_tokens").asLong() == 11
                                                    && value.path("completion_tokens").asLong()
                                                            == 7));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void toolCallsStayPrivateUntilTheNativeTurnCompletes(String protocol) throws Exception {
        var release = Sinks.<Void>empty();
        var firstText = new CountDownLatch(1);
        var chunks = new CopyOnWriteArrayList<Models.ChatChunk>();
        try (var upstream =
                new Upstream(
                        ignored ->
                                Flux.fromIterable(
                                                toolPrefix(
                                                        protocol,
                                                        "before",
                                                        "call_fixture",
                                                        "{\"query\":\"public\"}"))
                                        .concatWith(
                                                release.asMono()
                                                        .thenMany(
                                                                Flux.fromIterable(
                                                                        toolEnding(
                                                                                protocol,
                                                                                "call_fixture",
                                                                                "{\"query\":\"public\"}")))))) {
            var model = new CompatibleModels(upstream.settings(protocol), JSON);
            var result =
                    model.chat(MESSAGES, TOOLS)
                            .doOnNext(
                                    chunk -> {
                                        chunks.add(chunk);
                                        if (!chunk.content().isEmpty()) firstText.countDown();
                                    })
                            .collectList()
                            .toFuture();
            try {
                assertTrue(
                        firstText.await(5, TimeUnit.SECONDS),
                        "text must arrive before provider completion");
                assertFalse(result.isDone());
                assertTrue(chunks.stream().allMatch(chunk -> chunk.calls().isEmpty()));
                var request = upstream.request();
                assertEndpointAndCredentials(protocol, request);
                assertTrue(request.body().path("tools").isArray());
                assertTrue(request.body().path("tools").toString().contains("lookup"));
                release.tryEmitEmpty();
                var complete = result.get(5, TimeUnit.SECONDS);
                var calls = complete.stream().flatMap(chunk -> chunk.calls().stream()).toList();
                assertEquals(1, calls.size());
                assertEquals("call_fixture", calls.getFirst().id());
                assertEquals("lookup", calls.getFirst().function().name());
                assertEquals(
                        JSON.readTree("{\"query\":\"public\"}"),
                        JSON.readTree(calls.getFirst().function().arguments()));
                assertEquals(
                        "before",
                        complete.stream()
                                .map(Models.ChatChunk::content)
                                .reduce("", String::concat));
            } finally {
                release.tryEmitEmpty();
                result.cancel(true);
            }
        }
    }

    @ParameterizedTest
    @CsvSource({
        "openai-responses,eof",
        "openai-responses,failed",
        "openai-responses,incomplete",
        "anthropic,eof",
        "anthropic,max_tokens",
        "gemini,eof",
        "gemini,MAX_TOKENS",
        "gemini,SAFETY"
    })
    void missingOrUnsuccessfulNativeTerminalCannotComplete(String protocol, String failure) {
        var emitted = new CopyOnWriteArrayList<Models.ChatChunk>();
        try (var upstream =
                new Upstream(ignored -> Flux.fromIterable(failedTurn(protocol, failure)))) {
            var model = new CompatibleModels(upstream.settings(protocol), JSON);
            assertThrows(
                    RuntimeException.class,
                    () ->
                            model.chat(MESSAGES, TOOLS)
                                    .doOnNext(emitted::add)
                                    .collectList()
                                    .block(WAIT));
            assertTrue(
                    emitted.stream().allMatch(chunk -> chunk.calls().isEmpty()),
                    "failed turns must not emit executable tools");
        }
    }

    @ParameterizedTest
    @CsvSource({
        "openai-responses,failed",
        "openai-responses,incomplete",
        "anthropic,max_tokens",
        "gemini,MAX_TOKENS"
    })
    void failedNativeTerminalStillReportsItsActualUsage(String protocol, String failure) {
        var observations = mock(ModelObservations.class);
        var generation = mock(ModelObservations.Generation.class);
        when(observations.capture()).thenReturn(new ModelObservations.Context("", "", 0, ""));
        when(observations.start(any(), eq("chat"), anyString(), anyString(), any(), anyMap()))
                .thenReturn(generation);
        try (var upstream =
                new Upstream(ignored -> Flux.fromIterable(failedTurn(protocol, failure)))) {
            var emitted = new CopyOnWriteArrayList<Models.ChatChunk>();
            assertThrows(
                    RuntimeException.class,
                    () ->
                            new CompatibleModels(upstream.settings(protocol), JSON, observations)
                                    .chat(MESSAGES, TOOLS)
                                    .doOnNext(emitted::add)
                                    .collectList()
                                    .block(WAIT));
            assertTrue(emitted.stream().allMatch(chunk -> chunk.calls().isEmpty()));
            verify(generation, atLeastOnce())
                    .usage(
                            argThat(
                                    value ->
                                            value != null
                                                    && value.path("prompt_tokens").asLong() == 11
                                                    && value.path("completion_tokens").asLong()
                                                            == 7));
            verify(generation).error(any(Throwable.class));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"missing", "in_progress", "incomplete"})
    void responsesFinalOutputMustConfirmEveryStreamedTool(String finalStatus) {
        String terminal =
                finalStatus.equals("missing")
                        ? responsesTerminal("completed")
                        : responsesTerminal(
                                "completed",
                                List.of(
                                        finalTool(
                                                "call_fixture",
                                                "{\"query\":\"public\"}",
                                                finalStatus)));
        try (var upstream =
                new Upstream(
                        ignored ->
                                Flux.concat(
                                        Flux.fromIterable(
                                                toolPrefix(
                                                        "openai-responses",
                                                        "before",
                                                        "call_fixture",
                                                        "{\"query\":\"public\"}")),
                                        Flux.just(terminal)))) {
            var emitted = new CopyOnWriteArrayList<Models.ChatChunk>();
            assertThrows(
                    RuntimeException.class,
                    () ->
                            new CompatibleModels(upstream.settings("openai-responses"), JSON)
                                    .chat(MESSAGES, TOOLS)
                                    .doOnNext(emitted::add)
                                    .collectList()
                                    .block(WAIT));
            assertTrue(
                    emitted.stream().allMatch(chunk -> chunk.calls().isEmpty()),
                    "contradictory final output must not release tools");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic"})
    void successfulTerminalCannotMakeTruncatedToolJsonExecutable(String protocol) {
        try (var upstream =
                new Upstream(
                        ignored ->
                                Flux.concat(
                                        Flux.fromIterable(
                                                toolPrefix(protocol, "", "call_bad", "{")),
                                        Flux.fromIterable(
                                                toolEnding(protocol, "call_bad", "{"))))) {
            var chunks = new CopyOnWriteArrayList<Models.ChatChunk>();
            assertThrows(
                    RuntimeException.class,
                    () ->
                            new CompatibleModels(upstream.settings(protocol), JSON)
                                    .chat(MESSAGES, TOOLS)
                                    .doOnNext(chunks::add)
                                    .collectList()
                                    .block(WAIT));
            assertTrue(chunks.stream().allMatch(chunk -> chunk.calls().isEmpty()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void unsupportedThinkingIsRejectedInsteadOfBecomingVisibleHistory(String protocol) {
        String frame =
                switch (protocol) {
                    case "openai-responses" ->
                            event(
                                    "response.reasoning_summary_text.delta",
                                    Map.of("delta", "private thought"));
                    case "anthropic" ->
                            event(
                                    "content_block_start",
                                    Map.of(
                                            "index",
                                            0,
                                            "content_block",
                                            Map.of(
                                                    "type",
                                                    "thinking",
                                                    "thinking",
                                                    "",
                                                    "signature",
                                                    "native-signature")));
                    case "gemini" ->
                            data(
                                    Map.of(
                                            "candidates",
                                            List.of(
                                                    Map.of(
                                                            "index",
                                                            0,
                                                            "content",
                                                            Map.of(
                                                                    "role",
                                                                    "model",
                                                                    "parts",
                                                                    List.of(
                                                                            Map.of(
                                                                                    "text",
                                                                                    "private"
                                                                                        + " thought",
                                                                                    "thought",
                                                                                    true,
                                                                                    "thoughtSignature",
                                                                                    "native-signature")))))));
                    default -> throw new AssertionError(protocol);
                };
        // A thinking block is otherwise a valid first Anthropic block; do not make
        // this test pass merely because a previous text block remained open.
        var prefix = protocol.equals("anthropic") ? start(protocol).subList(0, 1) : start(protocol);
        try (var upstream =
                new Upstream(
                        ignored ->
                                Flux.concat(
                                        Flux.fromIterable(prefix),
                                        Flux.just(frame),
                                        Flux.fromIterable(textEnding(protocol))))) {
            var text = new CopyOnWriteArrayList<String>();
            assertThrows(
                    RuntimeException.class,
                    () ->
                            new CompatibleModels(upstream.settings(protocol), JSON)
                                    .chat(MESSAGES)
                                    .doOnNext(text::add)
                                    .collectList()
                                    .block(WAIT));
            assertFalse(String.join("", text).contains("private thought"));
        }
    }

    @ParameterizedTest
    @CsvSource({
        "openai-responses,bytes",
        "anthropic,bytes",
        "gemini,bytes",
        "openai-responses,events",
        "anthropic,events",
        "gemini,events"
    })
    void aggregateWireBudgetCancelsTheHttpResponse(String protocol, String budget)
            throws Exception {
        var cancelled = new CountDownLatch(1);
        // Comments are legitimate frames, but still consume wire and event resources.
        String comment = ": " + (budget.equals("bytes") ? "中".repeat(3000) : "heartbeat") + "\n\n";
        var body =
                Flux.concat(Flux.range(0, 24).map(ignored -> comment), Flux.<String>never())
                        .doOnCancel(cancelled::countDown);
        try (var upstream = new Upstream(ignored -> body)) {
            var settings = upstream.settings(protocol);
            settings.setMaxSseEventBytes(16384);
            if (budget.equals("bytes")) settings.setMaxStreamBytes(16384);
            else settings.setMaxStreamEvents(16);
            var failure =
                    assertThrows(
                            RuntimeException.class,
                            () ->
                                    new CompatibleModels(settings, JSON)
                                            .chat(MESSAGES)
                                            .collectList()
                                            .block(WAIT));
            assertFalse(
                    hasCause(failure, java.util.concurrent.TimeoutException.class),
                    "budget must reject without waiting for an idle timeout");
            assertTrue(
                    cancelled.await(3, TimeUnit.SECONDS),
                    "budget rejection must cancel the actual HTTP body");
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void twoSubscriptionsToOnePublisherHaveIndependentConversionState(String protocol) {
        var sequence = new AtomicInteger();
        try (var upstream =
                new Upstream(
                        ignored -> {
                            int id = sequence.incrementAndGet();
                            var frames =
                                    new ArrayList<>(
                                            toolPrefix(
                                                    protocol,
                                                    "answer-" + id,
                                                    "call_" + id,
                                                    "{\"query\":\"" + id + "\"}"));
                            frames.addAll(
                                    toolEnding(
                                            protocol, "call_" + id, "{\"query\":\"" + id + "\"}"));
                            return Flux.fromIterable(frames).delayElements(Duration.ofMillis(2));
                        })) {
            var publisher =
                    new CompatibleModels(upstream.settings(protocol), JSON).chat(MESSAGES, TOOLS);
            var results = Mono.zip(publisher.collectList(), publisher.collectList()).block(WAIT);
            assertNotNull(results);
            assertEquals(2, sequence.get());
            var seen = new java.util.HashSet<String>();
            for (var chunks : List.of(results.getT1(), results.getT2())) {
                String text =
                        chunks.stream().map(Models.ChatChunk::content).reduce("", String::concat);
                var calls = chunks.stream().flatMap(chunk -> chunk.calls().stream()).toList();
                assertEquals(1, calls.size());
                String id = calls.getFirst().id().substring("call_".length());
                assertEquals("answer-" + id, text);
                assertEquals("{\"query\":\"" + id + "\"}", calls.getFirst().function().arguments());
                seen.add(id);
            }
            assertEquals(java.util.Set.of("1", "2"), seen);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"openai-responses", "anthropic", "gemini"})
    void slowNativeConsumerHasFinitePrefetchAndCancelsItsSocket(String protocol) throws Exception {
        var cancelled = new CountDownLatch(1);
        var received = new AtomicInteger();
        var decoded = new AtomicInteger();
        var first = new CountDownLatch(1);
        var body =
                Flux.concat(
                                Flux.fromIterable(start(protocol)),
                                Flux.interval(Duration.ofMillis(1))
                                        .take(10000)
                                        .map(ignored -> textDelta(protocol, "x")))
                        .doOnCancel(cancelled::countDown);
        try (var upstream = new Upstream(ignored -> body)) {
            var model = new CompatibleModels(upstream.settings(protocol), JSON);
            var output =
                    OutputBatching.apply(
                            new ModelPipeline(model)
                                    .output(
                                            model.chat(MESSAGES)
                                                    .doOnNext(ignored -> decoded.incrementAndGet()),
                                            (step, state) -> {}),
                            ignored -> {});
            var subscriber =
                    new BaseSubscriber<ServerEvent>() {
                        @Override
                        protected void hookOnSubscribe(
                                org.reactivestreams.Subscription subscription) {
                            request(1);
                        }

                        @Override
                        protected void hookOnNext(ServerEvent event) {
                            received.incrementAndGet();
                            first.countDown();
                        }
                    };
            try {
                output.subscribe(subscriber);
                assertTrue(first.await(5, TimeUnit.SECONDS));
                Thread.sleep(250); // Give network input time to outrun a consumer with no further
                // demand.
                assertEquals(1, received.get());
                assertTrue(
                        decoded.get() >= 1 && decoded.get() <= 128,
                        "decoder must not drain the whole provider stream");
                subscriber.cancel();
                assertTrue(
                        cancelled.await(3, TimeUnit.SECONDS),
                        "downstream cancellation must cancel HTTP upstream");
                int stopped = decoded.get();
                Thread.sleep(40);
                assertEquals(stopped, decoded.get());
            } finally {
                subscriber.cancel();
            }
        }
    }

    @Test
    void explicitDeepSeekProfileDisablesThinkingWithoutChangingChatAuthentication()
            throws Exception {
        try (var upstream =
                new Upstream(
                        ignored ->
                                Flux.just(
                                        data(
                                                Map.of(
                                                        "choices",
                                                        List.of(
                                                                Map.of(
                                                                        "index",
                                                                        0,
                                                                        "delta",
                                                                        Map.of("content", "answer"),
                                                                        "finish_reason",
                                                                        "stop")))),
                                        "data: [DONE]\n\n"))) {
            var settings = upstream.settings("openai-chat");
            settings.setProviderProfile("deepseek-chat");
            assertEquals(
                    List.of("answer"),
                    new CompatibleModels(settings, JSON).chat(MESSAGES).collectList().block(WAIT));
            var request = upstream.request();
            assertEquals("/fixture/provider/v1/chat/completions", request.uri());
            assertEquals("Bearer fixture-key", request.headers().get("Authorization"));
            assertEquals("fixture-model", request.body().path("model").asText());
            assertEquals("disabled", request.body().path("thinking").path("type").asText());
            assertEquals("none", request.body().path("reasoning_effort").asText());
            assertEquals(2048, request.body().path("max_tokens").asInt());
        }
    }

    @Test
    void geminiModelIsOneEncodedPathSegmentAndKeepsTheConfiguredBasePrefix() throws Exception {
        try (var upstream =
                new Upstream(ignored -> Flux.fromIterable(textTurn("gemini", "answer")))) {
            var settings = upstream.settings("gemini");
            settings.setChatModel("vendor/model");
            assertEquals(
                    List.of("answer"),
                    new CompatibleModels(settings, JSON).chat(MESSAGES).collectList().block(WAIT));
            assertEquals(
                    "/fixture/provider/v1/models/vendor%2Fmodel:streamGenerateContent?alt=sse",
                    upstream.request().uri());
        }
    }

    static void assertEndpointAndCredentials(String protocol, Request request) {
        String suffix =
                switch (protocol) {
                    case "openai-responses" -> "/responses";
                    case "anthropic" -> "/messages";
                    case "gemini" -> "/models/fixture-model:streamGenerateContent?alt=sse";
                    default -> throw new AssertionError(protocol);
                };
        assertEquals("/fixture/provider/v1" + suffix, request.uri());
        switch (protocol) {
            case "openai-responses" ->
                    assertEquals("Bearer fixture-key", request.headers().get("Authorization"));
            case "anthropic" -> {
                assertEquals("fixture-key", request.headers().get("x-api-key"));
                assertEquals("2023-06-01", request.headers().get("anthropic-version"));
                assertNull(request.headers().get("Authorization"));
            }
            case "gemini" -> {
                assertEquals("fixture-key", request.headers().get("x-goog-api-key"));
                assertNull(request.headers().get("Authorization"));
            }
        }
    }

    static List<String> start(String protocol) {
        return protocol.equals("anthropic")
                ? List.of(
                        event(
                                "message_start",
                                Map.of(
                                        "message",
                                        Map.of(
                                                "id",
                                                "msg_fixture",
                                                "type",
                                                "message",
                                                "role",
                                                "assistant",
                                                "model",
                                                "fixture-model",
                                                "content",
                                                List.of(),
                                                "usage",
                                                Map.of("input_tokens", 11, "output_tokens", 0)))),
                        event(
                                "content_block_start",
                                Map.of(
                                        "index",
                                        0,
                                        "content_block",
                                        Map.of("type", "text", "text", ""))))
                : List.of();
    }

    static String textDelta(String protocol, String text) {
        return switch (protocol) {
            case "openai-responses" ->
                    event(
                            "response.output_text.delta",
                            Map.of(
                                    "item_id",
                                    "msg_fixture",
                                    "output_index",
                                    0,
                                    "content_index",
                                    0,
                                    "delta",
                                    text));
            case "anthropic" ->
                    event(
                            "content_block_delta",
                            Map.of(
                                    "index",
                                    0,
                                    "delta",
                                    Map.of("type", "text_delta", "text", text)));
            case "gemini" ->
                    data(
                            Map.of(
                                    "candidates",
                                    List.of(
                                            Map.of(
                                                    "index",
                                                    0,
                                                    "content",
                                                    Map.of(
                                                            "role",
                                                            "model",
                                                            "parts",
                                                            List.of(Map.of("text", text)))))));
            default -> throw new AssertionError(protocol);
        };
    }

    static List<String> textEnding(String protocol) {
        return switch (protocol) {
            case "openai-responses" -> List.of(responsesTerminal("completed"));
            case "anthropic" ->
                    List.of(
                            event("content_block_stop", Map.of("index", 0)),
                            event(
                                    "message_delta",
                                    Map.of(
                                            "delta",
                                            Map.of("stop_reason", "end_turn"),
                                            "usage",
                                            Map.of("output_tokens", 7))),
                            event("message_stop", Map.of()));
            case "gemini" -> List.of(geminiTerminal("STOP"));
            default -> throw new AssertionError(protocol);
        };
    }

    static List<String> textTurn(String protocol, String text) {
        var result = new ArrayList<>(start(protocol));
        result.add(textDelta(protocol, text));
        result.addAll(textEnding(protocol));
        return result;
    }

    static List<String> toolPrefix(String protocol, String text, String id, String arguments) {
        var frames = new ArrayList<>(start(protocol));
        if (!text.isEmpty()) frames.add(textDelta(protocol, text));
        switch (protocol) {
            case "openai-responses" -> {
                frames.add(
                        event(
                                "response.output_item.added",
                                Map.of(
                                        "output_index",
                                        1,
                                        "item",
                                        Map.of(
                                                "type",
                                                "function_call",
                                                "id",
                                                "fc_fixture",
                                                "call_id",
                                                id,
                                                "name",
                                                "lookup",
                                                "arguments",
                                                ""))));
                int split = arguments.length() / 2;
                frames.add(
                        event(
                                "response.function_call_arguments.delta",
                                Map.of(
                                        "item_id",
                                        "fc_fixture",
                                        "output_index",
                                        1,
                                        "delta",
                                        arguments.substring(0, split))));
                frames.add(
                        event(
                                "response.function_call_arguments.delta",
                                Map.of(
                                        "item_id",
                                        "fc_fixture",
                                        "output_index",
                                        1,
                                        "delta",
                                        arguments.substring(split))));
                frames.add(
                        event(
                                "response.function_call_arguments.done",
                                Map.of(
                                        "item_id",
                                        "fc_fixture",
                                        "output_index",
                                        1,
                                        "arguments",
                                        arguments)));
            }
            case "anthropic" -> {
                frames.add(event("content_block_stop", Map.of("index", 0)));
                frames.add(
                        event(
                                "content_block_start",
                                Map.of(
                                        "index",
                                        1,
                                        "content_block",
                                        Map.of(
                                                "type",
                                                "tool_use",
                                                "id",
                                                id,
                                                "name",
                                                "lookup",
                                                "input",
                                                Map.of()))));
                int split = arguments.length() / 2;
                frames.add(
                        event(
                                "content_block_delta",
                                Map.of(
                                        "index",
                                        1,
                                        "delta",
                                        Map.of(
                                                "type",
                                                "input_json_delta",
                                                "partial_json",
                                                arguments.substring(0, split)))));
                frames.add(
                        event(
                                "content_block_delta",
                                Map.of(
                                        "index",
                                        1,
                                        "delta",
                                        Map.of(
                                                "type",
                                                "input_json_delta",
                                                "partial_json",
                                                arguments.substring(split)))));
                frames.add(event("content_block_stop", Map.of("index", 1)));
            }
            case "gemini" -> {
                try {
                    frames.add(
                            data(
                                    Map.of(
                                            "candidates",
                                            List.of(
                                                    Map.of(
                                                            "index",
                                                            0,
                                                            "content",
                                                            Map.of(
                                                                    "role",
                                                                    "model",
                                                                    "parts",
                                                                    List.of(
                                                                            Map.of(
                                                                                    "functionCall",
                                                                                    Map.of(
                                                                                            "id",
                                                                                            id,
                                                                                            "name",
                                                                                            "lookup",
                                                                                            "args",
                                                                                            JSON
                                                                                                    .readTree(
                                                                                                            arguments))))))))));
                } catch (Exception failure) {
                    throw new IllegalArgumentException(failure);
                }
            }
        }
        return frames;
    }

    static List<String> toolEnding(String protocol, String callId, String arguments) {
        return switch (protocol) {
            case "openai-responses" ->
                    List.of(
                            responsesTerminal(
                                    "completed",
                                    List.of(finalTool(callId, arguments, "completed"))));
            case "anthropic" ->
                    List.of(
                            event(
                                    "message_delta",
                                    Map.of(
                                            "delta",
                                            Map.of("stop_reason", "tool_use"),
                                            "usage",
                                            Map.of("output_tokens", 7))),
                            event("message_stop", Map.of()));
            case "gemini" -> List.of(geminiTerminal("STOP"));
            default -> throw new AssertionError(protocol);
        };
    }

    static List<String> failedTurn(String protocol, String failure) {
        var frames = new ArrayList<>(start(protocol));
        frames.add(textDelta(protocol, "partial"));
        if (failure.equals("eof")) return frames;
        switch (protocol) {
            case "openai-responses" -> frames.add(responsesTerminal(failure));
            case "anthropic" -> {
                frames.add(event("content_block_stop", Map.of("index", 0)));
                frames.add(
                        event(
                                "message_delta",
                                Map.of(
                                        "delta",
                                        Map.of("stop_reason", failure),
                                        "usage",
                                        Map.of("output_tokens", 7))));
                frames.add(event("message_stop", Map.of()));
            }
            case "gemini" -> frames.add(geminiTerminal(failure));
        }
        return frames;
    }

    static String responsesTerminal(String status) {
        return responsesTerminal(status, List.of());
    }

    static Map<String, Object> finalTool(String id, String arguments, String status) {
        return Map.of(
                "type",
                "function_call",
                "id",
                "fc_fixture",
                "call_id",
                id,
                "name",
                "lookup",
                "arguments",
                arguments,
                "status",
                status);
    }

    static String responsesTerminal(String status, List<?> output) {
        var response = JSON.createObjectNode().put("id", "resp_fixture").put("status", status);
        response.set("output", JSON.valueToTree(output));
        response.set("usage", JSON.valueToTree(Map.of("input_tokens", 11, "output_tokens", 7)));
        if (status.equals("failed"))
            response.set(
                    "error",
                    JSON.valueToTree(Map.of("code", "server_error", "message", "fixture failure")));
        if (status.equals("incomplete"))
            response.set(
                    "incomplete_details", JSON.valueToTree(Map.of("reason", "max_output_tokens")));
        return event("response." + status, Map.of("response", response));
    }

    static String geminiTerminal(String reason) {
        return data(
                Map.of(
                        "candidates",
                        List.of(
                                Map.of(
                                        "index",
                                        0,
                                        "content",
                                        Map.of("role", "model", "parts", List.of()),
                                        "finishReason",
                                        reason)),
                        "usageMetadata",
                        Map.of(
                                "promptTokenCount",
                                11,
                                "candidatesTokenCount",
                                7,
                                "totalTokenCount",
                                18)));
    }

    static String event(String name, Map<String, ?> fields) {
        var value = JSON.createObjectNode().put("type", name);
        fields.forEach((key, item) -> value.set(key, JSON.valueToTree(item)));
        return "event: " + name + "\n" + data(value);
    }

    static String data(Object value) {
        try {
            return "data: " + JSON.writeValueAsString(value) + "\n\n";
        } catch (Exception failure) {
            throw new IllegalArgumentException(failure);
        }
    }

    static boolean hasCause(Throwable failure, Class<? extends Throwable> type) {
        for (var current = failure; current != null; current = current.getCause())
            if (type.isInstance(current)) return true;
        return false;
    }
}
