package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;

import java.util.*;
import java.util.concurrent.TimeUnit;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:transport;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
class TransportIntegrationTest {
    @LocalServerPort int port;

    @org.springframework.beans.factory.annotation.Autowired
    io.micrometer.core.instrument.MeterRegistry meters;

    @Test
    void heartbeatMetricsCoverTheRealWebSocketAndGrpcBridge() throws Exception {
        double before =
                meters.get("agent.gateway.inbound")
                        .tags("stage", "received", "type", "heartbeat")
                        .counter()
                        .count();
        double forwarded =
                meters.get("agent.gateway.inbound")
                        .tags("stage", "forwarded", "type", "heartbeat")
                        .counter()
                        .count();
        double pongs =
                meters.get("agent.gateway.outbound")
                        .tag("type", "heartbeat.pong")
                        .counter()
                        .count();
        try (var peer = new WirePeer(port)) {
            String id = UUID.randomUUID().toString();
            peer.raw(Map.of("type", "heartbeat", "request_id", id));
            assertEquals(id, peer.await("heartbeat.pong").path("request_id").asText());
            assertTrue(
                    meters.get("agent.gateway.inbound")
                                    .tags("stage", "received", "type", "heartbeat")
                                    .counter()
                                    .count()
                            > before);
            assertTrue(
                    meters.get("agent.gateway.inbound")
                                    .tags("stage", "forwarded", "type", "heartbeat")
                                    .counter()
                                    .count()
                            > forwarded);
            assertTrue(
                    meters.get("agent.gateway.outbound")
                                    .tag("type", "heartbeat.pong")
                                    .counter()
                                    .count()
                            > pongs);
            assertTrue(
                    meters.get("agent.gateway.ready.wait")
                                    .tag("outcome", "complete")
                                    .timer()
                                    .count()
                            > 0);
            assertTrue(
                    meters.get("agent.gateway.grpc.send").tag("outcome", "complete").timer().count()
                            > 0);
            assertTrue(
                    meters.getMeters().stream()
                            .filter(m -> m.getId().getName().startsWith("agent.gateway."))
                            .flatMap(m -> m.getId().getTags().stream())
                            .noneMatch(t -> t.getValue().equals(id)));
        }
    }

    @Test
    void rejectedCommandsCarryProofButConflictingAcceptedIdsDoNot() throws Exception {
        try (var peer = new WirePeer(port)) {
            String rejectedId = UUID.randomUUID().toString();
            peer.raw(
                    Map.of(
                            "type",
                            "text.submit",
                            "command_id",
                            rejectedId,
                            "client_seq",
                            1,
                            "text",
                            "   "));
            var rejected = peer.await("command.nack");
            assertEquals("empty_input", rejected.path("text").asText());
            assertEquals(rejectedId, rejected.path("command_id").asText());
            assertEquals(1, rejected.path("expected_client_seq").asLong());
            assertTrue(rejected.path("state").path("not_accepted").asBoolean());
            assertTrue(rejected.path("connection_epoch").asLong() > 0);
            String correctedId = UUID.randomUUID().toString();
            peer.raw(
                    Map.of(
                            "type",
                            "text.submit",
                            "command_id",
                            correctedId,
                            "client_seq",
                            1,
                            "text",
                            "corrected"));
            var ack = peer.acks.poll(5, TimeUnit.SECONDS);
            assertNotNull(ack);
            assertEquals(correctedId, ack.path("command_id").asText());
            peer.raw(
                    Map.of(
                            "type",
                            "text.submit",
                            "command_id",
                            correctedId,
                            "client_seq",
                            1,
                            "text",
                            "different payload"));
            var conflict = peer.await("command.nack");
            assertEquals("command_conflict", conflict.path("text").asText());
            assertEquals(correctedId, conflict.path("command_id").asText());
            assertFalse(conflict.path("state").path("not_accepted").asBoolean());
            assertEquals(2, peer.snapshot().path("expected_client_seq").asLong());
        }
    }

    @Test
    void streamsCancelsAndAcceptsAudioAcrossRealWebSocketAndGrpc() throws Exception {
        try (var peer = new WirePeer(port)) {
            var command = peer.text("你好");
            String generation = peer.await("generation.started").path("generation_id").asText();
            assertFalse(peer.await("text.delta").path("text").asText().isEmpty());
            peer.interrupt(generation);
            assertEquals(
                    generation, peer.await("generation.cancelled").path("generation_id").asText());
            assertNull(peer.events.poll(250, TimeUnit.MILLISECONDS));
            peer.acks.clear();
            peer.raw(command);
            var duplicate = peer.acks.poll(2, TimeUnit.SECONDS);
            assertNotNull(duplicate);
            assertEquals("duplicate", duplicate.path("text").asText());
            peer.audio(new byte[640]);
            String next = peer.await("generation.started").path("generation_id").asText();
            assertNotEquals(generation, next);
            assertTrue(peer.await("transcript.final").path("text").asText().contains("640"));
            assertTrue(peer.await("text.final").path("text").asText().contains("模拟 ASR"));
            peer.await("generation.completed");
        }
    }

    @Test
    void newInputCancelsOldGenerationAndRejectsInvalidAudio() throws Exception {
        try (var peer = new WirePeer(port)) {
            peer.text("旧消息");
            String old = peer.await("generation.started").path("generation_id").asText();
            peer.text("新消息😀");
            assertEquals(old, peer.await("generation.cancelled").path("generation_id").asText());
            assertNotEquals(old, peer.await("generation.started").path("generation_id").asText());
            assertTrue(peer.await("text.final").path("text").asText().contains("新消息😀"));
            peer.await("generation.completed");
            peer.binary(new byte[3]);
            assertTrue(peer.await("error").path("text").asText().contains("invalid PCM16"));
        }
    }

    @Test
    void detachedTaskCompletesAndReconnectReplaysOnlyMissingEvents() throws Exception {
        var first = new WirePeer(port);
        first.text("断线后继续任务");
        first.await("generation.started");
        var credentials = first.credentials;
        long cursor = first.cursor;
        first.close();
        try (var resumed = new WirePeer("http://127.0.0.1:" + port, credentials, cursor)) {
            boolean complete =
                    resumed.durable.stream()
                            .anyMatch(e -> e.path("type").asText().equals("generation.completed"));
            if (!complete) resumed.await("generation.completed");
            long expected = cursor + 1;
            for (var e : resumed.durable) assertEquals(expected++, e.path("server_seq").asLong());
            assertEquals(1, resumed.snapshot().path("runs").size());
            assertTrue(
                    resumed.durable.stream()
                            .noneMatch(
                                    e -> e.path("type").asText().equals("generation.cancelled")));
        }
    }

    @Test
    void separateSessionsDoNotShareReplies() throws Exception {
        try (var first = new WirePeer(port);
                var second = new WirePeer(port)) {
            first.text("private");
            first.await("generation.completed");
            assertNull(second.events.poll(200, TimeUnit.MILLISECONDS));
        }
    }
}
