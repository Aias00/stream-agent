package org.streamagent.worker.model;

import com.google.protobuf.ByteString;

import org.streamagent.domain.model.Models;
import org.streamagent.proto.ServerEvent;

import reactor.core.publisher.*;

import java.util.*;

public final class ModelPipeline {
    private final Models models;
    private final boolean speechEnabled;
    private final long maxAudioBytes;
    // One pipeline per run; audio sequence and answer limits span tool/model turns.
    private final int[] segment = {0};
    private final long[] audioBytes = {0};
    private int characters;

    public ModelPipeline(Models models) {
        var policy = org.streamagent.domain.conversation.SpeechPolicy.current();
        this.models = policy == null ? models : models.forSpeech(policy);
        // Compatibility only: legacy native sessions retain voice, published Tasks retain text.
        var selection = org.streamagent.domain.model.ExecutionSelection.current();
        this.speechEnabled =
                policy == null ? selection == null || selection.nativeChat() : policy.audio();
        this.maxAudioBytes = 48000L * (policy == null ? 120 : policy.maxOutputSeconds());
    }

    public Flux<ServerEvent> output(
            Flux<String> text, java.util.function.BiConsumer<String, String> progress) {
        StringBuilder pending = new StringBuilder();
        return text.publishOn(reactor.core.scheduler.Schedulers.boundedElastic(), 1)
                .doOnComplete(() -> progress.accept("LLM", "COMPLETED"))
                .concatMap(
                        delta -> {
                            if (delta.length() > 16384)
                                return Flux.error(
                                        new IllegalStateException("oversized text delta"));
                            pending.append(delta);
                            if (pending.length() > 32000)
                                return Flux.error(
                                        new IllegalStateException("text segment too long"));
                            int boundary = sentenceBoundary(pending);
                            Flux<ServerEvent> speech = Flux.empty();
                            if (boundary > 0) {
                                String sentence = pending.substring(0, boundary);
                                pending.delete(0, boundary);
                                speech = speech(sentence, segment[0]++, audioBytes, progress);
                            }
                            // Worker completion, tool continuations and history require the full
                            // answer.
                            // ConversationEvents applies the client's text/audio visibility policy.
                            return Flux.concat(
                                    Flux.just(
                                            ServerEvent.newBuilder()
                                                    .setType("text.delta")
                                                    .setText(delta)
                                                    .build()),
                                    speech);
                        },
                        1)
                .concatWith(
                        Flux.defer(
                                () ->
                                        pending.isEmpty()
                                                ? Flux.empty()
                                                : speech(
                                                        pending.toString(),
                                                        segment[0]++,
                                                        audioBytes,
                                                        progress)))
                .map(
                        event -> {
                            characters += event.getText().length();
                            if (characters > 16000)
                                throw new IllegalStateException("model answer exceeds limit");
                            return event;
                        });
    }

    int sentenceBoundary(StringBuilder text) {
        for (int i = 0; i < text.length(); i++)
            if ("。！？!?；;\n".indexOf(text.charAt(i)) >= 0) return i + 1;
        if (text.length() >= 120) {
            int end = 120;
            if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
            return end;
        }
        return 0;
    }

    Flux<ServerEvent> speech(
            String text,
            int segment,
            long[] total,
            java.util.function.BiConsumer<String, String> progress) {
        if (!speechEnabled) return Flux.empty();
        return Flux.defer(
                () -> {
                    int[] chunk = {0};
                    // Reframe arbitrary HTTP chunks to bounded, sample-aligned PCM blocks.
                    var framer = new PcmFramer();
                    boolean[] produced = {false};
                    return models.synthesize(text)
                            .publishOn(reactor.core.scheduler.Schedulers.boundedElastic(), 1)
                            .concatMap(bytes -> Flux.fromIterable(framer.accept(bytes)), 1)
                            .concatWith(
                                    Flux.defer(
                                            () ->
                                                    framer.hasRemainder()
                                                            ? Flux.error(
                                                                    new IllegalStateException(
                                                                            "unaligned PCM"
                                                                                    + " response"))
                                                            : Flux.empty()))
                            .map(
                                    bytes -> {
                                        if (!produced[0]) {
                                            produced[0] = true;
                                            progress.accept("TTS", "RUNNING");
                                        }
                                        long pts = total[0] * 1000 / 48000;
                                        total[0] += bytes.length;
                                        if (total[0] > maxAudioBytes)
                                            throw new IllegalStateException(
                                                    "speech exceeds audio limit");
                                        return ServerEvent.newBuilder()
                                                .setType("audio.chunk")
                                                .setAudio(ByteString.copyFrom(bytes))
                                                .setSegmentSeq(segment)
                                                .setChunkSeq(chunk[0]++)
                                                .setPtsMs(pts)
                                                .build();
                                    })
                            .doOnComplete(
                                    () -> {
                                        if (produced[0]) progress.accept("TTS", "COMPLETED");
                                    });
                });
    }

    static final class PcmFramer {
        int carry = -1;

        List<byte[]> accept(byte[] bytes) {
            byte[] joined = bytes;
            if (carry >= 0) {
                joined = new byte[bytes.length + 1];
                joined[0] = (byte) carry;
                System.arraycopy(bytes, 0, joined, 1, bytes.length);
                carry = -1;
            }
            int even = joined.length & ~1;
            if (even < joined.length) carry = joined[even] & 255;
            var chunks = new ArrayList<byte[]>();
            for (int i = 0; i < even; i += 4800)
                chunks.add(Arrays.copyOfRange(joined, i, Math.min(even, i + 4800)));
            return chunks;
        }

        boolean hasRemainder() {
            return carry >= 0;
        }
    }
}
