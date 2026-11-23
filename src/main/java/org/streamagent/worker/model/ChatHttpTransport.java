package org.streamagent.worker.model;

import org.springframework.core.ParameterizedTypeReference;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferLimitException;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.MediaType;
import org.springframework.http.client.reactive.ReactorClientHttpConnector;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.web.reactive.function.client.WebClient;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.infrastructure.http.SseFrameBudget;

import reactor.core.publisher.Flux;
import reactor.netty.http.client.HttpClient;

import java.time.Duration;

/** Owns HTTP/SSE lifetimes and wire budgets; protocol adapters never subscribe independently. */
final class ChatHttpTransport {
    private final WebClient http;
    private final int eventLimit;
    private final String baseUrl;

    ChatHttpTransport(ModelSettings settings) {
        settings.validateStreaming();
        baseUrl = settings.getBaseUrl().replaceAll("/+$", "");
        var endpoint = java.net.URI.create(baseUrl);
        if (!java.util.Set.of("http", "https").contains(endpoint.getScheme())
                || endpoint.getHost() == null
                || endpoint.getUserInfo() != null
                || endpoint.getRawQuery() != null
                || endpoint.getRawFragment() != null)
            throw new IllegalArgumentException("invalid model endpoint");
        eventLimit = settings.getMaxStreamEvents();
        int frameLimit = settings.getMaxSseEventBytes(), streamLimit = settings.getMaxStreamBytes();
        http =
                WebClient.builder()
                        .clientConnector(
                                new ReactorClientHttpConnector(
                                        HttpClient.create().proxyWithSystemProperties()))
                        .baseUrl(baseUrl)
                        .codecs(codecs -> codecs.defaultCodecs().maxInMemorySize(frameLimit))
                        .filter(
                                (request, next) ->
                                        next.exchange(request)
                                                .map(
                                                        response ->
                                                                response.mutate()
                                                                        .body(
                                                                                body ->
                                                                                        limitSseFrames(
                                                                                                body,
                                                                                                frameLimit,
                                                                                                streamLimit))
                                                                        .build()))
                        .build();
    }

    Flux<ServerSentEvent<String>> stream(
            ChatProtocol.Prepared request, int firstSeconds, int idleSeconds) {
        return stream(request, firstSeconds, idleSeconds, null);
    }

    Flux<ServerSentEvent<String>> stream(
            ChatProtocol.Prepared request,
            int firstSeconds,
            int idleSeconds,
            ModelObservations.Generation generation) {
        return Flux.defer(
                () -> {
                    int[] events = {0};
                    // Prepared paths are already encoded. Passing a URI prevents WebClient's
                    // string-template expansion from encoding Gemini model segments a second time.
                    return http.post()
                            .uri(java.net.URI.create(baseUrl + request.path()))
                            .contentType(MediaType.APPLICATION_JSON)
                            .accept(MediaType.TEXT_EVENT_STREAM)
                            .headers(headers -> request.headers().forEach(headers::set))
                            .bodyValue(request.body())
                            .exchangeToFlux(
                                    response -> {
                                        if (generation != null) generation.headers();
                                        if (response.statusCode().isError())
                                            return response.releaseBody()
                                                    .thenMany(
                                                            Flux.error(
                                                                    org.streamagent.domain.model
                                                                            .ModelFailure.http(
                                                                            response.statusCode()
                                                                                    .value(),
                                                                            response.headers()
                                                                                    .asHttpHeaders()
                                                                                    .getFirst(
                                                                                            "Retry-After"),
                                                                            java.time.Instant
                                                                                    .now())));
                                        return response.bodyToFlux(
                                                new ParameterizedTypeReference<
                                                        ServerSentEvent<String>>() {});
                                    })
                            .doOnNext(
                                    frame -> {
                                        if (generation != null) generation.frame();
                                        if (++events[0] > eventLimit)
                                            throw new DataBufferLimitException(
                                                    "model stream event budget exceeded");
                                    })
                            // Complete frames, including comments/role/usage, advance these clocks.
                            // Pause while downstream backpressure or synchronous delivery prevents
                            // a read.
                            // Conversion may emit zero or many events and must not move this
                            // timeout.
                            .transform(
                                    frames ->
                                            DemandAwareTimeout.apply(
                                                    frames,
                                                    Duration.ofSeconds(firstSeconds),
                                                    Duration.ofSeconds(idleSeconds)))
                            .takeUntil(request.decoder()::terminalFrame);
                });
    }

    static Flux<DataBuffer> limitSseFrames(Flux<DataBuffer> body, int frameLimit) {
        return limitSseFrames(body, frameLimit, Long.MAX_VALUE);
    }

    private static Flux<DataBuffer> limitSseFrames(
            Flux<DataBuffer> body, int frameLimit, long streamLimit) {
        return Flux.defer(
                () -> {
                    var frames = new SseFrameBudget(frameLimit);
                    long[] bytes = {0};
                    return body.map(
                            buffer -> {
                                try {
                                    bytes[0] += buffer.readableByteCount();
                                    if (bytes[0] > streamLimit)
                                        throw new DataBufferLimitException(
                                                "model stream byte budget exceeded");
                                    frames.accept(buffer);
                                    return buffer;
                                } catch (RuntimeException failure) {
                                    // Release only the application reference. The SSE decoder owns
                                    // its
                                    // accepted buffers; a second discard hook would double-release
                                    // them.
                                    DataBufferUtils.release(buffer);
                                    throw failure;
                                }
                            });
                });
    }
}
