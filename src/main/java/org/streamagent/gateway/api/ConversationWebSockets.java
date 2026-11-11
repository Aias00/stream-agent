package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.*;

import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.HttpMethod;
import org.springframework.http.codec.ServerSentEvent;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.handler.AbstractHandlerMapping;
import org.springframework.web.reactive.socket.*;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;
import org.springframework.web.server.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.domain.conversation.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.transport.StreamRoutes;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.*;
import reactor.netty.http.server.WebsocketServerSpec;

import java.io.ByteArrayOutputStream;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.atomic.*;

/**
 * Backend-authenticated, bounded duplex conversation socket. No application credentials in URLs.
 */
@Component
@EnabledRole("gateway")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.api.conversations-enabled"},
        havingValue = "true")
public class ConversationWebSockets extends AbstractHandlerMapping implements WebHandler {
    private final Conversations conversations;
    private final ConversationEvents events;
    private final ApiEventStreams streams;
    private final ApiTransport transport;
    private final ApiAccess access;
    private final DatabaseTasks db;
    private final ObjectMapper json;
    private final DurableStore store;

    @org.springframework.beans.factory.annotation.Autowired(required = false)
    private org.streamagent.gateway.speech.ConversationRecognition recognition;

    private final ApiWebSocketEventEncoder encoder;
    private final WebSocketService upgrades;

    private record Lease(
            Conversations.Connection connection,
            ApiTaskEvents.Subscription subscription,
            AtomicInteger owner) {
        Lease(Conversations.Connection c, ApiTaskEvents.Subscription s) {
            this(c, s, new AtomicInteger());
        }
    }

    public ConversationWebSockets(
            Conversations conversations,
            ConversationEvents events,
            ApiEventStreams streams,
            ApiTransport transport,
            ApiAccess access,
            DatabaseTasks db,
            ObjectMapper json,
            DurableStore store) {
        this.conversations = conversations;
        this.events = events;
        this.streams = streams;
        this.transport = transport;
        this.access = access;
        this.db = db;
        this.json = json;
        this.store = store;
        encoder = new ApiWebSocketEventEncoder(json, 131072);
        setOrder(-3);
        upgrades =
                new HandshakeWebSocketService(
                        new ReactorNettyRequestUpgradeStrategy(
                                () -> WebsocketServerSpec.builder().maxFramePayloadLength(32768)));
    }

    @Override
    protected Mono<Object> getHandlerInternal(ServerWebExchange exchange) {
        return StreamRoutes.conversationWebSocket(
                                exchange.getRequest().getPath().pathWithinApplication())
                        == null
                ? Mono.empty()
                : Mono.just(this);
    }

    public Mono<Void> handle(ServerWebExchange exchange) {
        return db.call(
                        () -> {
                            var request = exchange.getRequest();
                            String id =
                                    StreamRoutes.conversationWebSocket(
                                            request.getPath().pathWithinApplication());
                            if (request.getMethod() != HttpMethod.GET
                                    || !request.getQueryParams().isEmpty()
                                    || request.getHeaders().containsKey("Sec-WebSocket-Protocol"))
                                throw new ApiProblem(400, "INVALID_WEBSOCKET_HANDSHAKE");
                            var caller =
                                    transport.authenticate(request, access, "conversations:write");
                            var cursors = request.getHeaders().get("Last-Event-ID");
                            if (cursors != null && cursors.size() != 1)
                                throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
                            var connection = conversations.connect(caller, id);
                            try {
                                return new Lease(
                                        connection,
                                        events.open(
                                                caller,
                                                id,
                                                cursors == null ? null : cursors.getFirst(),
                                                true,
                                                1,
                                                null));
                            } catch (RuntimeException failure) {
                                conversations.disconnect(connection);
                                throw failure;
                            }
                        })
                .doOnDiscard(Lease.class, lease -> release(lease, 0).subscribe())
                .flatMap(
                        lease ->
                                upgrades.handleRequest(exchange, session -> socket(session, lease))
                                        .doFinally(signal -> release(lease, 0).subscribe()))
                .onErrorResume(
                        failure -> {
                            if (exchange.getResponse().isCommitted()) return Mono.error(failure);
                            int status = failure instanceof ApiProblem p ? p.status : 503;
                            exchange.getResponse().setRawStatusCode(status);
                            exchange.getResponse().getHeaders().setCacheControl("no-store");
                            return exchange.getResponse().setComplete();
                        });
    }

    private Mono<Void> release(Lease lease, int owner) {
        return Mono.defer(
                () ->
                        lease.owner().compareAndSet(owner, 2)
                                ? Mono.fromCallable(
                                                () -> {
                                                    try {
                                                        conversations.disconnect(
                                                                lease.connection());
                                                    } finally {
                                                        events.close(lease.subscription());
                                                    }
                                                    return true;
                                                })
                                        .subscribeOn(
                                                reactor.core.scheduler.Schedulers.boundedElastic())
                                        .then()
                                : Mono.empty());
    }

    private static boolean emit(
            Sinks.Many<ServerSentEvent<Map<String, Object>>> sink,
            ServerSentEvent<Map<String, Object>> frame) {
        synchronized (sink) {
            return sink.tryEmitNext(frame).isSuccess();
        }
    }

    /**
     * Mark closed before async cleanup; a handle returned after closure must close itself on its
     * owning worker.
     */
    private static final class RecordingSlot {
        private boolean closed;
        private volatile org.streamagent.gateway.speech.ConversationRecognition.Recording current;

        synchronized org.streamagent.gateway.speech.ConversationRecognition.Recording stop() {
            closed = true;
            return clear();
        }

        synchronized org.streamagent.gateway.speech.ConversationRecognition.Recording clear() {
            var value = current;
            current = null;
            return value;
        }

        synchronized void clear(
                org.streamagent.gateway.speech.ConversationRecognition.Recording expected) {
            if (current == expected) current = null;
        }

        synchronized boolean stopped() {
            return closed;
        }

        org.streamagent.gateway.speech.ConversationRecognition.Recording get() {
            return current;
        }

        void install(org.streamagent.gateway.speech.ConversationRecognition.Recording value) {
            synchronized (this) {
                if (!closed) {
                    current = value;
                    return;
                }
            }
            value.close();
            throw new ApiProblem(409, "CONVERSATION_STREAM_CLOSED");
        }
    }

    private Mono<Void> releaseRecording(Lease lease, RecordingSlot recording) {
        return Mono.defer(
                () -> {
                    var active = recording.stop();
                    // Cleanup must run even when ordinary database admission is saturated by
                    // in-flight opens.
                    return Mono.fromRunnable(
                                    () -> {
                                        if (active != null) active.close();
                                    })
                            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                            .onErrorResume(failure -> release(lease, 1).then(Mono.error(failure)))
                            .then(release(lease, 1));
                });
    }

    private Mono<Void> socket(WebSocketSession socket, Lease lease) {
        return Mono.defer(
                () -> {
                    if (!lease.owner().compareAndSet(0, 1))
                        return socket.close(CloseStatus.GOING_AWAY);
                    var streaming = new RecordingSlot();
                    return Mono.usingWhen(
                            Mono.just(lease),
                            owned -> {
                                var acknowledgements =
                                        Sinks.many()
                                                .unicast()
                                                .<ServerSentEvent<Map<String, Object>>>
                                                        onBackpressureBuffer(
                                                                new ArrayBlockingQueue<>(16));
                                var audio = new ByteArrayOutputStream();
                                var recording = new AtomicBoolean();
                                var started = new AtomicLong();
                                var sent = new AtomicLong(owned.subscription().cursor());
                                var policy =
                                        conversations.forSession(
                                                owned.connection().binding().sessionId());
                                int maxAudio =
                                        policy.speech() == null
                                                ? 0
                                                : policy.speech().maxInputSeconds() * 32000;
                                var inbound =
                                        socket.receive()
                                                .concatMap(
                                                        message -> {
                                                            if (message.getType()
                                                                    != WebSocketMessage.Type.TEXT)
                                                                return Mono.error(
                                                                        new ApiProblem(
                                                                                400,
                                                                                "TEXT_FRAMES_REQUIRED"));
                                                            String payload =
                                                                    message.getPayloadAsText();
                                                            if (payload.length() > 16000)
                                                                return Mono.error(
                                                                        new ApiProblem(
                                                                                400,
                                                                                "FRAME_TOO_LARGE"));
                                                            return db.call(
                                                                            () -> {
                                                                                try {
                                                                                    JsonNode body;
                                                                                    try {
                                                                                        body =
                                                                                                json.reader()
                                                                                                        .with(
                                                                                                                com
                                                                                                                        .fasterxml
                                                                                                                        .jackson
                                                                                                                        .core
                                                                                                                        .JsonParser
                                                                                                                        .Feature
                                                                                                                        .STRICT_DUPLICATE_DETECTION)
                                                                                                        .readTree(
                                                                                                                payload);
                                                                                    } catch (
                                                                                            Exception
                                                                                                    invalid) {
                                                                                        throw new ApiProblem(
                                                                                                400,
                                                                                                "INVALID_FRAME");
                                                                                    }
                                                                                    var caller =
                                                                                            owned.connection()
                                                                                                    .caller();
                                                                                    String id =
                                                                                            owned.connection()
                                                                                                    .conversationId();
                                                                                    conversations
                                                                                            .command(
                                                                                                    caller,
                                                                                                    "conversations:write",
                                                                                                    () -> {
                                                                                                        conversations
                                                                                                                .owned(
                                                                                                                        caller,
                                                                                                                        id);
                                                                                                        if (!store
                                                                                                                .owns(
                                                                                                                        owned.connection()
                                                                                                                                .binding()))
                                                                                                            throw new ApiProblem(
                                                                                                                    409,
                                                                                                                    "STALE_CONNECTION");
                                                                                                        return true;
                                                                                                    });
                                                                                    {
                                                                                        Map<
                                                                                                        String,
                                                                                                        Object>
                                                                                                result;
                                                                                        String
                                                                                                type =
                                                                                                        body.path(
                                                                                                                        "type")
                                                                                                                .asText();
                                                                                        String
                                                                                                command =
                                                                                                        body.path(
                                                                                                                        "command_id")
                                                                                                                .asText();
                                                                                        switch (type) {
                                                                                            case "text.submit" -> {
                                                                                                if (recording
                                                                                                        .get())
                                                                                                    throw new ApiProblem(
                                                                                                            409,
                                                                                                            "AUDIO_INPUT_ACTIVE");
                                                                                                var
                                                                                                        turn =
                                                                                                                conversations
                                                                                                                        .turn(
                                                                                                                                caller,
                                                                                                                                id,
                                                                                                                                command,
                                                                                                                                body.path(
                                                                                                                                                "text")
                                                                                                                                        .asText(),
                                                                                                                                null,
                                                                                                                                "",
                                                                                                                                owned
                                                                                                                                        .connection());
                                                                                                result =
                                                                                                        Map
                                                                                                                .of(
                                                                                                                        "turn",
                                                                                                                        turn);
                                                                                            }
                                                                                            case "audio.start" -> {
                                                                                                if (maxAudio
                                                                                                                == 0
                                                                                                        || policy.speech()
                                                                                                                        .asr()
                                                                                                                == null)
                                                                                                    throw new ApiProblem(
                                                                                                            422,
                                                                                                            "AUDIO_INPUT_NOT_PUBLISHED");
                                                                                                if (!recording
                                                                                                        .compareAndSet(
                                                                                                                false,
                                                                                                                true))
                                                                                                    throw new ApiProblem(
                                                                                                            409,
                                                                                                            "AUDIO_INPUT_ACTIVE");
                                                                                                audio
                                                                                                        .reset();
                                                                                                started
                                                                                                        .set(
                                                                                                                System
                                                                                                                        .nanoTime());
                                                                                                if (policy.speech()
                                                                                                                .recognition()
                                                                                                        == SpeechPolicy
                                                                                                                .Recognition
                                                                                                                .STREAMING) {
                                                                                                    if (recognition
                                                                                                            == null)
                                                                                                        throw new ApiProblem(
                                                                                                                503,
                                                                                                                "STREAMING_ASR_UNAVAILABLE");
                                                                                                    var
                                                                                                            active =
                                                                                                                    recognition
                                                                                                                            .start(
                                                                                                                                    owned
                                                                                                                                            .connection(),
                                                                                                                                    command,
                                                                                                                                    text -> {
                                                                                                                                        var
                                                                                                                                                frame =
                                                                                                                                                        ServerSentEvent
                                                                                                                                                                .<Map<
                                                                                                                                                                                String,
                                                                                                                                                                                Object>>
                                                                                                                                                                        builder(
                                                                                                                                                                                Map
                                                                                                                                                                                        .of(
                                                                                                                                                                                                "conversation_id",
                                                                                                                                                                                                id,
                                                                                                                                                                                                "text",
                                                                                                                                                                                                text,
                                                                                                                                                                                                "provisional",
                                                                                                                                                                                                true))
                                                                                                                                                                .event(
                                                                                                                                                                        "conversation.transcript.partial")
                                                                                                                                                                .build();
                                                                                                                                        if (!emit(
                                                                                                                                                acknowledgements,
                                                                                                                                                frame))
                                                                                                                                            throw new ApiProblem(
                                                                                                                                                    429,
                                                                                                                                                    "TRANSCRIPT_BACKPRESSURE");
                                                                                                                                    });
                                                                                                    streaming
                                                                                                            .install(
                                                                                                                    active);
                                                                                                    result =
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "recording",
                                                                                                                            true,
                                                                                                                            "input_id",
                                                                                                                            active
                                                                                                                                    .id());
                                                                                                } else
                                                                                                    result =
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "recording",
                                                                                                                            true);
                                                                                            }
                                                                                            case "audio.chunk" -> {
                                                                                                if (!recording
                                                                                                        .get())
                                                                                                    throw new ApiProblem(
                                                                                                            409,
                                                                                                            "AUDIO_INPUT_NOT_ACTIVE");
                                                                                                byte
                                                                                                                []
                                                                                                        bytes;
                                                                                                try {
                                                                                                    bytes =
                                                                                                            Base64
                                                                                                                    .getDecoder()
                                                                                                                    .decode(
                                                                                                                            body.path(
                                                                                                                                            "pcm_base64")
                                                                                                                                    .asText());
                                                                                                } catch (
                                                                                                        IllegalArgumentException
                                                                                                                e) {
                                                                                                    throw new ApiProblem(
                                                                                                            400,
                                                                                                            "INVALID_AUDIO");
                                                                                                }
                                                                                                if (bytes.length
                                                                                                                == 0
                                                                                                        || bytes.length
                                                                                                                > 4800
                                                                                                        || bytes.length
                                                                                                                        % 2
                                                                                                                != 0
                                                                                                        || bytes.length
                                                                                                                > maxAudio
                                                                                                                        - audio
                                                                                                                                .size()
                                                                                                        || System
                                                                                                                                .nanoTime()
                                                                                                                        - started
                                                                                                                                .get()
                                                                                                                > Duration
                                                                                                                        .ofSeconds(
                                                                                                                                policy.speech()
                                                                                                                                        .maxInputSeconds())
                                                                                                                        .toNanos())
                                                                                                    throw new ApiProblem(
                                                                                                            413,
                                                                                                            "AUDIO_INPUT_LIMITED");
                                                                                                if (streaming
                                                                                                                .get()
                                                                                                        != null) {
                                                                                                    streaming
                                                                                                            .get()
                                                                                                            .append(
                                                                                                                    bytes);
                                                                                                    result =
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "input_id",
                                                                                                                            streaming
                                                                                                                                    .get()
                                                                                                                                    .id(),
                                                                                                                            "received_bytes",
                                                                                                                            bytes.length);
                                                                                                } else {
                                                                                                    audio
                                                                                                            .writeBytes(
                                                                                                                    bytes);
                                                                                                    result =
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "received_bytes",
                                                                                                                            audio
                                                                                                                                    .size());
                                                                                                }
                                                                                            }
                                                                                            case "audio.end" -> {
                                                                                                if (!recording
                                                                                                        .compareAndSet(
                                                                                                                true,
                                                                                                                false)) {
                                                                                                    result =
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "turn",
                                                                                                                            policy
                                                                                                                                                            .speech()
                                                                                                                                                    != null
                                                                                                                                            && policy.speech()
                                                                                                                                                            .recognition()
                                                                                                                                                    == SpeechPolicy
                                                                                                                                                            .Recognition
                                                                                                                                                            .STREAMING
                                                                                                                                    ? recognition
                                                                                                                                            .retryEnd(
                                                                                                                                                    owned
                                                                                                                                                            .connection(),
                                                                                                                                                    command)
                                                                                                                                    : conversations
                                                                                                                                            .audioReceipt(
                                                                                                                                                    caller,
                                                                                                                                                    id,
                                                                                                                                                    command));
                                                                                                    break;
                                                                                                }
                                                                                                var
                                                                                                        active =
                                                                                                                streaming
                                                                                                                        .get();
                                                                                                if (active
                                                                                                        != null) {
                                                                                                    try {
                                                                                                        result =
                                                                                                                Map
                                                                                                                        .of(
                                                                                                                                "turn",
                                                                                                                                active
                                                                                                                                        .finish(
                                                                                                                                                command),
                                                                                                                                "input_id",
                                                                                                                                active
                                                                                                                                        .id());
                                                                                                    } finally {
                                                                                                        streaming
                                                                                                                .clear(
                                                                                                                        active);
                                                                                                    }
                                                                                                } else {
                                                                                                    byte
                                                                                                                    []
                                                                                                            pcm =
                                                                                                                    audio
                                                                                                                            .toByteArray();
                                                                                                    audio
                                                                                                            .reset();
                                                                                                    var
                                                                                                            turn =
                                                                                                                    conversations
                                                                                                                            .turn(
                                                                                                                                    caller,
                                                                                                                                    id,
                                                                                                                                    command,
                                                                                                                                    "",
                                                                                                                                    pcm,
                                                                                                                                    "",
                                                                                                                                    owned
                                                                                                                                            .connection());
                                                                                                    result =
                                                                                                            Map
                                                                                                                    .of(
                                                                                                                            "turn",
                                                                                                                            turn);
                                                                                                }
                                                                                            }
                                                                                            case "audio.cancel" -> {
                                                                                                var
                                                                                                        active =
                                                                                                                streaming
                                                                                                                        .clear();
                                                                                                if (active
                                                                                                        != null)
                                                                                                    active
                                                                                                            .close();
                                                                                                audio
                                                                                                        .reset();
                                                                                                recording
                                                                                                        .set(
                                                                                                                false);
                                                                                                result =
                                                                                                        Map
                                                                                                                .of(
                                                                                                                        "recording",
                                                                                                                        false);
                                                                                            }
                                                                                            case "turn.cancel" ->
                                                                                                    result =
                                                                                                            conversations
                                                                                                                    .cancel(
                                                                                                                            caller,
                                                                                                                            id,
                                                                                                                            body.path(
                                                                                                                                            "turn_id")
                                                                                                                                    .asText());
                                                                                            case "events.ack" -> {
                                                                                                store
                                                                                                        .acknowledge(
                                                                                                                owned.connection()
                                                                                                                        .binding(),
                                                                                                                body.path(
                                                                                                                                "seq")
                                                                                                                        .longValue(),
                                                                                                                sent
                                                                                                                        .get());
                                                                                                result =
                                                                                                        Map
                                                                                                                .of(
                                                                                                                        "acknowledged",
                                                                                                                        true);
                                                                                            }
                                                                                            case "audio.played" -> {
                                                                                                store
                                                                                                        .played(
                                                                                                                owned.connection()
                                                                                                                        .binding(),
                                                                                                                body.path(
                                                                                                                                "run_id")
                                                                                                                        .asText(),
                                                                                                                body.path(
                                                                                                                                "output_seq")
                                                                                                                        .longValue());
                                                                                                result =
                                                                                                        Map
                                                                                                                .of(
                                                                                                                        "acknowledged",
                                                                                                                        true);
                                                                                            }
                                                                                            default ->
                                                                                                    throw new ApiProblem(
                                                                                                            400,
                                                                                                            "UNKNOWN_CONVERSATION_COMMAND");
                                                                                        }
                                                                                        return ServerSentEvent
                                                                                                .<Map<
                                                                                                                String,
                                                                                                                Object>>
                                                                                                        builder(
                                                                                                                Map
                                                                                                                        .of(
                                                                                                                                "command_id",
                                                                                                                                command,
                                                                                                                                "result",
                                                                                                                                result))
                                                                                                .event(
                                                                                                        "conversation.command.accepted")
                                                                                                .build();
                                                                                    }
                                                                                } catch (
                                                                                        ApiProblem
                                                                                                failure) {
                                                                                    if (streaming
                                                                                                    .stopped()
                                                                                            && Set
                                                                                                    .of(
                                                                                                            "ASR_CANCELLED",
                                                                                                            "CONVERSATION_STREAM_CLOSED",
                                                                                                            "STALE_CONNECTION")
                                                                                                    .contains(
                                                                                                            failure.code))
                                                                                        return null;
                                                                                    throw failure;
                                                                                }
                                                                            })
                                                                    .doOnNext(
                                                                            ack -> {
                                                                                if (!emit(
                                                                                        acknowledgements,
                                                                                        ack))
                                                                                    throw new ApiProblem(
                                                                                            429,
                                                                                            "COMMAND_BACKPRESSURE");
                                                                            })
                                                                    .then();
                                                        },
                                                        1)
                                                .then();
                                var outbound =
                                        streams.stream(
                                                        events.forConnection(owned.connection()),
                                                        owned.subscription(),
                                                        "websocket")
                                                .doOnNext(
                                                        frame -> {
                                                            if (frame.id() != null)
                                                                sent.set(
                                                                        Long.parseLong(
                                                                                frame.id()
                                                                                        .substring(
                                                                                                frame.id()
                                                                                                                .lastIndexOf(
                                                                                                                        ':')
                                                                                                        + 1)));
                                                        });
                                var send =
                                        socket.send(
                                                        Flux.merge(
                                                                        1,
                                                                        outbound,
                                                                        acknowledgements.asFlux())
                                                                .limitRate(1)
                                                                .map(
                                                                        frame ->
                                                                                encoder.encode(
                                                                                        socket,
                                                                                        frame))
                                                                .doOnDiscard(
                                                                        WebSocketMessage.class,
                                                                        WebSocketMessage::release))
                                                .then(Mono.defer(socket::close));
                                var renew =
                                        Flux.interval(Duration.ofSeconds(5))
                                                .concatMap(
                                                        tick ->
                                                                db.call(
                                                                        () -> {
                                                                            conversations.renew(
                                                                                    owned
                                                                                            .connection());
                                                                            var active =
                                                                                    streaming.get();
                                                                            if (active != null)
                                                                                active
                                                                                        .checkDeadline();
                                                                            return true;
                                                                        }),
                                                        1)
                                                .then();
                                return Mono.firstWithSignal(inbound, send, renew)
                                        .onErrorResume(
                                                failure ->
                                                        socket.close(
                                                                new CloseStatus(
                                                                        1008,
                                                                        failure
                                                                                        instanceof
                                                                                        ApiProblem p
                                                                                ? p.code
                                                                                : "CONVERSATION_STREAM_FAILED")))
                                        .doFinally(
                                                signal -> {
                                                    audio.reset();
                                                    synchronized (acknowledgements) {
                                                        acknowledgements.tryEmitComplete();
                                                    }
                                                });
                            },
                            owned -> releaseRecording(owned, streaming),
                            (owned, failure) -> releaseRecording(owned, streaming),
                            owned -> releaseRecording(owned, streaming));
                });
    }
}
