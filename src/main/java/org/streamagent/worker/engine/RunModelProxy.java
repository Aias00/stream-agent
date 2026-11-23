package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.netty.buffer.Unpooled;
import io.netty.handler.codec.http.HttpHeaderNames;

import org.springframework.web.util.UriUtils;
import org.streamagent.domain.execution.EngineToolCalls;
import org.streamagent.domain.execution.EngineToolPolicy;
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
import java.util.*;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Host-side keyless multi-protocol model proxy. Only deployment-resolved OpenAI Chat, OpenAI
 * Responses, Anthropic Messages and Gemini Generate endpoints are accepted; containers receive a
 * single-run token and never see upstream credentials or alter model/tool boundaries.
 */
public final class RunModelProxy implements AutoCloseable {
    public static final int MAX_BODY_BYTES = 1024 * 1024;
    private static final String DEFAULT_ANTHROPIC_VERSION = "2023-06-01";
    private static final String TOKEN_PATTERN = "[A-Za-z0-9_-]{43}";
    private static final String ANTHROPIC_VERSION_PATTERN = "20[0-9]{2}-[0-9]{2}-[0-9]{2}";
    private final ObjectMapper json;
    private final ProxyModelAccounting accounting;
    private final EngineToolPolicy toolPolicy;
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
            var protocol = ProxyProtocol.fromModelProtocol(selected.getProtocol());
            String base = selected.getBaseUrl().replaceAll("/+$", "");
            URI endpoint =
                    switch (protocol) {
                        case OPENAI_CHAT -> URI.create(base + "/chat/completions");
                        case OPENAI_RESPONSES -> URI.create(base + "/responses");
                        case ANTHROPIC_MESSAGES -> URI.create(base + "/messages");
                        case GEMINI_GENERATE ->
                                URI.create(
                                        base
                                                + "/models/"
                                                + UriUtils.encodePathSegment(
                                                        binding.model(), StandardCharsets.UTF_8)
                                                + ":streamGenerateContent?alt=sse");
                    };
            return new Target(
                    endpoint,
                    selected.getApiKey(),
                    binding.model(),
                    binding.route(),
                    selected.getCapacityBucket(),
                    protocol,
                    localGateway && binding.route().equals("default"));
        }

        final URI endpoint;
        final String apiKey;
        final String model;
        final String route, bucket;
        final ProxyProtocol protocol;

        public Target(URI endpoint, String apiKey, String model) {
            this(endpoint, apiKey, model, "default", "default", ProxyProtocol.OPENAI_CHAT);
        }

        public Target(URI endpoint, String apiKey, String model, ProxyProtocol protocol) {
            this(endpoint, apiKey, model, "default", "default", protocol);
        }

        public Target(URI endpoint, String apiKey, String model, String route, String bucket) {
            this(endpoint, apiKey, model, route, bucket, ProxyProtocol.OPENAI_CHAT, false);
        }

        public Target(
                URI endpoint,
                String apiKey,
                String model,
                String route,
                String bucket,
                ProxyProtocol protocol) {
            this(endpoint, apiKey, model, route, bucket, protocol, false);
        }

        private Target(
                URI endpoint,
                String apiKey,
                String model,
                String route,
                String bucket,
                ProxyProtocol protocol,
                boolean localGateway) {
            Objects.requireNonNull(protocol, "protocol");
            if (!validEndpoint(endpoint, protocol, localGateway)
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
            this.protocol = protocol;
        }

        public ProxyProtocol protocol() {
            return protocol;
        }

        private static boolean validEndpoint(
                URI endpoint, ProxyProtocol protocol, boolean localGateway) {
            if (endpoint == null
                    || endpoint.getHost() == null
                    || endpoint.getUserInfo() != null
                    || endpoint.getFragment() != null
                    || endpoint.getPath() == null) return false;
            boolean schemeAllowed =
                    "https".equals(endpoint.getScheme())
                            || localGateway
                                    && protocol == ProxyProtocol.OPENAI_CHAT
                                    && endpoint.toString()
                                            .equals(
                                                    "http://host.lima.internal:3425/v1/chat/completions")
                            || "http".equals(endpoint.getScheme())
                                    && ("127.0.0.1".equals(endpoint.getHost())
                                            || "localhost".equals(endpoint.getHost()));
            if (!schemeAllowed) return false;
            String path = endpoint.getPath();
            String query = endpoint.getQuery();
            return switch (protocol) {
                case OPENAI_CHAT -> path.endsWith("/chat/completions") && query == null;
                case OPENAI_RESPONSES -> path.endsWith("/responses") && query == null;
                case ANTHROPIC_MESSAGES -> path.endsWith("/messages") && query == null;
                case GEMINI_GENERATE ->
                        path.matches(".*/models/[^/]+:streamGenerateContent")
                                && (query == null || "alt=sse".equals(query));
            };
        }

        @Override
        public String toString() {
            return "RunModelProxy.Target[redacted]";
        }
    }

    public RunModelProxy(ObjectMapper json) {
        this(json, null, EngineToolPolicy.resourceOnly());
    }

    public RunModelProxy(ObjectMapper json, ProxyModelAccounting accounting) {
        this(json, accounting, EngineToolPolicy.resourceOnly());
    }

    public RunModelProxy(
            ObjectMapper json, ProxyModelAccounting accounting, EngineToolPolicy toolPolicy) {
        this.accounting = accounting;
        this.json = Objects.requireNonNull(json, "json");
        this.toolPolicy = Objects.requireNonNull(toolPolicy, "toolPolicy");
        client =
                HttpClient.create()
                        .proxyWithSystemProperties()
                        .followRedirect(false)
                        .option(io.netty.channel.ChannelOption.CONNECT_TIMEOUT_MILLIS, 3000);
        server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .httpRequestDecoder(
                                spec -> spec.maxHeaderSize(8192).maxInitialLineLength(4096))
                        .route(
                                routes ->
                                        routes.post(
                                                        "/v1/chat/completions",
                                                        (req, res) ->
                                                                forward(
                                                                        req,
                                                                        res,
                                                                        ProxyProtocol.OPENAI_CHAT,
                                                                        null))
                                                .post(
                                                        "/v1/responses",
                                                        (req, res) ->
                                                                forward(
                                                                        req,
                                                                        res,
                                                                        ProxyProtocol
                                                                                .OPENAI_RESPONSES,
                                                                        null))
                                                .post(
                                                        "/v1/messages",
                                                        (req, res) ->
                                                                forward(
                                                                        req,
                                                                        res,
                                                                        ProxyProtocol
                                                                                .ANTHROPIC_MESSAGES,
                                                                        null))
                                                .post(
                                                        "/v1beta/models/{modelAction}",
                                                        (req, res) ->
                                                                forwardGemini(
                                                                        req,
                                                                        res,
                                                                        req.param("modelAction"))))
                        .bindNow(Duration.ofSeconds(5));
    }

    public String baseUrl() {
        return baseUrl(ProxyProtocol.OPENAI_CHAT);
    }

    public String baseUrl(ProxyProtocol protocol) {
        return "http://127.0.0.1:"
                + server.port()
                + Objects.requireNonNull(protocol, "protocol").localBasePath();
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

        public ProxyProtocol protocol() {
            return lease.target.protocol;
        }

        public String baseUrl() {
            return RunModelProxy.this.baseUrl(lease.target.protocol);
        }

        /** Non-secret immutable route/credential identity used only for trust partitioning. */
        public Map<String, String> partitionIdentity() {
            var t = lease.target;
            final String toolsHash;
            try {
                toolsHash =
                        org.streamagent.domain.context.TextTerms.hash(
                                json.writeValueAsString(new TreeMap<>(lease.tools)));
            } catch (java.io.IOException invalid) {
                throw new IllegalArgumentException("invalid immutable tool definitions", invalid);
            }
            return Map.of(
                    "route",
                    t.route,
                    "bucket",
                    t.bucket,
                    "model",
                    t.model,
                    "protocol",
                    t.protocol.name(),
                    "endpointHash",
                    org.streamagent.domain.context.TextTerms.hash(t.endpoint.toString()),
                    "credentialHash",
                    org.streamagent.domain.context.TextTerms.hash(t.apiKey),
                    "toolDefinitionsHash",
                    toolsHash);
        }

        public boolean inFlight() {
            return lease.inFlight.get();
        }

        public Map<String, Object> diagnostics() {
            return lease.diagnostics.snapshot(
                    lease.context.runId(),
                    lease.context.epoch(),
                    lease.closed,
                    lease.inFlight.get());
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
        final Map<String, EngineToolCalls.Definition> tools;
        final AtomicBoolean inFlight = new AtomicBoolean();
        final ProxyDiagnostics diagnostics = new ProxyDiagnostics();
        final Sinks.One<Boolean> revoked = Sinks.one();
        volatile boolean closed;

        Lease(
                ExecutionContext context,
                Target target,
                Map<String, EngineToolCalls.Definition> tools) {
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
            Map<String, EngineToolCalls.Definition> tools) {
        if (!toolPolicy.allowsAllNames(tools.keySet()))
            throw new IllegalArgumentException("unsupported proxy tools");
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

    private Mono<Void> forwardGemini(
            HttpServerRequest request, HttpServerResponse response, String modelAction) {
        String suffix = ":streamGenerateContent";
        if (modelAction == null
                || !modelAction.endsWith(suffix)
                || modelAction.length() <= suffix.length())
            return error(response, 404, "model_route_not_found");
        String rawModel = modelAction.substring(0, modelAction.length() - suffix.length());
        String decodedModel;
        try {
            decodedModel = UriUtils.decode(rawModel, StandardCharsets.UTF_8);
        } catch (IllegalArgumentException invalid) {
            return error(response, 400, "invalid_model_request");
        }
        return forward(request, response, ProxyProtocol.GEMINI_GENERATE, decodedModel);
    }

    private Mono<Void> forward(
            HttpServerRequest request,
            HttpServerResponse response,
            ProxyProtocol routeProtocol,
            String pathModel) {
        String token = extractToken(request, routeProtocol);
        if (token == null) return error(response, 401, "unauthorized");
        var lease = leases.get(digest(token));
        if (lease == null) return error(response, 401, "unauthorized");
        if (!lease.inFlight.compareAndSet(false, true))
            return error(response, 429, "run_model_call_in_progress");
        final var diagnostic = lease.diagnostics.begin(routeProtocol);
        // Revalidation may access SQL; never run it on a Netty event loop.
        return Mono.fromRunnable(lease::check)
                .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                .then(
                        Mono.defer(
                                () -> {
                                    if (lease.target.protocol != routeProtocol) {
                                        diagnostic.local(400);
                                        return error(response, 400, "model_protocol_mismatch");
                                    }
                                    if (routeProtocol == ProxyProtocol.GEMINI_GENERATE
                                            && !validGeminiQuery(request.uri())) {
                                        diagnostic.local(400);
                                        return error(response, 400, "model_request_not_allowed");
                                    }
                                    final String anthropicVersion;
                                    if (routeProtocol == ProxyProtocol.ANTHROPIC_MESSAGES) {
                                        anthropicVersion = extractAnthropicVersion(request);
                                        if (anthropicVersion == null) {
                                            diagnostic.local(400);
                                            return error(
                                                    response, 400, "model_request_not_allowed");
                                        }
                                    } else {
                                        anthropicVersion = null;
                                    }
                                    return request.receive()
                                            .asByteArray()
                                            .reduce(
                                                    new ByteArrayOutputStream(),
                                                    (body, part) -> {
                                                        if (body.size() + part.length
                                                                > MAX_BODY_BYTES)
                                                            throw new IllegalArgumentException(
                                                                    "request too large");
                                                        body.writeBytes(part);
                                                        return body;
                                                    })
                                            .flatMap(
                                                    body -> {
                                                        final byte[] bytes = body.toByteArray();
                                                        try {
                                                            var data =
                                                                    json.reader()
                                                                            .with(
                                                                                    DeserializationFeature
                                                                                            .FAIL_ON_TRAILING_TOKENS)
                                                                            .readTree(bytes);
                                                            if (!validateRequest(
                                                                    data,
                                                                    lease,
                                                                    routeProtocol,
                                                                    pathModel)) {
                                                                diagnostic.local(400);
                                                                return error(
                                                                        response,
                                                                        400,
                                                                        "model_request_not_allowed");
                                                            }
                                                        } catch (Exception invalid) {
                                                            diagnostic.local(400);
                                                            return error(
                                                                    response,
                                                                    400,
                                                                    "invalid_model_request");
                                                        }
                                                        var parser =
                                                                new ProxyUsageParser(
                                                                        json, routeProtocol);
                                                        java.util.function.Function<
                                                                        ProxyModelAccounting.Call,
                                                                        Mono<Void>>
                                                                forwardCall =
                                                                        call -> {
                                                                            if (call != null)
                                                                                diagnostic.call(
                                                                                        call
                                                                                                .diagnosticCallId());
                                                                            return forwardUpstream(
                                                                                    lease,
                                                                                    bytes,
                                                                                    anthropicVersion,
                                                                                    parser,
                                                                                    call,
                                                                                    response,
                                                                                    diagnostic);
                                                                        };
                                                        if (accounting == null)
                                                            return forwardCall.apply(null);
                                                        java.util.function.Function<
                                                                        ProxyModelAccounting.Call,
                                                                        Mono<Void>>
                                                                cleanup =
                                                                        call ->
                                                                                Mono.fromRunnable(
                                                                                                () ->
                                                                                                        call
                                                                                                                .finish(
                                                                                                                        parser
                                                                                                                                .finish()))
                                                                                        .subscribeOn(
                                                                                                reactor
                                                                                                        .core
                                                                                                        .scheduler
                                                                                                        .Schedulers
                                                                                                        .boundedElastic())
                                                                                        .then();
                                                        return Mono.usingWhen(
                                                                Mono.fromCallable(
                                                                                () ->
                                                                                        accounting
                                                                                                .start(
                                                                                                        lease.context,
                                                                                                        lease.target))
                                                                        .subscribeOn(
                                                                                reactor.core
                                                                                        .scheduler
                                                                                        .Schedulers
                                                                                        .boundedElastic()),
                                                                call ->
                                                                        forwardCall
                                                                                .apply(call)
                                                                                .timeout(
                                                                                        call
                                                                                                .remaining()),
                                                                cleanup,
                                                                (call, failure) ->
                                                                        cleanup.apply(call),
                                                                cleanup);
                                                    });
                                }))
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

    private static String extractToken(HttpServerRequest request, ProxyProtocol protocol) {
        var headers = request.requestHeaders();
        if (headers.contains(HttpHeaderNames.ORIGIN)) return null;
        String uri = request.uri();
        if (uri != null && uri.contains("key=")) return null;
        var auths = headers.getAll(HttpHeaderNames.AUTHORIZATION);
        var anthropicKeys = headers.getAll("x-api-key");
        var geminiKeys = headers.getAll("x-goog-api-key");
        return switch (protocol) {
            case OPENAI_CHAT, OPENAI_RESPONSES -> {
                if (auths.size() != 1 || !anthropicKeys.isEmpty() || !geminiKeys.isEmpty())
                    yield null;
                String auth = auths.getFirst();
                yield auth != null && auth.matches("Bearer " + TOKEN_PATTERN)
                        ? auth.substring(7)
                        : null;
            }
            case ANTHROPIC_MESSAGES -> {
                if (!geminiKeys.isEmpty() || auths.size() + anthropicKeys.size() != 1) yield null;
                if (anthropicKeys.size() == 1) {
                    String key = anthropicKeys.getFirst();
                    yield key != null && key.matches(TOKEN_PATTERN) ? key : null;
                }
                String auth = auths.getFirst();
                yield auth != null && auth.matches("Bearer " + TOKEN_PATTERN)
                        ? auth.substring(7)
                        : null;
            }
            case GEMINI_GENERATE -> {
                if (!anthropicKeys.isEmpty() || auths.size() + geminiKeys.size() != 1) yield null;
                if (geminiKeys.size() == 1) {
                    String key = geminiKeys.getFirst();
                    yield key != null && key.matches(TOKEN_PATTERN) ? key : null;
                }
                String auth = auths.getFirst();
                yield auth != null && auth.matches("Bearer " + TOKEN_PATTERN)
                        ? auth.substring(7)
                        : null;
            }
        };
    }

    private static boolean validGeminiQuery(String uri) {
        if (uri == null) return false;
        int q = uri.indexOf('?');
        if (q < 0) return true;
        String query = uri.substring(q + 1);
        return query.isEmpty() || "alt=sse".equals(query);
    }

    private static String extractAnthropicVersion(HttpServerRequest request) {
        var versions = request.requestHeaders().getAll("anthropic-version");
        if (versions.isEmpty()) return DEFAULT_ANTHROPIC_VERSION;
        if (versions.size() != 1) return null;
        String value = versions.getFirst();
        return value != null && value.matches(ANTHROPIC_VERSION_PATTERN) ? value : null;
    }

    private boolean validateRequest(
            JsonNode data, Lease lease, ProxyProtocol protocol, String pathModel) {
        if (data == null || !data.isObject()) return false;
        return switch (protocol) {
            case OPENAI_CHAT ->
                    data.path("model").isTextual()
                            && lease.target.model.equals(data.path("model").asText())
                            && data.path("stream").isBoolean()
                            && data.path("stream").asBoolean()
                            && allowedOpenAiChatTools(data, lease)
                            && !data.has("functions")
                            && !data.has("function_call")
                            && (!data.has("n")
                                    || data.path("n").isInt() && data.path("n").asInt() == 1);
            case OPENAI_RESPONSES ->
                    data.path("model").isTextual()
                            && lease.target.model.equals(data.path("model").asText())
                            && data.path("stream").isBoolean()
                            && data.path("stream").asBoolean()
                            && allowedOpenAiResponsesTools(data, lease);
            case ANTHROPIC_MESSAGES ->
                    data.path("model").isTextual()
                            && lease.target.model.equals(data.path("model").asText())
                            && data.path("stream").isBoolean()
                            && data.path("stream").asBoolean()
                            && allowedAnthropicTools(data, lease);
            case GEMINI_GENERATE ->
                    pathModel != null
                            && lease.target.model.equals(pathModel)
                            && (!data.has("model")
                                    || data.path("model").isTextual()
                                            && lease.target.model.equals(
                                                    data.path("model").asText()))
                            && allowedGeminiTools(data, lease);
        };
    }

    private boolean allowedOpenAiChatTools(JsonNode request, Lease lease) {
        var tools = request.path("tools");
        if (tools.isMissingNode() || tools.isNull()) return true;
        if (!tools.isArray() || tools.size() > lease.tools.size()) return false;
        var seen = new HashSet<String>();
        for (var tool : tools) {
            String name = tool.path("function").path("name").asText();
            if (!tool.path("type").asText().equals("function")
                    || !lease.tools.containsKey(EngineToolCalls.canonicalName(name))
                    || !seen.add(name)) return false;
        }
        var choice = request.path("tool_choice");
        return !choice.isObject()
                || lease.tools.containsKey(
                        EngineToolCalls.canonicalName(
                                choice.path("function").path("name").asText()));
    }

    private boolean allowedOpenAiResponsesTools(JsonNode request, Lease lease) {
        var tools = request.path("tools");
        if (tools.isMissingNode() || tools.isNull()) return true;
        if (!tools.isArray() || tools.size() > lease.tools.size()) return false;
        var seen = new HashSet<String>();
        for (var tool : tools) {
            if (!tool.isObject() || !"function".equals(tool.path("type").asText())) return false;
            String name = tool.path("name").asText("");
            if (name.isEmpty()
                    || !lease.tools.containsKey(EngineToolCalls.canonicalName(name))
                    || !seen.add(name)) return false;
        }
        var choice = request.path("tool_choice");
        if (!choice.isObject()) return true;
        if (!"function".equals(choice.path("type").asText())) return false;
        return lease.tools.containsKey(EngineToolCalls.canonicalName(choice.path("name").asText()));
    }

    private boolean allowedAnthropicTools(JsonNode request, Lease lease) {
        var tools = request.path("tools");
        if (tools.isMissingNode() || tools.isNull()) return true;
        if (!tools.isArray() || tools.size() > lease.tools.size()) return false;
        var seen = new HashSet<String>();
        for (var tool : tools) {
            if (!tool.isObject()) return false;
            // Reject built-in Anthropic server tools (e.g. web_search_*, bash_*, computer_*).
            if (tool.has("type") && !"custom".equals(tool.path("type").asText())) return false;
            String name = tool.path("name").asText("");
            if (name.isEmpty()
                    || !lease.tools.containsKey(EngineToolCalls.canonicalName(name))
                    || !seen.add(name)) return false;
        }
        var choice = request.path("tool_choice");
        if (!choice.isObject()) return true;
        if ("tool".equals(choice.path("type").asText()))
            return lease.tools.containsKey(
                    EngineToolCalls.canonicalName(choice.path("name").asText()));
        return Set.of("auto", "any", "none").contains(choice.path("type").asText());
    }

    private boolean allowedGeminiTools(JsonNode request, Lease lease) {
        var tools = request.path("tools");
        if (!(tools.isMissingNode() || tools.isNull())) {
            if (!tools.isArray()) return false;
            var seen = new HashSet<String>();
            for (var entry : tools) {
                if (!entry.isObject()) return false;
                // Only functionDeclarations / function_declarations are permitted; block
                // googleSearch, codeExecution, urlContext, googleSearchRetrieval, etc.
                var names = new ArrayList<String>();
                entry.fieldNames().forEachRemaining(names::add);
                if (names.size() != 1
                        || !Set.of("functionDeclarations", "function_declarations")
                                .contains(names.getFirst())) return false;
                var decls = entry.get(names.getFirst());
                if (!decls.isArray()) return false;
                for (var decl : decls) {
                    if (!decl.isObject()) return false;
                    String name = decl.path("name").asText("");
                    if (name.isEmpty()
                            || !lease.tools.containsKey(EngineToolCalls.canonicalName(name))
                            || !seen.add(name)) return false;
                }
            }
            if (seen.size() > lease.tools.size()) return false;
        }
        var toolConfig = request.path("toolConfig");
        if (toolConfig.isMissingNode() || toolConfig.isNull())
            toolConfig = request.path("tool_config");
        if (toolConfig.isObject()) {
            var fnConfig = toolConfig.path("functionCallingConfig");
            if (fnConfig.isMissingNode()) fnConfig = toolConfig.path("function_calling_config");
            if (fnConfig.isObject()) {
                var allowed = fnConfig.path("allowedFunctionNames");
                if (allowed.isMissingNode()) allowed = fnConfig.path("allowed_function_names");
                if (allowed.isArray()) {
                    for (var n : allowed) {
                        if (!n.isTextual()
                                || !lease.tools.containsKey(
                                        EngineToolCalls.canonicalName(n.asText()))) return false;
                    }
                }
            }
        }
        return true;
    }

    private Mono<Void> forwardUpstream(
            Lease lease,
            byte[] bytes,
            String anthropicVersion,
            ProxyUsageParser parser,
            ProxyModelAccounting.Call call,
            HttpServerResponse response,
            ProxyDiagnostics.State diagnostic) {
        return client.headers(
                        h -> {
                            switch (lease.target.protocol) {
                                case OPENAI_CHAT, OPENAI_RESPONSES ->
                                        h.set(
                                                HttpHeaderNames.AUTHORIZATION,
                                                "Bearer " + lease.target.apiKey);
                                case ANTHROPIC_MESSAGES -> {
                                    h.set("x-api-key", lease.target.apiKey);
                                    h.set(
                                            "anthropic-version",
                                            anthropicVersion == null
                                                    ? DEFAULT_ANTHROPIC_VERSION
                                                    : anthropicVersion);
                                }
                                case GEMINI_GENERATE ->
                                        h.set("x-goog-api-key", lease.target.apiKey);
                            }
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
                                                                        && usage.input() != null
                                                                        && usage.output() != null)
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
