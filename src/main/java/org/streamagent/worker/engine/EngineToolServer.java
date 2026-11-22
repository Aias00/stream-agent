package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.execution.EngineToolCalls;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.*;

import java.io.ByteArrayOutputStream;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;

/** Stateless MCP tools server over Streamable HTTP. Tool execution stays on the owning Worker. */
public final class EngineToolServer implements AutoCloseable {
    private final DisposableServer server;
    private final String token;
    private final EngineToolCalls tools;
    private final ObjectMapper json;
    private final ConcurrentMap<String, CompletableFuture<String>> pending =
            new ConcurrentHashMap<>();

    public EngineToolServer(EngineToolCalls tools, ObjectMapper json) {
        this.tools = tools;
        this.json = json;
        byte[] bytes = new byte[32];
        new SecureRandom().nextBytes(bytes);
        token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes);
        server =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post("/mcp", this::handle)
                                                .get("/mcp", (req, res) -> res.status(405).send())
                                                .delete(
                                                        "/mcp",
                                                        (req, res) -> res.status(405).send()))
                        .bindNow(java.time.Duration.ofSeconds(5));
    }

    private Mono<Void> handle(HttpServerRequest request, HttpServerResponse response) {
        if (!("Bearer " + token).equals(request.requestHeaders().get("Authorization"))
                || request.requestHeaders().getAll("Authorization").size() != 1
                || request.requestHeaders().contains("Origin"))
            return response.status(401).send().then();
        return request.receive()
                .asByteArray()
                .reduce(
                        new ByteArrayOutputStream(),
                        (body, part) -> {
                            if (body.size() + part.length > 65536)
                                throw new IllegalArgumentException("MCP request too large");
                            body.writeBytes(part);
                            return body;
                        })
                .flatMap(
                        body ->
                                Mono.fromCallable(
                                                () ->
                                                        json.reader()
                                                                .with(
                                                                        com.fasterxml.jackson
                                                                                .databind
                                                                                .DeserializationFeature
                                                                                .FAIL_ON_TRAILING_TOKENS)
                                                                .readTree(body.toByteArray()))
                                        .subscribeOn(
                                                reactor.core.scheduler.Schedulers.boundedElastic()))
                .flatMap(value -> dispatch(value, response))
                .onErrorResume(
                        failure ->
                                response.hasSentHeaders()
                                        ? Mono.empty()
                                        : response.status(400)
                                                .sendString(
                                                        Mono.just(
                                                                "{\"jsonrpc\":\"2.0\",\"id\":null,\"error\":{\"code\":-32700,\"message\":\"Invalid"
                                                                    + " MCP request\"}}"))
                                                .then());
    }

    private Mono<Void> dispatch(JsonNode request, HttpServerResponse response) {
        var id = request.path("id");
        String method = request.path("method").asText();
        if (!request.isObject()
                || !request.path("jsonrpc").asText().equals("2.0")
                || method.isEmpty()) return rpcError(response, id, -32600, "Invalid request");
        if (!request.has("id")) {
            if (method.equals("notifications/cancelled")) {
                var future = pending.get(request.path("params").path("requestId").toString());
                if (future != null) future.cancel(false);
            }
            return response.status(202).send().then();
        }
        if (!id.isTextual() && !id.isIntegralNumber())
            return rpcError(response, id, -32600, "Invalid request ID");
        switch (method) {
            case "initialize":
                {
                    String version = request.path("params").path("protocolVersion").asText();
                    if (!Set.of("2024-11-05", "2025-03-26", "2025-06-18", "2025-11-25")
                            .contains(version)) version = "2025-03-26";
                    return result(
                            response,
                            id,
                            Map.of(
                                    "protocolVersion",
                                    version,
                                    "capabilities",
                                    Map.of("tools", Map.of("listChanged", false)),
                                    "serverInfo",
                                    Map.of("name", "stream-agent", "version", "1")));
                }
            case "ping":
                return result(response, id, Map.of());
            case "tools/list":
                {
                    var definitions =
                            tools.definitions().entrySet().stream()
                                    .sorted(Map.Entry.comparingByKey())
                                    .map(
                                            entry ->
                                                    Map.of(
                                                            "name",
                                                            entry.getKey(),
                                                            "description",
                                                            entry.getValue().description(),
                                                            "inputSchema",
                                                            entry.getValue().parameters(),
                                                            "annotations",
                                                            Map.of(
                                                                    "readOnlyHint",
                                                                    true,
                                                                    "destructiveHint",
                                                                    false,
                                                                    "idempotentHint",
                                                                    true)))
                                    .toList();
                    return result(response, id, Map.of("tools", definitions));
                }
            case "tools/call":
                {
                    var params = request.path("params");
                    if (!params.path("name").isTextual() || !params.path("arguments").isObject())
                        return rpcError(response, id, -32602, "Invalid tool parameters");
                    return Mono.fromCallable(
                                    () ->
                                            tools.request(
                                                    "mcp-" + UUID.randomUUID(),
                                                    params.path("name").asText(),
                                                    json.writeValueAsString(
                                                            params.path("arguments"))))
                            .subscribeOn(reactor.core.scheduler.Schedulers.boundedElastic())
                            .flatMap(
                                    future -> {
                                        if (pending.putIfAbsent(id.toString(), future) != null) {
                                            future.cancel(false);
                                            return rpcError(
                                                    response, id, -32600, "Request ID in use");
                                        }
                                        return Mono.fromFuture(future, true)
                                                .flatMap(
                                                        body ->
                                                                result(
                                                                        response,
                                                                        id,
                                                                        toolResult(body)))
                                                .onErrorResume(
                                                        failure ->
                                                                rpcError(
                                                                        response,
                                                                        id,
                                                                        -32602,
                                                                        "Tool call rejected"))
                                                .doFinally(
                                                        signal ->
                                                                pending.remove(
                                                                        id.toString(), future));
                                    })
                            .onErrorResume(
                                    failure ->
                                            rpcError(response, id, -32602, "Tool call rejected"));
                }
            default:
                return rpcError(response, id, -32601, "Method not found");
        }
    }

    private Map<String, Object> toolResult(String body) {
        boolean oversized =
                body.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 20 * 1024;
        return Map.of(
                "content",
                List.of(
                        Map.of(
                                "type",
                                "text",
                                "text",
                                oversized
                                        ? "Tool result exceeds the direct MCP transport limit; no"
                                                + " evidence was delivered. Use smaller resource"
                                                + " pages."
                                        : body)),
                "isError",
                oversized);
    }

    private Mono<Void> result(HttpServerResponse response, JsonNode id, Object value) {
        var body = json.createObjectNode().put("jsonrpc", "2.0");
        body.set("id", id);
        body.set("result", json.valueToTree(value));
        return response.header("Content-Type", "application/json")
                .sendString(Mono.just(body.toString()))
                .then();
    }

    private Mono<Void> rpcError(
            HttpServerResponse response, JsonNode id, int code, String message) {
        var body = json.createObjectNode().put("jsonrpc", "2.0");
        body.set("id", id.isMissingNode() ? json.nullNode() : id);
        body.putObject("error").put("code", code).put("message", message);
        return response.header("Content-Type", "application/json")
                .sendString(Mono.just(body.toString()))
                .then();
    }

    /** Host-owned ledger view, independent of a bridge's claimed audit or completion. */
    AcpSettlementVerifier.ToolLedgerView settlementView(Set<String> allowed) {
        return AcpSettlementVerifier.ToolLedgerView.from(tools, allowed);
    }

    public Map<String, Object> manifest() {
        return Map.of("url", "http://127.0.0.1:" + server.port() + "/mcp", "token", token);
    }

    public Map<String, Object> configuration() {
        return Map.of(
                "autoEnableCodemode",
                false,
                "mcpServers",
                Map.of(
                        "streamagent",
                        Map.of(
                                "url",
                                manifest().get("url"),
                                "headers",
                                Map.of("Authorization", "Bearer " + token),
                                "exposure",
                                "direct")));
    }

    @Override
    public void close() {
        tools.close();
        pending.values().forEach(future -> future.cancel(false));
        server.dispose();
    }

    @Override
    public String toString() {
        return "EngineToolServer[redacted]";
    }
}
