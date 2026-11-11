package org.streamagent.gateway.speech;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.stereotype.Component;
import org.streamagent.domain.speech.StreamingAsr;

import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.time.Duration;
import java.util.concurrent.*;
import java.util.function.Consumer;

/** Bounded asr.v1 bridge protocol, intended for provider adapters; not a vendor-native API. */
@Component
public class WebSocketStreamingAsr implements StreamingAsr {
    private final StreamingAsrRoutes routes;
    private final ObjectMapper json;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();

    public WebSocketStreamingAsr(StreamingAsrRoutes routes, ObjectMapper json) {
        this.routes = routes;
        this.json = json;
    }

    public boolean supports(String route) {
        try {
            routes.require(route);
            return true;
        } catch (IllegalArgumentException missing) {
            return false;
        }
    }

    public Session open(String route, Request request, Consumer<String> partial) throws Exception {
        var config = routes.require(route);
        var session = new Live(partial);
        try {
            var handshake =
                    http.newWebSocketBuilder()
                            .connectTimeout(Duration.ofSeconds(5))
                            .header("Authorization", "Bearer " + config.getApiKey())
                            .buildAsync(URI.create(config.getUrl()), session);
            try {
                session.socket = handshake.get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
                handshake.cancel(true);
                throw failure;
            }
            session.send(
                    json.writeValueAsString(
                            java.util.Map.of(
                                    "type",
                                    "asr.start",
                                    "protocol",
                                    "asr.v1",
                                    "input_id",
                                    request.inputId(),
                                    "model",
                                    request.model(),
                                    "sample_rate",
                                    request.sampleRate(),
                                    "format",
                                    "pcm_s16le",
                                    "channels",
                                    1,
                                    "max_seconds",
                                    request.maxSeconds())));
            return session;
        } catch (Exception failure) {
            session.close();
            throw failure;
        }
    }

    @jakarta.annotation.PreDestroy
    public void shutdown() {
        http.close();
    }

    private final class Live implements Session, WebSocket.Listener {
        private volatile WebSocket socket;
        private final Consumer<String> partial;
        private final StringBuilder frame = new StringBuilder();
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private boolean ended;
        private volatile boolean closed;
        private int received;

        Live(Consumer<String> partial) {
            this.partial = partial;
        }

        public void onOpen(WebSocket ws) {
            socket = ws;
            if (closed) {
                ws.abort();
                return;
            }
            ws.request(1);
        }

        public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
            try {
                if (frame.length() + data.length() > 16384 || ++received > 1024)
                    throw new IllegalArgumentException("ASR response limited");
                frame.append(data);
                if (last) {
                    var value = json.readTree(frame.toString());
                    frame.setLength(0);
                    String type = value.path("type").asText(), text = value.path("text").asText();
                    if (text.length() > 4000)
                        throw new IllegalArgumentException("ASR transcript limited");
                    if (type.equals("asr.partial")) {
                        if (!result.isDone()) partial.accept(text);
                    } else if (type.equals("asr.final")) {
                        synchronized (this) {
                            if (!ended) throw new IllegalArgumentException("ASR final before end");
                        }
                        if (text.isBlank())
                            throw new IllegalArgumentException("ASR empty transcript");
                        result.complete(text);
                    } else throw new IllegalArgumentException("ASR protocol error");
                }
                ws.request(1);
            } catch (Exception failure) {
                result.completeExceptionally(new IllegalStateException("ASR response invalid"));
                close();
            }
            return CompletableFuture.completedFuture(null);
        }

        public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
            result.completeExceptionally(new IllegalStateException("ASR text response required"));
            close();
            return CompletableFuture.completedFuture(null);
        }

        public void onError(WebSocket ws, Throwable failure) {
            result.completeExceptionally(new IllegalStateException("ASR connection failed"));
        }

        public CompletionStage<?> onClose(WebSocket ws, int status, String reason) {
            result.completeExceptionally(new IllegalStateException("ASR connection closed"));
            return CompletableFuture.completedFuture(null);
        }

        synchronized void send(String value) throws Exception {
            if (closed) throw new IllegalStateException("ASR closed");
            socket.sendText(value, true).get(5, TimeUnit.SECONDS);
        }

        public synchronized void append(byte[] pcm) {
            if (ended || closed || result.isDone())
                throw new IllegalStateException("ASR input ended");
            try {
                socket.sendBinary(ByteBuffer.wrap(pcm.clone()), true).get(5, TimeUnit.SECONDS);
            } catch (Exception failure) {
                close();
                throw new IllegalStateException("ASR append failed");
            }
        }

        public synchronized CompletionStage<String> finish() {
            if (!ended) {
                ended = true;
                try {
                    send("{\"type\":\"asr.end\"}");
                } catch (Exception failure) {
                    result.completeExceptionally(new IllegalStateException("ASR finish failed"));
                }
            }
            return result;
        }

        public synchronized void close() {
            if (closed) return;
            closed = true;
            if (socket != null) socket.abort();
            result.completeExceptionally(new CancellationException("ASR cancelled"));
        }
    }
}
