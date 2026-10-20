package org.streamagent.model;

import com.google.protobuf.ByteString;
import org.streamagent.proto.ServerEvent;
import reactor.core.publisher.*;
import java.util.*;

public final class ModelPipeline {
    private final Models models;
    public ModelPipeline(Models models) { this.models = models; }
        public Flux<ServerEvent> output(List<Models.Message> messages, java.util.function.BiConsumer<String,String> progress) {
            StringBuilder pending = new StringBuilder();
            int[] segment = {0};
            long[] audioBytes = {0};
            return models.chat(messages).publishOn(reactor.core.scheduler.Schedulers.boundedElastic(), 1).doOnComplete(() -> progress.accept("LLM", "COMPLETED")).concatMap(delta -> {
                if (delta.length() > 16384) return Flux.error(new IllegalStateException("oversized text delta"));
                pending.append(delta);
                if (pending.length() > 32000) return Flux.error(new IllegalStateException("text segment too long"));
                int boundary = sentenceBoundary(pending);
                Flux<ServerEvent> speech = Flux.empty();
                if (boundary > 0) {
                    String text = pending.substring(0, boundary); pending.delete(0, boundary);
                    speech = speech(text, segment[0]++, audioBytes, progress);
                }
                return Flux.concat(Flux.just(ServerEvent.newBuilder().setType("text.delta").setText(delta).build()), speech);
            }, 1).concatWith(Flux.defer(() -> pending.isEmpty() ? Flux.empty() : speech(pending.toString(), segment[0]++, audioBytes, progress)))
                .scanWith(() -> new Counted(null, 0), (state, event) -> {
                    int count = state.characters() + event.getText().length();
                    if (count > 16000) throw new IllegalStateException("model answer exceeds limit");
                    return new Counted(event, count);
                }).skip(1).map(Counted::event);
        }
        record Counted(ServerEvent event, int characters) { }
        int sentenceBoundary(StringBuilder text) {
            for (int i = 0; i < text.length(); i++) if ("。！？!?；;\n".indexOf(text.charAt(i)) >= 0) return i + 1;
            if (text.length() >= 120) {
                int end = 120;
                if (Character.isHighSurrogate(text.charAt(end - 1))) end--;
                return end;
            }
            return 0;
        }
        Flux<ServerEvent> speech(String text, int segment, long[] total, java.util.function.BiConsumer<String,String> progress) {
            return Flux.defer(() -> {
                int[] chunk = {0};
                // Reframe arbitrary HTTP chunks to bounded, sample-aligned PCM blocks.
                var framer = new PcmFramer();
                progress.accept("TTS", "RUNNING");
                return models.synthesize(text).publishOn(reactor.core.scheduler.Schedulers.boundedElastic(), 1).concatMap(bytes -> Flux.fromIterable(framer.accept(bytes)), 1)
                    .concatWith(Flux.defer(() -> framer.hasRemainder() ? Flux.error(new IllegalStateException("unaligned PCM response")) : Flux.empty()))
                    .map(bytes -> {
                        long pts = total[0] * 1000 / 48000; total[0] += bytes.length;
                        if (total[0] > 48000L * 120) throw new IllegalStateException("speech exceeds audio limit");
                        return ServerEvent.newBuilder().setType("audio.chunk").setAudio(ByteString.copyFrom(bytes))
                            .setSegmentSeq(segment).setChunkSeq(chunk[0]++).setPtsMs(pts).build();
                    }).doOnComplete(() -> progress.accept("TTS", "COMPLETED"));
            });
        }
        static final class PcmFramer {
            int carry = -1;
            List<byte[]> accept(byte[] bytes) {
                byte[] joined = bytes;
                if (carry >= 0) {
                    joined = new byte[bytes.length + 1]; joined[0] = (byte)carry;
                    System.arraycopy(bytes, 0, joined, 1, bytes.length); carry = -1;
                }
                int even = joined.length & ~1;
                if (even < joined.length) carry = joined[even] & 255;
                var chunks = new ArrayList<byte[]>();
                for (int i = 0; i < even; i += 4800) chunks.add(Arrays.copyOfRange(joined, i, Math.min(even, i + 4800)));
                return chunks;
            }
            boolean hasRemainder() { return carry >= 0; }
        }
}
