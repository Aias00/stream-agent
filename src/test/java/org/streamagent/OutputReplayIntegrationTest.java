package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.output.AudioBlobs;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:output-replay;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.output.blob-dir=target/test-audio"
        })
@Import(OutputReplayIntegrationTest.FixtureModels.class)
class OutputReplayIntegrationTest {
    @TestConfiguration
    static class FixtureModels {
        @Bean
        @Primary
        Models fixtureBackend() {
            return new Models() {
                public Flux<String> chat(List<Message> messages) {
                    return Flux.just("甲", "乙", "丙").delayElements(Duration.ofMillis(60));
                }

                public Mono<String> transcribe(byte[] bytes) {
                    return Mono.just("录音");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.just(new byte[4800], new byte[4800]);
                }

                public String mode() {
                    return "test";
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired DurableStore store;
    @Autowired org.springframework.jdbc.core.JdbcTemplate jdbc;

    @Test
    void everyDisconnectedOutputIsReplayedEvenAfterCompletion() throws Exception {
        var first = new WirePeer(port);
        first.text("offline");
        String id = first.await("generation.started").path("run_id").asText();
        var credentials = first.credentials;
        long cursor = 0;
        first.close(); // Replay the complete log; the first socket may already have received a
        // prefix.
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!store.run(id).status().equals("COMPLETED") && System.nanoTime() < end)
            Thread.sleep(20);
        assertEquals("COMPLETED", store.run(id).status());
        try (var peer = new WirePeer("http://127.0.0.1:" + port, credentials, cursor)) {
            assertEquals(2, peer.audio.size());
            assertEquals(
                    "甲乙丙",
                    peer.durable.stream()
                            .filter(e -> e.path("type").asText().equals("text.delta"))
                            .map(e -> e.path("text").asText())
                            .reduce("", String::concat));
            long expected = cursor + 1;
            for (var event : peer.durable)
                assertEquals(expected++, event.path("server_seq").asLong());
            var bodies =
                    peer.audio.stream().map(a -> Base64.getEncoder().encodeToString(a)).toList();
            try (var replay = new WirePeer("http://127.0.0.1:" + port, credentials, cursor)) {
                assertEquals(
                        bodies,
                        replay.audio.stream()
                                .map(a -> Base64.getEncoder().encodeToString(a))
                                .toList());
            }
        }
    }

    @Test
    void missingBlobReportsFailureWithoutSkippingItsSequence() throws Exception {
        var first = new WirePeer(port);
        first.text("missing");
        String id = first.await("generation.started").path("run_id").asText();
        var credentials = first.credentials;
        first.close();
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!store.run(id).status().equals("COMPLETED") && System.nanoTime() < end)
            Thread.sleep(20);
        var missing =
                store.events(credentials.path("session_id").asText(), 0, 100).stream()
                        .filter(e -> e.getType().equals("audio.chunk"))
                        .findFirst()
                        .orElseThrow();
        java.nio.file.Files.delete(
                java.nio.file.Path.of("target/test-audio", missing.getAudioRef()));
        var messages =
                new java.util.concurrent.LinkedBlockingQueue<
                        com.fasterxml.jackson.databind.JsonNode>();
        var binary = new java.util.concurrent.atomic.AtomicInteger();
        var ws =
                java.net.http.HttpClient.newHttpClient()
                        .newWebSocketBuilder()
                        .buildAsync(
                                java.net.URI.create("ws://127.0.0.1:" + port + "/ws"),
                                new java.net.http.WebSocket.Listener() {
                                    final StringBuilder text = new StringBuilder();

                                    public void onOpen(java.net.http.WebSocket socket) {
                                        socket.request(1);
                                    }

                                    public java.util.concurrent.CompletionStage<?> onText(
                                            java.net.http.WebSocket socket,
                                            CharSequence data,
                                            boolean last) {
                                        text.append(data);
                                        if (last) {
                                            try {
                                                messages.add(
                                                        WirePeer.JSON.readTree(text.toString()));
                                            } catch (Exception ex) {
                                                throw new RuntimeException(ex);
                                            }
                                            text.setLength(0);
                                        }
                                        socket.request(1);
                                        return null;
                                    }

                                    public java.util.concurrent.CompletionStage<?> onBinary(
                                            java.net.http.WebSocket socket,
                                            java.nio.ByteBuffer bytes,
                                            boolean last) {
                                        binary.incrementAndGet();
                                        socket.request(1);
                                        return null;
                                    }
                                })
                        .join();
        try {
            ws.sendText(
                            WirePeer.JSON.writeValueAsString(
                                    Map.of(
                                            "type",
                                            "session.resume",
                                            "session_id",
                                            credentials.path("session_id").asText(),
                                            "resume_token",
                                            credentials.path("resume_token").asText(),
                                            "client_stream_id",
                                            credentials.path("client_stream_id").asText(),
                                            "last_server_seq",
                                            0)),
                            true)
                    .join();
            long max = 0;
            boolean error = false;
            end = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (System.nanoTime() < end) {
                var e = messages.poll(100, TimeUnit.MILLISECONDS);
                if (e == null) continue;
                max = Math.max(max, e.path("server_seq").asLong());
                if (e.path("type").asText().equals("recovery.error")) {
                    error = true;
                    break;
                }
            }
            assertTrue(error);
            assertEquals(0, binary.get());
            assertEquals(missing.getServerSeq() - 1, max);
        } finally {
            ws.abort();
            new AudioBlobs("target/test-audio")
                    .externalize(
                            missing.toBuilder()
                                    .setAudio(
                                            com.google.protobuf.ByteString.copyFrom(new byte[4800]))
                                    .build());
        }
    }

    @Test
    void retentionGapReturnsSnapshotInsteadOfSilentlySkipping() throws Exception {
        var peer = new WirePeer(port);
        peer.text("snapshot");
        String id = peer.await("generation.started").path("run_id").asText();
        peer.await("generation.completed");
        var credentials = peer.credentials;
        long high = peer.cursor;
        long audioOutput =
                store.events(credentials.path("session_id").asText(), 0, 100).stream()
                        .filter(e -> e.getType().equals("audio.chunk"))
                        .mapToLong(e -> e.getOutputSeq())
                        .max()
                        .orElseThrow();
        peer.raw(Map.of("type", "playback.ack", "generation_id", id, "output_seq", audioOutput));
        Thread.sleep(100);
        peer.close();
        var binding =
                store.attach(
                        credentials.path("session_id").asText(),
                        credentials.path("resume_token").asText(),
                        credentials.path("client_stream_id").asText(),
                        high);
        store.acknowledge(binding, high, high);
        store.played(binding, id, audioOutput);
        jdbc.update("UPDATE agent_event SET created_at=0 WHERE session_id=?", binding.sessionId());
        jdbc.update("UPDATE agent_outbox SET published=1 WHERE session_id=?", binding.sessionId());
        assertTrue(store.trim(binding.sessionId(), 1) > 0);
        try (var resumed = new WirePeer("http://127.0.0.1:" + port, credentials, 0)) {
            // WirePeer records controls discarded while waiting for session.ready separately.
            assertTrue(
                    resumed.controls.stream()
                            .anyMatch(e -> e.path("type").asText().equals("recovery.gap")));
            var gap =
                    resumed.controls.stream()
                            .filter(e -> e.path("type").asText().equals("recovery.gap"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(high, gap.path("state").path("server_seq").asLong());
        }
    }
}
