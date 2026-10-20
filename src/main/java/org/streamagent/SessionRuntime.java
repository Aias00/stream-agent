package org.streamagent;

import com.google.protobuf.ByteString;
import io.grpc.Status;
import io.grpc.stub.*;
import org.streamagent.model.Models;
import org.streamagent.proto.*;
import reactor.core.Disposable;
import reactor.core.publisher.*;
import reactor.core.scheduler.*;
import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/** Per-RPC serial state, bounded model streams, and generation-scoped cancellation. */
public class SessionRuntime extends SessionServiceGrpc.SessionServiceImplBase {
    private final Models models;
    public SessionRuntime(Models models) { this.models = models; }
    @Override public StreamObserver<ClientEvent> connect(StreamObserver<ServerEvent> response) {
        var state = new Session(response, models);
        ((ServerCallStreamObserver<ServerEvent>) response).setOnCancelHandler(state::close);
        return new StreamObserver<>() {
            public void onNext(ClientEvent e) { state.accept(e); }
            public void onError(Throwable t) { state.close(); }
            public void onCompleted() { state.finish(); }
        };
    }
    private static final class Session {
        final StreamObserver<ServerEvent> out;
        final Models models;
        final ScheduledThreadPoolExecutor loop = new ScheduledThreadPoolExecutor(1);
        final Scheduler scheduler = Schedulers.fromExecutorService(loop);
        final LinkedHashMap<String, Boolean> requests = new LinkedHashMap<>();
        final List<Models.Message> history = new ArrayList<>();
        final ByteArrayOutputStream audio = new ByteArrayOutputStream();
        volatile Disposable job;
        String generation = "", request = "";
        long seq;
        boolean active, audioOverrun;
        volatile boolean closed;
        Session(StreamObserver<ServerEvent> out, Models models) {
            this.out = out; this.models = models; loop.setRemoveOnCancelPolicy(true);
        }
        void accept(ClientEvent e) {
            if (closed) return;
            if (loop.getQueue().size() >= 128) {
                try { loop.execute(() -> { if (!closed) out.onError(Status.RESOURCE_EXHAUSTED.withDescription("input queue full").asRuntimeException()); close(); }); }
                catch (RejectedExecutionException ignored) { }
                return;
            }
            try { loop.execute(() -> handle(e)); } catch (RejectedExecutionException ignored) { }
        }
        void handle(ClientEvent e) {
            if (closed) return;
            switch (e.getInputCase()) {
                case TEXT -> {
                    if (e.getRequestId().isBlank() || e.getText().isBlank() || e.getText().length() > 4000) {
                        emit("error", "request_id and text (1..4000 characters) required"); return;
                    }
                    if (requests.containsKey(e.getRequestId())) { emit("request.duplicate", e.getRequestId()); return; }
                    requests.put(e.getRequestId(), true);
                    if (requests.size() > 256) requests.remove(requests.keySet().iterator().next());
                    audio.reset(); audioOverrun = false;
                    start(Mono.just(e.getText()), e.getRequestId(), false);
                }
                case INTERRUPT_GENERATION -> { if (active && generation.equals(e.getInterruptGeneration())) cancel(); }
                case AUDIO -> {
                    int count = e.getAudio().size();
                    if (count == 0 || count > 6400 || count % 2 != 0) { emit("error", "invalid PCM16 chunk"); return; }
                    if (audioOverrun) return;
                    if (audio.size() + count > 960000) { audio.reset(); audioOverrun = true; emit("error", "audio.overrun: maximum 30 seconds"); return; }
                    audio.writeBytes(e.getAudio().toByteArray());
                }
                case AUDIO_END -> {
                    if (audioOverrun) { audioOverrun = false; emit("error", "audio discarded; please record again"); return; }
                    if (audio.size() == 0) { emit("error", "no audio received"); return; }
                    byte[] pcm = audio.toByteArray(); audio.reset();
                    start(Mono.defer(() -> models.transcribe(pcm)), UUID.randomUUID().toString(), true);
                }
                default -> emit("error", "unsupported input");
            }
        }
        void start(Mono<String> input, String requestId, boolean transcription) {
            cancel(); generation = UUID.randomUUID().toString(); request = requestId; seq = 0; active = true;
            String id = generation;
            emit("generation.started", "");
            StringBuilder answer = new StringBuilder();
            String[] user = {""};
            job = input.publishOn(scheduler).flatMapMany(text -> {
                if (!current(id)) return Flux.empty();
                user[0] = text;
                if (transcription) emit("transcript.final", text);
                var messages = new ArrayList<>(history);
                messages.add(new Models.Message("user", text));
                return output(messages);
            }).timeout(Duration.ofSeconds(60))
                .takeUntilOther(Mono.delay(Duration.ofSeconds(90)).flatMap(t -> Mono.error(new IllegalStateException("generation deadline"))))
                .publishOn(scheduler, 1)
                .concatMap(event -> waitForReady().then(event.getAudio().isEmpty() ? Mono.just(event)
                    : Mono.delay(Duration.ofNanos(event.getAudio().size() * 1_000_000_000L / 48000), scheduler).thenReturn(event)), 1)
                .subscribe(event -> {
                    if (!current(id)) return;
                    if (event.getType().equals("text.delta")) answer.append(event.getText());
                    emit(event.toBuilder());
                }, error -> {
                    if (!current(id)) return;
                    active = false;
                    emit("generation.failed", "Model request failed or timed out; verify endpoint, model names and credentials.");
                }, () -> {
                    if (!current(id)) return;
                    if (answer.isEmpty()) { active = false; emit("generation.failed", "Model returned no text"); return; }
                    history.add(new Models.Message("user", user[0])); history.add(new Models.Message("assistant", answer.toString()));
                    while (history.size() > 20 || history.stream().mapToInt(m -> m.content().length()).sum() > 16000) {
                        if (history.size() <= 2) { history.clear(); break; }
                        history.subList(0, 2).clear();
                    }
                    emit("text.final", answer.toString()); active = false; emit("generation.completed", "");
                });
        }
        Flux<ServerEvent> output(List<Models.Message> messages) {
            StringBuilder pending = new StringBuilder();
            int[] segment = {0};
            long[] audioBytes = {0};
            return models.chat(messages).concatMap(delta -> {
                if (delta.length() > 16384) return Flux.error(new IllegalStateException("oversized text delta"));
                pending.append(delta);
                if (pending.length() > 32000) return Flux.error(new IllegalStateException("text segment too long"));
                int boundary = sentenceBoundary(pending);
                Flux<ServerEvent> speech = Flux.empty();
                if (boundary > 0) {
                    String text = pending.substring(0, boundary); pending.delete(0, boundary);
                    speech = speech(text, segment[0]++, audioBytes);
                }
                return Flux.concat(Flux.just(ServerEvent.newBuilder().setType("text.delta").setText(delta).build()), speech);
            }, 1).concatWith(Flux.defer(() -> pending.isEmpty() ? Flux.empty() : speech(pending.toString(), segment[0]++, audioBytes)))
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
        Flux<ServerEvent> speech(String text, int segment, long[] total) {
            return Flux.defer(() -> {
                int[] chunk = {0};
                // Reframe arbitrary HTTP chunks to bounded, sample-aligned PCM blocks.
                var framer = new PcmFramer();
                return models.synthesize(text).concatMap(bytes -> Flux.fromIterable(framer.accept(bytes)), 1)
                    .concatWith(Flux.defer(() -> framer.hasRemainder() ? Flux.error(new IllegalStateException("unaligned PCM response")) : Flux.empty()))
                    .map(bytes -> {
                        long pts = total[0] * 1000 / 48000; total[0] += bytes.length;
                        if (total[0] > 48000L * 120) throw new IllegalStateException("speech exceeds audio limit");
                        return ServerEvent.newBuilder().setType("audio.chunk").setAudio(ByteString.copyFrom(bytes))
                            .setSegmentSeq(segment).setChunkSeq(chunk[0]++).setPtsMs(pts).build();
                    });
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
        Mono<Void> waitForReady() {
            return Flux.interval(Duration.ZERO, Duration.ofMillis(5), scheduler)
                .filter(t -> ((ServerCallStreamObserver<ServerEvent>) out).isReady()).next()
                .timeout(Duration.ofSeconds(2), scheduler).then();
        }
        boolean current(String id) { return !closed && active && generation.equals(id); }
        void cancel() {
            if (!active) return;
            active = false;
            if (job != null) job.dispose();
            emit("generation.cancelled", "");
        }
        void emit(String type, String text) { emit(ServerEvent.newBuilder().setType(type).setText(text)); }
        void emit(ServerEvent.Builder event) {
            if (closed) return;
            try { out.onNext(event.setGenerationId(generation).setRequestId(request).setSeq(++seq).build()); }
            catch (RuntimeException ex) { close(); }
        }
        void finish() {
            if (closed) return;
            try { loop.execute(() -> { cancel(); if (!closed) out.onCompleted(); close(); }); }
            catch (RejectedExecutionException ignored) { }
        }
        void close() { closed = true; if (job != null) job.dispose(); scheduler.dispose(); loop.shutdownNow(); }
    }
}
