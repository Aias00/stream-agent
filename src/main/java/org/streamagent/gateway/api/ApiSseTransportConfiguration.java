package org.streamagent.gateway.api;

import io.micrometer.core.instrument.MeterRegistry;
import io.netty.handler.codec.http.HttpMethod;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.web.embedded.netty.NettyReactiveWebServerFactory;
import org.springframework.boot.web.server.WebServerFactoryCustomizer;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.streamagent.gateway.transport.StreamRoutes;

import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerRequest;

import java.time.Duration;

/** Installs a response-scoped guard after SSE encoding, before the HTTP codecs. */
@Configuration(proxyBeanMethods = false)
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public class ApiSseTransportConfiguration {
    static final String HANDLER = "agentSseWriteGuard";
    private final long maxPendingBytes;
    private final Duration writeStall;
    private final SseWriteGuard.Observations observations;

    public ApiSseTransportConfiguration(
            MeterRegistry registry,
            @Value("${agent.api.stream.max-frame-bytes:131072}") long maxFrameBytes,
            @Value("${agent.api.stream.max-pending-bytes:524288}") long maxPendingBytes,
            @Value("${agent.api.stream.write-stall-ms:30000}") long writeStallMs) {
        if (maxFrameBytes <= 0 || maxPendingBytes < maxFrameBytes || writeStallMs <= 0)
            throw new IllegalArgumentException(
                    "SSE write limits must be positive and pending bytes must allow one frame");
        this.maxPendingBytes = maxPendingBytes;
        this.writeStall = Duration.ofMillis(writeStallMs);
        this.observations = new SseWriteGuard.Observations(registry);
    }

    @Bean
    WebServerFactoryCustomizer<NettyReactiveWebServerFactory> apiSseTransportCustomizer() {
        return factory -> factory.addServerCustomizers(this::configure);
    }

    HttpServer configure(HttpServer server) {
        return server.mapHandle(
                (response, connection) -> {
                    if (connection instanceof HttpServerRequest request
                            && HttpMethod.GET.equals(request.method())
                            && StreamRoutes.taskEvents(request.uri())) {
                        // addHandlerLast removes the handler on this operation's onTerminate,
                        // including
                        // HTTP/1 keep-alive reuse. HTTP/2 operations own a child stream channel,
                        // never its parent.
                        connection.addHandlerLast(
                                HANDLER,
                                new SseWriteGuard(maxPendingBytes, writeStall, observations));
                    }
                    return response;
                });
    }
}
