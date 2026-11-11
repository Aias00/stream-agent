package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.buffer.PooledByteBufAllocator;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.NettyDataBuffer;
import org.springframework.core.io.buffer.NettyDataBufferFactory;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.ClientResponse;
import org.springframework.web.reactive.function.client.WebClient;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.worker.model.CompatibleModels;

import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

class CompatibleSpeechTimeoutTest {
    private static final NettyDataBufferFactory BUFFERS =
            new NettyDataBufferFactory(PooledByteBufAllocator.DEFAULT);
    private static final Duration VERIFY = Duration.ofSeconds(5);

    private static DataBuffer pcm(List<NettyDataBuffer> allocated) {
        var buffer = BUFFERS.allocateBuffer(8);
        buffer.write(new byte[] {1, 2, 3, 4, 5, 6, 7, 8});
        allocated.add(buffer);
        return buffer;
    }

    private static CompatibleModels upstream(Supplier<Flux<DataBuffer>> body) {
        var settings = new ModelSettings();
        settings.setChatModel("timeout-fixture");
        settings.setTtsEnabled(true);
        settings.setTtsModel("speech-fixture");
        var models = new CompatibleModels(settings, new ObjectMapper());
        var http =
                WebClient.builder()
                        .exchangeFunction(
                                request ->
                                        reactor.core.publisher.Mono.fromSupplier(
                                                () ->
                                                        ClientResponse.create(HttpStatus.OK)
                                                                .header(
                                                                        HttpHeaders.CONTENT_TYPE,
                                                                        MediaType
                                                                                .APPLICATION_OCTET_STREAM_VALUE)
                                                                .body(body.get())
                                                                .build()))
                        .build();
        ReflectionTestUtils.setField(models, "mediaHttp", http);
        return models;
    }

    private static void assertReleased(List<NettyDataBuffer> allocated) {
        assertFalse(allocated.isEmpty());
        for (var buffer : allocated)
            assertEquals(
                    0,
                    buffer.getNativeBuffer().refCnt(),
                    "each pooled response buffer must be released");
    }

    @Test
    void speechCanResumeAfterConsumptionWasPausedLongerThanFifteenSeconds() {
        var allocated = new ArrayList<NettyDataBuffer>();
        var models = upstream(() -> Flux.range(0, 40).map(ignored -> pcm(allocated)));
        StepVerifier.withVirtualTime(
                        () -> models.synthesize("fixture"), VirtualTimeScheduler::create, 1)
                .expectNextMatches(bytes -> bytes.length == 8)
                .thenAwait(Duration.ofSeconds(30))
                .thenRequest(39)
                .expectNextCount(39)
                .expectComplete()
                .verify(VERIFY);
        assertEquals(40, allocated.size());
        assertReleased(allocated);
    }

    @Test
    void genuineSpeechIdleStillTimesOutAndReleasesReceivedPcm() {
        var allocated = new ArrayList<NettyDataBuffer>();
        var cancelled = new AtomicInteger();
        var models =
                upstream(
                        () ->
                                Flux.concat(Flux.just(pcm(allocated)), Flux.<DataBuffer>never())
                                        .doOnCancel(cancelled::incrementAndGet));
        StepVerifier.withVirtualTime(() -> models.synthesize("fixture"))
                .expectNextMatches(bytes -> bytes.length == 8)
                .thenAwait(Duration.ofSeconds(15))
                .expectError(TimeoutException.class)
                .verify(VERIFY);
        assertEquals(1, cancelled.get());
        assertReleased(allocated);
    }

    @Test
    void cancellingSpeechDuringBackpressureReleasesBuffersAndCancelsTheSource() {
        var allocated = new ArrayList<NettyDataBuffer>();
        var cancelled = new AtomicInteger();
        var models =
                upstream(
                        () ->
                                Flux.range(0, 40)
                                        .map(ignored -> pcm(allocated))
                                        .doOnCancel(cancelled::incrementAndGet));
        StepVerifier.withVirtualTime(
                        () -> models.synthesize("fixture"), VirtualTimeScheduler::create, 1)
                .expectNextMatches(bytes -> bytes.length == 8)
                .thenAwait(Duration.ofSeconds(30))
                .thenCancel()
                .verify(VERIFY);
        assertEquals(1, cancelled.get());
        assertReleased(allocated);
    }
}
