package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.*;
import java.net.*;
import java.nio.channels.*;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;

class EngineSocketRelayTest {
    @TempDir Path root;

    Path socket() throws Exception {
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwx------"));
        return root.resolve("model.sock");
    }

    @Test
    void forwardsHalfClosedRequestAndCompleteResponse() throws Exception {
        assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> {
                    try (var target = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                        var handler =
                                Thread.ofVirtual()
                                        .start(
                                                () -> {
                                                    try (var c = target.accept()) {
                                                        String body =
                                                                new String(
                                                                        c.getInputStream()
                                                                                .readAllBytes(),
                                                                        java.nio.charset
                                                                                .StandardCharsets
                                                                                .UTF_8);
                                                        c.getOutputStream()
                                                                .write(
                                                                        ("response:" + body)
                                                                                .getBytes(
                                                                                        java.nio
                                                                                                .charset
                                                                                                .StandardCharsets
                                                                                                .UTF_8));
                                                    } catch (IOException e) {
                                                        throw new UncheckedIOException(e);
                                                    }
                                                });
                        Path path = socket();
                        try (var relay =
                                        new EngineSocketRelay(
                                                path,
                                                new InetSocketAddress(
                                                        InetAddress.getLoopbackAddress(),
                                                        target.getLocalPort()));
                                var client = SocketChannel.open(UnixDomainSocketAddress.of(path))) {
                            client.write(
                                    java.nio.ByteBuffer.wrap(
                                            "hello世界"
                                                    .getBytes(
                                                            java.nio.charset.StandardCharsets
                                                                    .UTF_8)));
                            client.shutdownOutput();
                            assertEquals(
                                    "response:hello世界",
                                    new String(
                                            Channels.newInputStream(client).readAllBytes(),
                                            java.nio.charset.StandardCharsets.UTF_8));
                        }
                        handler.join();
                        assertFalse(Files.exists(path));
                    }
                });
    }

    @Test
    void closingRelayClosesActiveConnections() throws Exception {
        assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> {
                    try (var target = new ServerSocket(0, 1, InetAddress.getLoopbackAddress())) {
                        Path path = socket();
                        try (var relay =
                                        new EngineSocketRelay(
                                                path,
                                                new InetSocketAddress(
                                                        InetAddress.getLoopbackAddress(),
                                                        target.getLocalPort()));
                                var client = SocketChannel.open(UnixDomainSocketAddress.of(path));
                                var upstream = target.accept()) {
                            relay.close();
                            assertEquals(-1, client.read(java.nio.ByteBuffer.allocate(1)));
                            assertEquals(-1, upstream.getInputStream().read());
                            relay.close();
                            assertFalse(Files.exists(path));
                        }
                    }
                });
    }

    @Test
    void transportDoesNotBypassModelGrantAuthorization() throws Exception {
        assertTimeoutPreemptively(
                Duration.ofSeconds(5),
                () -> {
                    try (var proxy =
                            new RunModelProxy(new com.fasterxml.jackson.databind.ObjectMapper())) {
                        var context =
                                new org.streamagent.domain.execution.ExecutionContext(
                                        "run",
                                        "session",
                                        1,
                                        "",
                                        new org.streamagent.domain.execution
                                                .ExecutionCancellation(),
                                        System.nanoTime()
                                                + java.util.concurrent.TimeUnit.SECONDS.toNanos(4),
                                        () -> {});
                        var grant =
                                proxy.grant(
                                        context,
                                        new RunModelProxy.Target(
                                                URI.create(
                                                        "http://127.0.0.1:1/v1/chat/completions"),
                                                "fixture-secret",
                                                "test-model"),
                                        java.util.Map.of());
                        var address = URI.create(proxy.baseUrl());
                        Path path = socket();
                        try (var relay =
                                new EngineSocketRelay(
                                        path,
                                        new InetSocketAddress("127.0.0.1", address.getPort()))) {
                            assertTrue(request(path, "").startsWith("HTTP/1.1 401"));
                            grant.close();
                            assertTrue(request(path, grant.token()).startsWith("HTTP/1.1 401"));
                        } finally {
                            grant.close();
                        }
                    }
                });
    }

    String request(Path socket, String token) throws Exception {
        try (var channel = SocketChannel.open(UnixDomainSocketAddress.of(socket))) {
            String body = "{}";
            String request =
                    "POST /v1/chat/completions HTTP/1.1\r\nHost: localhost\r\nConnection: close\r\n"
                            + (token.isEmpty() ? "" : "Authorization: Bearer " + token + "\r\n")
                            + "Content-Type: application/json\r\nContent-Length: 2\r\n\r\n"
                            + body;
            Channels.newOutputStream(channel)
                    .write(request.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return new String(
                    Channels.newInputStream(channel).readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        }
    }

    @Test
    void rejectsRemoteTargetAndSharedDirectory() throws Exception {
        Path path = socket();
        assertThrows(
                IllegalArgumentException.class,
                () -> new EngineSocketRelay(path, new InetSocketAddress("192.0.2.1", 80)));
        Files.setPosixFilePermissions(root, PosixFilePermissions.fromString("rwxr-xr-x"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new EngineSocketRelay(
                                path, new InetSocketAddress(InetAddress.getLoopbackAddress(), 80)));
    }
}
