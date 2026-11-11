package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.streamagent.bootstrap.rpc.GrpcTransport;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.*;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.*;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:governance;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.transport.heartbeat-interval-ms=200",
            "agent.transport.heartbeat-timeout-ms=3000",
            "agent.transport.connect-timeout-ms=800",
            "agent.transport.ack-timeout-ms=1500",
            "agent.gateway.allowed-origins=https://agent.example.test",
            "agent.transport.max-connections=2",
            "agent.transport.commands-per-second=1",
            "agent.transport.command-burst=2"
        })
@Import(ConnectionGovernanceTest.FastText.class)
class ConnectionGovernanceTest {
    @TestConfiguration
    static class FastText {
        @Bean
        @Primary
        Models fastText() {
            return new Models() {
                public Flux<String> chat(List<Message> messages) {
                    return Flux.range(0, 800).map(i -> "文字");
                }

                public Mono<String> transcribe(byte[] pcm) {
                    return Mono.just("text");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "test";
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired DurableStore store;
    @Autowired GrpcTransport grpc;

    @Test
    void heartbeatRoundTripDoesNotConsumeDurableSequencesAndIdleCloses() throws Exception {
        try (var peer = new WirePeer(port)) {
            peer.raw(Map.of("type", "heartbeat", "request_id", "probe"));
            var pong = peer.await("heartbeat.pong");
            assertEquals("probe", pong.path("request_id").asText());
            assertEquals(0, pong.path("server_seq").asLong());
            assertEquals(0, peer.cursor);
            assertNotNull(peer.closed.get(6, TimeUnit.SECONDS));
        }
    }

    @Test
    void serverProbesKeepTimerThrottledClientsAliveWithoutDurableWrites() throws Exception {
        try (var peer = new WirePeer(port)) {
            long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(6500);
            while (System.nanoTime() < end) {
                var probe = peer.await("heartbeat.ping", 2);
                assertEquals(0, probe.path("server_seq").asLong());
                assertFalse(probe.path("request_id").asText().isBlank());
                peer.raw(
                        Map.of(
                                "type",
                                "heartbeat",
                                "request_id",
                                probe.path("request_id").asText()));
                assertEquals(
                        probe.path("request_id"),
                        peer.await("heartbeat.pong", 2).path("request_id"));
                assertFalse(peer.closed.isDone());
            }
            assertEquals(0, peer.cursor);
            assertEquals(0, peer.snapshot().path("server_seq").asLong());
            assertEquals(1, peer.next);
            // Server probes alone must not keep an unresponsive client alive.
            assertNotNull(peer.closed.get(6, TimeUnit.SECONDS));
        }
    }

    @Test
    void missingAckBoundsDeliveryButWorkerCompletesAndReplayRecoversEverything() throws Exception {
        try (var peer = new WirePeer(port)) {
            peer.autoAck = false;
            peer.text("slow client");
            String id = peer.await("generation.started").path("run_id").asText();
            peer.closed.get(5, TimeUnit.SECONDS);
            assertEquals(32, peer.durable.size());
            assertEquals("COMPLETED", store.run(id).status());
            try (var resumed = new WirePeer("http://127.0.0.1:" + port, peer.credentials, 0)) {
                if (resumed.durable.stream()
                        .noneMatch(e -> e.path("type").asText().equals("generation.completed")))
                    resumed.await("generation.completed");
                long seq = 1;
                for (var event : resumed.durable)
                    assertEquals(seq++, event.path("server_seq").asLong());
                assertEquals(
                        "文字".repeat(800),
                        resumed.durable.stream()
                                .filter(e -> e.path("type").asText().equals("text.delta"))
                                .map(e -> e.path("text").asText())
                                .reduce("", String::concat));
            }
        }
    }

    @Test
    void commandFloodClosesWithoutAcceptingThirdCommand() throws Exception {
        try (var peer = new WirePeer(port)) {
            var command = peer.text("rate");
            peer.raw(command);
            peer.raw(command);
            peer.closed.get(5, TimeUnit.SECONDS);
            assertEquals(1, peer.snapshot().path("runs").size());
        }
    }

    @Test
    void connectionLimitRejectsAndReleasesPermits() throws Exception {
        try (var first = new WirePeer(port);
                var second = new WirePeer(port)) {
            var closed = new CompletableFuture<Integer>();
            var ws =
                    HttpClient.newHttpClient()
                            .newWebSocketBuilder()
                            .buildAsync(
                                    URI.create("ws://127.0.0.1:" + port + "/ws"),
                                    new WebSocket.Listener() {
                                        public void onOpen(WebSocket socket) {
                                            socket.request(1);
                                        }

                                        public CompletionStage<?> onClose(
                                                WebSocket socket, int code, String reason) {
                                            closed.complete(code);
                                            return null;
                                        }
                                    })
                            .join();
            try {
                assertEquals(1013, closed.get(3, TimeUnit.SECONDS));
            } finally {
                ws.abort();
            }
            first.ws.sendClose(1000, "done").join();
            first.closed.get(3, TimeUnit.SECONDS);
            try (var replacement = new WirePeer(port)) {
                assertNotNull(replacement.credentials);
            }
        }
    }

    @Test
    void oversizedUtf8FrameClosesBeforeAcceptingACommand() throws Exception {
        try (var peer = new WirePeer(port)) {
            peer.text("界".repeat(12000));
            assertTrue(peer.closed.handle((code, error) -> true).get(3, TimeUnit.SECONDS));
            assertEquals(0, peer.snapshot().path("runs").size());
        }
    }

    @Test
    void explicitHttpsOriginIsAllowedAndOtherOriginsAreRejected() throws Exception {
        com.fasterxml.jackson.databind.JsonNode credentials;
        try (var peer = new WirePeer(port)) {
            credentials = peer.credentials;
            peer.ws.sendClose(1000, "done").join();
            peer.closed.get(3, TimeUnit.SECONDS);
        }
        var ready = new CompletableFuture<Boolean>();
        var allowed =
                HttpClient.newHttpClient()
                        .newWebSocketBuilder()
                        .header("Origin", "https://agent.example.test")
                        .buildAsync(
                                URI.create("ws://127.0.0.1:" + port + "/ws"),
                                new WebSocket.Listener() {
                                    final StringBuilder text = new StringBuilder();

                                    public void onOpen(WebSocket socket) {
                                        socket.request(1);
                                    }

                                    public CompletionStage<?> onText(
                                            WebSocket socket, CharSequence part, boolean last) {
                                        text.append(part);
                                        if (last) {
                                            try {
                                                if (WirePeer.JSON
                                                        .readTree(text.toString())
                                                        .path("type")
                                                        .asText()
                                                        .equals("session.ready"))
                                                    ready.complete(true);
                                            } catch (Exception e) {
                                                ready.completeExceptionally(e);
                                            }
                                            text.setLength(0);
                                        }
                                        socket.request(1);
                                        return null;
                                    }
                                })
                        .join();
        try {
            allowed.sendText(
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
            assertTrue(ready.get(3, TimeUnit.SECONDS));
            var denied = new CompletableFuture<Integer>();
            var rejected =
                    HttpClient.newHttpClient()
                            .newWebSocketBuilder()
                            .header("Origin", "https://other.example.test")
                            .buildAsync(
                                    URI.create("ws://127.0.0.1:" + port + "/ws"),
                                    new WebSocket.Listener() {
                                        public void onOpen(WebSocket socket) {
                                            socket.request(1);
                                        }

                                        public CompletionStage<?> onClose(
                                                WebSocket socket, int code, String reason) {
                                            denied.complete(code);
                                            return null;
                                        }
                                    })
                            .join();
            try {
                assertEquals(1008, denied.get(3, TimeUnit.SECONDS));
            } finally {
                rejected.abort();
            }
        } finally {
            allowed.abort();
        }
    }

    @Test
    void grpcClientWithoutResumeIsTimedOut() throws Exception {
        var ended = new CompletableFuture<io.grpc.Status>();
        var input =
                org.streamagent.proto.SessionServiceGrpc.newStub(grpc.channel())
                        .connect(
                                new io.grpc.stub.StreamObserver<
                                        org.streamagent.proto.ServerEvent>() {
                                    public void onNext(org.streamagent.proto.ServerEvent event) {}

                                    public void onError(Throwable error) {
                                        ended.complete(io.grpc.Status.fromThrowable(error));
                                    }

                                    public void onCompleted() {
                                        ended.complete(io.grpc.Status.OK);
                                    }
                                });
        assertEquals(
                io.grpc.Status.Code.FAILED_PRECONDITION, ended.get(3, TimeUnit.SECONDS).getCode());
        input.onCompleted();
    }
}
