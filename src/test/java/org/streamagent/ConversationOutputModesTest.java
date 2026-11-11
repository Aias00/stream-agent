package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.ApiTaskEvents;
import org.streamagent.domain.access.ConversationEvents;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.conversation.Conversations;
import org.streamagent.domain.conversation.SpeechPolicy;
import org.streamagent.domain.execution.AgentRuntime;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.ApiEventNotifications;
import org.streamagent.infrastructure.output.AudioBlobs;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

class ConversationOutputModesTest {
    @TempDir Path audioRoot;

    @ParameterizedTest
    @EnumSource(SpeechPolicy.Output.class)
    void workerPreservesAnswerAndHistoryWhilePublicOutputRespectsMode(SpeechPolicy.Output mode)
            throws Exception {
        try (var f = new ApplicationConversationsTest.Fixture();
                var notifications = new ApiEventNotifications()) {
            var meters = new SimpleMeterRegistry();
            var telemetry = new ExecutionTelemetry(io.micrometer.tracing.Tracer.NOOP, meters);
            var policy = publishSpeech(f, mode);
            f.conversations.publish(
                    new Conversations.Publication(
                            "output-modes",
                            "1",
                            "conversation",
                            null,
                            null,
                            policy.id(),
                            policy.version(),
                            3600),
                    f.agents.get("conversation").revision(),
                    "test");
            f.conversations.grant("alpha", "output-modes", "1", true, "test");

            var seen = new CopyOnWriteArrayList<List<Models.Message>>();
            var synthesized = new AtomicInteger();
            String answer = "Remembered tea。";
            Models models =
                    new Models() {
                        public Flux<String> chat(List<Message> messages) {
                            seen.add(List.copyOf(messages));
                            return Flux.just("Remembered ", "tea。");
                        }

                        public Mono<String> transcribe(byte[] pcm) {
                            return Mono.just("Remember tea");
                        }

                        public Flux<byte[]> synthesize(String text) {
                            synthesized.incrementAndGet();
                            return Flux.just(new byte[4800]);
                        }

                        public String mode() {
                            return "fake";
                        }
                    };
            var context =
                    new ContextService(
                            null,
                            null,
                            f.base.store,
                            f.base.db,
                            telemetry,
                            false,
                            false,
                            16000,
                            ApiPlatformTest.JSON);
            var budget = new ModelBudget(f.base.db, f.base.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "configuration", f.agents);
            ReflectionTestUtils.setField(budget, "security", f.security);
            var audio = new AudioBlobs(audioRoot.toString());
            AgentRuntime runtime =
                    new AgentRuntime() {
                        public Descriptor descriptor() {
                            return NATIVE_DESCRIPTOR;
                        }

                        public Conversation open(
                                ExecutionContext execution, List<Models.Message> messages) {
                            return new Conversation() {
                                public Flux<Models.ChatChunk> next() {
                                    return models.chat(messages)
                                            .map(text -> new Models.ChatChunk(text, List.of()));
                                }

                                public boolean continueWith(
                                        String text, List<Models.ToolCall> calls) {
                                    assertEquals(answer, text);
                                    return false;
                                }

                                public FinalTextMode finalTextMode() {
                                    return FinalTextMode.LAST_TURN;
                                }
                            };
                        }
                    };
            var worker =
                    new RunWorker(
                            f.base.store,
                            models,
                            audio,
                            10000,
                            telemetry,
                            "output-mode-worker",
                            0,
                            1,
                            context,
                            runtime,
                            budget);
            try {
                String id =
                        (String)
                                f.conversations
                                        .create(f.caller, "output-create", "output-modes", "1")
                                        .get("id");
                worker.start();
                for (int i = 0; i < 2; i++) {
                    var turn = f.turn(id, "turn-" + i, i == 0 ? "Remember tea" : "What drink?");
                    await().atMost(Duration.ofSeconds(5))
                            .untilAsserted(
                                    () -> {
                                        worker.poll();
                                        assertEquals(
                                                "COMPLETED",
                                                f.base.store.run(turn.runId()).status());
                                    });
                    assertEquals(answer, f.base.store.run(turn.runId()).output());
                    var result = f.conversations.getTurn(f.caller, id, turn.id());
                    assertEquals(policy.text(), result.containsKey("output_text"));
                    if (policy.text()) assertEquals(answer, result.get("output_text"));
                }
                assertEquals(2, seen.size());
                assertTrue(
                        seen.get(1).stream()
                                .anyMatch(
                                        m ->
                                                m.role().equals("assistant")
                                                        && m.content().equals(answer)));
                assertEquals(policy.audio() ? 2 : 0, synthesized.get());

                var source =
                        new ConversationEvents(
                                f.conversations,
                                f.base.store,
                                notifications,
                                f.governance,
                                f.base.db,
                                audio);
                var subscription = source.open(f.caller, id, null, true, 1, null);
                try {
                    var events = new ArrayList<ApiTaskEvents.Event>();
                    long cursor = 0;
                    ApiTaskEvents.Batch batch;
                    do {
                        batch = source.read(subscription, cursor);
                        assertTrue(batch.cursor() > cursor || !batch.hasMore());
                        events.addAll(batch.events());
                        cursor = batch.cursor();
                    } while (batch.hasMore());
                    assertEquals(
                            ((Number) f.conversations.view(f.caller, id).get("event_cursor"))
                                    .longValue(),
                            cursor);
                    assertEquals(
                            policy.text(),
                            events.stream().anyMatch(e -> e.type().equals("text.delta")));
                    assertEquals(
                            policy.audio(),
                            events.stream().anyMatch(e -> e.type().equals("audio.chunk")));
                    var completions =
                            events.stream()
                                    .filter(e -> e.type().equals("generation.completed"))
                                    .toList();
                    assertEquals(2, completions.size());
                    for (var event : completions) {
                        assertEquals(policy.text(), event.data().containsKey("text"));
                        if (policy.text()) assertEquals(answer, event.data().get("text"));
                    }
                    if (!policy.text())
                        assertTrue(
                                events.stream()
                                        .noneMatch(
                                                e ->
                                                        answer.equals(e.data().get("text"))
                                                                || e.data()
                                                                        .containsKey(
                                                                                "output_text")));
                } finally {
                    source.close(subscription);
                }
            } finally {
                worker.close();
                meters.close();
            }
        }
    }

    private SpeechPolicy publishSpeech(
            ApplicationConversationsTest.Fixture f, SpeechPolicy.Output mode) {
        for (Object owner : List.of(f.conversations, f.catalog)) {
            var settings = (ModelSettings) ReflectionTestUtils.getField(owner, "models");
            settings.setTtsEnabled(true);
            var route = new ModelSettings.Route();
            route.setBaseUrl("http://127.0.0.1:1/v1");
            settings.getRoutes().put("media", route);
        }
        var tts =
                f.catalog.save(
                        new ExecutionSelection.ModelBinding(
                                "output-tts", 0, "Output TTS", true, "media", "fixture-tts"),
                        "test");
        return f.conversations.publishSpeech(
                new SpeechPolicy(
                        "output-voice",
                        "1",
                        mode,
                        null,
                        mode == SpeechPolicy.Output.TEXT ? null : tts,
                        "alloy",
                        1,
                        16000,
                        24000,
                        30,
                        120,
                        5,
                        5,
                        20),
                "test");
    }
}
