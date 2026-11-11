package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.*;

import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

@Tag("framework-policy")
class FrameworkExternalEffectGuardTest {
    static ToolRegistry.Invocation context(Runnable guard) {
        var run =
                new DurableStore.Run(
                        UUID.randomUUID().toString(),
                        "session-fixture",
                        "command",
                        "RUNNING",
                        "text",
                        null,
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE);
        return new ToolRegistry.Invocation(
                run,
                UUID.randomUUID().toString(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                "",
                "tenant-a",
                "alice",
                guard);
    }

    @Test
    void mcpRevalidatesAfterHandshakeBeforeSendingToolCall() throws Exception {
        var json = new ObjectMapper();
        var calls = new AtomicInteger();
        var revoked = new AtomicBoolean();
        var initialized = new AtomicInteger();
        var server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            server.setExecutor(threads);
            server.createContext(
                    "/mcp",
                    exchange -> {
                        try {
                            var request = json.readTree(exchange.getRequestBody());
                            String method = request.path("method").asText();
                            if (method.equals("notifications/initialized")) {
                                revoked.set(true);
                                exchange.sendResponseHeaders(202, -1);
                                return;
                            }
                            Object result;
                            if (method.equals("initialize")) {
                                initialized.incrementAndGet();
                                result =
                                        Map.of(
                                                "protocolVersion",
                                                McpClient.VERSION,
                                                "capabilities",
                                                Map.of("tools", Map.of()));
                            } else {
                                calls.incrementAndGet();
                                result =
                                        Map.of(
                                                "content",
                                                List.of(Map.of("type", "text", "text", "fixture")));
                            }
                            byte[] body =
                                    json.writeValueAsString(
                                                    Map.of(
                                                            "jsonrpc",
                                                            "2.0",
                                                            "id",
                                                            request.path("id").asLong(),
                                                            "result",
                                                            result))
                                            .getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders().set("Content-Type", "application/json");
                            exchange.sendResponseHeaders(200, body.length);
                            exchange.getResponseBody().write(body);
                        } finally {
                            exchange.close();
                        }
                    });
            server.start();
            try (var client =
                    new McpClient(
                            "http://127.0.0.1:" + server.getAddress().getPort() + "/mcp",
                            "",
                            json)) {
                var context =
                        context(
                                () -> {
                                    if (revoked.get())
                                        throw new CancellationException("revoked during handshake");
                                });
                assertThrows(
                        CancellationException.class,
                        () -> client.call("fixture", json.createObjectNode(), context));
                assertEquals(1, initialized.get());
                assertEquals(0, calls.get());
            } finally {
                server.stop(0);
            }
        }
    }

    @Test
    void sandboxRevalidatesBeforeAttemptingProcessLaunch() {
        var sandbox =
                new DockerSandbox(
                        new SandboxSettings(
                                true,
                                "nonexistent-framework-policy-binary",
                                "python:3.12-alpine",
                                "",
                                1000,
                                1024,
                                1));
        assertThrows(
                CancellationException.class,
                () ->
                        sandbox.execute(
                                "print(42)",
                                context(
                                        () -> {
                                            throw new CancellationException(
                                                    "revoked before process launch");
                                        })));
    }
}
