package org.streamagent;

import com.fasterxml.jackson.databind.*;

import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;

final class WirePeer implements AutoCloseable {
    static final ObjectMapper JSON = new ObjectMapper();
    final String base;
    final JsonNode credentials;
    final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>(),
            acks = new LinkedBlockingQueue<>();
    final List<JsonNode> controls = new CopyOnWriteArrayList<>();
    final List<JsonNode> durable = new CopyOnWriteArrayList<>();
    final List<byte[]> audio = new CopyOnWriteArrayList<>();
    WebSocket ws;
    private CompletableFuture<Void> outgoing = CompletableFuture.completedFuture(null);

    private synchronized CompletableFuture<Void> transmit(
            java.util.function.Supplier<CompletableFuture<WebSocket>> send) {
        outgoing =
                outgoing.handle((v, e) -> null).thenCompose(v -> send.get()).thenApply(v -> null);
        return outgoing;
    }

    void binary(byte[] bytes) {
        transmit(() -> ws.sendBinary(ByteBuffer.wrap(bytes), true)).join();
    }

    void ack(WebSocket socket, long seq) {
        if (!autoAck) return;
        transmit(
                () -> socket.sendText("{\"type\":\"event.ack\",\"server_seq\":" + seq + "}", true));
    }

    long next = 1;
    volatile long cursor;
    volatile boolean autoAck = true;
    final CompletableFuture<Integer> closed = new CompletableFuture<>();

    WirePeer(int port) throws Exception {
        this("http://127.0.0.1:" + port, null, 0);
    }

    WirePeer(String base, JsonNode credentials, long cursor) throws Exception {
        this.base = base;
        this.cursor = cursor;
        this.credentials =
                credentials == null
                        ? JSON.readTree(
                                HttpClient.newHttpClient()
                                        .send(
                                                HttpRequest.newBuilder(
                                                                URI.create(base + "/api/sessions"))
                                                        .header("Content-Type", "application/json")
                                                        .POST(
                                                                HttpRequest.BodyPublishers.ofString(
                                                                        JSON.writeValueAsString(
                                                                                Map.of(
                                                                                        "client_stream_id",
                                                                                        UUID.randomUUID()
                                                                                                .toString()))))
                                                        .build(),
                                                HttpResponse.BodyHandlers.ofString())
                                        .body())
                        : credentials;
        ws =
                HttpClient.newHttpClient()
                        .newWebSocketBuilder()
                        .buildAsync(
                                URI.create(base.replace("http:", "ws:") + "/ws"),
                                new WebSocket.Listener() {
                                    final StringBuilder text = new StringBuilder();
                                    final java.io.ByteArrayOutputStream binary =
                                            new java.io.ByteArrayOutputStream();

                                    public void onOpen(WebSocket socket) {
                                        socket.request(1);
                                    }

                                    public CompletionStage<?> onClose(
                                            WebSocket socket, int code, String reason) {
                                        closed.complete(code);
                                        return null;
                                    }

                                    public void onError(WebSocket socket, Throwable error) {
                                        closed.completeExceptionally(error);
                                    }

                                    public CompletionStage<?> onText(
                                            WebSocket socket, CharSequence data, boolean last) {
                                        text.append(data);
                                        if (last) {
                                            try {
                                                JsonNode event = JSON.readTree(text.toString());
                                                long seq = event.path("server_seq").asLong();
                                                if (seq == 0) controls.add(event);
                                                if (seq > 0) {
                                                    durable.add(event);
                                                    WirePeer.this.cursor =
                                                            Math.max(WirePeer.this.cursor, seq);
                                                    ack(socket, WirePeer.this.cursor);
                                                }
                                                if (event.path("type")
                                                        .asText()
                                                        .equals("command.ack")) acks.add(event);
                                                else events.add(event);
                                            } catch (Exception e) {
                                                throw new RuntimeException(e);
                                            }
                                            text.setLength(0);
                                        }
                                        socket.request(1);
                                        return null;
                                    }

                                    public CompletionStage<?> onBinary(
                                            WebSocket socket, ByteBuffer data, boolean last) {
                                        byte[] bytes = new byte[data.remaining()];
                                        data.get(bytes);
                                        binary.writeBytes(bytes);
                                        if (last) {
                                            byte[] frame = binary.toByteArray();
                                            audio.add(frame);
                                            binary.reset();
                                            if (frame.length >= 72 && frame[0] == 2) {
                                                long seq = ByteBuffer.wrap(frame).getLong(40);
                                                WirePeer.this.cursor =
                                                        Math.max(WirePeer.this.cursor, seq);
                                                try {
                                                    durable.add(
                                                            JSON.readTree(
                                                                    "{\"type\":\"audio.chunk\",\"server_seq\":"
                                                                            + seq
                                                                            + "}"));
                                                } catch (Exception ex) {
                                                    throw new RuntimeException(ex);
                                                }
                                                ack(socket, WirePeer.this.cursor);
                                            }
                                        }
                                        socket.request(1);
                                        return null;
                                    }
                                })
                        .join();
        raw(
                Map.of(
                        "type",
                        "session.resume",
                        "session_id",
                        this.credentials.path("session_id").asText(),
                        "resume_token",
                        this.credentials.path("resume_token").asText(),
                        "client_stream_id",
                        this.credentials.path("client_stream_id").asText(),
                        "last_server_seq",
                        cursor,
                        "identity_token",
                        this.credentials.path("identity_token").asText()));
        next = await("session.ready").path("expected_client_seq").asLong();
    }

    void raw(Map<String, ?> body) throws Exception {
        String text = JSON.writeValueAsString(body);
        transmit(() -> ws.sendText(text, true)).join();
    }

    Map<String, Object> command(String type, Map<String, ?> fields) throws Exception {
        var body = new LinkedHashMap<String, Object>(fields);
        body.put("type", type);
        body.put("command_id", UUID.randomUUID().toString());
        body.put("client_seq", next++);
        raw(body);
        return body;
    }

    Map<String, Object> text(String text) throws Exception {
        return command("text.submit", Map.of("text", text));
    }

    void interrupt(String id) throws Exception {
        command("interrupt", Map.of("generation_id", id));
    }

    void audio(byte[] pcm) throws Exception {
        raw(Map.of("type", "audio.start"));
        for (int i = 0; i < pcm.length; i += 640)
            binary(Arrays.copyOfRange(pcm, i, Math.min(i + 640, pcm.length)));
        command("audio.end", Map.of());
    }

    JsonNode await(String type) throws Exception {
        return await(type, 10);
    }

    JsonNode await(String type, long seconds) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(seconds);
        while (System.nanoTime() < end) {
            var e = events.poll(100, TimeUnit.MILLISECONDS);
            if (e != null && e.path("type").asText().equals(type)) return e;
        }
        throw new AssertionError(
                "Missing event: "
                        + type
                        + "; received="
                        + durable
                        + "; controls="
                        + controls
                        + "; snapshot="
                        + snapshot());
    }

    JsonNode snapshot() throws Exception {
        return JSON.readTree(
                HttpClient.newHttpClient()
                        .send(
                                HttpRequest.newBuilder(
                                                URI.create(
                                                        base
                                                                + "/api/sessions/"
                                                                + credentials
                                                                        .path("session_id")
                                                                        .asText()))
                                        .header(
                                                "Authorization",
                                                "Bearer "
                                                        + credentials.path("resume_token").asText())
                                        .header(
                                                "X-Client-Stream",
                                                credentials.path("client_stream_id").asText())
                                        .header(
                                                "X-Identity-Token",
                                                credentials.path("identity_token").asText())
                                        .build(),
                                HttpResponse.BodyHandlers.ofString())
                        .body());
    }

    public void close() {
        ws.abort();
    }
}
