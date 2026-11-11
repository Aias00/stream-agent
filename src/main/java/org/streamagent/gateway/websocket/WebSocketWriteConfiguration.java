package org.streamagent.gateway.websocket;

import io.micrometer.core.instrument.MeterRegistry;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.http.HttpHeaders;
import org.springframework.http.HttpMethod;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.server.ServerWebExchange;
import org.springframework.web.server.WebFilter;
import org.springframework.web.server.WebFilterChain;
import org.streamagent.gateway.transport.StreamRoutes;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServerResponse;

import java.time.Duration;

/** Uses the upgrade request's connection; does not replace HttpServer.mapHandle customizers. */
@Configuration(proxyBeanMethods = false)
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class WebSocketWriteConfiguration implements WebFilter {
    static final String HANDLER = "agentWebSocketWriteGuard";
    private final int maxFrameBytes;
    private final long maxPendingBytes;
    private final Duration stall;
    private final int apiFrameBytes;
    private final long apiPendingBytes;
    private final Duration apiStall;
    private final WebSocketWriteGuard.Observations observations;
    private final WebSocketEventEncoder encoder;

    public WebSocketWriteConfiguration(
            MeterRegistry registry, int maxFrameBytes, long maxPendingBytes, long writeStallMs) {
        this(registry, maxFrameBytes, maxPendingBytes, writeStallMs, 131072, 524288, 30000);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public WebSocketWriteConfiguration(
            MeterRegistry registry,
            @Value("${agent.transport.ws-max-frame-bytes:4194304}") int maxFrameBytes,
            @Value("${agent.transport.ws-max-pending-bytes:4194304}") long maxPendingBytes,
            @Value("${agent.transport.ws-write-stall-ms:30000}") long writeStallMs,
            @Value("${agent.api.stream.max-frame-bytes:131072}") int apiFrameBytes,
            @Value("${agent.api.stream.max-pending-bytes:524288}") long apiPendingBytes,
            @Value("${agent.api.stream.write-stall-ms:30000}") long apiWriteStallMs) {
        if (maxFrameBytes < 128
                || maxPendingBytes < maxFrameBytes
                || writeStallMs <= 0
                || apiFrameBytes < 128
                || apiPendingBytes < apiFrameBytes
                || apiWriteStallMs <= 0)
            throw new IllegalArgumentException(
                    "WebSocket write limits must allow a control frame and one data frame");
        this.maxFrameBytes = maxFrameBytes;
        this.maxPendingBytes = maxPendingBytes;
        this.stall = Duration.ofMillis(writeStallMs);
        this.apiFrameBytes = apiFrameBytes;
        this.apiPendingBytes = apiPendingBytes;
        this.apiStall = Duration.ofMillis(apiWriteStallMs);
        this.observations = new WebSocketWriteGuard.Observations(registry);
        this.encoder =
                new WebSocketEventEncoder(
                        maxFrameBytes, registry.counter("agent.gateway.ws.frame.rejected"));
    }

    @Bean
    WebSocketEventEncoder webSocketEventEncoder() {
        return encoder;
    }

    @Override
    public Mono<Void> filter(ServerWebExchange exchange, WebFilterChain chain) {
        if (exchange.getRequest().getMethod() == HttpMethod.GET
                && StreamRoutes.websocket(exchange.getRequest().getPath().pathWithinApplication())
                && "websocket"
                        .equalsIgnoreCase(
                                exchange.getRequest().getHeaders().getFirst(HttpHeaders.UPGRADE))) {
            Object nativeResponse =
                    ServerHttpResponseDecorator.getNativeResponse(exchange.getResponse());
            if (nativeResponse instanceof HttpServerResponse response)
                response.withConnection(
                        connection -> {
                            // The WebSocket operation inherits onTerminate from the HTTP upgrade
                            // operation.
                            // Failed upgrades also remove the handler before HTTP keep-alive reuse.
                            boolean application =
                                    StreamRoutes.taskWebSocket(
                                                    exchange.getRequest()
                                                            .getPath()
                                                            .pathWithinApplication())
                                            != null;
                            if (connection.channel().pipeline().get(HANDLER) == null)
                                connection.addHandlerLast(
                                        HANDLER,
                                        new WebSocketWriteGuard(
                                                application ? apiFrameBytes : maxFrameBytes,
                                                application ? apiPendingBytes : maxPendingBytes,
                                                application ? apiStall : stall,
                                                observations));
                        });
        }
        return chain.filter(exchange);
    }
}
