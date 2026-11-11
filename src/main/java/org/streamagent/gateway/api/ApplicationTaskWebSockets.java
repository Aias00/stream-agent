package org.streamagent.gateway.api;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.http.*;
import org.springframework.stereotype.Component;
import org.springframework.web.reactive.handler.AbstractHandlerMapping;
import org.springframework.web.reactive.socket.*;
import org.springframework.web.reactive.socket.server.WebSocketService;
import org.springframework.web.reactive.socket.server.support.HandshakeWebSocketService;
import org.springframework.web.reactive.socket.server.upgrade.ReactorNettyRequestUpgradeStrategy;
import org.springframework.web.server.*;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.access.*;
import org.streamagent.gateway.http.DatabaseTasks;
import org.streamagent.gateway.transport.StreamRoutes;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.WebsocketServerSpec;
import reactor.util.retry.Retry;

import java.time.Duration;
import java.util.*;

/**
 * Header-authenticated, receive-only application event subscriptions. Task commands remain HTTP.
 */
@Component
@EnabledRole("gateway")
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ApplicationTaskWebSockets extends AbstractHandlerMapping implements WebHandler {
    private final DatabaseTasks database;
    private final ApiAccess access;
    private final ApiTransport transport;
    private final ApiEventStreams streams;
    private final Map<Integer, TaskEventSource> sources;
    private final ObjectMapper json;
    private final ApiWebSocketEventEncoder encoder;
    private final WebSocketService upgrades;

    private record Lease(
            TaskEventSource source,
            ApiTaskEvents.Subscription subscription,
            java.util.concurrent.atomic.AtomicInteger owner) {
        Lease(TaskEventSource source, ApiTaskEvents.Subscription subscription) {
            this(source, subscription, new java.util.concurrent.atomic.AtomicInteger());
        }
        // 0: HTTP admission owns cleanup; 1: socket owns cleanup; 2: released.
    }

    private static final class ApplicationInput extends RuntimeException {}

    @Autowired
    public ApplicationTaskWebSockets(
            DatabaseTasks database,
            ApiAccess access,
            ApiTransport transport,
            ApiTaskEvents tasks,
            ApiEventStreams streams,
            @Qualifier("executionTaskEvents") ObjectProvider<TaskEventSource> executions,
            ObjectMapper json,
            @Value("${agent.api.agent-tasks-enabled:false}") boolean v2,
            @Value("${agent.api.executions-enabled:false}") boolean v3,
            @Value("${agent.api.stream.max-frame-bytes:131072}") int maxFrameBytes) {
        this(
                database,
                access,
                transport,
                streams,
                sources(tasks, v2, v3 ? executions.getIfAvailable() : null),
                json,
                maxFrameBytes);
    }

    public ApplicationTaskWebSockets(
            DatabaseTasks database,
            ApiAccess access,
            ApiTransport transport,
            ApiEventStreams streams,
            Map<Integer, TaskEventSource> sources,
            ObjectMapper json,
            int maxFrameBytes) {
        this.database = database;
        this.access = access;
        this.transport = transport;
        this.streams = streams;
        this.sources = Map.copyOf(sources);
        this.json = json;
        encoder = new ApiWebSocketEventEncoder(json, maxFrameBytes);
        // Incoming task commands are unsupported. Bound even a malicious frame before delivering
        // it.
        upgrades =
                new HandshakeWebSocketService(
                        new ReactorNettyRequestUpgradeStrategy(
                                () -> WebsocketServerSpec.builder().maxFramePayloadLength(1024)));
        setOrder(-2);
    }

    private static Map<Integer, TaskEventSource> sources(
            TaskEventSource tasks, boolean v2, TaskEventSource executions) {
        var sources = new HashMap<Integer, TaskEventSource>();
        sources.put(1, tasks);
        if (v2) sources.put(2, tasks);
        if (executions != null) sources.put(3, executions);
        return sources;
    }

    @Override
    protected Mono<Object> getHandlerInternal(ServerWebExchange exchange) {
        return StreamRoutes.taskWebSocket(exchange.getRequest().getPath().pathWithinApplication())
                        == null
                ? Mono.empty()
                : Mono.just(this);
    }

    @Override
    public Mono<Void> handle(ServerWebExchange exchange) {
        exchange.getResponse().getHeaders().setCacheControl("no-store");
        exchange.getResponse().getHeaders().set("X-Content-Type-Options", "nosniff");
        // A cancelled HTTP request does not interrupt shared database I/O. Discard closes any
        // lease returned after cancellation, before usingWhen has acquired the resource.
        var acquired =
                database.call(() -> open(exchange))
                        .doOnDiscard(Lease.class, this::releaseDiscarded);
        return Mono.usingWhen(
                        acquired,
                        lease ->
                                upgrades.handleRequest(exchange, session -> socket(session, lease)),
                        lease -> release(lease, 0),
                        (lease, failure) -> release(lease, 0),
                        lease -> release(lease, 0))
                .onErrorResume(failure -> problem(exchange, failure));
    }

    private Lease open(ServerWebExchange exchange) {
        var request = exchange.getRequest();
        var route = StreamRoutes.taskWebSocket(request.getPath().pathWithinApplication());
        if (route == null || !sources.containsKey(route.protocol()))
            throw new ApiProblem(404, "TASK_NOT_FOUND");
        if (request.getMethod() != HttpMethod.GET) throw new ApiProblem(405, "METHOD_NOT_ALLOWED");
        var principal = transport.authenticate(request, access, "tasks:read");
        // Credentials are accepted only in X-API-Key; no URL or subprotocol credential mode.
        if (request.getHeaders().containsKey("Sec-WebSocket-Protocol"))
            throw new ApiProblem(400, "INVALID_WEBSOCKET_PROTOCOL");
        var query = request.getQueryParams();
        if (!Set.of("preview", "consumer").containsAll(query.keySet())
                || query.values().stream().anyMatch(values -> values.size() != 1))
            throw new ApiProblem(400, "INVALID_REQUEST");
        String preview = query.getFirst("preview");
        if (preview != null && !Set.of("true", "false").contains(preview))
            throw new ApiProblem(400, "INVALID_REQUEST");
        var cursors = request.getHeaders().get("Last-Event-ID");
        if (cursors != null && cursors.size() != 1)
            throw new ApiProblem(400, "INVALID_EVENT_CURSOR");
        var source = sources.get(route.protocol());
        return new Lease(
                source,
                source.open(
                        principal,
                        route.taskId(),
                        cursors == null ? null : cursors.getFirst(),
                        "true".equals(preview),
                        route.protocol(),
                        query.getFirst("consumer")));
    }

    private Mono<Void> socket(WebSocketSession session, Lease lease) {
        // Reactor Netty completes the upgrade Mono at handshake completion and subscribes
        // the WebSocket handler separately. Transfer cleanup before that completion; the
        // admitted lease must remain alive until this socket publisher actually terminates.
        return Mono.defer(
                () -> {
                    if (!lease.owner().compareAndSet(0, 1))
                        return session.close(CloseStatus.GOING_AWAY);
                    return Mono.usingWhen(
                            Mono.just(lease),
                            owned -> stream(session, owned),
                            owned -> release(owned, 1),
                            (owned, failure) -> release(owned, 1),
                            owned -> release(owned, 1));
                });
    }

    private Mono<Void> stream(WebSocketSession session, Lease lease) {
        var receive =
                session.receive()
                        .concatMap(
                                message -> {
                                    if (message.getType() != WebSocketMessage.Type.TEXT
                                            && message.getType() != WebSocketMessage.Type.BINARY)
                                        return Mono.<Void>empty();
                                    // Write the explicit close before cancelling send(); cancelling
                                    // the Netty writer
                                    // first can send an empty close frame and lose the policy
                                    // status.
                                    return session.close(
                                                    new CloseStatus(
                                                            1008,
                                                            "task event subscriptions are"
                                                                    + " receive-only"))
                                            .then(Mono.<Void>error(new ApplicationInput()));
                                },
                                1)
                        .then();
        var send =
                session.send(
                                streams.stream(lease.source(), lease.subscription(), "websocket")
                                        .limitRate(1)
                                        .map(frame -> encoder.encode(session, frame))
                                        .doOnDiscard(
                                                WebSocketMessage.class, WebSocketMessage::release)
                                        .onErrorResume(
                                                ApiWebSocketEventEncoder.FrameTooLarge.class,
                                                failure ->
                                                        session.close(
                                                                        CloseStatus
                                                                                .TOO_BIG_TO_PROCESS)
                                                                .thenMany(
                                                                        reactor.core.publisher.Flux
                                                                                .empty())))
                        .then(Mono.defer(session::close));
        return Mono.firstWithSignal(receive, send)
                .onErrorResume(ApplicationInput.class, failure -> Mono.empty());
    }

    private Mono<Void> release(Lease lease, int owner) {
        return Mono.defer(
                () ->
                        lease.owner().compareAndSet(owner, 2)
                                ? database.call(
                                                () -> {
                                                    lease.source().close(lease.subscription());
                                                    return true;
                                                })
                                        .retryWhen(
                                                Retry.fixedDelay(2, Duration.ofMillis(50))
                                                        .filter(
                                                                DatabaseTasks.Rejected.class
                                                                        ::isInstance))
                                        .onErrorResume(failure -> Mono.empty())
                                        .then()
                                : Mono.empty());
    }

    private void releaseDiscarded(Lease lease) {
        release(lease, 0).subscribe();
    }

    /**
     * ControllerAdvice does not cover a WebHandler; preserve the public API's bounded errors here.
     */
    private Mono<Void> problem(ServerWebExchange exchange, Throwable failure) {
        if (exchange.getResponse().isCommitted()) return Mono.error(failure);
        int status = 503;
        String code = "STREAM_UNAVAILABLE";
        if (failure instanceof ApiProblem p) {
            status = p.status;
            code = p.code;
        } else if (failure instanceof DatabaseTasks.Rejected) {
            code = "REQUEST_LIMITED";
        } else if (failure instanceof org.streamagent.domain.security.TenantGovernance.Limited) {
            status = 429;
            code = "QUOTA_EXCEEDED";
        } else if (failure
                instanceof
                org.streamagent.infrastructure.persistence.DurableStore.ProtocolException) {
            status = 403;
            code = "EXECUTION_NOT_ALLOWED";
        } else if (failure instanceof org.springframework.dao.DataAccessException
                || failure instanceof org.springframework.transaction.TransactionException) {
            code = "DATABASE_UNAVAILABLE";
        } else if (failure instanceof IllegalArgumentException
                || failure instanceof ServerWebInputException) {
            status = 400;
            code = "INVALID_REQUEST";
        } else if (failure instanceof ResponseStatusException p) {
            status = p.getStatusCode().value();
            code = "INVALID_WEBSOCKET_HANDSHAKE";
        }
        var response = exchange.getResponse();
        response.setStatusCode(HttpStatusCode.valueOf(status));
        response.getHeaders().setContentType(MediaType.valueOf("application/problem+json"));
        if (status == 429 || status == 503) response.getHeaders().set("Retry-After", "1");
        try {
            byte[] body =
                    json.writeValueAsBytes(
                            Map.of(
                                    "type",
                                    "urn:stream-agent:problem:"
                                            + code.toLowerCase(Locale.ROOT).replace('_', '-'),
                                    "title",
                                    code,
                                    "status",
                                    status,
                                    "code",
                                    code,
                                    "request_id",
                                    UUID.randomUUID().toString()));
            response.getHeaders().setContentLength(body.length);
            return response.writeWith(Mono.fromSupplier(() -> response.bufferFactory().wrap(body)));
        } catch (java.io.IOException impossible) {
            return Mono.error(new IllegalStateException("problem serialization failed"));
        }
    }
}
