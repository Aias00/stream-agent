package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.*;

import org.junit.jupiter.api.*;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.worker.tools.*;
import org.streamagent.worker.tools.examples.ReferenceBusinessClient;

import java.io.IOException;
import java.net.InetSocketAddress;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

@Tag("business-reference")
@Tag("transport")
class ReferenceBusinessTransportTest {
    static final ObjectMapper JSON = new ObjectMapper();

    @FunctionalInterface
    interface Reply {
        void send(HttpExchange exchange) throws Exception;
    }

    static final class Server implements AutoCloseable {
        final HttpServer server;
        final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
        final AtomicReference<Throwable> failure = new AtomicReference<>();

        Server(Reply reply) throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.setExecutor(threads);
            server.createContext(
                    "/",
                    exchange -> {
                        try {
                            reply.send(exchange);
                        } catch (IOException ignored) {
                            /* A deliberately cancelled response may close its socket. */
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                        } catch (Exception e) {
                            failure.set(e);
                        } finally {
                            exchange.close();
                        }
                    });
            server.start();
        }

        String base() {
            return "http://127.0.0.1:" + server.getAddress().getPort();
        }

        @Override
        public void close() {
            server.stop(0);
            threads.shutdownNow();
            assertNull(failure.get());
        }
    }

    static void response(HttpExchange e, int status, String text) throws Exception {
        byte[] b = text.getBytes(StandardCharsets.UTF_8);
        e.sendResponseHeaders(status, b.length);
        e.getResponseBody().write(b);
    }

    @Test
    @Tag("boundary")
    void deadlineCoversResponseBodyNotJustHeaders() throws Exception {
        var headers = new AtomicBoolean();
        var release = new CountDownLatch(1);
        try (var server =
                        new Server(
                                e -> {
                                    e.sendResponseHeaders(200, 0);
                                    e.getResponseBody().write('{');
                                    e.getResponseBody().flush();
                                    headers.set(true);
                                    release.await(5, TimeUnit.SECONDS);
                                });
                var client =
                        new ReferenceBusinessClient(server.base(), "transport-test-token", JSON)) {
            var context =
                    new ToolRegistry.Invocation(
                            null,
                            "body-deadline",
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(1),
                            "",
                            "tenant-a",
                            "alice");
            long began = System.nanoTime();
            try {
                assertThrows(
                        HttpTimeoutException.class,
                        () ->
                                client.call(
                                        context,
                                        "/knowledge/search",
                                        JSON.createObjectNode().put("query", "help"),
                                        false));
                assertTrue(headers.get());
                assertTrue(System.nanoTime() - began < TimeUnit.SECONDS.toNanos(4));
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    @Tag("boundary")
    void oversizedResponseIsRejectedBeforeJsonEntersTheModel() throws Exception {
        try (var server =
                        new Server(
                                e ->
                                        response(
                                                e,
                                                200,
                                                "{\"answer\":\""
                                                        + "x".repeat(17000)
                                                        + "\",\"source\":\"fixture\"}"));
                var client =
                        new ReferenceBusinessClient(server.base(), "transport-test-token", JSON)) {
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            client.call(
                                    ReferenceBusinessClientTest.caller(
                                            "tenant-a", "alice", "oversize"),
                                    "/knowledge/search",
                                    JSON.createObjectNode().put("query", "help"),
                                    false));
        }
    }

    @Test
    void malformedSuccessResponsePreservesWriteUncertainty() throws Exception {
        try (var server = new Server(e -> response(e, 200, "{"));
                var client =
                        new ReferenceBusinessClient(server.base(), "transport-test-token", JSON)) {
            for (boolean write : new boolean[] {false, true}) {
                var error =
                        assertThrows(
                                ToolFailure.class,
                                () ->
                                        client.scenarioOperation(
                                                ReferenceBusinessClientTest.caller(
                                                        "tenant-a", "alice", "malformed"),
                                                "operation",
                                                "resource_reserve",
                                                write));
                assertEquals("business_response_invalid", error.code());
                assertEquals(write, error.uncertain());
            }
        }
    }

    @Test
    void failureStatusDistinguishesDefiniteRefusalFromUncertainWrite() throws Exception {
        var status = new AtomicInteger(503);
        try (var server = new Server(e -> response(e, status.get(), "{\"error\":\"fixture\"}"));
                var client =
                        new ReferenceBusinessClient(server.base(), "transport-test-token", JSON)) {
            for (int code : new int[] {503, 429, 403})
                for (boolean write : new boolean[] {false, true}) {
                    status.set(code);
                    var error =
                            assertThrows(
                                    ToolFailure.class,
                                    () ->
                                            client.scenarioOperation(
                                                    ReferenceBusinessClientTest.caller(
                                                            "tenant-a", "alice", "status"),
                                                    "operation",
                                                    "resource_reserve",
                                                    write));
                    assertEquals(
                            code == 403 ? "business_request_rejected" : "upstream_unavailable",
                            error.code());
                    assertEquals(code != 403 && write, error.uncertain());
                }
        }
    }

    @Test
    @Tag("cancellation")
    void expiredBudgetDoesNotSendAnyRequest() throws Exception {
        var requests = new AtomicInteger();
        try (var server =
                        new Server(
                                e -> {
                                    requests.incrementAndGet();
                                    response(e, 200, "{}");
                                });
                var client =
                        new ReferenceBusinessClient(server.base(), "transport-test-token", JSON)) {
            var expired =
                    new ToolRegistry.Invocation(
                            null, "expired", System.nanoTime() - 1, "", "tenant-a", "alice");
            assertThrows(
                    IllegalStateException.class,
                    () -> client.scenarioOperation(expired, "operation", "resource_reserve", true));
            assertEquals(0, requests.get());
        }
    }

    @Test
    @Tag("authorization")
    void redirectIsNotFollowedWithServiceCredentials() throws Exception {
        var redirected = new AtomicInteger();
        try (var server =
                        new Server(
                                e -> {
                                    if (e.getRequestURI().getPath().equals("/target"))
                                        redirected.incrementAndGet();
                                    e.getResponseHeaders().set("Location", "/target");
                                    response(e, 302, "{}");
                                });
                var client =
                        new ReferenceBusinessClient(server.base(), "transport-test-token", JSON)) {
            assertThrows(
                    ToolFailure.class,
                    () ->
                            client.scenarioOperation(
                                    ReferenceBusinessClientTest.caller(
                                            "tenant-a", "alice", "redirect"),
                                    "operation",
                                    "resource_reserve",
                                    false));
            assertEquals(0, redirected.get());
        }
    }
}
