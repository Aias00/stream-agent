package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.bootstrap.Bootstrap;
import io.netty.buffer.Unpooled;
import io.netty.channel.*;
import io.netty.channel.nio.NioEventLoopGroup;
import io.netty.channel.socket.nio.NioSocketChannel;
import io.netty.handler.codec.http2.*;
import io.netty.util.ReferenceCountUtil;

import org.junit.jupiter.api.Test;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.HttpProtocol;
import reactor.netty.http.server.HttpServer;

import java.io.*;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.nio.charset.StandardCharsets;
import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Uses real sockets and the production Netty customizer; no application tasks or model calls. */
class SseTransportHttpTest {
    private static final String SLOW = "/api/v1/tasks/slow/events",
            FAST = "/api/v2/tasks/fast/events";

    @Test
    void stoppedTcpReaderIsClosedWhileOtherSubscriptionRemainsUsable() throws Exception {
        try (var fixture = new ServerFixture(HttpProtocol.HTTP11, 250);
                var slow = new HttpConnection(fixture.port())) {
            slow.request(SLOW);
            assertTrue(fixture.slowSubscribed.await(3, TimeUnit.SECONDS));
            try (var fast = new HttpConnection(fixture.port())) {
                fast.request(FAST);
                assertTrue(fast.response() > 0);
            }
            assertTrue(
                    fixture.slowCancelled.await(8, TimeUnit.SECONDS),
                    "stalled writes must cancel the response publisher");
            assertEquals(1, fixture.count("write_stall"), fixture.diagnostics());
            assertEquals(0, fixture.count("pending_bytes"));
            awaitZeroPending(fixture);
            try (var after = new HttpConnection(fixture.port())) {
                after.request(FAST);
                assertTrue(after.response() > 0);
            }
        }
    }

    @Test
    void pendingByteLimitClosesOnlyTheOverBudgetHttpSubscription() throws Exception {
        try (var fixture = new ServerFixture(HttpProtocol.HTTP11, 5000, 8192);
                var slow = new HttpConnection(fixture.port())) {
            slow.request(SLOW);
            assertTrue(fixture.slowCancelled.await(3, TimeUnit.SECONDS));
            assertEquals(1, fixture.count("pending_bytes"), fixture.diagnostics());
            assertEquals(0, fixture.count("write_stall"));
            awaitZeroPending(fixture);
            try (var other = new HttpConnection(fixture.port())) {
                other.request(FAST);
                assertTrue(other.response() > 0);
            }
        }
    }

    @Test
    void tcpReaderCanResumeBeforeDeadlineAndKeepAliveRequestHasNoOldGuard() throws Exception {
        try (var fixture = new ServerFixture(HttpProtocol.HTTP11, 3000);
                var connection = new HttpConnection(fixture.port(), 65536)) {
            connection.request("/api/v1/tasks/recover/events");
            assertTrue(fixture.recoverSubscribed.await(3, TimeUnit.SECONDS));
            Thread.sleep(
                    100); // Real receive window fills, then the same subscriber resumes reading.
            assertTrue(
                    fixture.pending() > 0,
                    "unread response must have outstanding network writes before resuming: "
                            + fixture.diagnostics());
            assertEquals(512L * 1024, connection.response());
            connection.request("/ordinary");
            assertEquals(600000, connection.response());
            assertFalse(
                    fixture.ordinaryHadGuard.get(),
                    "completed SSE handler must not survive HTTP/1 keep-alive reuse");
            assertEquals(0, fixture.count("write_stall"));
            assertEquals(0, fixture.count("pending_bytes"));
            awaitZeroPending(fixture);
        }
    }

    @Test
    void stalledHttp2ChildDoesNotCloseParentOrOtherStreams() throws Exception {
        var group = new NioEventLoopGroup(1);
        Channel parent = null;
        try (var fixture = new ServerFixture(HttpProtocol.H2C, 400)) {
            parent =
                    new Bootstrap()
                            .group(group)
                            .channel(NioSocketChannel.class)
                            .handler(
                                    new ChannelInitializer<Channel>() {
                                        @Override
                                        protected void initChannel(Channel channel) {
                                            channel.pipeline()
                                                    .addLast(
                                                            Http2FrameCodecBuilder.forClient()
                                                                    .initialSettings(
                                                                            new Http2Settings()
                                                                                    .initialWindowSize(
                                                                                            1024))
                                                                    .build());
                                            channel.pipeline()
                                                    .addLast(
                                                            new Http2MultiplexHandler(
                                                                    new ChannelInboundHandlerAdapter()));
                                        }
                                    })
                            .connect("127.0.0.1", fixture.port())
                            .sync()
                            .channel();
            var slow = openStream(parent, false, new ChannelInboundHandlerAdapter());
            request(slow, SLOW, fixture.port());
            assertTrue(fixture.slowSubscribed.await(3, TimeUnit.SECONDS));
            var fastBody = new Body();
            var fast = openStream(parent, true, fastBody);
            request(fast, FAST, fixture.port());
            assertTrue(fastBody.done.await(3, TimeUnit.SECONDS));
            assertEquals("200", fastBody.status.get());
            assertTrue(fastBody.bytes > 0);
            assertTrue(fixture.slowCancelled.await(5, TimeUnit.SECONDS));
            assertEquals(1, fixture.count("write_stall"), fixture.diagnostics());
            assertTrue(
                    parent.isActive(),
                    "closing the slow HTTP/2 stream must preserve the shared connection");
            var afterBody = new Body();
            var after = openStream(parent, true, afterBody);
            request(after, "/small", fixture.port());
            assertTrue(afterBody.done.await(3, TimeUnit.SECONDS));
            assertEquals("200", afterBody.status.get());
            assertEquals(5, afterBody.bytes);
            assertFalse(fixture.ordinaryHadGuard.get());
            assertSame(fixture.slowParent.get(), fixture.fastParent.get());
            awaitZeroPending(fixture);
        } finally {
            if (parent != null) parent.close().sync();
            group.shutdownGracefully(0, 2, TimeUnit.SECONDS).sync();
        }
    }

    private static Http2StreamChannel openStream(
            Channel parent, boolean read, ChannelHandler handler) throws Exception {
        return new Http2StreamChannelBootstrap(parent)
                .option(ChannelOption.AUTO_READ, read)
                .handler(handler)
                .open()
                .sync()
                .getNow();
    }

    private static void request(Http2StreamChannel channel, String path, int port) {
        var headers =
                new DefaultHttp2Headers()
                        .method("GET")
                        .scheme("http")
                        .authority("127.0.0.1:" + port)
                        .path(path);
        channel.writeAndFlush(new DefaultHttp2HeadersFrame(headers, true));
    }

    private static final class Body extends ChannelInboundHandlerAdapter {
        final CountDownLatch done = new CountDownLatch(1);
        final AtomicReference<String> status = new AtomicReference<>();
        long bytes;

        @Override
        public void channelRead(ChannelHandlerContext context, Object message) {
            try {
                if (message instanceof Http2HeadersFrame headers) {
                    if (headers.headers().status() != null)
                        status.set(headers.headers().status().toString());
                    if (headers.isEndStream()) done.countDown();
                }
                if (message instanceof Http2DataFrame data) {
                    bytes += data.content().readableBytes();
                    if (data.isEndStream()) done.countDown();
                }
            } finally {
                ReferenceCountUtil.release(message);
            }
        }
    }

    private static void awaitZeroPending(ServerFixture fixture) throws Exception {
        long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (fixture.pending() != 0 && System.nanoTime() < end) Thread.sleep(10);
        assertEquals(0, fixture.pending());
    }

    private static final class ServerFixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final DisposableServer server;
        final CountDownLatch slowSubscribed = new CountDownLatch(1),
                slowCancelled = new CountDownLatch(1),
                recoverSubscribed = new CountDownLatch(1);
        final AtomicBoolean ordinaryHadGuard = new AtomicBoolean();
        final AtomicReference<Channel> slowParent = new AtomicReference<>(),
                fastParent = new AtomicReference<>();

        ServerFixture(HttpProtocol protocol, long stall) {
            this(protocol, stall, 1024);
        }

        ServerFixture(HttpProtocol protocol, long stall, int chunkBytes) {
            var settings = new ApiSseTransportConfiguration(meters, 131072, 524288, stall);
            var base =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .protocol(protocol)
                            .childOption(ChannelOption.SO_SNDBUF, 4096)
                            .childOption(
                                    ChannelOption.WRITE_BUFFER_WATER_MARK,
                                    new WriteBufferWaterMark(4096, 8192));
            server =
                    settings.configure(base)
                            .handle(
                                    (request, response) -> {
                                        String path = request.fullPath();
                                        if (path.equals(SLOW)) {
                                            request.withConnection(
                                                    c -> slowParent.set(c.channel().parent()));
                                            return response.header(
                                                            "Content-Type", "text/event-stream")
                                                    .send(
                                                            Flux.<io.netty.buffer.ByteBuf>generate(
                                                                            sink ->
                                                                                    sink.next(
                                                                                            chunk(
                                                                                                    chunkBytes)))
                                                                    .doOnSubscribe(
                                                                            s ->
                                                                                    slowSubscribed
                                                                                            .countDown())
                                                                    .doOnCancel(
                                                                            slowCancelled
                                                                                    ::countDown),
                                                            ignored -> true);
                                        }
                                        if (path.equals(FAST)) {
                                            request.withConnection(
                                                    c -> fastParent.set(c.channel().parent()));
                                            return response.header(
                                                            "Content-Type", "text/event-stream")
                                                    .sendString(
                                                            Mono.just("id: 1\ndata: ready\n\n"));
                                        }
                                        if (path.contains("/recover/"))
                                            return response.header(
                                                            "Content-Type", "text/event-stream")
                                                    .send(
                                                            Flux.range(0, 512)
                                                                    .map(i -> chunk(chunkBytes))
                                                                    .doOnSubscribe(
                                                                            s ->
                                                                                    recoverSubscribed
                                                                                            .countDown()),
                                                            ignored -> true);
                                        request.withConnection(
                                                c ->
                                                        ordinaryHadGuard.set(
                                                                c.channel()
                                                                                .pipeline()
                                                                                .get(
                                                                                        ApiSseTransportConfiguration
                                                                                                .HANDLER)
                                                                        != null));
                                        return response.sendByteArray(
                                                Mono.just(
                                                        path.equals("/small")
                                                                ? "alive"
                                                                        .getBytes(
                                                                                StandardCharsets
                                                                                        .US_ASCII)
                                                                : new byte[600000]));
                                    })
                            .bindNow();
        }

        int port() {
            return server.port();
        }

        double count(String reason) {
            return meters.get("agent.api.stream.transport.closed")
                    .tag("reason", reason)
                    .counter()
                    .count();
        }

        double pending() {
            return meters.get("agent.api.stream.transport.pending.bytes").gauge().value();
        }

        String diagnostics() {
            return "pending="
                    + pending()
                    + ", pending_limit="
                    + count("pending_bytes")
                    + ", failure="
                    + count("write_failure");
        }

        public void close() {
            server.disposeNow();
            meters.close();
        }
    }

    private static io.netty.buffer.ByteBuf chunk(int size) {
        var bytes = new byte[size];
        Arrays.fill(bytes, (byte) 'x');
        System.arraycopy("data: ".getBytes(StandardCharsets.US_ASCII), 0, bytes, 0, 6);
        bytes[size - 2] = '\n';
        bytes[size - 1] = '\n';
        return Unpooled.wrappedBuffer(bytes);
    }

    private static final class HttpConnection implements AutoCloseable {
        final Socket socket = new Socket();
        final BufferedInputStream input;

        HttpConnection(int port) throws IOException {
            this(port, 1024);
        }

        HttpConnection(int port, int receiveBytes) throws IOException {
            socket.setReceiveBufferSize(receiveBytes);
            socket.connect(new InetSocketAddress("127.0.0.1", port));
            socket.setSoTimeout(8000);
            input = new BufferedInputStream(socket.getInputStream());
        }

        void request(String path) throws IOException {
            socket.getOutputStream()
                    .write(
                            ("GET "
                                            + path
                                            + " HTTP/1.1\r\n"
                                            + "Host: 127.0.0.1\r\n"
                                            + "Accept: text/event-stream\r\n\r\n")
                                    .getBytes(StandardCharsets.US_ASCII));
            socket.getOutputStream().flush();
        }

        long response() throws IOException {
            assertTrue(line().startsWith("HTTP/1.1 200"));
            boolean chunked = false;
            long length = -1;
            for (String header; !(header = line()).isEmpty(); ) {
                String lower = header.toLowerCase(java.util.Locale.ROOT);
                if (lower.startsWith("transfer-encoding:")) chunked = lower.contains("chunked");
                if (lower.startsWith("content-length:"))
                    length = Long.parseLong(header.substring(header.indexOf(':') + 1).trim());
            }
            if (!chunked) {
                assertTrue(length >= 0);
                drain(length);
                return length;
            }
            long total = 0;
            for (; ; ) {
                String size = line().split(";", 2)[0];
                long count = Long.parseLong(size, 16);
                if (count == 0) {
                    while (!line().isEmpty()) {}
                    return total;
                }
                drain(count);
                assertEquals("", line());
                total += count;
            }
        }

        private void drain(long length) throws IOException {
            byte[] bytes = new byte[8192];
            while (length > 0) {
                int count = input.read(bytes, 0, (int) Math.min(length, bytes.length));
                if (count < 0) throw new EOFException();
                length -= count;
            }
        }

        private String line() throws IOException {
            var bytes = new ByteArrayOutputStream();
            for (int b; (b = input.read()) != '\n'; ) {
                if (b < 0) throw new EOFException();
                if (b != '\r') bytes.write(b);
            }
            return bytes.toString(StandardCharsets.US_ASCII);
        }

        public void close() throws IOException {
            socket.close();
        }
    }
}
