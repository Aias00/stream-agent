package org.streamagent;

import com.fasterxml.jackson.databind.*;
import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import reactor.core.publisher.*;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import java.net.URI;
import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import static org.junit.jupiter.api.Assertions.*;

@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT, properties = {"agent.grpc.port=0", "agent.models.mode=compatible", "agent.models.chat-model=fixture-chat", "agent.models.asr-model=fixture-asr", "agent.models.tts-model=fixture-tts", "agent.models.tts-enabled=true", "agent.models.api-key=fixture-secret"})
class CompatibleTransportIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> chatRequests = new CopyOnWriteArrayList<>();
    static final List<String> speechRequests = new CopyOnWriteArrayList<>();
    static final AtomicInteger cancelled = new AtomicInteger();
    static final AtomicInteger speechCancelled = new AtomicInteger();
    static volatile boolean wavReceived, authenticated;
    static final DisposableServer upstream = HttpServer.create().host("127.0.0.1").port(0).route(routes -> routes
        .post("/v1/chat/completions", (req, res) -> req.receive().aggregate().asString().flatMapMany(body -> {
            chatRequests.add(body); authenticated = "Bearer fixture-secret".equals(req.requestHeaders().get("Authorization"));
            res.header("Content-Type", "text/event-stream");
            if (body.contains("fail-now")) return res.status(401).sendString(Mono.just("secret upstream error body"));
            if (body.contains("truncated-now")) return res.sendString(Flux.just("data: {\"choices\":[{\"delta\":{\"content\":\"unfinished\"}}]}\n\n"));
            if (body.contains("slow-now")) return res.sendString(Flux.interval(Duration.ofMillis(100)).map(i -> "data: {\"choices\":[{\"delta\":{\"content\":\"slow\"}}]}\n\n")
                .doFinally(signal -> { if (signal == SignalType.CANCEL) cancelled.incrementAndGet(); }));
            if (body.contains("slow-speech-now")) return res.sendString(Flux.just(
                "data: {\"choices\":[{\"delta\":{\"content\":\"慢速语音。\"}}]}\n\n",
                "data: [DONE]\n\n"));
            return res.sendString(Flux.just(
                "data: {\"choices\":[{\"delta\":{\"content\":\"你好。\"}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{\"content\":\"第二句！\"}}]}\n\n",
                "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
                "data: [DONE]\n\n").delayElements(Duration.ofMillis(20)));
        }))
        .post("/v1/audio/transcriptions", (req, res) -> req.receive().aggregate().asByteArray().flatMapMany(bytes -> {
            String body = new String(bytes, StandardCharsets.ISO_8859_1);
            wavReceived = body.contains("RIFF") && body.contains("WAVEfmt ") && body.contains("utterance.wav") && body.contains("fixture-asr");
            return res.header("Content-Type", "application/json").sendString(Mono.just("{\"text\":\"识别到的真实接口测试文字\"}"));
        }))
        .post("/v1/audio/speech", (req, res) -> req.receive().aggregate().asString().flatMapMany(body -> {
            speechRequests.add(body);
            if (body.contains("慢速语音")) return res.header("Content-Type", "application/octet-stream")
                .sendByteArray(Flux.interval(Duration.ofMillis(30)).map(i -> new byte[960])
                    .doFinally(signal -> { if (signal == SignalType.CANCEL) speechCancelled.incrementAndGet(); }));
            // HTTP chunk boundaries may split a PCM16 sample.
            return res.header("Content-Type", "application/octet-stream").sendByteArray(Flux.just(new byte[5], new byte[955]).delayElements(Duration.ofMillis(5)));
        }))).bindNow();
    @DynamicPropertySource static void properties(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + upstream.port() + "/v1");
    }
    @AfterAll static void closeFixture() { upstream.disposeNow(); }
    @LocalServerPort int port;
    final BlockingQueue<JsonNode> events = new LinkedBlockingQueue<>();
    final List<byte[]> audio = new CopyOnWriteArrayList<>();
    WebSocket connect() {
        return HttpClient.newHttpClient().newWebSocketBuilder().buildAsync(URI.create("ws://127.0.0.1:" + port + "/ws"), new WebSocket.Listener() {
            final StringBuilder text = new StringBuilder();
            final java.io.ByteArrayOutputStream binary = new java.io.ByteArrayOutputStream();
            public void onOpen(WebSocket ws) { ws.request(1); }
            public CompletionStage<?> onText(WebSocket ws, CharSequence data, boolean last) {
                text.append(data);
                if (last) { try { events.add(JSON.readTree(text.toString())); } catch (Exception e) { throw new RuntimeException(e); } text.setLength(0); }
                ws.request(1); return null;
            }
            public CompletionStage<?> onBinary(WebSocket ws, ByteBuffer data, boolean last) {
                byte[] bytes = new byte[data.remaining()]; data.get(bytes); binary.writeBytes(bytes);
                if (last) { audio.add(binary.toByteArray()); binary.reset(); }
                ws.request(1); return null;
            }
        }).join();
    }
    JsonNode await(String type) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
        while (System.nanoTime() < end) { JsonNode e = events.poll(100, TimeUnit.MILLISECONDS); if (e != null && e.path("type").asText().equals(type)) return e; }
        throw new AssertionError("Missing event: " + type);
    }
    void send(WebSocket ws, String text) throws Exception {
        ws.sendText(JSON.writeValueAsString(Map.of("type", "text.submit", "request_id", UUID.randomUUID().toString(), "text", text)), true).join();
    }
    @Test void transcribesStreamsSpeechAndCarriesHistory() throws Exception {
        chatRequests.clear(); speechRequests.clear();
        WebSocket ws = connect();
        try {
            ws.sendBinary(ByteBuffer.wrap(new byte[640]), true).join();
            ws.sendText("{\"type\":\"audio.end\"}", true).join();
            String id = await("generation.started").path("generation_id").asText();
            assertEquals("识别到的真实接口测试文字", await("transcript.final").path("text").asText());
            assertEquals("你好。第二句！", await("text.final").path("text").asText()); await("generation.completed");
            assertTrue(wavReceived); assertTrue(authenticated); assertFalse(audio.isEmpty());
            int total = 0;
            for (byte[] bytes : audio) {
                ByteBuffer frame = ByteBuffer.wrap(bytes);
                assertEquals(1, frame.get()); assertEquals(2, frame.get()); frame.getShort();
                assertEquals(UUID.fromString(id), new UUID(frame.getLong(), frame.getLong()));
                int segment = frame.getInt(); int chunk = frame.getInt(); long pts = frame.getLong(); int length = frame.getInt();
                assertTrue(segment >= 0 && chunk >= 0 && pts >= 0); assertEquals(bytes.length - 40, length); assertEquals(0, length % 2); total += length;
            }
            assertEquals(1920, total);
            assertEquals(List.of("你好。", "第二句！"), speechRequests.stream().map(body -> { try { return JSON.readTree(body).path("input").asText(); } catch (Exception e) { throw new RuntimeException(e); } }).toList());
            send(ws, "下一轮"); await("generation.completed");
            JsonNode messages = JSON.readTree(chatRequests.getLast()).path("messages");
            assertEquals(3, messages.size()); assertEquals("assistant", messages.get(1).path("role").asText());
            assertEquals("你好。第二句！", messages.get(1).path("content").asText());
        } finally { ws.abort(); }
    }
    @Test void rejectsHttpErrorsAndTruncatedStreamsWithoutLeakingBody() throws Exception {
        WebSocket ws = connect();
        try {
            send(ws, "fail-now"); JsonNode failed = await("generation.failed");
            assertFalse(failed.toString().contains("secret"));
            send(ws, "truncated-now"); await("generation.failed");
            send(ws, "recovery"); await("generation.completed");
            assertEquals(1, JSON.readTree(chatRequests.getLast()).path("messages").size(), "failed runs are not committed to history");
        } finally { ws.abort(); }
    }
    @Test void interruptCancelsSpeechAndPreventsLateAudio() throws Exception {
        int before = speechCancelled.get(); WebSocket ws = connect();
        try {
            send(ws, "slow-speech-now"); String id = await("generation.started").path("generation_id").asText();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (audio.isEmpty() && System.nanoTime() < end) Thread.sleep(20);
            assertFalse(audio.isEmpty());
            ws.sendText(JSON.writeValueAsString(Map.of("type", "interrupt", "generation_id", id)), true).join();
            await("generation.cancelled"); int count = audio.size();
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (speechCancelled.get() == before && System.nanoTime() < end) Thread.sleep(20);
            assertTrue(speechCancelled.get() > before);
            assertNull(events.poll(250, TimeUnit.MILLISECONDS)); assertEquals(count, audio.size());
        } finally { ws.abort(); }
    }
    @Test void interruptCancelsUpstreamHttpStream() throws Exception {
        int before = cancelled.get(); WebSocket ws = connect();
        try {
            send(ws, "slow-now"); String id = await("generation.started").path("generation_id").asText(); await("text.delta");
            ws.sendText(JSON.writeValueAsString(Map.of("type", "interrupt", "generation_id", id)), true).join();
            await("generation.cancelled");
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (cancelled.get() == before && System.nanoTime() < end) Thread.sleep(20);
            assertTrue(cancelled.get() > before, "HTTP stream must be cancelled");
            assertNull(events.poll(250, TimeUnit.MILLISECONDS));
        } finally { ws.abort(); }
    }
}
