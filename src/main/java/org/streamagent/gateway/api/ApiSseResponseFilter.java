package org.streamagent.gateway.api;

import io.micrometer.core.instrument.Counter;
import io.micrometer.core.instrument.MeterRegistry;

import org.reactivestreams.Publisher;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.core.io.buffer.DataBuffer;
import org.springframework.core.io.buffer.DataBufferUtils;
import org.springframework.http.HttpMethod;
import org.springframework.http.MediaType;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.streamagent.gateway.transport.StreamRoutes;
import org.streamagent.infrastructure.http.SseFrameBudget;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

/** Checks actual UTF-8 SSE framing after Spring encoding, including frames split across buffers. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApiSseResponseFilter implements WebFilter {
    private final int maxFrameBytes;
    private final Counter rejected;

    public ApiSseResponseFilter(
            @Value("${agent.api.stream.max-frame-bytes:131072}") int maxFrameBytes,
            MeterRegistry registry) {
        if (maxFrameBytes <= 0)
            throw new IllegalArgumentException("SSE frame byte limit must be positive");
        this.maxFrameBytes = maxFrameBytes;
        rejected = registry.counter("agent.api.stream.frame.rejected");
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getRequest().getMethod() != HttpMethod.GET
                || !StreamRoutes.taskEvents(
                        exchange.getRequest().getPath().pathWithinApplication()))
            return chain.filter(exchange);
        var response =
                new ServerHttpResponseDecorator(exchange.getResponse()) {
                    private boolean isSse() {
                        var status = getStatusCode();
                        var type = getHeaders().getContentType();
                        return (status == null || status.is2xxSuccessful())
                                && type != null
                                && MediaType.TEXT_EVENT_STREAM.isCompatibleWith(type);
                    }

                    @Override
                    public Mono<Void> writeWith(Publisher<? extends DataBuffer> body) {
                        if (!isSse()) return super.writeWith(body);
                        return super.writeWith(guard(body, new SseFrameBudget(maxFrameBytes)));
                    }

                    @Override
                    public Mono<Void> writeAndFlushWith(
                            Publisher<? extends Publisher<? extends DataBuffer>> body) {
                        if (!isSse()) return super.writeAndFlushWith(body);
                        var budget = new SseFrameBudget(maxFrameBytes);
                        // Keep flush boundaries. One budget spans all groups; an HTTP chunk is not
                        // an SSE frame.
                        // Each group has only a one-buffer prefetch boundary for cancellation
                        // cleanup.
                        return super.writeAndFlushWith(
                                Flux.from(body).map(group -> guard(group, budget)));
                    }
                };
        return chain.filter(exchange.mutate().response(response).build());
    }

    private Flux<DataBuffer> guard(Publisher<? extends DataBuffer> body, SseFrameBudget budget) {
        return Flux.from(body)
                .concatMap(
                        buffer -> {
                            // hide avoids concatMap's WeakScalarSubscription, whose cancel discards
                            // an
                            // already delivered scalar when the writer cancels synchronously in
                            // onNext.
                            try {
                                budget.accept(buffer);
                                return Mono.just((DataBuffer) buffer).hide();
                            } catch (RuntimeException failure) {
                                DataBufferUtils.release(buffer);
                                rejected.increment();
                                return Mono.<DataBuffer>error(failure);
                            }
                        },
                        1)
                .doOnDiscard(DataBuffer.class, DataBufferUtils::release);
    }
}
