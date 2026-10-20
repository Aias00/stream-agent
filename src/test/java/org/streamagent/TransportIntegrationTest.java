package org.streamagent;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import java.net.URI;
import java.net.http.*;
import java.nio.ByteBuffer;
import java.util.*;
import java.util.concurrent.*;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = "agent.grpc.port=0")
class TransportIntegrationTest {
    @LocalServerPort int port;
    final ObjectMapper mapper = new ObjectMapper();
    final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
    WebSocket connect() {
        return HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), new WebSocket.Listener() {
            final StringBuilder buffer = new StringBuilder();
            public void onOpen(WebSocket ws) { ws.request(1); }
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                buffer.append(data);
                if (last) { try { events.add(mapper.readTree(buffer.toString())); } catch (Exception e) { throw new RuntimeException(e); } buffer.setLength(0); }
                ws.request(1); return null;
            }
        }).join();
    }
    JsonNode await(String type) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < end) {
            JsonNode event = events.poll(100, TimeUnit.MILLISECONDS);
            if (event != null && event.path("type").asText().equals(type)) return event;
        }
        throw new AssertionError("Missing event: " + type);
    }
    void send(WebSocket ws, Map<String, String> data) throws Exception { ws.sendText(mapper.writeValueAsString(data), true).join(); }
    @Test void streamsCancelsAndAcceptsAudioAcrossRealWebSocketAndGrpc() throws Exception {
        WebSocket ws = connect();
        try {
            send(ws, Map.of("type", "text.submit", "request_id", "r1", "text", "你好"));
            String generation = await("generation.started").path("generation_id").asText();
            assertFalse(await("text.delta").path("text").asText().isEmpty());
            send(ws, Map.of("type", "interrupt", "generation_id", generation));
            assertEquals(generation, await("generation.cancelled").path("generation_id").asText());
            JsonNode late = events.poll(250, TimeUnit.MILLISECONDS);
            assertNull(late, "no generation output after cancellation acknowledgement");
            send(ws, Map.of("type", "text.submit", "request_id", "r1", "text", "重复"));
            await("request.duplicate");
            ws.sendBinary(ByteBuffer.wrap(new byte[640]), true).join();
            send(ws, Map.of("type", "audio.end"));
            String next = await("generation.started").path("generation_id").asText();
            assertTrue(await("transcript.final").path("text").asText().contains("640"));
            assertNotEquals(generation, next);
            assertTrue(await("text.final").path("text").asText().contains("模拟 ASR"));
            await("generation.completed");
        } finally { ws.abort(); }
    }
    @Test void newInputCancelsOldGenerationAndRejectsInvalidAudio() throws Exception {
        WebSocket ws = connect();
        try {
            send(ws, Map.of("type", "text.submit", "request_id", "old", "text", "旧消息"));
            String old = await("generation.started").path("generation_id").asText();
            send(ws, Map.of("type", "text.submit", "request_id", "new", "text", "新消息😀"));
            assertEquals(old, await("generation.cancelled").path("generation_id").asText());
            assertNotEquals(old, await("generation.started").path("generation_id").asText());
            assertTrue(await("text.final").path("text").asText().contains("新消息😀"));
            await("generation.completed");
            ws.sendBinary(ByteBuffer.wrap(new byte[3]), true).join();
            assertTrue(await("error").path("text").asText().contains("invalid PCM16"));
        } finally { ws.abort(); }
    }
    @Test void separateConnectionsDoNotShareReplies() throws Exception {
        WebSocket first = connect();
        BlockingQueue<String> other = new LinkedBlockingQueue<>();
        WebSocket second = HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), new WebSocket.Listener() {
            public void onOpen(WebSocket ws) { ws.request(1); }
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) { other.add(data.toString()); ws.request(1); return null; }
        }).join();
        try {
            send(first, Map.of("type", "text.submit", "request_id", "isolated", "text", "private"));
            await("generation.completed");
            assertNull(other.poll(200, TimeUnit.MILLISECONDS));
        } finally { first.abort(); second.abort(); }
    }
}
