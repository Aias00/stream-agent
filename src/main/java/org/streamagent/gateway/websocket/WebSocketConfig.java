package org.streamagent.gateway.websocket;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import io.grpc.stub.*;

import org.springframework.context.annotation.*;
import org.springframework.web.reactive.HandlerMapping;
import org.springframework.web.reactive.handler.SimpleUrlHandlerMapping;
import org.springframework.web.reactive.socket.*;
import org.springframework.web.reactive.socket.server.support.WebSocketHandlerAdapter;
import org.streamagent.infrastructure.rpc.GatewayRpcConnection;
import org.streamagent.infrastructure.rpc.IdentityFailure;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;

import reactor.core.publisher.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;

@Configuration
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class WebSocketConfig {
    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.infrastructure.output.RedisOutputNotifications notifications;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private GatewayBridgeMetrics bridgeMetrics;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private WebSocketEventEncoder eventEncoder = WebSocketEventEncoder.defaults();

    private final Set<String> allowedOrigins;

    public WebSocketConfig(
            @org.springframework.beans.factory.annotation.Value("${agent.gateway.allowed-origins:}")
                    String origins) {
        allowedOrigins =
                Arrays.stream(origins.split(","))
                        .map(String::trim)
                        .filter(s -> !s.isEmpty())
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
    }

    @Bean
    WebSocketHandlerAdapter handlerAdapter() {
        return new WebSocketHandlerAdapter();
    }

    @Bean
    HandlerMapping wsMapping(
            GatewayRpcConnection transport, ObjectMapper mapper, TransportSettings settings) {
        var connections = new java.util.concurrent.Semaphore(settings.maxConnections());
        WebSocketHandler handler =
                session ->
                        Mono.defer(
                                () -> {
                                    if (notifications != null && !notifications.available())
                                        return session.close(
                                                new CloseStatus(
                                                        1013, "realtime delivery unavailable"));
                                    if (!connections.tryAcquire())
                                        return session.close(
                                                new CloseStatus(1013, "connection limit"));
                                    return handle(session, transport, mapper, settings)
                                            .doFinally(signal -> connections.release());
                                });
        return new SimpleUrlHandlerMapping(Map.of("/ws", handler), -1);
    }

    private Mono<Void> handle(
            WebSocketSession session,
            GatewayRpcConnection transport,
            ObjectMapper mapper,
            TransportSettings settings) {
        var startedCall =
                new java.util.concurrent.atomic.AtomicReference<
                        ClientCallStreamObserver<ClientEvent>>();
        var readiness =
                new GrpcReadiness(
                        () -> {
                            var call = startedCall.get();
                            return call != null && call.isReady();
                        },
                        Duration.ofMillis(settings.readyTimeoutMs()));
        try {
            // Demo binds HTTP to loopback; reject cross-origin browser connections.
            String origin = session.getHandshakeInfo().getHeaders().getOrigin();
            String host = session.getHandshakeInfo().getHeaders().getFirst("Host");
            if (origin != null
                    && !(allowedOrigins.isEmpty()
                            ? origin.equals("http://" + host)
                            : allowedOrigins.contains(origin)))
                return session.close(CloseStatus.POLICY_VIOLATION);
            Sinks.Many<ServerEvent> events =
                    Sinks.many()
                            .unicast()
                            .onBackpressureBuffer(new ArrayBlockingQueue<>(settings.queueEvents()));
            var bufferedBytes = new java.util.concurrent.atomic.AtomicLong();
            var closingStatus =
                    new java.util.concurrent.atomic.AtomicReference<>(CloseStatus.NORMAL);
            Sinks.One<Boolean> identityClosed = Sinks.one();
            var observer =
                    new ClientResponseObserver<ClientEvent, ServerEvent>() {
                        ClientCallStreamObserver<ClientEvent> call;

                        public void beforeStart(ClientCallStreamObserver<ClientEvent> stream) {
                            call = stream;
                            startedCall.set(stream);
                            stream.setOnReadyHandler(readiness::signal);
                            stream.disableAutoRequestWithInitial(1);
                        }

                        public void onNext(ServerEvent e) {
                            try {
                                long bytes = bufferedBytes.addAndGet(e.getSerializedSize());
                                if (bytes > settings.queueBytes()
                                        || events.tryEmitNext(e).isFailure()) {
                                    call.cancel("slow websocket consumer", null);
                                    events.tryEmitError(
                                            new IllegalStateException("response queue full"));
                                }
                            } catch (Exception ex) {
                                call.cancel("serialization failure", ex);
                            }
                        }

                        public void onError(Throwable t) {
                            org.slf4j.LoggerFactory.getLogger(WebSocketConfig.class)
                                    .info(
                                            "RPC ended: {}",
                                            io.grpc.Status.fromThrowable(t).getCode());
                            if (IdentityFailure.matches(t)) {
                                closingStatus.set(
                                        new CloseStatus(4401, "identity verification required"));
                                identityClosed.tryEmitValue(true);
                                events.tryEmitComplete();
                                return;
                            }
                            onNext(
                                    ServerEvent.newBuilder()
                                            .setType("recovery.error")
                                            .setText(
                                                    "Connection interrupted, overloaded, or"
                                                            + " superseded; reconnect to replay"
                                                            + " committed output.")
                                            .build());
                            events.tryEmitComplete();
                        }

                        public void onCompleted() {
                            events.tryEmitComplete();
                        }
                    };
            StreamObserver<ClientEvent> input =
                    SessionServiceGrpc.newStub(transport.channel()).connect(observer);
            // Decode before async waiting: Reactor Netty releases pooled WebSocket payloads after
            // onNext.
            Mono<Void> receive =
                    session.receive()
                            .timeout(Duration.ofMillis(settings.heartbeatTimeoutMs()))
                            .map(
                                    msg -> {
                                        try {
                                            ClientEvent.Builder event = ClientEvent.newBuilder();
                                            if (msg.getType() == WebSocketMessage.Type.BINARY) {
                                                if (msg.getPayload().readableByteCount() > 6400)
                                                    throw new IllegalArgumentException(
                                                            "audio chunk too large");
                                                byte[] bytes =
                                                        new byte
                                                                [msg.getPayload()
                                                                        .readableByteCount()];
                                                msg.getPayload().read(bytes);
                                                event.setAudio(ByteString.copyFrom(bytes));
                                            } else {
                                                if (msg.getPayload().readableByteCount()
                                                        > settings.maxFrameBytes())
                                                    throw new IllegalArgumentException(
                                                            "message too large");
                                                var json = mapper.readTree(msg.getPayloadAsText());
                                                event.setCommandId(json.path("command_id").asText())
                                                        .setClientSeq(
                                                                json.path("client_seq").asLong());
                                                switch (json.path("type").asText()) {
                                                    case "session.resume" ->
                                                            event.setResume(
                                                                    org.streamagent.proto
                                                                            .ResumeRequest
                                                                            .newBuilder()
                                                                            .setSessionId(
                                                                                    json.path(
                                                                                                    "session_id")
                                                                                            .asText())
                                                                            .setResumeToken(
                                                                                    json.path(
                                                                                                    "resume_token")
                                                                                            .asText())
                                                                            .setClientStreamId(
                                                                                    json.path(
                                                                                                    "client_stream_id")
                                                                                            .asText())
                                                                            .setLastServerSeq(
                                                                                    json.path(
                                                                                                    "last_server_seq")
                                                                                            .asLong())
                                                                            .setIdentityToken(
                                                                                    json.path(
                                                                                                    "identity_token")
                                                                                            .asText()));
                                                    case "event.ack" ->
                                                            event.setEventAck(
                                                                    org.streamagent.proto.EventAck
                                                                            .newBuilder()
                                                                            .setServerSeq(
                                                                                    json.path(
                                                                                                    "server_seq")
                                                                                            .asLong()));
                                                    case "playback.ack" ->
                                                            event.setPlaybackAck(
                                                                    org.streamagent.proto
                                                                            .PlaybackAck
                                                                            .newBuilder()
                                                                            .setGenerationId(
                                                                                    json.path(
                                                                                                    "generation_id")
                                                                                            .asText())
                                                                            .setOutputSeq(
                                                                                    json.path(
                                                                                                    "output_seq")
                                                                                            .asLong())
                                                                            .setDiscarded(
                                                                                    json.path(
                                                                                                    "discarded")
                                                                                            .asBoolean()));
                                                    case "run.retry" ->
                                                            event.setRetryRun(
                                                                    json.path("run_id").asText());
                                                    case "audio.start" -> event.setAudioStart(true);
                                                    case "text.submit" ->
                                                            event.setRequestId(
                                                                            json.path("request_id")
                                                                                    .asText())
                                                                    .setText(
                                                                            json.path("text")
                                                                                    .asText());
                                                    case "interrupt" ->
                                                            event.setInterruptGeneration(
                                                                    json.path("generation_id")
                                                                            .asText());
                                                    case "audio.end" -> event.setAudioEnd(true);
                                                    case "heartbeat" -> {
                                                        String id =
                                                                json.path("request_id").asText();
                                                        if (id.length() > 64)
                                                            throw new IllegalArgumentException(
                                                                    "heartbeat ID too long");
                                                        event.setHeartbeat(id);
                                                    }
                                                    default ->
                                                            throw new IllegalArgumentException(
                                                                    "unsupported event");
                                                }
                                            }
                                            return event.build();
                                        } catch (Exception ex) {
                                            throw new IllegalArgumentException(
                                                    "invalid websocket payload");
                                        }
                                    })
                            .doOnNext(
                                    built -> {
                                        if (bridgeMetrics != null)
                                            bridgeMetrics.received(built.hasHeartbeat());
                                    })
                            .concatMap(
                                    built ->
                                            Mono.defer(
                                                    () -> {
                                                        long began = System.nanoTime();
                                                        return readiness
                                                                .await()
                                                                .doOnSuccess(
                                                                        ignored -> {
                                                                            if (bridgeMetrics
                                                                                    != null)
                                                                                bridgeMetrics
                                                                                        .readyWait(
                                                                                                began,
                                                                                                SignalType
                                                                                                        .ON_COMPLETE);
                                                                        })
                                                                .doOnError(
                                                                        error -> {
                                                                            if (bridgeMetrics
                                                                                    != null)
                                                                                bridgeMetrics
                                                                                        .readyWait(
                                                                                                began,
                                                                                                SignalType
                                                                                                        .ON_ERROR);
                                                                        })
                                                                .doOnCancel(
                                                                        () -> {
                                                                            if (bridgeMetrics
                                                                                    != null)
                                                                                bridgeMetrics
                                                                                        .readyWait(
                                                                                                began,
                                                                                                SignalType
                                                                                                        .CANCEL);
                                                                        })
                                                                .then(
                                                                        Mono.fromRunnable(
                                                                                () -> {
                                                                                    long sendBegan =
                                                                                            System
                                                                                                    .nanoTime();
                                                                                    boolean sent =
                                                                                            false;
                                                                                    try {
                                                                                        if (built
                                                                                                        .hasText()
                                                                                                || built
                                                                                                        .hasAudioEnd()
                                                                                                || built
                                                                                                        .hasRetryRun()
                                                                                                || built
                                                                                                        .hasInterruptGeneration()) {
                                                                                            try (var
                                                                                                    span =
                                                                                                            transport
                                                                                                                    .telemetry()
                                                                                                                    .open(
                                                                                                                            "agent.gateway.command",
                                                                                                                            "",
                                                                                                                            Map
                                                                                                                                    .of())) {
                                                                                                input
                                                                                                        .onNext(
                                                                                                                built
                                                                                                                        .toBuilder()
                                                                                                                        .setTraceParent(
                                                                                                                                span
                                                                                                                                        .parent())
                                                                                                                        .build());
                                                                                            }
                                                                                        } else
                                                                                            input
                                                                                                    .onNext(
                                                                                                            built);
                                                                                        sent = true;
                                                                                        if (bridgeMetrics
                                                                                                != null)
                                                                                            bridgeMetrics
                                                                                                    .forwarded(
                                                                                                            built
                                                                                                                    .hasHeartbeat());
                                                                                    } finally {
                                                                                        if (bridgeMetrics
                                                                                                != null)
                                                                                            bridgeMetrics
                                                                                                    .sent(
                                                                                                            sendBegan,
                                                                                                            sent);
                                                                                    }
                                                                                }));
                                                    }),
                                    1)
                            .then();
            return Mono.firstWithSignal(
                            receive,
                            session.send(
                                            events.asFlux()
                                                    .limitRate(1)
                                                    .takeUntilOther(identityClosed.asMono())
                                                    .map(
                                                            e -> {
                                                                if (bridgeMetrics != null)
                                                                    bridgeMetrics.outbound(
                                                                            e.getType());
                                                                var encoded =
                                                                        eventEncoder.encode(
                                                                                session, mapper, e);
                                                                bufferedBytes.addAndGet(
                                                                        -e.getSerializedSize());
                                                                try {
                                                                    observer.call.request(1);
                                                                    return encoded;
                                                                } catch (RuntimeException failure) {
                                                                    encoded.release();
                                                                    throw failure;
                                                                }
                                                            }))
                                    .then(Mono.defer(() -> session.close(closingStatus.get()))))
                    .onErrorResume(
                            WebSocketEventEncoder.FrameTooLarge.class,
                            failure -> session.close(CloseStatus.TOO_BIG_TO_PROCESS))
                    .doOnError(
                            error -> {
                                if (bridgeMetrics != null) bridgeMetrics.failed(error);
                                org.slf4j.LoggerFactory.getLogger(WebSocketConfig.class)
                                        .debug("WebSocket bridge failed", error);
                            })
                    .doFinally(signal -> observer.call.cancel("websocket closed", null));
        } catch (Exception ex) {
            var call = startedCall.get();
            if (call != null)
                try {
                    call.cancel("websocket setup failed", ex);
                } catch (RuntimeException ignored) {
                }
            return Mono.error(ex);
        }
    }
}
