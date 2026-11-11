package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.websocket.WebSocketWriteConfiguration;
import org.streamagent.infrastructure.output.ApiEventNotifications;

import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

/** Real HTTP upgrades and WebSocket frames through the production handler and event publisher. */
class ApplicationTaskWebSocketHttpTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "private-application-header-key";
    private static final ApiAccess.Principal CALLER =
            new ApiAccess.Principal("app", "key", Set.of("tasks:read"));

    private static String route(int protocol, String task) {
        return "/api/v" + protocol + "/tasks/" + task + "/events/ws";
    }

    @Test
    void everyProtocolUsesItsOwnSourceAndPreservesTheDurableJsonEnvelope() throws Exception {
        try (var f = new Fixture(true, true)) {
            for (int protocol = 1; protocol <= 3; protocol++) {
                var peer = f.connect(route(protocol, "done"), Map.of("Last-Event-ID", "done:1"));
                var frames = peer.complete();
                assertEquals("stream.comment", frames.getFirst().path("event").asText());
                assertEquals(1000, frames.getFirst().path("retry_ms").asInt());
                assertFalse(frames.getFirst().has("id"));
                var event =
                        frames.stream().filter(value -> value.has("id")).findFirst().orElseThrow();
                assertEquals("done:2", event.path("id").asText());
                assertEquals("task.completed", event.path("event").asText());
                assertEquals(protocol, event.path("data").path("source_protocol").asInt());
                verify(f.source(protocol)).open(CALLER, "done", "done:1", false, protocol, null);
            }
            await(() -> f.live.isEmpty());
        }
    }

    @Test
    void failedAuthenticationOwnershipCursorAndAdmissionStayHttpErrors() throws Exception {
        try (var f = new Fixture(true, true)) {
            assertEquals(401, f.reject(route(1, "done"), Map.of(), false));
            assertEquals(401, f.reject(route(1, "done"), Map.of("X-API-Key", "wrong"), false));
            assertEquals(
                    401,
                    f.reject(route(1, "done"), Map.of("Authorization", "Bearer invalid"), true));
            for (var entry :
                    Map.of("foreign", 404, "cursor", 400, "limited", 429, "unavailable", 503)
                            .entrySet())
                assertEquals(entry.getValue(), f.reject(route(1, entry.getKey()), Map.of(), true));
            assertEquals(400, f.reject(route(3, "done") + "?preview=true", Map.of(), true));
            assertEquals(400, f.reject(route(2, "done") + "?api_key=never-in-url", Map.of(), true));
            assertEquals(
                    400,
                    f.reject(
                            route(2, "done"),
                            Map.of("Sec-WebSocket-Protocol", "never-in-subprotocol"),
                            true));
            assertEquals(
                    400,
                    f.reject(route(2, "done") + "?preview=true&preview=false", Map.of(), true));
            assertTrue(f.live.isEmpty());
        }
    }

    @Test
    void disabledProtocolsAndHttpsRequirementsCannotBeBypassedByUpgrade() throws Exception {
        try (var f = new Fixture(false, false)) {
            assertEquals(404, f.reject(route(2, "done"), Map.of(), true));
            assertEquals(404, f.reject(route(3, "done"), Map.of(), true));
            verifyNoInteractions(f.v3);
        }
        try (var f = new Fixture(true, true, false)) {
            assertEquals(403, f.reject(route(1, "done"), Map.of(), true));
            assertTrue(f.live.isEmpty());
        }
    }

    @Test
    void encodedAndMatrixPathsReceiveTheSameAuthenticationAndStreamHandling() throws Exception {
        try (var f = new Fixture(true, true)) {
            var peer = f.connect("/%61pi;v=1/v2/tasks/done/%65vents/w%73;v=1", Map.of());
            assertTrue(
                    peer.complete().stream()
                            .anyMatch(frame -> "done:1".equals(frame.path("id").asText())));
            await(() -> f.live.isEmpty());
        }
    }

    @Test
    void applicationMessagesCloseWithPolicyViolationAndReleaseOnlyTheObserver() throws Exception {
        try (var f = new Fixture(true, true)) {
            var peer = f.connect(route(1, "live") + "?consumer=food", Map.of());
            peer.first.get(3, TimeUnit.SECONDS);
            peer.socket.sendText("{\"type\":\"task.cancel\"}", true).get(3, TimeUnit.SECONDS);
            assertEquals(1008, peer.closed.get(3, TimeUnit.SECONDS));
            await(() -> f.live.isEmpty());
            verify(f.v1).open(CALLER, "live", null, false, 1, "food");
            verify(f.v1, never()).ack(any(), anyString(), anyString(), anyString(), anyInt());
            var another = f.connect(route(1, "live"), Map.of());
            another.first.get(3, TimeUnit.SECONDS);
            another.socket.sendClose(WebSocket.NORMAL_CLOSURE, "finished").get(3, TimeUnit.SECONDS);
            another.closed.get(3, TimeUnit.SECONDS);
            await(() -> f.live.isEmpty());
        }
    }

    @Test
    void subscriptionRevocationIsABoundedControlFrameWithoutAnEventId() throws Exception {
        try (var f = new Fixture(true, true)) {
            var peer = f.connect(route(1, "revoked"), Map.of());
            var frames = peer.complete();
            var error = frames.getLast();
            assertEquals("stream.error", error.path("event").asText());
            assertFalse(error.has("id"));
            assertEquals("INVALID_API_KEY", error.path("data").path("code").asText());
            assertFalse(error.path("data").path("retryable").asBoolean());
            await(() -> f.live.isEmpty());
        }
    }

    @Test
    void completedHttpHandshakeDoesNotReleaseAnOngoingWebSocketLease() throws Exception {
        try (var f = new Fixture(true, true)) {
            var peer = f.connect(route(3, "live"), Map.of());
            peer.first.get(3, TimeUnit.SECONDS);
            Thread.sleep(100);
            assertEquals(
                    1, f.live.size(), "HTTP upgrade completion must hand cleanup to the socket");
            assertFalse(peer.closed.isDone());
            peer.socket.sendClose(WebSocket.NORMAL_CLOSURE, "finished").get(3, TimeUnit.SECONDS);
            peer.closed.get(3, TimeUnit.SECONDS);
            await(() -> f.live.isEmpty());
        }
    }

    @Test
    void ordinaryHttpUpgradeFailureReleasesTheLeaseAndReturnsASanitizedProblem() throws Exception {
        try (var f = new Fixture(true, true)) {
            var request =
                    HttpRequest.newBuilder(f.http(route(1, "done")))
                            .header("X-API-Key", KEY)
                            .GET()
                            .build();
            var response = f.http.send(request, HttpResponse.BodyHandlers.ofString());
            assertEquals(400, response.statusCode());
            assertTrue(
                    response.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .startsWith("application/problem+json"));
            assertFalse(response.body().contains(KEY));
            verify(f.v1).open(CALLER, "done", null, false, 1, null);
            await(() -> f.live.isEmpty());
        }
    }

    @Test
    void cancellationWhileDatabaseAdmissionFinishesReleasesTheLateLease() throws Exception {
        try (var f = new Fixture(true, true)) {
            var entered = new CountDownLatch(1);
            var resume = new CountDownLatch(1);
            doAnswer(
                            call -> {
                                entered.countDown();
                                assertTrue(resume.await(3, TimeUnit.SECONDS));
                                return f.open(1, call.getArgument(1), null, false, null);
                            })
                    .when(f.v1)
                    .open(eq(CALLER), eq("late"), isNull(), eq(false), eq(1), isNull());
            var request =
                    MockServerHttpRequest.get("http://127.0.0.1" + route(1, "late"))
                            .remoteAddress(new java.net.InetSocketAddress("127.0.0.1", 1))
                            .header("X-API-Key", KEY)
                            .build();
            var pending = f.handler.handle(MockServerWebExchange.from(request)).subscribe();
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            pending.dispose();
            resume.countDown();
            await(() -> f.closed.get() > 0);
            assertTrue(f.live.isEmpty());
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }

    private static final class Fixture implements AutoCloseable {
        final DatabaseTasks database = new DatabaseTasks();
        final ApiAccess access = mock(ApiAccess.class);
        final TaskEventSource v1 = mock(TaskEventSource.class), v3 = mock(TaskEventSource.class);
        final ApiEventNotifications notifications = new ApiEventNotifications();
        final Set<String> live = ConcurrentHashMap.newKeySet();
        final AtomicInteger closed = new AtomicInteger();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ApplicationTaskWebSockets handler;
        final DisposableServer server;
        final HttpClient http =
                HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3)).build();

        Fixture(boolean second, boolean third) {
            this(second, third, true);
        }

        Fixture(boolean second, boolean third, boolean insecure) {
            when(access.authenticate(anyString(), eq("tasks:read"), eq(""), eq("")))
                    .thenAnswer(
                            call -> {
                                if (!KEY.equals(call.getArgument(0)))
                                    throw new ApiProblem(401, "INVALID_API_KEY");
                                return CALLER;
                            });
            setup(v1);
            setup(v3);
            var sources = new HashMap<Integer, TaskEventSource>();
            sources.put(1, v1);
            if (second) sources.put(2, v1);
            if (third) sources.put(3, v3);
            var streams =
                    new ApiEventStreams(
                            mock(ApiTaskEvents.class),
                            database,
                            Duration.ofSeconds(10),
                            Duration.ofSeconds(1),
                            Duration.ofMillis(20));
            handler =
                    new ApplicationTaskWebSockets(
                            database,
                            access,
                            new ApiTransport(insecure),
                            streams,
                            sources,
                            JSON,
                            131072);
            var web =
                    WebHttpHandlerBuilder.webHandler(handler)
                            .filter(
                                    new WebSocketWriteConfiguration(
                                            meters, 4194304, 4194304, 30000))
                            .build();
            server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .handle(new ReactorHttpHandlerAdapter(web))
                            .bindNow();
        }

        TaskEventSource source(int protocol) {
            return protocol == 3 ? v3 : v1;
        }

        ApiTaskEvents.Subscription open(
                int protocol, String task, String cursor, boolean preview, String consumer) {
            String id = UUID.randomUUID().toString();
            live.add(id);
            return new ApiTaskEvents.Subscription(
                    id, task, CALLER, preview, cursor == null ? 0 : 1, 2, protocol, consumer);
        }

        void setup(TaskEventSource source) {
            when(source.notifications()).thenReturn(notifications);
            when(source.open(
                            any(),
                            anyString(),
                            nullable(String.class),
                            anyBoolean(),
                            anyInt(),
                            nullable(String.class)))
                    .thenAnswer(
                            call -> {
                                String task = call.getArgument(1);
                                int protocol = call.getArgument(4);
                                boolean preview = call.getArgument(3);
                                int status =
                                        switch (task) {
                                            case "foreign" -> 404;
                                            case "cursor" -> 400;
                                            case "limited" -> 429;
                                            case "unavailable" -> 503;
                                            default -> 0;
                                        };
                                if (status > 0) throw new ApiProblem(status, "FIXTURE_REJECTED");
                                if (protocol == 3 && preview)
                                    throw new ApiProblem(400, "PREVIEW_UNSUPPORTED");
                                return open(
                                        protocol,
                                        task,
                                        call.getArgument(2),
                                        preview,
                                        call.getArgument(5));
                            });
            when(source.read(any(), anyLong()))
                    .thenAnswer(
                            call -> {
                                ApiTaskEvents.Subscription sub = call.getArgument(0);
                                long after = call.getArgument(1);
                                if (!live.contains(sub.id()))
                                    throw new ApiProblem(409, "STREAM_LEASE_EXPIRED");
                                if (sub.taskId().equals("revoked"))
                                    throw new ApiProblem(401, "INVALID_API_KEY");
                                if (sub.taskId().equals("live"))
                                    return new ApiTaskEvents.Batch(
                                            List.of(), after, false, null, false);
                                long sequence = after + 1;
                                return new ApiTaskEvents.Batch(
                                        List.of(
                                                new ApiTaskEvents.Event(
                                                        sequence,
                                                        "task.completed",
                                                        Map.of(
                                                                "source_protocol",
                                                                sub.protocol(),
                                                                "data",
                                                                Map.of("answer", "ok")))),
                                        sequence,
                                        true,
                                        null,
                                        false);
                            });
            doAnswer(
                            call -> {
                                ApiTaskEvents.Subscription sub = call.getArgument(0);
                                if (!live.contains(sub.id()))
                                    throw new ApiProblem(409, "STREAM_LEASE_EXPIRED");
                                return null;
                            })
                    .when(source)
                    .renew(any());
            doAnswer(
                            call -> {
                                ApiTaskEvents.Subscription sub = call.getArgument(0);
                                if (live.remove(sub.id())) closed.incrementAndGet();
                                return null;
                            })
                    .when(source)
                    .close(any());
        }

        URI http(String path) {
            return URI.create("http://127.0.0.1:" + server.port() + path);
        }

        Peer connect(String path, Map<String, String> headers) throws Exception {
            var peer = new Peer();
            var builder = http.newWebSocketBuilder().header("X-API-Key", KEY);
            headers.forEach(builder::header);
            peer.socket =
                    builder.buildAsync(URI.create("ws://127.0.0.1:" + server.port() + path), peer)
                            .get(5, TimeUnit.SECONDS);
            return peer;
        }

        int reject(String path, Map<String, String> headers, boolean credential) throws Exception {
            var builder = http.newWebSocketBuilder();
            if (credential) builder.header("X-API-Key", KEY);
            headers.forEach(
                    (name, value) -> {
                        if (name.equals("Sec-WebSocket-Protocol")) builder.subprotocols(value);
                        else builder.header(name, value);
                    });
            var failure =
                    assertThrows(
                            ExecutionException.class,
                            () ->
                                    builder.buildAsync(
                                                    URI.create(
                                                            "ws://127.0.0.1:"
                                                                    + server.port()
                                                                    + path),
                                                    new Peer())
                                            .get(5, TimeUnit.SECONDS));
            assertInstanceOf(WebSocketHandshakeException.class, failure.getCause());
            return ((WebSocketHandshakeException) failure.getCause()).getResponse().statusCode();
        }

        public void close() {
            server.disposeNow();
            http.close();
            database.close();
            notifications.close();
            meters.close();
        }
    }

    private static final class Peer implements WebSocket.Listener {
        volatile WebSocket socket;
        final List<JsonNode> frames = new CopyOnWriteArrayList<>();
        final CompletableFuture<JsonNode> first = new CompletableFuture<>();
        final CompletableFuture<Integer> closed = new CompletableFuture<>();
        final StringBuilder text = new StringBuilder();

        @Override
        public void onOpen(WebSocket socket) {
            socket.request(1);
        }

        @Override
        public CompletionStage<?> onText(WebSocket socket, CharSequence value, boolean last) {
            text.append(value);
            if (last)
                try {
                    var event = JSON.readTree(text.toString());
                    frames.add(event);
                    first.complete(event);
                    text.setLength(0);
                } catch (Exception failure) {
                    closed.completeExceptionally(failure);
                }
            socket.request(1);
            return null;
        }

        @Override
        public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
            closed.complete(status);
            return null;
        }

        @Override
        public void onError(WebSocket socket, Throwable failure) {
            closed.completeExceptionally(failure);
            first.completeExceptionally(failure);
        }

        List<JsonNode> complete() throws Exception {
            assertEquals(1000, closed.get(5, TimeUnit.SECONDS));
            return List.copyOf(frames);
        }
    }
}
