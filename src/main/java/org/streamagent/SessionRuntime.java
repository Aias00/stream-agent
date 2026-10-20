package org.streamagent;

import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;
import org.streamagent.proto.*;
import java.util.*;
import java.util.concurrent.*;

/** P0 fake provider. State is isolated per RPC; all writes use one serial scheduler. */
public class SessionRuntime extends SessionServiceGrpc.SessionServiceImplBase {
    @Override public StreamObserver<ClientEvent> connect(StreamObserver<ServerEvent> response) {
        var state = new Session(response);
        ((ServerCallStreamObserver<ServerEvent>) response).setOnCancelHandler(state::close);
        return new StreamObserver<>() {
            public void onNext(ClientEvent e) { state.accept(e); }
            public void onError(Throwable t) { state.close(); }
            public void onCompleted() { state.finish(); }
        };
    }
    private static final class Session {
        final StreamObserver<ServerEvent> out;
        final ScheduledThreadPoolExecutor loop = new ScheduledThreadPoolExecutor(1);
        final LinkedHashMap<String, Boolean> requests = new LinkedHashMap<>();
        ScheduledFuture<?> task;
        String generation = "";
        String request = "";
        long seq;
        int audioBytes;
        boolean active;
        volatile boolean closed;
        Session(StreamObserver<ServerEvent> out) {
            this.out = out;
            loop.setRemoveOnCancelPolicy(true);
        }
        void accept(ClientEvent e) {
            if (closed) return;
            // Bound pending work, including audio awaiting execution.
            if (loop.getQueue().size() >= 128) {
                try { loop.execute(() -> {
                    if (!closed) out.onError(io.grpc.Status.RESOURCE_EXHAUSTED.withDescription("input queue full").asRuntimeException());
                    close();
                }); } catch (RejectedExecutionException ignored) { }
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
                    generate(e.getText(), e.getRequestId());
                }
                case INTERRUPT_GENERATION -> {
                    if (active && generation.equals(e.getInterruptGeneration())) cancel();
                }
                case AUDIO -> {
                    int count = e.getAudio().size();
                    if (count == 0 || count > 6400 || count % 2 != 0) { emit("error", "invalid PCM16 chunk"); return; }
                    if (audioBytes + count > 960000) { audioBytes = 0; emit("error", "audio.overrun: maximum 30 seconds"); return; }
                    audioBytes += count;
                }
                case AUDIO_END -> {
                    if (audioBytes == 0) { emit("error", "no audio received"); return; }
                    int bytes = audioBytes; audioBytes = 0;
                    emit("transcript.final", "[模拟 ASR：收到 " + bytes + " 字节 PCM；尚未识别真实语音]");
                    generate("语音输入 " + bytes + " 字节", UUID.randomUUID().toString());
                }
                default -> emit("error", "unsupported input");
            }
        }
        void generate(String text, String requestId) {
            cancel();
            generation = UUID.randomUUID().toString(); request = requestId; seq = 0; active = true;
            emit("generation.started", "");
            String answer = "这是模拟 Agent 的流式回复。你输入了：" + text + "。真实 ASR、LLM 和 TTS 将通过适配器接入。";
            int[] offset = {0};
            task = loop.scheduleAtFixedRate(() -> {
                if (!active || closed) return;
                var call = (ServerCallStreamObserver<ServerEvent>) out;
                if (!call.isReady()) return;
                if (offset[0] < answer.length()) {
                    int remaining = answer.codePointCount(offset[0], answer.length());
                    int end = answer.offsetByCodePoints(offset[0], Math.min(remaining, 3));
                    emit("text.delta", answer.substring(offset[0], end)); offset[0] = end;
                } else {
                    emit("text.final", answer); emit("generation.completed", "");
                    active = false; task.cancel(false);
                }
            }, 40, 60, TimeUnit.MILLISECONDS);
        }
        void cancel() {
            if (!active) return;
            active = false;
            if (task != null) task.cancel(false);
            emit("generation.cancelled", "");
        }
        void emit(String type, String text) {
            if (closed) return;
            try {
                out.onNext(ServerEvent.newBuilder().setType(type).setText(text)
                    .setGenerationId(generation).setRequestId(request).setSeq(++seq).build());
            } catch (RuntimeException ex) { close(); }
        }
        void finish() {
            if (closed) return;
            try { loop.execute(() -> { cancel(); if (!closed) out.onCompleted(); close(); }); }
            catch (RejectedExecutionException ignored) { }
        }
        void close() { closed = true; loop.shutdownNow(); }
    }
}
