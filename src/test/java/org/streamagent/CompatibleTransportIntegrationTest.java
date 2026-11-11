package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;

import reactor.core.publisher.*;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.http.*;
import java.nio.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:compatible;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.models.mode=compatible",
            "agent.models.chat-model=fixture-chat",
            "agent.models.asr-model=fixture-asr",
            "agent.models.tts-model=fixture-tts",
            "agent.models.tts-enabled=true",
            "agent.models.api-key=fixture-secret"
        })
class CompatibleTransportIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<String> chatRequests = new CopyOnWriteArrayList<>();
    static final List<String> speechRequests = new CopyOnWriteArrayList<>();
    static final AtomicInteger cancelled = new AtomicInteger();
    static final AtomicInteger speechCancelled = new AtomicInteger();
    static volatile boolean wavReceived, authenticated;
    static final DisposableServer upstream =
            HttpServer.create()
                    .host("127.0.0.1")
                    .port(0)
                    .route(
                            routes ->
                                    routes.post(
                                                    "/v1/chat/completions",
                                                    (req, res) ->
                                                            req.receive()
                                                                    .aggregate()
                                                                    .asString()
                                                                    .flatMapMany(
                                                                            body -> {
                                                                                chatRequests.add(
                                                                                        body);
                                                                                authenticated =
                                                                                        "Bearer fixture-secret"
                                                                                                .equals(
                                                                                                        req.requestHeaders()
                                                                                                                .get(
                                                                                                                        "Authorization"));
                                                                                res.header(
                                                                                        "Content-Type",
                                                                                        "text/event-stream");
                                                                                if (body.contains(
                                                                                        "fail-now"))
                                                                                    return res.status(
                                                                                                    401)
                                                                                            .sendString(
                                                                                                    Mono
                                                                                                            .just(
                                                                                                                    "secret"
                                                                                                                        + " upstream"
                                                                                                                        + " error"
                                                                                                                        + " body"));
                                                                                if (body.contains(
                                                                                        "truncated-now"))
                                                                                    return res
                                                                                            .sendString(
                                                                                                    Flux
                                                                                                            .just(
                                                                                                                    "data:"
                                                                                                                        + " {\"choices\":[{\"delta\":{\"content\":\"unfinished\"}}]}\n\n"));
                                                                                if (body.contains(
                                                                                        "slow-now"))
                                                                                    return res
                                                                                            .sendString(
                                                                                                    Flux
                                                                                                            .interval(
                                                                                                                    Duration
                                                                                                                            .ofMillis(
                                                                                                                                    100))
                                                                                                            .map(
                                                                                                                    i ->
                                                                                                                            "data:"
                                                                                                                                + " {\"choices\":[{\"delta\":{\"content\":\"slow\"}}]}\n\n")
                                                                                                            .doFinally(
                                                                                                                    signal -> {
                                                                                                                        if (signal
                                                                                                                                == SignalType
                                                                                                                                        .CANCEL)
                                                                                                                            cancelled
                                                                                                                                    .incrementAndGet();
                                                                                                                    }));
                                                                                if (body.contains(
                                                                                        "slow-speech-now"))
                                                                                    return res
                                                                                            .sendString(
                                                                                                    Flux
                                                                                                            .just(
                                                                                                                    "data:"
                                                                                                                        + " {\"choices\":[{\"delta\":{\"content\":\"慢速语音。\"}}]}\n\n",
                                                                                                                    "data:"
                                                                                                                        + " [DONE]\n\n"));
                                                                                return res
                                                                                        .sendString(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                "data:"
                                                                                                                    + " {\"choices\":[{\"delta\":{\"content\":\"你好。\"}}]}\n\n",
                                                                                                                "data:"
                                                                                                                    + " {\"choices\":[{\"delta\":{\"content\":\"第二句！\"}}]}\n\n",
                                                                                                                "data:"
                                                                                                                    + " {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n",
                                                                                                                "data:"
                                                                                                                    + " [DONE]\n\n")
                                                                                                        .delayElements(
                                                                                                                Duration
                                                                                                                        .ofMillis(
                                                                                                                                20)));
                                                                            }))
                                            .post(
                                                    "/v1/audio/transcriptions",
                                                    (req, res) ->
                                                            req.receive()
                                                                    .aggregate()
                                                                    .asByteArray()
                                                                    .flatMapMany(
                                                                            bytes -> {
                                                                                String body =
                                                                                        new String(
                                                                                                bytes,
                                                                                                StandardCharsets
                                                                                                        .ISO_8859_1);
                                                                                wavReceived =
                                                                                        body
                                                                                                        .contains(
                                                                                                                "RIFF")
                                                                                                && body
                                                                                                        .contains(
                                                                                                                "WAVEfmt"
                                                                                                                    + " ")
                                                                                                && body
                                                                                                        .contains(
                                                                                                                "utterance.wav")
                                                                                                && body
                                                                                                        .contains(
                                                                                                                "fixture-asr");
                                                                                return res.header(
                                                                                                "Content-Type",
                                                                                                "application/json")
                                                                                        .sendString(
                                                                                                Mono
                                                                                                        .just(
                                                                                                                "{\"text\":\"识别到的真实接口测试文字\"}"));
                                                                            }))
                                            .post(
                                                    "/v1/audio/speech",
                                                    (req, res) ->
                                                            req.receive()
                                                                    .aggregate()
                                                                    .asString()
                                                                    .flatMapMany(
                                                                            body -> {
                                                                                speechRequests.add(
                                                                                        body);
                                                                                if (body.contains(
                                                                                        "慢速语音"))
                                                                                    return res.header(
                                                                                                    "Content-Type",
                                                                                                    "application/octet-stream")
                                                                                            .sendByteArray(
                                                                                                    Flux
                                                                                                            .interval(
                                                                                                                    Duration
                                                                                                                            .ofMillis(
                                                                                                                                    30))
                                                                                                            .map(
                                                                                                                    i ->
                                                                                                                            new byte
                                                                                                                                    [960])
                                                                                                            .doFinally(
                                                                                                                    signal -> {
                                                                                                                        if (signal
                                                                                                                                == SignalType
                                                                                                                                        .CANCEL)
                                                                                                                            speechCancelled
                                                                                                                                    .incrementAndGet();
                                                                                                                    }));
                                                                                // HTTP chunk
                                                                                // boundaries may
                                                                                // split a PCM16
                                                                                // sample.
                                                                                return res.header(
                                                                                                "Content-Type",
                                                                                                "application/octet-stream")
                                                                                        .sendByteArray(
                                                                                                Flux
                                                                                                        .just(
                                                                                                                new byte
                                                                                                                        [5],
                                                                                                                new byte
                                                                                                                        [955])
                                                                                                        .delayElements(
                                                                                                                Duration
                                                                                                                        .ofMillis(
                                                                                                                                5)));
                                                                            })))
                    .bindNow();

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + upstream.port() + "/v1");
    }

    @AfterAll
    static void closeFixture() {
        upstream.disposeNow();
    }

    @LocalServerPort int port;

    @org.springframework.beans.factory.annotation.Autowired
    org.springframework.jdbc.core.JdbcTemplate db;

    @Test
    void switchingToLiveModelOmitsSimulatedHistoryWithoutDeletingIt() throws Exception {
        try (var peer = new WirePeer(port)) {
            String input = "before provider setup";
            peer.text(input);
            String simulatedRun = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            String simulatedReply = "这是模拟 Agent 的流式回复。你输入了：" + input + "。配置兼容接口后即可使用真实模型。";
            db.update(
                    "UPDATE agent_run SET output_text=? WHERE run_id=?",
                    simulatedReply,
                    simulatedRun);
            db.update(
                    "UPDATE agent_run_context SET provenance=? WHERE run_id=?",
                    "{\"model_mode\":\"fake\"}",
                    simulatedRun);

            peer.text("我的服务器现在几点");
            String pollutedRun = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            String pollutedReply = "我的服务器没有向你提供实时时钟。我只能确认：这是模拟环境，没有实时数据接入。";
            db.update(
                    "UPDATE agent_run SET output_text=? WHERE run_id=?",
                    pollutedReply,
                    pollutedRun);
            db.update(
                    "UPDATE agent_run_context SET provenance=? WHERE run_id=?", "{}", pollutedRun);

            peer.text("现在几点了");
            peer.await("generation.completed");
            JsonNode messages = JSON.readTree(chatRequests.getLast()).path("messages");
            assertFalse(
                    messages.toString().contains(simulatedReply),
                    "demo replies must not teach the live model to keep simulating");
            assertFalse(
                    messages.toString().contains(pollutedReply),
                    "legacy live replies can also have inherited a simulated identity");
            assertFalse(messages.toString().contains(input), "omit the entire simulated turn");
            assertEquals("system", messages.get(0).path("role").asText());
            assertTrue(messages.get(0).path("content").asText().contains("live language model"));
            assertEquals("现在几点了", messages.get(1).path("content").asText());
            assertEquals(
                    simulatedReply,
                    db.queryForObject(
                            "SELECT output_text FROM agent_run WHERE run_id=?",
                            String.class,
                            simulatedRun));
            assertEquals(
                    pollutedReply,
                    db.queryForObject(
                            "SELECT output_text FROM agent_run WHERE run_id=?",
                            String.class,
                            pollutedRun));

            peer.text("解释模拟模式与真实模式的区别");
            peer.await("generation.completed");
            messages = JSON.readTree(chatRequests.getLast()).path("messages");
            assertEquals(4, messages.size(), "normal completed turns still carry forward");
            assertEquals("你好。第二句！", messages.get(2).path("content").asText());
        }
    }

    @Test
    void transcribesStreamsSpeechAndCarriesHistory() throws Exception {
        chatRequests.clear();
        speechRequests.clear();
        var peer = new WirePeer(port);
        try {
            peer.audio(new byte[640]);
            String id = peer.await("generation.started").path("generation_id").asText();
            assertEquals("识别到的真实接口测试文字", peer.await("transcript.final").path("text").asText());
            assertEquals("你好。第二句！", peer.await("text.final").path("text").asText());
            peer.await("generation.completed");
            assertTrue(wavReceived);
            assertTrue(authenticated);
            assertFalse(peer.audio.isEmpty());
            int total = 0;
            for (byte[] bytes : peer.audio) {
                ByteBuffer frame = ByteBuffer.wrap(bytes);
                assertEquals(2, frame.get());
                assertEquals(2, frame.get());
                frame.getShort();
                assertEquals(UUID.fromString(id), new UUID(frame.getLong(), frame.getLong()));
                int segment = frame.getInt();
                int chunk = frame.getInt();
                long pts = frame.getLong();
                int length = frame.getInt();
                assertTrue(segment >= 0 && chunk >= 0 && pts >= 0);
                assertEquals(bytes.length - 72, length);
                assertEquals(0, length % 2);
                total += length;
            }
            assertEquals(1920, total);
            assertEquals(
                    List.of("你好。", "第二句！"),
                    speechRequests.stream()
                            .map(
                                    body -> {
                                        try {
                                            return JSON.readTree(body).path("input").asText();
                                        } catch (Exception e) {
                                            throw new RuntimeException(e);
                                        }
                                    })
                            .toList());
            peer.text("下一轮");
            peer.await("generation.completed");
            JsonNode messages = JSON.readTree(chatRequests.getLast()).path("messages");
            assertEquals(4, messages.size());
            assertEquals("assistant", messages.get(2).path("role").asText());
            assertEquals("你好。第二句！", messages.get(2).path("content").asText());
        } finally {
            peer.close();
        }
    }

    @Test
    void rejectsHttpErrorsAndTruncatedStreamsWithoutLeakingBody() throws Exception {
        var peer = new WirePeer(port);
        try {
            peer.text("fail-now");
            JsonNode failed = peer.await("generation.failed");
            assertFalse(failed.toString().contains("secret"));
            peer.text("truncated-now");
            peer.await("generation.failed");
            peer.text("recovery");
            peer.await("generation.completed");
            assertEquals(
                    2,
                    JSON.readTree(chatRequests.getLast()).path("messages").size(),
                    "only runtime instructions and current input remain after failed runs");
        } finally {
            peer.close();
        }
    }

    @Test
    void interruptCancelsSpeechAndPreventsLateAudio() throws Exception {
        int before = speechCancelled.get();
        var peer = new WirePeer(port);
        try {
            peer.text("slow-speech-now");
            String id = peer.await("generation.started").path("generation_id").asText();
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (peer.audio.isEmpty() && System.nanoTime() < end) Thread.sleep(20);
            assertFalse(peer.audio.isEmpty());
            peer.interrupt(id);
            peer.await("generation.cancelled");
            int count = peer.audio.size();
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (speechCancelled.get() == before && System.nanoTime() < end) Thread.sleep(20);
            assertTrue(speechCancelled.get() > before);
            assertNull(peer.events.poll(250, TimeUnit.MILLISECONDS));
            assertEquals(count, peer.audio.size());
        } finally {
            peer.close();
        }
    }

    @Test
    void interruptCancelsUpstreamHttpStream() throws Exception {
        int before = cancelled.get();
        var peer = new WirePeer(port);
        try {
            peer.text("slow-now");
            String id = peer.await("generation.started").path("generation_id").asText();
            peer.await("text.delta");
            peer.interrupt(id);
            peer.await("generation.cancelled");
            long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (cancelled.get() == before && System.nanoTime() < end) Thread.sleep(20);
            assertTrue(cancelled.get() > before, "HTTP stream must be cancelled");
            assertNull(peer.events.poll(250, TimeUnit.MILLISECONDS));
        } finally {
            peer.close();
        }
    }
}
