package org.streamagent.gateway.websocket;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.channel.ChannelOption;
import io.netty.channel.WriteBufferWaterMark;

import org.junit.jupiter.api.Test;
import org.springframework.http.HttpStatus;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerResponse;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/** Real Spring WebSocket upgrades and TCP flow control, without creating application tasks. */
class WebSocketWriteTransportTest {
    @Test
    void stalledSocketIsClosedAndAnotherWebSocketRemainsUsable() throws Exception {
        try (var f = new Fixture(4194304, 4194304, 250, 1024);
                var slow = new Peer(f.port(), 1024)) {
            slow.upgrade("slow");
            assertTrue(f.started.await(3, TimeUnit.SECONDS));
            try (var other = new Peer(f.port(), 65536)) {
                other.upgrade("fast");
                assertEquals("alive", other.frame().text());
            }
            assertTrue(f.cancelled.await(5, TimeUnit.SECONDS));
            assertEquals(1, f.count("write_stall"));
            assertEquals(0, f.count("pending_bytes"));
            await(() -> f.pending() == 0);
            try (var after = new Peer(f.port(), 65536)) {
                after.upgrade("fast");
                assertEquals("alive", after.frame().text());
            }
        }
    }

    @Test
    void pendingLimitClosesOnlyTheOverBudgetConnection() throws Exception {
        try (var f = new Fixture(8192, 32768, 5000, 8192);
                var slow = new Peer(f.port(), 1024)) {
            slow.upgrade("slow");
            assertTrue(f.cancelled.await(3, TimeUnit.SECONDS));
            assertEquals(1, f.count("pending_bytes"));
            assertEquals(0, f.count("write_stall"));
            await(() -> f.pending() == 0);
            try (var other = new Peer(f.port(), 65536)) {
                other.upgrade("fast");
                assertEquals("alive", other.frame().text());
            }
        }
    }

    @Test
    void guardSurvivesUpgradeAndMeasuresTheActualUtf8Frame() {
        assertDoesNotThrow(
                () -> {
                    try (var f = new Fixture(128, 1024, 5000, 1024);
                            var peer = new Peer(f.port(), 65536)) {
                        peer.upgrade("oversize");
                        await(() -> f.count("frame_bytes") == 1);
                        await(() -> f.pending() == 0);
                        assertEquals(
                                -1,
                                peer.input.read(),
                                "oversized payload must not reach the socket");
                    }
                });
    }

    @Test
    void pausedReaderCanResumeBeforeDeadlineWithoutLosingFrames() throws Exception {
        try (var f = new Fixture(4194304, 4194304, 3000, 1024);
                var peer = new Peer(f.port(), 65536)) {
            peer.upgrade("recover");
            assertTrue(f.started.await(3, TimeUnit.SECONDS));
            Thread.sleep(100);
            assertTrue(f.pending() > 0, "stopped TCP reader must leave pending writes");
            for (int i = 0; i < 512; i++) {
                var frame = peer.frame();
                assertEquals(1, frame.opcode);
                assertEquals(1024, frame.bytes.length);
            }
            assertEquals(8, peer.frame().opcode);
            await(() -> f.pending() == 0);
            assertEquals(0, f.count("write_stall"));
            assertEquals(0, f.count("pending_bytes"));
        }
    }

    @Test
    void rejectedUpgradeDoesNotLeaveGuardOnTheNextKeepAliveResponse() throws Exception {
        try (var f = new Fixture(128, 1024, 100, 1024);
                var peer = new Peer(f.port(), 65536)) {
            peer.upgradeRequest("reject");
            assertEquals(403, peer.httpResponse());
            peer.socket
                    .getOutputStream()
                    .write(
                            "GET /ordinary HTTP/1.1\r\nHost: localhost\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
            peer.socket.getOutputStream().flush();
            assertEquals(200, peer.httpResponse());
            assertFalse(f.ordinaryHadGuard.get());
            assertEquals(0, f.count("frame_bytes"));
            assertEquals(0, f.count("pending_bytes"));
        }
    }

    @Test
    void applicationAliasUsesItsOwnFrameBudgetAndFailedUpgradeReleasesTheGuard() throws Exception {
        String path = "/%61pi/v3/tasks/task/%65vents/w%73;v=1";
        try (var f = new Fixture(128, 1024, 5000, 1024, true);
                var peer = new Peer(f.port(), 65536)) {
            peer.upgradeAt(path, "oversize");
            await(() -> f.count("frame_bytes") == 1);
            await(() -> f.pending() == 0);
            assertEquals(
                    -1,
                    peer.input.read(),
                    "application budget must apply even when native WS allows larger frames");
        }
        try (var f = new Fixture(128, 1024, 100, 1024, true);
                var peer = new Peer(f.port(), 65536)) {
            peer.upgradeRequestAt(path, "reject");
            assertEquals(403, peer.httpResponse());
            peer.socket
                    .getOutputStream()
                    .write(
                            "GET /ordinary HTTP/1.1\r\nHost: localhost\r\n\r\n"
                                    .getBytes(StandardCharsets.US_ASCII));
            peer.socket.getOutputStream().flush();
            assertEquals(200, peer.httpResponse());
            assertFalse(f.ordinaryHadGuard.get());
        }
    }

    @Test
    void stalledApplicationWebSocketUsesTheApplicationDeadlineOnly() throws Exception {
        try (var f = new Fixture(4194304, 4194304, 250, 1024, true);
                var slow = new Peer(f.port(), 1024)) {
            slow.upgradeAt("/api/v2/tasks/slow/events/ws", "slow");
            assertTrue(f.started.await(3, TimeUnit.SECONDS));
            try (var other = new Peer(f.port(), 65536)) {
                other.upgradeAt("/api/v1/tasks/fast/events/ws", "fast");
                assertEquals("alive", other.frame().text());
            }
            assertTrue(f.cancelled.await(5, TimeUnit.SECONDS));
            assertEquals(1, f.count("write_stall"));
            await(() -> f.pending() == 0);
        }
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(4);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(10);
        assertTrue(condition.getAsBoolean());
    }

    private static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final DisposableServer server;
        final CountDownLatch started = new CountDownLatch(1), cancelled = new CountDownLatch(1);
        final AtomicBoolean ordinaryHadGuard = new AtomicBoolean();

        Fixture(int frame, long pending, long stall, int chunk) {
            this(frame, pending, stall, chunk, false);
        }

        Fixture(int frame, long pending, long stall, int chunk, boolean application) {
            var limits =
                    application
                            ? new WebSocketWriteConfiguration(
                                    meters, 4194304, 4194304, 30000, frame, pending, stall)
                            : new WebSocketWriteConfiguration(meters, frame, pending, stall);
            var upgrades = new HandshakeWebSocketService();
            var handler =
                    WebHttpHandlerBuilder.webHandler(
                                    exchange -> {
                                        String mode =
                                                exchange.getRequest()
                                                        .getQueryParams()
                                                        .getFirst("mode");
                                        if (!org.streamagent.gateway.transport.StreamRoutes
                                                        .websocket(
                                                                exchange.getRequest()
                                                                        .getPath()
                                                                        .pathWithinApplication())
                                                || "reject".equals(mode)) {
                                            if (!"reject".equals(mode)) {
                                                HttpServerResponse nativeResponse =
                                                        ServerHttpResponseDecorator
                                                                .getNativeResponse(
                                                                        exchange.getResponse());
                                                nativeResponse.withConnection(
                                                        c ->
                                                                ordinaryHadGuard.set(
                                                                        c.channel()
                                                                                        .pipeline()
                                                                                        .get(
                                                                                                WebSocketWriteConfiguration
                                                                                                        .HANDLER)
                                                                                != null));
                                            }
                                            exchange.getResponse()
                                                    .setStatusCode(
                                                            "reject".equals(mode)
                                                                    ? HttpStatus.FORBIDDEN
                                                                    : HttpStatus.OK);
                                            exchange.getResponse().getHeaders().setContentLength(5);
                                            return exchange.getResponse()
                                                    .writeWith(
                                                            Mono.fromSupplier(
                                                                    () ->
                                                                            exchange.getResponse()
                                                                                    .bufferFactory()
                                                                                    .wrap(
                                                                                            "alive"
                                                                                                    .getBytes(
                                                                                                            StandardCharsets
                                                                                                                    .US_ASCII))));
                                        }
                                        return upgrades.handleRequest(
                                                exchange,
                                                session -> {
                                                    String text = "x".repeat(chunk);
                                                    if ("slow".equals(mode))
                                                        return session.send(
                                                                Flux
                                                                        .<org.springframework.web
                                                                                        .reactive
                                                                                        .socket
                                                                                        .WebSocketMessage>
                                                                                generate(
                                                                                        sink ->
                                                                                                sink
                                                                                                        .next(
                                                                                                                session
                                                                                                                        .textMessage(
                                                                                                                                text)))
                                                                        .doOnSubscribe(
                                                                                s ->
                                                                                        started
                                                                                                .countDown())
                                                                        .doOnCancel(
                                                                                cancelled
                                                                                        ::countDown));
                                                    if ("recover".equals(mode))
                                                        return session.send(
                                                                        Flux.range(0, 512)
                                                                                .map(
                                                                                        i ->
                                                                                                session
                                                                                                        .textMessage(
                                                                                                                text))
                                                                                .doOnSubscribe(
                                                                                        s ->
                                                                                                started
                                                                                                        .countDown()))
                                                                .then(session.close());
                                                    return session.send(
                                                                    Mono.just(
                                                                            session.textMessage(
                                                                                    "oversize"
                                                                                                    .equals(
                                                                                                            mode)
                                                                                            ? "食"
                                                                                                    .repeat(
                                                                                                            100)
                                                                                            : "alive")))
                                                            .then(session.close());
                                                });
                                    })
                            .filter(limits)
                            .build();
            server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .childOption(ChannelOption.SO_SNDBUF, 4096)
                            .childOption(
                                    ChannelOption.WRITE_BUFFER_WATER_MARK,
                                    new WriteBufferWaterMark(4096, 8192))
                            .handle(new ReactorHttpHandlerAdapter(handler))
                            .bindNow();
        }

        int port() {
            return server.port();
        }

        double count(String reason) {
            return meters.get("agent.gateway.ws.transport.closed")
                    .tag("reason", reason)
                    .counter()
                    .count();
        }

        double pending() {
            return meters.get("agent.gateway.ws.transport.pending.bytes").gauge().value();
        }

        public void close() {
            server.disposeNow();
            meters.close();
        }
    }

    private record Frame(int opcode, byte[] bytes) {
        String text() {
            return new String(bytes, StandardCharsets.UTF_8);
        }
    }

    private static final class Peer implements AutoCloseable {
        final Socket socket = new Socket();
        final BufferedInputStream input;

        Peer(int port, int receiveBytes) throws IOException {
            socket.setReceiveBufferSize(receiveBytes);
            socket.connect(new InetSocketAddress("127.0.0.1", port));
            socket.setSoTimeout(8000);
            input = new BufferedInputStream(socket.getInputStream());
        }

        void upgradeRequest(String mode) throws IOException {
            upgradeRequestAt("/ws", mode);
        }

        void upgradeRequestAt(String path, String mode) throws IOException {
            socket.getOutputStream()
                    .write(
                            ("GET "
                                            + path
                                            + "?mode="
                                            + mode
                                            + " HTTP/1.1\r\n"
                                            + "Host: localhost\r\n"
                                            + "Connection: Upgrade\r\n"
                                            + "Upgrade: websocket\r\n"
                                            + "Sec-WebSocket-Version: 13\r\n"
                                            + "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
        }

        void upgradeAt(String path, String mode) throws IOException {
            upgradeRequestAt(path, mode);
            assertEquals(101, httpResponse());
        }

        void upgrade(String mode) throws IOException {
            upgradeRequest(mode);
            assertEquals(101, httpResponse());
        }

        int httpResponse() throws IOException {
            String status = line();
            int code = Integer.parseInt(status.split(" ", 3)[1]);
            int length = 0;
            for (String header; !(header = line()).isEmpty(); )
                if (header.toLowerCase(java.util.Locale.ROOT).startsWith("content-length:"))
                    length = Integer.parseInt(header.substring(header.indexOf(':') + 1).trim());
            if (length > 0) assertEquals(length, input.readNBytes(length).length);
            return code;
        }

        Frame frame() throws IOException {
            int first = read(), second = read();
            assertEquals(0, second & 128, "server frames must be unmasked");
            long length = second & 127;
            if (length == 126) length = (read() << 8) | read();
            else if (length == 127) {
                length = 0;
                for (int i = 0; i < 8; i++) length = (length << 8) | read();
            }
            assertTrue(length <= 4194304);
            byte[] bytes = input.readNBytes((int) length);
            assertEquals(length, bytes.length);
            return new Frame(first & 15, bytes);
        }

        int read() throws IOException {
            int value = input.read();
            if (value < 0) throw new EOFException();
            return value;
        }

        String line() throws IOException {
            var bytes = new ByteArrayOutputStream();
            for (int value; (value = read()) != '\n'; ) if (value != '\r') bytes.write(value);
            return bytes.toString(StandardCharsets.US_ASCII);
        }

        public void close() throws IOException {
            socket.close();
        }
    }
}
