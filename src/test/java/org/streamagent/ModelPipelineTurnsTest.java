package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.Models;
import org.streamagent.worker.model.ModelPipeline;

import reactor.core.publisher.*;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

class ModelPipelineTurnsTest {
    private Models model(boolean audio) {
        return new Models() {
            public Flux<String> chat(List<Message> messages) {
                return Flux.empty();
            }

            public Mono<String> transcribe(byte[] pcm) {
                return Mono.empty();
            }

            public Flux<byte[]> synthesize(String text) {
                return audio ? Flux.just(new byte[4800]) : Flux.empty();
            }

            public String mode() {
                return "test";
            }
        };
    }

    @Test
    void emptySpeechDoesNotInventTtsWork() {
        var stages = new CopyOnWriteArrayList<String>();
        var events =
                new ModelPipeline(model(false))
                        .output(
                                Flux.just("First sentence!", "Second sentence!"),
                                (step, state) -> stages.add(step + ":" + state))
                        .collectList()
                        .block();
        assertTrue(events.stream().noneMatch(e -> !e.getAudio().isEmpty()));
        assertTrue(stages.stream().noneMatch(s -> s.startsWith("TTS:")));
        assertTrue(stages.contains("LLM:COMPLETED"));
    }

    @Test
    void actualSpeechRecordsTtsWork() {
        // LLM and TTS progress callbacks can arrive on different scheduler threads.
        var stages = new CopyOnWriteArrayList<String>();
        new ModelPipeline(model(true))
                .output(Flux.just("Hello!"), (step, state) -> stages.add(step + ":" + state))
                .blockLast();
        assertEquals(1, stages.stream().filter(s -> s.equals("TTS:RUNNING")).count());
        assertEquals(1, stages.stream().filter(s -> s.equals("TTS:COMPLETED")).count());
    }

    @Test
    void audioSequenceAndPlaybackTimeContinueAcrossToolTurns() {
        var pipeline = new ModelPipeline(model(true));
        var first =
                pipeline.output(Flux.just("Checking."), (step, state) -> {}).collectList().block();
        var second =
                pipeline.output(Flux.just("Answer."), (step, state) -> {}).collectList().block();
        var a = first.stream().filter(e -> !e.getAudio().isEmpty()).findFirst().orElseThrow();
        var b = second.stream().filter(e -> !e.getAudio().isEmpty()).findFirst().orElseThrow();
        assertEquals(0, a.getSegmentSeq());
        assertEquals(1, b.getSegmentSeq());
        assertEquals(0, a.getPtsMs());
        assertEquals(100, b.getPtsMs());
    }

    @Test
    void answerLimitAppliesToTheWholeRunAcrossToolTurns() {
        var pipeline = new ModelPipeline(model(false));
        pipeline.output(Flux.just("x".repeat(8000)), (step, state) -> {}).blockLast();
        assertThrows(
                IllegalStateException.class,
                () ->
                        pipeline.output(Flux.just("x".repeat(8001)), (step, state) -> {})
                                .blockLast());
    }
}
