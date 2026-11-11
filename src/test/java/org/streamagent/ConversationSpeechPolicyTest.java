package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.conversation.SpeechPolicy;
import org.streamagent.domain.model.*;
import org.streamagent.worker.model.*;

import reactor.core.publisher.*;

import java.util.*;
import java.util.concurrent.atomic.*;

class ConversationSpeechPolicyTest {
    static ExecutionSelection.ModelBinding binding(String model) {
        return new ExecutionSelection.ModelBinding(model, 1, model, true, "media", model);
    }

    static SpeechPolicy policy(SpeechPolicy.Output output, int seconds) {
        return new SpeechPolicy(
                "voice",
                "1",
                output,
                null,
                output == SpeechPolicy.Output.TEXT ? null : binding("tts"),
                "alloy",
                1,
                16000,
                24000,
                30,
                seconds,
                5,
                5,
                20);
    }

    @Test
    void explicitVoiceOverridesTaskCompatibilityAndSurvivesReactiveThreadHop() {
        var calls = new AtomicInteger();
        Models models =
                new Models() {
                    public Flux<String> chat(List<Message> m) {
                        return Flux.empty();
                    }

                    public Mono<String> transcribe(byte[] p) {
                        return Mono.empty();
                    }

                    public Flux<byte[]> synthesize(String text) {
                        calls.incrementAndGet();
                        return Flux.just(new byte[4800]);
                    }

                    public String mode() {
                        return "fake";
                    }
                };
        ModelPipeline spoken;
        ExecutionSelection.enter(new ExecutionSelection(null, null));
        SpeechPolicy.enter(policy(SpeechPolicy.Output.TEXT_AND_AUDIO, 120));
        try {
            spoken = new ModelPipeline(models);
        } finally {
            SpeechPolicy.clear();
            ExecutionSelection.clear();
        }
        var events = spoken.output(Flux.just("Hello。"), (step, state) -> {}).collectList().block();
        assertEquals(1, calls.get());
        assertTrue(events.stream().anyMatch(e -> e.getType().equals("audio.chunk")));
        SpeechPolicy.enter(policy(SpeechPolicy.Output.TEXT, 120));
        ModelPipeline text;
        try {
            text = new ModelPipeline(models);
        } finally {
            SpeechPolicy.clear();
        }
        text.output(Flux.just("{\"answer\":\"preview\"}"), (step, state) -> {}).blockLast();
        assertEquals(1, calls.get());
        SpeechPolicy.enter(policy(SpeechPolicy.Output.AUDIO, 120));
        ModelPipeline audio;
        try {
            audio = new ModelPipeline(models);
        } finally {
            SpeechPolicy.clear();
        }
        var internal =
                audio.output(Flux.just("Only audio。"), (step, state) -> {}).collectList().block();
        assertTrue(
                internal.stream()
                        .anyMatch(
                                e ->
                                        e.getType().equals("text.delta")
                                                && e.getText().equals("Only audio。")));
        assertTrue(internal.stream().anyMatch(e -> e.getType().equals("audio.chunk")));
    }

    @Test
    void formatAndOutputLimitsAreEnforcedAcrossSentences() {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SpeechPolicy(
                                "voice",
                                "1",
                                SpeechPolicy.Output.TEXT,
                                null,
                                null,
                                "alloy",
                                1,
                                48000,
                                24000,
                                30,
                                120,
                                5,
                                5,
                                20));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new SpeechPolicy(
                                "voice",
                                "1",
                                SpeechPolicy.Output.AUDIO,
                                null,
                                null,
                                "alloy",
                                1,
                                16000,
                                24000,
                                30,
                                120,
                                5,
                                5,
                                20));
        Models models =
                new Models() {
                    public Flux<String> chat(List<Message> m) {
                        return Flux.empty();
                    }

                    public Mono<String> transcribe(byte[] p) {
                        return Mono.empty();
                    }

                    public Flux<byte[]> synthesize(String text) {
                        return Flux.just(new byte[48000]);
                    }

                    public String mode() {
                        return "fake";
                    }
                };
        SpeechPolicy.enter(policy(SpeechPolicy.Output.TEXT_AND_AUDIO, 1));
        ModelPipeline pipeline;
        try {
            pipeline = new ModelPipeline(models);
        } finally {
            SpeechPolicy.clear();
        }
        pipeline.output(Flux.just("First。"), (step, state) -> {}).blockLast();
        assertThrows(
                IllegalStateException.class,
                () -> pipeline.output(Flux.just("Second。"), (step, state) -> {}).blockLast());
    }

    @Test
    void mediaRequestsUseFrozenRouteVoiceSpeedAndKeepFallbackUnused() throws Exception {
        var speechBody = new AtomicReference<String>();
        var auth = new AtomicReference<String>();
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/audio/speech",
                exchange -> {
                    speechBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8));
                    auth.set(exchange.getRequestHeaders().getFirst("Authorization"));
                    exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
                    exchange.sendResponseHeaders(200, 4800);
                    exchange.getResponseBody().write(new byte[4800]);
                    exchange.close();
                });
        server.createContext(
                "/v1/audio/transcriptions",
                exchange -> {
                    exchange.getRequestBody().readAllBytes();
                    byte[] body = "{\"text\":\"recognized\"}".getBytes();
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, body.length);
                    exchange.getResponseBody().write(body);
                    exchange.close();
                });
        server.start();
        try {
            var settings = new ModelSettings();
            settings.setTtsEnabled(true);
            var route = new ModelSettings.Route();
            route.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            route.setApiKey("media-test-secret");
            settings.getRoutes().put("media", route);
            var fallback = org.mockito.Mockito.mock(Models.class);
            var routing =
                    new RoutingModels(
                            fallback,
                            settings,
                            new com.fasterxml.jackson.databind.ObjectMapper(),
                            null);
            var policy =
                    new SpeechPolicy(
                            "voice",
                            "1",
                            SpeechPolicy.Output.TEXT_AND_AUDIO,
                            binding("asr"),
                            binding("tts"),
                            "nova",
                            1.25,
                            16000,
                            24000,
                            30,
                            120,
                            5,
                            5,
                            20);
            var selected = routing.forSpeech(policy);
            assertEquals(
                    "recognized",
                    selected.transcribe(new byte[320]).block(java.time.Duration.ofSeconds(5)));
            assertEquals(
                    4800,
                    selected.synthesize("hello")
                            .map(a -> a.length)
                            .reduce(0, Integer::sum)
                            .block(java.time.Duration.ofSeconds(5)));
            var body = new com.fasterxml.jackson.databind.ObjectMapper().readTree(speechBody.get());
            assertEquals("tts", body.path("model").asText());
            assertEquals("nova", body.path("voice").asText());
            assertEquals(1.25, body.path("speed").asDouble());
            assertEquals("Bearer media-test-secret", auth.get());
            org.mockito.Mockito.verifyNoInteractions(fallback);
        } finally {
            server.stop(0);
        }
    }
}
