package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpExchange;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.McpClient;
import org.streamagent.worker.tools.ToolRegistry;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Timeout(15)
class McpDeadlineTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {"initialize", "tools", "call"})
    void queuedInitializationExpiresWithoutSendingAnotherRequest(String entryPoint)
            throws Exception {
        try (var fixture = new Fixture()) {
            var release = fixture.blockInitialization(1);
            var owner =
                    fixture.callers.submit(
                            () -> {
                                fixture.client.initialize(5000);
                                return null;
                            });
            fixture.awaitInitialization(1);
            var waiter =
                    fixture.callers.submit(
                            () -> {
                                switch (entryPoint) {
                                    case "initialize" -> fixture.client.initialize(250);
                                    case "tools" -> fixture.client.tools(250);
                                    case "call" ->
                                            fixture.client.call(
                                                    "echo",
                                                    JSON.createObjectNode(),
                                                    invocation(250, () -> {}));
                                    default -> throw new AssertionError(entryPoint);
                                }
                                return null;
                            });
            var failure = assertInstanceOf(IllegalStateException.class, failure(waiter, 2000));
            assertTrue(failure.getMessage().contains("expired"));
            assertFalse(
                    owner.isDone(),
                    "the expired caller must not wait for the initialization owner");
            assertEquals(1, fixture.initializations.get());
            assertEquals(0, fixture.calls.get());
            assertEquals(0, fixture.lists.get());
            release.countDown();
            owner.get(2, TimeUnit.SECONDS);
            assertEquals(
                    1,
                    fixture.initializations.get(),
                    "no expired initialization may be sent after the lock is released");
        }
    }

    @Test
    void queuedToolCallChecksCancellationWithoutInterruptingInitializationOwner() throws Exception {
        try (var fixture = new Fixture()) {
            var release = fixture.blockInitialization(1);
            var owner =
                    fixture.callers.submit(
                            () -> {
                                fixture.client.initialize(5000);
                                return null;
                            });
            fixture.awaitInitialization(1);
            var cancelled = new AtomicBoolean();
            var guardChecks = new CountDownLatch(3);
            var waiter =
                    fixture.callers.submit(
                            () ->
                                    fixture.client.call(
                                            "echo",
                                            JSON.createObjectNode(),
                                            invocation(
                                                    5000,
                                                    () -> {
                                                        guardChecks.countDown();
                                                        if (cancelled.get())
                                                            throw new CancellationException(
                                                                    "run cancelled");
                                                    })));
            assertTrue(
                    guardChecks.await(2, TimeUnit.SECONDS),
                    "the live guard must run again while the initialization lock is held");
            cancelled.set(true);
            assertInstanceOf(CancellationException.class, failure(waiter, 1000));
            assertFalse(owner.isDone());
            assertEquals(1, fixture.initializations.get());
            assertEquals(0, fixture.calls.get());
            release.countDown();
            owner.get(2, TimeUnit.SECONDS);
            assertEquals(1, fixture.notifications.get());
        }
    }

    @Test
    void retryAfterFailedInitializerUsesOnlyTheOriginalRemainingBudget() throws Exception {
        try (var fixture = new Fixture()) {
            var releaseFirst = fixture.blockInitialization(1);
            fixture.failedInitializations.add(1);
            fixture.blockInitialization(2);
            var owner =
                    fixture.callers.submit(
                            () -> {
                                fixture.client.initialize(5000);
                                return null;
                            });
            fixture.awaitInitialization(1);
            var guardChecks = new CountDownLatch(3);
            var waiter =
                    fixture.callers.submit(
                            () ->
                                    fixture.client.call(
                                            "echo",
                                            JSON.createObjectNode(),
                                            invocation(1800, guardChecks::countDown)));
            assertTrue(guardChecks.await(1, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> waiter.get(1000, TimeUnit.MILLISECONDS));
            releaseFirst.countDown();
            failure(owner, 1000);
            fixture.awaitInitialization(2);
            // At most 800ms remain. Restarting the timeout after acquiring the lock would overrun
            // this bound.
            assertInstanceOf(java.net.http.HttpTimeoutException.class, failure(waiter, 1300));
            assertEquals(2, fixture.initializations.get());
            assertEquals(0, fixture.notifications.get());
        }
    }

    @Test
    void concurrentSuccessfulCallersShareOneInitialization() throws Exception {
        try (var fixture = new Fixture()) {
            var release = fixture.blockInitialization(1);
            var owner =
                    fixture.callers.submit(
                            () -> {
                                fixture.client.initialize(5000);
                                return null;
                            });
            fixture.awaitInitialization(1);
            var guardChecks = new CountDownLatch(3);
            var call =
                    fixture.callers.submit(
                            () ->
                                    fixture.client.call(
                                            "echo",
                                            JSON.createObjectNode(),
                                            invocation(5000, guardChecks::countDown)));
            var tools = fixture.callers.submit(() -> fixture.client.tools(5000));
            var initialize =
                    fixture.callers.submit(
                            () -> {
                                fixture.client.initialize(5000);
                                return null;
                            });
            assertTrue(guardChecks.await(2, TimeUnit.SECONDS));
            release.countDown();
            owner.get(2, TimeUnit.SECONDS);
            initialize.get(2, TimeUnit.SECONDS);
            assertEquals(
                    "ok",
                    call.get(2, TimeUnit.SECONDS).path("content").get(0).path("text").asText());
            assertTrue(tools.get(2, TimeUnit.SECONDS).isEmpty());
            assertEquals(1, fixture.initializations.get());
            assertEquals(1, fixture.notifications.get());
            assertEquals(1, fixture.calls.get());
            assertEquals(1, fixture.lists.get());
        }
    }

    @Test
    void sessionExpiryFailsCurrentCallAndNextConcurrentCallersInitializeOnce() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.client.initialize(3000);
            fixture.sessions.clear();
            var failure =
                    assertThrows(
                            IllegalStateException.class,
                            () ->
                                    fixture.client.call(
                                            "echo",
                                            JSON.createObjectNode(),
                                            invocation(3000, () -> {})));
            assertTrue(failure.getMessage().contains("session expired"));
            assertEquals(1, fixture.initializations.get());
            assertEquals(1, fixture.calls.get());
            var release = fixture.blockInitialization(2);
            var owner =
                    fixture.callers.submit(
                            () -> {
                                fixture.client.initialize(5000);
                                return null;
                            });
            fixture.awaitInitialization(1);
            fixture.awaitInitialization(2);
            var guardChecks = new CountDownLatch(3);
            var waiter =
                    fixture.callers.submit(
                            () ->
                                    fixture.client.call(
                                            "echo",
                                            JSON.createObjectNode(),
                                            invocation(5000, guardChecks::countDown)));
            assertTrue(guardChecks.await(2, TimeUnit.SECONDS));
            release.countDown();
            owner.get(2, TimeUnit.SECONDS);
            waiter.get(2, TimeUnit.SECONDS);
            assertEquals(2, fixture.initializations.get());
            assertEquals(2, fixture.notifications.get());
            assertEquals(2, fixture.calls.get());
        }
    }

    @Test
    void configuredCallDeadlineCanExceedLegacyFiveSecondsButStillHonorsRunDeadline()
            throws Exception {
        try (var fixture = new Fixture()) {
            fixture.callDelayMs = 5100;
            try (var client =
                    new McpClient(
                            "http://127.0.0.1:" + fixture.server.getAddress().getPort() + "/mcp",
                            "",
                            JSON,
                            6000)) {
                assertTrue(
                        client.call("echo", JSON.createObjectNode(), invocation(7000, () -> {}))
                                .has("content"));
                assertThrows(
                        Exception.class,
                        () ->
                                client.call(
                                        "echo",
                                        JSON.createObjectNode(),
                                        invocation(100, () -> {})));
            }
        }
        assertThrows(
                IllegalArgumentException.class,
                () -> new McpClient("http://127.0.0.1:1/mcp", "", JSON, 600001));
    }

    @Test
    void closeStillDeletesTheNegotiatedSession() throws Exception {
        try (var fixture = new Fixture()) {
            fixture.client.initialize(3000);
            assertEquals(Set.of("session-1"), fixture.sessions);
            fixture.client.close();
            assertEquals(1, fixture.deletes.get());
            assertTrue(fixture.sessions.isEmpty());
            fixture.client.close();
            assertEquals(1, fixture.deletes.get());
        }
    }

    private static Throwable failure(Future<?> future, long waitMs) throws Exception {
        return assertThrows(
                        ExecutionException.class, () -> future.get(waitMs, TimeUnit.MILLISECONDS))
                .getCause();
    }

    private static ToolRegistry.Invocation invocation(long milliseconds, Runnable guard) {
        return new ToolRegistry.Invocation(
                new DurableStore.Run(
                        "run-fixture",
                        "session-fixture",
                        "command",
                        "RUNNING",
                        "text",
                        null,
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE),
                "call-fixture",
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds),
                "",
                "tenant-fixture",
                "user-fixture",
                guard);
    }

    private static final class Fixture implements AutoCloseable {
        final ExecutorService callers = Executors.newVirtualThreadPerTaskExecutor();
        final ExecutorService handlers = Executors.newVirtualThreadPerTaskExecutor();
        volatile long callDelayMs;
        final HttpServer server;
        final McpClient client;
        final AtomicInteger initializations = new AtomicInteger(),
                notifications = new AtomicInteger(),
                calls = new AtomicInteger(),
                lists = new AtomicInteger(),
                deletes = new AtomicInteger();
        final Map<Integer, CountDownLatch> gates = new ConcurrentHashMap<>();
        final BlockingQueue<Integer> entered = new LinkedBlockingQueue<>();
        final Set<Integer> failedInitializations = ConcurrentHashMap.newKeySet();
        final Set<String> sessions = ConcurrentHashMap.newKeySet();

        Fixture() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(handlers);
            server.createContext("/mcp", this::handle);
            server.start();
            client =
                    new McpClient(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp", "", JSON);
        }

        CountDownLatch blockInitialization(int attempt) {
            var gate = new CountDownLatch(1);
            gates.put(attempt, gate);
            return gate;
        }

        void awaitInitialization(int attempt) throws Exception {
            assertEquals(attempt, entered.poll(2, TimeUnit.SECONDS));
        }

        void handle(HttpExchange exchange) {
            try {
                if (exchange.getRequestMethod().equals("DELETE")) {
                    deletes.incrementAndGet();
                    sessions.remove(exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                    exchange.sendResponseHeaders(204, -1);
                    return;
                }
                JsonNode request = JSON.readTree(exchange.getRequestBody().readNBytes(65536));
                String method = request.path("method").asText();
                Object result;
                if (method.equals("initialize")) {
                    int attempt = initializations.incrementAndGet();
                    entered.add(attempt);
                    var gate = gates.get(attempt);
                    if (gate != null && !gate.await(10, TimeUnit.SECONDS)) return;
                    if (failedInitializations.contains(attempt)) {
                        exchange.sendResponseHeaders(503, -1);
                        return;
                    }
                    String session = "session-" + attempt;
                    sessions.add(session);
                    exchange.getResponseHeaders().set("Mcp-Session-Id", session);
                    result =
                            Map.of(
                                    "protocolVersion",
                                    McpClient.VERSION,
                                    "capabilities",
                                    Map.of("tools", Map.of()));
                } else {
                    if (method.equals("tools/call")) {
                        calls.incrementAndGet();
                        if (callDelayMs > 0) Thread.sleep(callDelayMs);
                    }
                    if (!sessions.contains(
                            exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                        exchange.sendResponseHeaders(404, -1);
                        return;
                    }
                    if (method.equals("notifications/initialized")) {
                        notifications.incrementAndGet();
                        exchange.sendResponseHeaders(202, -1);
                        return;
                    }
                    if (method.equals("tools/list")) {
                        lists.incrementAndGet();
                        result = Map.of("tools", List.of());
                    } else
                        result = Map.of("content", List.of(Map.of("type", "text", "text", "ok")));
                }
                byte[] body =
                        JSON.writeValueAsString(
                                        Map.of(
                                                "jsonrpc",
                                                "2.0",
                                                "id",
                                                request.get("id"),
                                                "result",
                                                result))
                                .getBytes(StandardCharsets.UTF_8);
                exchange.getResponseHeaders().set("Content-Type", "application/json");
                exchange.sendResponseHeaders(200, body.length);
                exchange.getResponseBody().write(body);
            } catch (Exception ignored) {
            } finally {
                exchange.close();
            }
        }

        @Override
        public void close() {
            gates.values().forEach(CountDownLatch::countDown);
            callers.shutdownNow();
            client.close();
            server.stop(0);
            handlers.shutdownNow();
        }
    }
}
