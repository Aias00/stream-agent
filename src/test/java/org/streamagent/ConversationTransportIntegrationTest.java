package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.infrastructure.output.*;
import org.streamagent.proto.ServerEvent;

import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class ConversationTransportIntegrationTest {
    @Test
    void realWebSocketAcceptsTurnsReplaysEventsAndRejectsStaleConnection() throws Exception {
        try (var f = new ApplicationConversationsTest.Fixture();
                var notifications = new ApiEventNotifications()) {
            var database = new DatabaseTasks();
            var audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent e) {
                            return e;
                        }

                        public ServerEvent hydrate(ServerEvent e) {
                            return e;
                        }
                    };
            var source =
                    new ConversationEvents(
                            f.conversations,
                            f.base.store,
                            notifications,
                            f.governance,
                            f.base.db,
                            audio);
            var streams =
                    new ApiEventStreams(
                            f.events,
                            database,
                            Duration.ofSeconds(20),
                            Duration.ofSeconds(2),
                            Duration.ofMillis(20));
            var handler =
                    new ConversationWebSockets(
                            f.conversations,
                            source,
                            streams,
                            new ApiTransport(true),
                            f.access,
                            database,
                            ApiPlatformTest.JSON,
                            f.base.store);
            var server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .handle(
                                    new ReactorHttpHandlerAdapter(
                                            WebHttpHandlerBuilder.webHandler(handler).build()))
                            .bindNow();
            var client = HttpClient.newHttpClient();
            WebSocket socket = null, next = null;
            try {
                String id = f.create();
                var listener = new Listener();
                socket =
                        client.newWebSocketBuilder()
                                .header("X-API-Key", f.credential.apiKey())
                                .header("X-Agent-Tenant", "household")
                                .header("X-Agent-Subject", "user-1")
                                .buildAsync(
                                        URI.create(
                                                "ws://127.0.0.1:"
                                                        + server.port()
                                                        + "/api/v1/conversations/"
                                                        + id
                                                        + "/stream"),
                                        listener)
                                .get(5, TimeUnit.SECONDS);
                socket.sendText(
                                "{\"type\":\"text.submit\",\"command_id\":\"hello\",\"text\":\"remember"
                                    + " tea\"}",
                                true)
                        .get(5, TimeUnit.SECONDS);
                JsonNode receipt = listener.next("conversation.command.accepted");
                String run =
                        receipt.path("data").path("result").path("turn").path("run_id").asText();
                assertFalse(run.isBlank());
                JsonNode created = listener.next("run.created");
                assertEquals(id, created.path("data").path("conversation_id").asText());
                assertEquals(run, created.path("data").path("run_id").asText());
                var claimed = f.base.store.claim(run, "worker", 60000);
                assertNotNull(claimed);
                f.base.store.complete(claimed, "Tea remembered");
                assertEquals(
                        "Tea remembered",
                        listener.next("generation.completed").path("data").path("text").asText());
                var replay = new Listener();
                next =
                        client.newWebSocketBuilder()
                                .header("X-API-Key", f.credential.apiKey())
                                .header("X-Agent-Tenant", "household")
                                .header("X-Agent-Subject", "user-1")
                                .header("Last-Event-ID", created.path("id").asText())
                                .buildAsync(
                                        URI.create(
                                                "ws://127.0.0.1:"
                                                        + server.port()
                                                        + "/api/v1/conversations/"
                                                        + id
                                                        + "/stream"),
                                        replay)
                                .get(5, TimeUnit.SECONDS);
                assertEquals(
                        "Tea remembered",
                        replay.next("generation.completed").path("data").path("text").asText());
                socket.sendText(
                        "{\"type\":\"text.submit\",\"command_id\":\"stale\",\"text\":\"must not"
                                + " run\"}",
                        true);
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .until(() -> listener.closed.isDone());
                assertEquals(
                        1,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            } finally {
                if (socket != null) socket.abort();
                if (next != null) next.abort();
                client.close();
                server.disposeNow();
                database.close();
            }
        }
    }

    @Test
    void conversationEventsValidateOwnershipCursorFloorAndRevokedKey() throws Exception {
        try (var f = new ApplicationConversationsTest.Fixture();
                var notifications = new ApiEventNotifications()) {
            var audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent e) {
                            return e;
                        }

                        public ServerEvent hydrate(ServerEvent e) {
                            return e;
                        }
                    };
            var source =
                    new ConversationEvents(
                            f.conversations,
                            f.base.store,
                            notifications,
                            f.governance,
                            f.base.db,
                            audio);
            String id = f.create();
            f.turn(id, "first", "hello");
            var wrong =
                    f.access.authenticate(
                            f.credential.apiKey(), "conversations:read", "household", "other");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> source.open(wrong, id, null, true, 1, null))
                            .status);
            assertThrows(
                    ApiProblem.class,
                    () -> source.open(f.caller, id, "different:1", true, 1, null));
            var sub = source.open(f.caller, id, null, true, 1, null);
            try {
                assertFalse(source.read(sub, 0).events().isEmpty());
                f.access.revoke("alpha", f.caller.keyId(), "admin");
                assertEquals(401, assertThrows(ApiProblem.class, () -> source.read(sub, 0)).status);
            } finally {
                source.close(sub);
            }
            var rotated =
                    f.access.authenticate(
                            f.key("alpha").apiKey(), "conversations:read", "household", "user-1");
            f.base.db.update(
                    "UPDATE agent_session SET event_floor=1 WHERE session_id=?", f.session(id));
            assertEquals(
                    410,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> source.open(rotated, id, null, true, 1, null))
                            .status);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_stream_lease", Integer.class));
        }
    }

    static class Listener implements WebSocket.Listener {
        final BlockingQueue<JsonNode> frames = new LinkedBlockingQueue<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final StringBuilder partial = new StringBuilder();

        public void onOpen(WebSocket socket) {
            socket.request(1);
        }

        public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
            partial.append(data);
            if (last) {
                try {
                    frames.add(ApiPlatformTest.JSON.readTree(partial.toString()));
                } catch (Exception e) {
                    closed.completeExceptionally(e);
                }
                partial.setLength(0);
            }
            socket.request(1);
            return CompletableFuture.completedFuture(null);
        }

        public CompletionStage<?> onClose(WebSocket socket, int code, String reason) {
            closed.complete(code);
            return CompletableFuture.completedFuture(null);
        }

        public void onError(WebSocket socket, Throwable error) {
            closed.completeExceptionally(error);
        }

        JsonNode next(String event) throws Exception {
            var unmatched = new ArrayList<JsonNode>();
            try {
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(8);
                while (System.nanoTime() < deadline) {
                    var frame = frames.poll(200, TimeUnit.MILLISECONDS);
                    if (frame != null) {
                        if (event.equals(frame.path("event").asText())) return frame;
                        unmatched.add(frame);
                    }
                }
                throw new AssertionError("Missing event " + event);
            } finally {
                frames.addAll(unmatched);
            }
        }
    }
}
