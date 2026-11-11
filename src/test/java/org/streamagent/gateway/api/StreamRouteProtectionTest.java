package org.streamagent.gateway.api;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.context.support.GenericApplicationContext;
import org.springframework.core.ResolvableType;
import org.springframework.http.MediaType;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.http.codec.ServerSentEventHttpMessageWriter;
import org.springframework.http.codec.json.Jackson2JsonEncoder;
import org.springframework.http.server.reactive.ReactorHttpHandlerAdapter;
import org.springframework.http.server.reactive.ServerHttpResponseDecorator;
import org.springframework.web.reactive.DispatcherHandler;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.result.SimpleHandlerAdapter;
import org.springframework.web.reactive.socket.WebSocketHandler;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.springframework.web.server.WebHandler;
import org.springframework.web.server.adapter.WebHttpHandlerBuilder;
import org.streamagent.gateway.websocket.WebSocketWriteConfiguration;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerResponse;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;

/** Actual Spring routing, SSE encoding and WebSocket upgrades over loopback TCP. */
class StreamRouteProtectionTest {
    @Test
    void websocketPathVariantsCannotBypassTheNetworkGuard() {
        try (var f = new Fixture()) {
            for (var path : List.of("/ws", "/ws;v=1", "/w%73")) {
                double before = f.websocketRejections();
                var sizes =
                        f.client()
                                .websocket()
                                .uri(path)
                                .handle((in, out) -> in.receive().asString().map(String::length))
                                .collectList()
                                .block(Duration.ofSeconds(3));
                assertEquals(List.of(), sizes, path);
                assertEquals(before + 1, f.websocketRejections(), path);
            }
        }
    }

    @Test
    void ssePathVariantsKeepBothTheEncodedFrameAndNetworkGuards() {
        try (var f = new Fixture()) {
            for (var path :
                    List.of(
                            "/api/v1/tasks/t/events",
                            "/api/v2/tasks/t/events;v=1",
                            "/api/v1/tasks/t/%65vents",
                            "/api;v=1/v2/tasks/t/events")) {
                f.sseHadGuard.set(false);
                double before = f.sseRejections();
                Integer size =
                        f.client()
                                .get()
                                .uri(path)
                                .responseSingle(
                                        (response, body) ->
                                                body.asByteArray().map(bytes -> bytes.length))
                                .onErrorReturn(-1)
                                .defaultIfEmpty(0)
                                .block(Duration.ofSeconds(3));
                assertNotNull(size);
                assertTrue(size < 1024, path);
                assertTrue(f.sseHadGuard.get(), path);
                assertEquals(before + 1, f.sseRejections(), path);

                // A legal response through exactly the same route remains usable.
                String body =
                        f.client()
                                .get()
                                .uri(path + "?small=true")
                                .responseSingle(
                                        (response, bytes) -> {
                                            assertEquals(200, response.status().code(), path);
                                            return bytes.asString();
                                        })
                                .block(Duration.ofSeconds(3));
                assertNotNull(body);
                assertTrue(body.contains("ready"), path);
                assertEquals(before + 1, f.sseRejections(), path);
            }
        }
    }

    private static final class Fixture implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final GenericApplicationContext context = new GenericApplicationContext();
        final AtomicBoolean sseHadGuard = new AtomicBoolean();
        final DisposableServer server;

        Fixture() {
            context.registerBean(
                    "webHandler", DispatcherHandler.class, () -> new DispatcherHandler(context));
            WebSocketHandler websocket =
                    session ->
                            session.send(Mono.just(session.textMessage("x".repeat(1024))))
                                    .then(session.close());
            var writer =
                    new ServerSentEventHttpMessageWriter(
                            new Jackson2JsonEncoder(new ObjectMapper()));
            WebHandler sse =
                    exchange -> {
                        HttpServerResponse response =
                                ServerHttpResponseDecorator.getNativeResponse(
                                        exchange.getResponse());
                        response.withConnection(
                                c ->
                                        sseHadGuard.set(
                                                c.channel()
                                                                .pipeline()
                                                                .get(
                                                                        ApiSseTransportConfiguration
                                                                                .HANDLER)
                                                        != null));
                        String value =
                                exchange.getRequest().getQueryParams().containsKey("small")
                                        ? "ready"
                                        : "食".repeat(1024);
                        return writer.write(
                                Mono.just(ServerSentEvent.builder(Map.of("text", value)).build()),
                                ResolvableType.forClass(ServerSentEvent.class),
                                MediaType.TEXT_EVENT_STREAM,
                                exchange.getResponse(),
                                Map.of());
                    };
            context.registerBean(
                    "mapping",
                    SimpleUrlHandlerMapping.class,
                    () ->
                            new SimpleUrlHandlerMapping(
                                    Map.of(
                                            "/ws",
                                            websocket,
                                            "/api/v1/tasks/{id}/events",
                                            sse,
                                            "/api/v2/tasks/{id}/events",
                                            sse),
                                    -1));
            context.registerBean(
                    "webSocketAdapter",
                    WebSocketHandlerAdapter.class,
                    () -> new WebSocketHandlerAdapter());
            context.registerBean(
                    "httpAdapter", SimpleHandlerAdapter.class, SimpleHandlerAdapter::new);
            context.registerBean(
                    "websocketGuard",
                    WebSocketWriteConfiguration.class,
                    () -> new WebSocketWriteConfiguration(meters, 128, 4096, 500));
            context.registerBean(
                    "sseGuard",
                    ApiSseResponseFilter.class,
                    () -> new ApiSseResponseFilter(128, meters));
            context.refresh();
            var transport = new ApiSseTransportConfiguration(meters, 128, 4096, 500);
            server =
                    transport
                            .configure(
                                    HttpServer.create()
                                            .host("127.0.0.1")
                                            .port(0)
                                            .handle(
                                                    new ReactorHttpHandlerAdapter(
                                                            WebHttpHandlerBuilder
                                                                    .applicationContext(context)
                                                                    .build())))
                            .bindNow();
        }

        HttpClient client() {
            return HttpClient.create().host("127.0.0.1").port(server.port());
        }

        double websocketRejections() {
            return meters.get("agent.gateway.ws.transport.closed")
                    .tag("reason", "frame_bytes")
                    .counter()
                    .count();
        }

        double sseRejections() {
            return meters.get("agent.api.stream.frame.rejected").counter().count();
        }

        public void close() {
            server.disposeNow();
            context.close();
            meters.close();
        }
    }
}
