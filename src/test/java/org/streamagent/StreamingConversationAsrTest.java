package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.streamagent.domain.access.*;
import org.streamagent.domain.conversation.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.speech.StreamingAsr;
import org.streamagent.gateway.api.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.speech.*;
import org.streamagent.infrastructure.output.*;
import org.streamagent.proto.ServerEvent;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class StreamingConversationAsrTest {
    static class Provider implements StreamingAsr {
        final AtomicInteger closed = new AtomicInteger();

        public boolean supports(String route) {
            return true;
        }

        public Session open(
                String route, Request request, java.util.function.Consumer<String> partial) {
            return new Session() {
                boolean done;

                public void append(byte[] pcm) {
                    partial.accept("tea");
                }

                public CompletionStage<String> finish() {
                    return CompletableFuture.completedFuture("Remember tea");
                }

                public void close() {
                    if (!done) {
                        done = true;
                        closed.incrementAndGet();
                    }
                }
            };
        }
    }

    static class Fixture extends ApplicationConversationsTest.Fixture {
        final ConversationInputs inputs;
        final ConversationRecognition recognition;
        final String id;

        Fixture(StreamingAsr provider) throws Exception {
            inputs = new ConversationInputs(conversations, base.db, base.store, access);
            recognition = new ConversationRecognition(inputs, provider);
            ReflectionTestUtils.setField(conversations, "streamingAsr", provider);
            var route = new ModelSettings.Route();
            route.setBaseUrl("http://127.0.0.1:1/v1");
            ((ModelSettings) ReflectionTestUtils.getField(conversations, "models"))
                    .getRoutes()
                    .put("media", route);
            ((ModelSettings) ReflectionTestUtils.getField(catalog, "models"))
                    .getRoutes()
                    .put("media", route);
            var binding =
                    catalog.save(
                            new ExecutionSelection.ModelBinding(
                                    "asr", 0, "ASR", true, "media", "recognize"),
                            "admin");
            var policy =
                    new SpeechPolicy(
                            "stream",
                            "1",
                            SpeechPolicy.Output.TEXT,
                            binding,
                            null,
                            "alloy",
                            1,
                            16000,
                            24000,
                            30,
                            120,
                            5,
                            5,
                            20,
                            SpeechPolicy.Recognition.STREAMING);
            conversations.publishSpeech(policy, "admin");
            conversations.publish(
                    new Conversations.Publication(
                            "voice", "1", "conversation", null, null, "stream", "1", 3600),
                    agents.get("conversation").revision(),
                    "admin");
            conversations.grant("alpha", "voice", "1", true, "admin");
            id = (String) conversations.create(caller, "create-voice", "voice", "1").get("id");
        }
    }

    @Test
    void inputFinalizationIsDurableIdempotentAndDoesNotInvokeBatchAsr() throws Exception {
        var provider = new Provider();
        try (var f = new Fixture(provider)) {
            var connection = f.conversations.connect(f.caller, f.id);
            var partial = new ArrayList<String>();
            var input = f.recognition.start(connection, "start", partial::add);
            input.append(new byte[3200]);
            assertEquals(List.of("tea"), partial);
            assertEquals(
                    0, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            var turn = input.finish("end");
            assertEquals("Remember tea", f.base.store.run(turn.runId()).text());
            assertEquals("SUBMITTED", f.inputs.view(f.caller, f.id, input.id()).get("status"));
            assertEquals(100L, f.inputs.view(f.caller, f.id, input.id()).get("audio_duration_ms"));
            assertEquals(
                    false,
                    f.inputs.view(f.caller, f.id, input.id()).get("provider_usage_available"));
            assertEquals(turn.id(), f.conversations.audioReceipt(f.caller, f.id, "end").id());
            assertEquals(
                    1, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(1, provider.closed.get());
            assertEquals(
                    1,
                    f.base.store.events(f.session(f.id), 0, 100).stream()
                            .filter(e -> e.getType().equals("transcript.final"))
                            .count());
            var wrong =
                    f.access.authenticate(
                            f.credential.apiKey(), "conversations:read", "household", "other");
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> f.inputs.view(wrong, f.id, input.id()))
                            .status);
        }
    }

    @Test
    void cancellationStaleEpochAndExpiredRecordingNeverCreateModelRun() throws Exception {
        var provider = new Provider();
        try (var f = new Fixture(provider)) {
            var connection = f.conversations.connect(f.caller, f.id);
            var a = f.recognition.start(connection, "first", text -> {});
            a.append(new byte[32]);
            a.close();
            assertEquals("CANCELLED", f.inputs.view(f.caller, f.id, a.id()).get("status"));
            var b = f.recognition.start(connection, "second", text -> {});
            f.conversations.connect(f.caller, f.id);
            assertEquals(409, assertThrows(ApiProblem.class, () -> b.append(new byte[32])).status);
            b.close();
            var current = f.conversations.connect(f.caller, f.id);
            var c = f.recognition.start(current, "third", text -> {});
            f.base.db.update(
                    "UPDATE agent_conversation_input SET deadline=? WHERE input_id=?",
                    f.base.store.now() - 1,
                    c.id());
            f.inputs.expire();
            assertEquals("ABANDONED", f.inputs.view(f.caller, f.id, c.id()).get("status"));
            assertThrows(ApiProblem.class, () -> c.append(new byte[32]));
            c.close();
            assertEquals(
                    0, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(3, provider.closed.get());
        }
    }

    @Test
    void actualGatewayStreamsPartialBeforeEndAndReplaysLostEndReceipt() throws Exception {
        var ended = new AtomicInteger();
        var upstreamClosed = new AtomicInteger();
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.get(
                                                "/asr",
                                                (request, response) ->
                                                        response.sendWebsocket(
                                                                (in, out) ->
                                                                        out.sendString(
                                                                                in.receive()
                                                                                        .asString()
                                                                                        .doFinally(
                                                                                                signal ->
                                                                                                        upstreamClosed
                                                                                                                .incrementAndGet())
                                                                                        .concatMap(
                                                                                                value -> {
                                                                                                    if (value
                                                                                                            .contains(
                                                                                                                    "asr.start"))
                                                                                                        return Mono
                                                                                                                .empty();
                                                                                                    if (value
                                                                                                                    .contains(
                                                                                                                            "asr.end")
                                                                                                            && ended
                                                                                                                            .incrementAndGet()
                                                                                                                    > 1)
                                                                                                        return Mono
                                                                                                                .never();
                                                                                                    if (value
                                                                                                            .contains(
                                                                                                                    "asr.end"))
                                                                                                        return Mono
                                                                                                                .just(
                                                                                                                        "{\"type\":\"asr.final\",\"text\":\"Remember"
                                                                                                                            + " tea\"}");
                                                                                                    return Mono
                                                                                                            .just(
                                                                                                                    "{\"type\":\"asr.partial\",\"text\":\"tea\"}");
                                                                                                })))))
                        .bindNow();
        var routes = new StreamingAsrRoutes();
        var route = new StreamingAsrRoutes.Route();
        route.setUrl("ws://127.0.0.1:" + upstream.port() + "/asr");
        route.setApiKey("asr-key");
        routes.getRoutes().put("media", route);
        routes.validate();
        var provider = new WebSocketStreamingAsr(routes, ApiPlatformTest.JSON);
        try (var f = new Fixture(provider);
                var notifications = new ApiEventNotifications()) {
            var database = new DatabaseTasks();
            var audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent event) {
                            return event;
                        }

                        public ServerEvent hydrate(ServerEvent event) {
                            return event;
                        }
                    };
            var events =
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
                            events,
                            streams,
                            new ApiTransport(true),
                            f.access,
                            database,
                            ApiPlatformTest.JSON,
                            f.base.store);
            ReflectionTestUtils.setField(handler, "recognition", f.recognition);
            var gateway =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .handle(
                                    new ReactorHttpHandlerAdapter(
                                            WebHttpHandlerBuilder.webHandler(handler).build()))
                            .bindNow();
            var http = HttpClient.newHttpClient();
            WebSocket socket = null;
            try {
                var listener = new ConversationTransportIntegrationTest.Listener();
                socket =
                        http.newWebSocketBuilder()
                                .header("X-API-Key", f.credential.apiKey())
                                .header("X-Agent-Tenant", "household")
                                .header("X-Agent-Subject", "user-1")
                                .buildAsync(
                                        URI.create(
                                                "ws://127.0.0.1:"
                                                        + gateway.port()
                                                        + "/api/v1/conversations/"
                                                        + f.id
                                                        + "/stream"),
                                        listener)
                                .get(5, TimeUnit.SECONDS);
                socket.sendText("{\"type\":\"audio.start\",\"command_id\":\"start\"}", true)
                        .get(5, TimeUnit.SECONDS);
                var start = listener.next("conversation.command.accepted");
                String input = start.path("data").path("result").path("input_id").asText();
                assertFalse(input.isBlank());
                socket.sendText(
                                "{\"type\":\"audio.chunk\",\"pcm_base64\":\""
                                        + Base64.getEncoder().encodeToString(new byte[320])
                                        + "\"}",
                                true)
                        .get(5, TimeUnit.SECONDS);
                assertEquals(
                        "tea",
                        listener.next("conversation.transcript.partial")
                                .path("data")
                                .path("text")
                                .asText());
                listener.next("conversation.command.accepted");
                assertEquals(
                        0,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
                socket.sendText("{\"type\":\"audio.end\",\"command_id\":\"end\"}", true)
                        .get(5, TimeUnit.SECONDS);
                String turn =
                        listener.next("conversation.command.accepted")
                                .path("data")
                                .path("result")
                                .path("turn")
                                .path("turn_id")
                                .asText();
                assertFalse(turn.isBlank());
                assertEquals(
                        "Remember tea",
                        listener.next("transcript.final").path("data").path("text").asText());
                socket.sendText("{\"type\":\"audio.end\",\"command_id\":\"end\"}", true)
                        .get(5, TimeUnit.SECONDS);
                assertEquals(
                        turn,
                        listener.next("conversation.command.accepted")
                                .path("data")
                                .path("result")
                                .path("turn")
                                .path("turn_id")
                                .asText());
                assertEquals(
                        1,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
                socket.sendText("{\"type\":\"audio.start\",\"command_id\":\"start-again\"}", true)
                        .get(5, TimeUnit.SECONDS);
                String abandoned =
                        listener.next("conversation.command.accepted")
                                .path("data")
                                .path("result")
                                .path("input_id")
                                .asText();
                socket.sendText("{\"type\":\"audio.chunk\",\"pcm_base64\":\"AAAAAA==\"}", true)
                        .get(5, TimeUnit.SECONDS);
                listener.next("conversation.command.accepted");
                listener.next("conversation.transcript.partial");
                socket.sendText("{\"type\":\"audio.end\",\"command_id\":\"end-again\"}", true)
                        .get(5, TimeUnit.SECONDS);
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(() -> ended.get() == 2);
                socket.abort();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(() -> upstreamClosed.get() == 2);
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(
                                () ->
                                        !"STREAMING"
                                                .equals(
                                                        f.inputs
                                                                .view(f.caller, f.id, abandoned)
                                                                .get("status")));
                assertEquals(
                        1,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            } finally {
                if (socket != null) socket.abort();
                http.close();
                gateway.disposeNow();
                database.close();
            }
        } finally {
            provider.shutdown();
            upstream.disposeNow();
        }
    }
}
