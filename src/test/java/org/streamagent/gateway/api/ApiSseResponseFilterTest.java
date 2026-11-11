package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.netty.buffer.ByteBuf;
import io.netty.buffer.UnpooledByteBufAllocator;

import org.junit.jupiter.api.Test;
import org.springframework.core.ResolvableType;
import org.springframework.core.io.buffer.*;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.codec.ServerSentEventHttpMessageWriter;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.mock.http.server.reactive.MockServerHttpRequest;
import org.springframework.mock.http.server.reactive.MockServerHttpResponse;
import org.springframework.mock.web.server.MockServerWebExchange;
import org.springframework.web.server.ServerWebExchange;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;

class ApiSseResponseFilterTest {
    private static final String EVENTS = "/api/v2/tasks/example/events";

    @Test
    void springWriterCountsEncodedUtf8AcrossMetadataJsonAndDelimiterBuffers() {
        try (var ascii = new Fixture(EVENTS, 80);
                var unicode = new Fixture(EVENTS, 80)) {
            ascii.write(Flux.just(event("x".repeat(40)))).block(Duration.ofSeconds(2));
            assertTrue(ascii.delivered.size() < 80);
            ascii.released();
            assertThrows(
                    DataBufferLimitException.class,
                    () ->
                            unicode.write(Flux.just(event("食".repeat(40))))
                                    .block(Duration.ofSeconds(2)));
            assertEquals(1, unicode.rejections());
            unicode.released();
            assertTrue(
                    unicode.buffers.allocated.size() >= 3,
                    "real Spring writer produces separate start, JSON and delimiter buffers");
        }
    }

    @Test
    void manyLegalFramesMayExceedThePerFrameLimitInTotal() {
        try (var f = new Fixture(EVENTS, 80)) {
            f.write(Flux.range(0, 20).map(i -> event("x".repeat(40)))).block(Duration.ofSeconds(2));
            assertTrue(f.delivered.size() > 80 * 10);
            assertEquals(0, f.rejections());
            f.released();
        }
    }

    @Test
    void flushGroupsCannotResetAnUnterminatedFrameBudget() {
        try (var f = new Fixture(EVENTS, 12)) {
            assertThrows(
                    DataBufferLimitException.class,
                    () ->
                            f.filter
                                    .filter(
                                            f.exchange,
                                            exchange -> {
                                                exchange.getResponse()
                                                        .getHeaders()
                                                        .setContentType(
                                                                MediaType.TEXT_EVENT_STREAM);
                                                return exchange.getResponse()
                                                        .writeAndFlushWith(
                                                                Flux.just(
                                                                        Mono.fromSupplier(
                                                                                () ->
                                                                                        f.buffers
                                                                                                .wrap(
                                                                                                        "data:123"
                                                                                                                .getBytes(
                                                                                                                        StandardCharsets
                                                                                                                                .UTF_8))),
                                                                        Mono.fromSupplier(
                                                                                () ->
                                                                                        f.buffers
                                                                                                .wrap(
                                                                                                        "4567\n\n"
                                                                                                                .getBytes(
                                                                                                                        StandardCharsets
                                                                                                                                .UTF_8)))));
                                            })
                                    .block(Duration.ofSeconds(2)));
            assertEquals(1, f.rejections());
            assertEquals("data:123", f.delivered.toString(StandardCharsets.UTF_8));
            f.released();
        }
    }

    @Test
    void rejectionReleasesCurrentAndRemainingBuffersExactlyOnce() {
        try (var f = new Fixture(EVENTS, 5)) {
            assertThrows(
                    DataBufferLimitException.class,
                    () ->
                            f.write(Flux.just(event("large"), event("later")))
                                    .block(Duration.ofSeconds(2)));
            assertEquals(1, f.rejections());
            f.released();
            assertEquals(
                    3,
                    f.buffers.allocated.size(),
                    "next JSON event is not encoded after the current event fails");
        }
    }

    @Test
    void downstreamCancellationReleasesUnconsumedSpringEncoderBuffers() {
        try (var f = new Fixture(EVENTS, 80)) {
            var consumed = new AtomicInteger();
            f.response.setWriteHandler(
                    body ->
                            body.take(1)
                                    .map(
                                            buffer -> {
                                                consumed.incrementAndGet();
                                                DataBufferUtils.release(buffer);
                                                return true;
                                            })
                                    .then());
            f.write(Flux.just(event("first"), event("later"))).block(Duration.ofSeconds(2));
            assertEquals(1, consumed.get());
            f.released();
            assertEquals(0, f.rejections());
        }
    }

    @Test
    void nonSseErrorResponsesAndUnrelatedRoutesAreUnchanged() {
        try (var json = new Fixture(EVENTS, 5);
                var error = new Fixture(EVENTS, 5);
                var unrelated = new Fixture("/ordinary", 5)) {
            json.raw(MediaType.APPLICATION_JSON, HttpStatus.OK, "much larger than five")
                    .block(Duration.ofSeconds(2));
            error.raw(MediaType.TEXT_EVENT_STREAM, HttpStatus.UNAUTHORIZED, "much larger than five")
                    .block(Duration.ofSeconds(2));
            unrelated.write(Flux.just(event("much larger than five"))).block(Duration.ofSeconds(2));
            for (var f : List.of(json, error, unrelated)) {
                assertTrue(f.delivered.size() > 5);
                assertEquals(0, f.rejections());
                f.released();
            }
        }
    }

    private static ServerSentEvent<Map<String, String>> event(String value) {
        return ServerSentEvent.builder(Map.of("text", value)).build();
    }

    private static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final TrackingBuffers buffers = new TrackingBuffers();
        final MockServerHttpResponse response = new MockServerHttpResponse(buffers);
        final ServerWebExchange exchange;
        final ApiSseResponseFilter filter;
        final ByteArrayOutputStream delivered = new ByteArrayOutputStream();

        Fixture(String path, int limit) {
            exchange =
                    MockServerWebExchange.from(MockServerHttpRequest.get(path))
                            .mutate()
                            .response(response)
                            .build();
            filter = new ApiSseResponseFilter(limit, meters);
            // Consume the DataBuffer rather than forwarding an already released value to then().
            // MonoIgnoreElements discards its input; AbstractServerHttpResponse installs a
            // DataBuffer discard callback, so doOnNext(release).then() double releases it.
            response.setWriteHandler(
                    body ->
                            body.map(
                                            buffer -> {
                                                byte[] bytes = new byte[buffer.readableByteCount()];
                                                buffer.read(bytes);
                                                delivered.writeBytes(bytes);
                                                DataBufferUtils.release(buffer);
                                                return true;
                                            })
                                    .then());
        }

        Mono<Void> write(Flux<?> events) {
            var writer =
                    new ServerSentEventHttpMessageWriter(
                            new Jackson2JsonEncoder(new ObjectMapper()));
            return filter.filter(
                    exchange,
                    e ->
                            writer.write(
                                    events,
                                    ResolvableType.forClass(ServerSentEvent.class),
                                    MediaType.TEXT_EVENT_STREAM,
                                    e.getResponse(),
                                    Map.of()));
        }

        Mono<Void> raw(MediaType type, HttpStatus status, String text) {
            return filter.filter(
                    exchange,
                    e -> {
                        e.getResponse().setStatusCode(status);
                        e.getResponse().getHeaders().setContentType(type);
                        return e.getResponse()
                                .writeWith(
                                        Mono.fromSupplier(
                                                () ->
                                                        buffers.wrap(
                                                                text.getBytes(
                                                                        StandardCharsets.UTF_8))));
                    });
        }

        double rejections() {
            return meters.get("agent.api.stream.frame.rejected").counter().count();
        }

        void released() {
            for (int i = 0; i < buffers.allocated.size(); i++)
                assertEquals(
                        1,
                        buffers.allocated.get(i).refCnt(),
                        "buffer "
                                + i
                                + ": encoder must release exactly its reference, retaining the test"
                                + " owner's reference");
        }

        public void close() {
            for (ByteBuf buffer : buffers.allocated)
                if (buffer.refCnt() > 0) buffer.release(buffer.refCnt());
            meters.close();
        }
    }

    private static final class TrackingBuffers extends NettyDataBufferFactory {
        final List<ByteBuf> allocated = new ArrayList<>();

        TrackingBuffers() {
            super(UnpooledByteBufAllocator.DEFAULT);
        }

        private NettyDataBuffer track(NettyDataBuffer buffer) {
            allocated.add(buffer.getNativeBuffer().retain());
            return buffer;
        }

        @Override
        public NettyDataBuffer allocateBuffer() {
            return allocateBuffer(256);
        }

        @Override
        public NettyDataBuffer allocateBuffer(int capacity) {
            return track(super.allocateBuffer(capacity));
        }

        @Override
        public NettyDataBuffer wrap(ByteBuffer buffer) {
            return track(super.wrap(buffer));
        }

        @Override
        public DataBuffer wrap(byte[] bytes) {
            return track((NettyDataBuffer) super.wrap(bytes));
        }
    }
}
