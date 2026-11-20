package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaderNames;

import org.streamagent.domain.execution.ExecutionContext;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.client.HttpClient;
import reactor.netty.http.server.HttpServer;
import reactor.netty.http.server.HttpServerRequest;
import reactor.netty.http.server.HttpServerResponse;

import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.time.Duration;
import java.util.Base64;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Loopback transport prototype. Not auto-registered or exposed by the application gateway. Only
 * deployment-resolved OpenAI chat endpoints are accepted; no caller-controlled destinations. Proxy
 * admission and authoritative metering must be wired before production registration.
 */
public final class RunModelProxy implements AutoCloseable {
    public static final int MAX_BODY_BYTES = 1024 * 1024;
    private final ObjectMapper json;
    private final ProxyModelAccounting accounting;
    private final DisposableServer server;
    private final HttpClient client;
    private final Map<String, Lease> leases = new ConcurrentHashMap<>();
    private final SecureRandom random = new SecureRandom();
    private boolean closed;

    /** Must be built from operator-owned routing, never from an application request. */
    public static final class Target {
        public static Target forBinding(
                org.streamagent.domain.model.ModelSettings settings,
                org.streamagent.domain.model.ExecutionSelection.ModelBinding binding) {
            return forBinding(settings, binding, false);
        }

        /** Opt-in deployment bridge; callers and frozen definitions cannot select an HTTP host. */
        public static Target forBinding(
                org.streamagent.domain.model.ModelSettings settings,
                org.streamagent.domain.model.ExecutionSelection.ModelBinding binding,
                boolean localGateway) {
            if (binding == null || !binding.enabled())
                throw new IllegalArgumentException("model binding unavailable");
            var selected = settings.forBinding(binding);
            if (!"openai-chat".equals(selected.getProtocol()))
                throw new IllegalArgumentException("engine proxy protocol unavailable");
            String base = selected.getBaseUrl().replaceAll("/+$", "");
            return new Target(
                    URI.create(base + "/chat/completions"),
                    selected.getApiKey(),
                    binding.model(),
                    binding.route(),
                    selected.getCapacityBucket(),
                    localGateway && binding.route().equals("default"));
        }

        final URI endpoint;
        final String apiKey;
        final String model;
        final String route, bucket;

        public Target(URI endpoint, String apiKey, String model) {
            this(endpoint, apiKey, model, "default", "default");
        }

        public Target(URI endpoint, String apiKey, String model, String route, String bucket) {
            this(endpoint, apiKey, model, route, bucket, false);
        }

        private Target(URI endpoint, String apiKey, String model, String route, String bucket,
                boolean localGateway) {
            if (endpoint == null
                    || endpoint.getHost() == null
                    || endpoint.getUserInfo() != null
                    || endpoint.getQuery() != null
                    || endpoint.getFragment() != null
                    || !endpoint.getPath().endsWith("/chat/completions")
                    || !("https".equals(endpoint.getScheme())
                            || localGateway && endpoint.toString().equals(
                                    "http://host.lima.internal:3425/v1/chat/completions")
                            || "http".equals(endpoint.getScheme())
                                    && ("127.0.0.1".equals(endpoint.getHost())
                                            || "localhost".equals(endpoint.getHost())))
                    || apiKey == null
                    || apiKey.isBlank()
                    || apiKey.contains("\r")
                    || apiKey.contains("\n")
                    || model == null
                    || !model.matches("[A-Za-z0-9][A-Za-z0-9_./:@+\\-]{0,199}"))
                throw new IllegalArgumentException("invalid engine proxy target");
            if (route == null
                    || !route.matches("[A-Za-z0-9_-]{1,64}")
                    || bucket == null
                    || !bucket.matches("[A-Za-z0-9_-]{1,64}"))
                throw new IllegalArgumentException("invalid proxy capacity route");
            this.route = route;
            this.bucket = bucket;
            this.endpoint = endpoint;
            this.apiKey = apiKey;
            this.model = model;
        }

        @Override
        public String toString() {
            return "RunModelProxy.Target[redacted]";
        }
    }

    public RunModelProxy(ObjectMapper json) {
        this(json, null);
    }

    public RunModelProxy(ObjectMapper json, ProxyModelAccounting accounting) {
        this.accounting = accounting;
        this.json = json;
        client =
                HttpClient.create()
                        .followRedirect(false)
                        .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000);
        server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .httpRequestDecoder(
                                spec -> spec.maxHeaderSize(8192).maxInitialLineLength(4096))
                        .route(routes -> routes.post("/v1/chat/completions", this::forward))
                        .bindNow(Duration.ofSeconds(5));
    }

    public String baseUrl() {
        return "http://127.0.0.1:" + server.port() + "/v1";
    }

    /** An in-memory capability bound to one active Run, one endpoint and one frozen model. */
    public final class Grant implements AutoCloseable {
        private final String token;
        private final String digest;
        private final Lease lease;

        private Grant(String token, String digest, Lease lease) {
            this.token = token;
            this.digest = digest;
            this.lease = lease;
        }

        public boolean metered() {
            return accounting != null;
        }

        public String token() {
            return token;
        }

        public String baseUrl() {
            return RunModelProxy.this.baseUrl();
        }

        public Map<String, Object> diagnostics() {
            return lease.diagnostics.snapshot(
                    lease.context.runId(), lease.context.epoch(), lease.closed);
        }

        @Override
        public void close() {
            leases.remove(digest, lease);
            lease.revoke();
        }

        @Override
        public String toString() {
            return "RunModelProxy.Grant[redacted]";
        }
    }

    private static final class Lease {
        final ExecutionContext context;
        final Target target;
        final java.util.Map<String, org.streamagent.domain.execution.EngineToolCalls.Definition>
                tools;
        final AtomicBoolean inFlight = new AtomicBoolean();
        final ProxyDiagnostics diagnostics = new ProxyDiagnostics();
        final Sinks.One<Boolean> revoked = Sinks.one();
        volatile boolean closed;

        Lease(
                ExecutionContext context,
                Target target,
                java.util.Map<String, org.streamagent.domain.execution.EngineToolCalls.Definition>
                        tools) {
            this.tools = Map.copyOf(tools);
            this.context = context;
            this.target = target;
        }

        void revoke() {
            closed = true;
            revoked.tryEmitValue(true);
        }

        void check() {
            if (closed) throw new java.util.concurrent.CancellationException("grant revoked");
            context.checkActive();
        }
    }

    public Grant grant(ExecutionContext context, Target target) {
        return grant(context, target, Map.of());
    }

    public synchronized Grant grant(
            ExecutionContext context,
            Target target,
            java.util.Map<String, org.streamagent.domain.execution.EngineToolCalls.Definition>
                    tools) {
        if (!org.streamagent.domain.execution.EngineToolCalls.RESOURCE_READS.containsAll(
                tools.keySet())) throw new IllegalArgumentException("unsupported proxy tools");
        if (closed || leases.size() >= 64)
            throw new IllegalStateException("engine proxy unavailable or at capacity");
        context.checkActive();
        var bytes = new byte[32];
        random.nextBytes(bytes);
        String token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        String digest = digest(token);
        var lease = new Lease(context, target, tools);
        leases.put(digest, lease);
        return new Grant(token, digest, lease);
    }

    private Mono<Void> forward(HttpServerRequest request, HttpServerResponse response) {
        String auth = request.requestHeaders().get(HttpHeaderNames.AUTHORIZATION);
        if (auth == null
                || !auth.matches("Bearer [A-Za-z0-9_-]{43}")
                || request.requestHeaders().getAll(HttpHeaderNames.AUTHORIZATION).size() != 1
                || request.requestHeaders().contains(HttpHeaderNames.ORIGIN))
            return error(response, 401, "unauthorized");
        var lease = leases.get(digest(auth.substring(7)));
        if (lease == null) return error(response, 401, "unauthorized");
        if (!lease.inFlight.compareAndSet(false, true))
            return error(response, 429, "run_model_call_in_progress");
        final var diagnostic = lease.diagnostics.begin();
        // Revalidation may access SQL; never run it on a Netty event loop.
        return Mono.fromRunnable(lease::check)
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .then(
                        request.receive()
                                .asByteArray()
                                .reduce(
                                        new ByteArrayOutputStream(),
                                        (body, part) -> {
                                            if (body.size() + part.length > MAX_BODY_BYTES)
                                                throw new IllegalArgumentException(
                                                        "request too large");
                                            body.writeBytes(part);
                                            return body;
                                        }))
                .flatMap(
                        body -> {
                            final byte[] bytes = body.toByteArray();
                            try {
                                var data =
                                        json.reader()
                                                .with(
                                                        com.fasterxml.jackson.databind
                                                                .DeserializationFeature
                                                                .FAIL_ON_TRAILING_TOKENS)
                                                .readTree(bytes);
                                if (!data.isObject()
                                        || !data.path("model").isTextual()
                                        || !lease.target.model.equals(data.path("model").asText())
                                        || !data.path("stream").isBoolean()
                                        || !data.path("stream").asBoolean()
                                        || !allowedTools(data, lease)
                                        || data.has("functions")
                                        || data.has("function_call")
                                        || data.has("n")
                                                && (!data.path("n").isInt()
                                                        || data.path("n").asInt() != 1)) {
                                    diagnostic.local(400);
                                    return error(response, 400, "model_request_not_allowed");
                                }
                            } catch (Exception invalid) {
                                diagnostic.local(400);
                                return error(response, 400, "invalid_model_request");
                            }
                            var parser = new ProxyUsageParser(json);
                            java.util.function.Function<ProxyModelAccounting.Call, Mono<Void>>
                                    forwardCall =
                                            call -> {
                                                if (call != null)
                                                    diagnostic.call(call.diagnosticCallId());
                                                return forwardUpstream(
                                                        lease,
                                                        bytes,
                                                        parser,
                                                        call,
                                                        response,
                                                        diagnostic);
                                            };
                            if (accounting == null) return forwardCall.apply(null);
                            java.util.function.Function<ProxyModelAccounting.Call, Mono<Void>>
                                    cleanup =
                                            call ->
                                                    Mono.fromRunnable(
                                                                    () ->
                                                                            call.finish(
                                                                                    parser
                                                                                            .finish()))
                                                            .subscribeOn(
                                                                    reactor.core.scheduler
                                                                            .Schedulers
                                                                            .boundedElastic())
                                                            .then();
                            return Mono.usingWhen(
                                    Mono.fromCallable(
                                                    () ->
                                                            accounting.start(
                                                                    lease.context, lease.target))
                                            .subscribeOn(
                                                    reactor.core.scheduler.Schedulers
                                                            .boundedElastic()),
                                    call -> forwardCall.apply(call).timeout(call.remaining()),
                                    cleanup,
                                    (call, failure) -> cleanup.apply(call),
                                    cleanup);
                        })
                .flux()
                .transform(lease.context.cancellation()::guard)
                .takeUntilOther(
                        lease.revoked
                                .asMono()
                                .flatMap(
                                        ignored ->
                                                Mono.error(
                                                        new java.util.concurrent
                                                                .CancellationException(
                                                                "grant revoked"))))
                .takeUntilOther(
                        Mono.delay(
                                        Duration.ofNanos(
                                                Math.max(
                                                        1,
                                                        lease.context.deadlineNanos()
                                                                - System.nanoTime())))
                                .flatMap(
                                        ignored ->
                                                Mono.error(
                                                        new java.util.concurrent
                                                                .CancellationException(
                                                                "model deadline"))))
                .doOnComplete(
                        () -> {
                            diagnostic.headers(response.hasSentHeaders());
                            diagnostic.complete();
                        })
                .doOnCancel(
                        () -> {
                            diagnostic.headers(response.hasSentHeaders());
                            diagnostic.cancel();
                        })
                .onErrorResume(
                        failure -> {
                            diagnostic.headers(response.hasSentHeaders());
                            diagnostic.failure(failure);
                            if (response.hasSentHeaders()) return Mono.empty();
                            diagnostic.local(failureStatus(failure));
                            return error(response, failureStatus(failure), "model_proxy_failed");
                        })
                .doFinally(signal -> lease.inFlight.set(false))
                .then();
    }

    private boolean allowedTools(com.fasterxml.jackson.databind.JsonNode request, Lease lease) {
        var tools = request.path("tools");
        if (tools.isMissingNode()) return true;
        if (!tools.isArray() || tools.size() > lease.tools.size()) return false;
        var seen = new java.util.HashSet<String>();
        for (var tool : tools) {
            String name = tool.path("function").path("name").asText();
            if (!tool.path("type").asText().equals("function")
                    || !lease.tools.containsKey(
                            org.streamagent.domain.execution.EngineToolCalls.canonicalName(name))
                    || !seen.add(name)) return false;
        }
        var choice = request.path("tool_choice");
        return !choice.isObject()
                || lease.tools.containsKey(
                        org.streamagent.domain.execution.EngineToolCalls.canonicalName(
                                choice.path("function").path("name").asText()));
    }

    private Mono<Void> forwardUpstream(
            Lease lease,
            byte[] bytes,
            ProxyUsageParser parser,
            ProxyModelAccounting.Call call,
            HttpServerResponse response,
            ProxyDiagnostics.State diagnostic) {
        return client.headers(
                        h -> {
                            h.set(HttpHeaderNames.AUTHORIZATION, "Bearer " + lease.target.apiKey);
                            h.set(HttpHeaderNames.CONTENT_TYPE, "application/json");
                            h.set(HttpHeaderNames.ACCEPT, "text/event-stream");
                        })
                .post()
                .uri(lease.target.endpoint.toString())
                .send(Mono.just(Unpooled.wrappedBuffer(bytes)))
                .response(
                        (upstream, content) -> {
                            diagnostic.upstream(upstream.status().code());
                            if (upstream.status().code() < 200 || upstream.status().code() >= 300)
                                return error(
                                        response,
                                        upstream.status().code(),
                                        "model_upstream_rejected");
                            response.status(upstream.status())
                                    .header(HttpHeaderNames.CONTENT_TYPE, "text/event-stream");
                            return response.send(
                                            content.concatMap(
                                                            buffer -> {
                                                                byte[] copy =
                                                                        new byte
                                                                                [buffer
                                                                                        .readableBytes()];
                                                                buffer.getBytes(
                                                                        buffer.readerIndex(), copy);
                                                                parser.accept(
                                                                        java.nio.ByteBuffer.wrap(
                                                                                copy));
                                                                diagnostic.observe(
                                                                        parser.observation());
                                                                var usage = parser.finish();
                                                                if (call != null
                                                                        && usage.valid()
                                                                        && (usage.input() != null
                                                                                || usage.output()
                                                                                        != null))
                                                                    return Mono.fromRunnable(
                                                                                    () ->
                                                                                            call
                                                                                                    .record(
                                                                                                            usage))
                                                                            .subscribeOn(
                                                                                    reactor.core
                                                                                            .scheduler
                                                                                            .Schedulers
                                                                                            .boundedElastic())
                                                                            .then(
                                                                                    Mono
                                                                                            .fromSupplier(
                                                                                                    () ->
                                                                                                            Unpooled
                                                                                                                    .wrappedBuffer(
                                                                                                                            copy)));
                                                                return Mono.just(
                                                                        Unpooled.wrappedBuffer(
                                                                                copy));
                                                            },
                                                            1)
                                                    .doOnDiscard(
                                                            io.netty.buffer.ByteBuf.class,
                                                            io.netty.util.ReferenceCountUtil
                                                                    ::release))
                                    .then();
                        })
                .then();
    }

    private static int failureStatus(Throwable failure) {
        if (failure instanceof org.streamagent.worker.model.ModelCapacity.Limited) return 429;
        if (failure instanceof java.util.concurrent.CancellationException) return 403;
        if (failure instanceof IllegalArgumentException) return 413;
        return 502;
    }

    private static Mono<Void> error(HttpServerResponse response, int status, String code) {
        return response.status(status)
                .header(HttpHeaderNames.CONTENT_TYPE, "application/json")
                .sendString(
                        Mono.just(
                                "{\"error\":{\"message\":\""
                                        + code
                                        + "\",\"type\":\"model_proxy_error\"}}"))
                .then();
    }

    private static String digest(String token) {
        try {
            return Base64.getEncoder()
                    .encodeToString(
                            MessageDigest.getInstance("SHA-256")
                                    .digest(token.getBytes(StandardCharsets.US_ASCII)));
        } catch (java.security.NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    @Override
    public synchronized void close() {
        closed = true;
        leases.values().forEach(Lease::revoke);
        leases.clear();
        server.disposeNow(Duration.ofSeconds(5));
    }
}
