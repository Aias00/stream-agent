package org.streamagent.worker.tools;

import com.fasterxml.jackson.databind.*;

import org.streamagent.domain.tools.ToolTimeouts;
import org.streamagent.infrastructure.http.BoundedHttp;

import java.net.URI;
import java.net.http.*;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.locks.ReentrantLock;

/**
 * Streamable HTTP JSON / SSE request-response subset; no stdio execution or server-initiated
 * actions.
 */
public final class McpClient implements AutoCloseable {
    public static final String VERSION = "2025-06-18";
    private final URI endpoint;
    private final String token;
    private final long callTimeoutMs;
    private final ObjectMapper json;
    private final HttpClient http =
            HttpClient.newBuilder()
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .connectTimeout(Duration.ofSeconds(3))
                    .build();
    private final AtomicLong ids = new AtomicLong();
    private final ReentrantLock initializationLock = new ReentrantLock();
    private volatile String session = "", version = VERSION;
    private volatile boolean initialized;

    public McpClient(String endpoint, String token, ObjectMapper json) {
        this(endpoint, token, json, 5000);
    }

    public McpClient(String endpoint, String token, ObjectMapper json, long callTimeoutMs) {
        if (callTimeoutMs < 100 || callTimeoutMs > ToolTimeouts.MAX_ATTEMPT_MS)
            throw new IllegalArgumentException("invalid MCP call timeout");
        this.callTimeoutMs = callTimeoutMs;
        this.endpoint = URI.create(endpoint);
        this.token = token;
        this.json = json;
        String host = this.endpoint.getHost();
        if (host == null
                || this.endpoint.getUserInfo() != null
                || this.endpoint.getFragment() != null
                || !Set.of("http", "https").contains(this.endpoint.getScheme()))
            throw new IllegalArgumentException("invalid MCP endpoint");
        if (!this.endpoint.getScheme().equals("https")
                && !Set.of("localhost", "127.0.0.1", "::1", "[::1]").contains(host))
            throw new IllegalArgumentException("non-loopback MCP endpoints require HTTPS");
    }

    public void initialize(long timeoutMs) throws Exception {
        initializeUntil(System.nanoTime() + Duration.ofMillis(timeoutMs).toNanos(), () -> {});
    }

    private void initializeUntil(long deadline, Runnable checkActive) throws Exception {
        boolean acquired = false;
        try {
            // Lock queueing is part of this caller's original budget. Poll the live run guard
            // without interrupting an owner that may currently be checking its JDBC fence.
            while (!acquired) {
                checkActive.run();
                acquired =
                        initializationLock.tryLock(
                                Math.min(50, remaining(deadline)), TimeUnit.MILLISECONDS);
            }
            checkActive.run();
            remaining(deadline);
            if (initialized) return;
            JsonNode result =
                    rpc(
                            "initialize",
                            Map.of(
                                    "protocolVersion",
                                    VERSION,
                                    "capabilities",
                                    Map.of(),
                                    "clientInfo",
                                    Map.of("name", "stream-agent", "version", "0.1.0")),
                            remaining(deadline));
            if (!result.isObject() || !result.path("capabilities").has("tools"))
                throw new IllegalStateException("MCP server does not advertise tools");
            String offered = result.path("protocolVersion").asText();
            if (!Set.of(VERSION, "2025-03-26").contains(offered))
                throw new IllegalStateException("unsupported MCP protocol version");
            version = offered;
            checkActive.run();
            request(
                    Map.of("jsonrpc", "2.0", "method", "notifications/initialized"),
                    remaining(deadline),
                    false);
            initialized = true;
            checkActive.run();
            remaining(deadline);
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw ex;
        } finally {
            if (acquired) initializationLock.unlock();
        }
    }

    public List<JsonNode> tools(long timeoutMs) throws Exception {
        long deadline = System.nanoTime() + Duration.ofMillis(timeoutMs).toNanos();
        initializeUntil(deadline, () -> {});
        var tools = new ArrayList<JsonNode>();
        String cursor = "";
        for (int page = 0; page < 4; page++) {
            var result =
                    rpc(
                            "tools/list",
                            cursor.isEmpty() ? Map.of() : Map.of("cursor", cursor),
                            remaining(deadline));
            var values = result.path("tools");
            if (!values.isArray() || tools.size() + values.size() > 64)
                throw new IllegalStateException("MCP tool catalog budget");
            values.forEach(tools::add);
            cursor = result.path("nextCursor").asText("");
            if (cursor.isEmpty()) return List.copyOf(tools);
            if (cursor.length() > 1024) throw new IllegalStateException("MCP cursor budget");
        }
        throw new IllegalStateException("MCP catalog pagination limit");
    }

    public JsonNode call(String name, JsonNode arguments, ToolRegistry.Invocation context)
            throws Exception {
        context.checkActive();
        long deadline =
                Math.min(
                        context.deadlineNanos(),
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(callTimeoutMs));
        initializeUntil(deadline, context::checkActive);
        context.checkActive();
        var result =
                rpc(
                        "tools/call",
                        Map.of(
                                "name",
                                name,
                                "arguments",
                                arguments,
                                "_meta",
                                Map.of(
                                        "stream-agent/session-id",
                                        context.run().sessionId(),
                                        "stream-agent/run-id",
                                        context.run().id(),
                                        "stream-agent/call-id",
                                        context.callId(),
                                        "stream-agent/tenant-id",
                                        context.tenantId(),
                                        "stream-agent/user-id",
                                        context.userId(),
                                        "stream-agent/remaining-ms",
                                        Math.max(1, (deadline - System.nanoTime()) / 1_000_000))),
                        remaining(deadline));
        if (!result.isObject() || !result.path("content").isArray())
            throw new IllegalStateException("invalid MCP tool result");
        if (result.path("isError").asBoolean(false))
            throw new IllegalStateException("MCP tool returned an error");
        if (result.has("content")) {
            if (!result.path("content").isArray())
                throw new IllegalStateException("invalid MCP content");
            for (var content : result.path("content"))
                if (!content.path("type").asText().equals("text"))
                    throw new IllegalStateException("unsupported MCP content type");
        }
        return result;
    }

    private static long remaining(long deadline) {
        long value = (deadline - System.nanoTime()) / 1_000_000;
        if (value < 1) throw new IllegalStateException("MCP deadline expired");
        return value;
    }

    private JsonNode rpc(String method, Object params, long timeoutMs) throws Exception {
        long id = ids.incrementAndGet();
        var response =
                request(
                        Map.of("jsonrpc", "2.0", "id", id, "method", method, "params", params),
                        timeoutMs,
                        true);
        for (var node : response) {
            if (!node.has("id") && node.has("method")) continue;
            if (!node.path("jsonrpc").asText().equals("2.0")
                    || !node.path("id").isIntegralNumber()
                    || node.path("id").asLong() != id)
                throw new IllegalStateException("MCP response correlation mismatch");
            if (node.has("error") || !node.has("result"))
                throw new IllegalStateException("MCP RPC error");
            return node.get("result");
        }
        throw new IllegalStateException("MCP response result missing");
    }

    private List<JsonNode> request(Object body, long timeoutMs, boolean responseRequired)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(endpoint)
                        .timeout(Duration.ofMillis(Math.max(1, timeoutMs)))
                        .header("Accept", "application/json, text/event-stream")
                        .header("Content-Type", "application/json")
                        .header("MCP-Protocol-Version", version);
        if (!token.isEmpty()) builder.header("Authorization", "Bearer " + token);
        if (!session.isEmpty()) builder.header("Mcp-Session-Id", session);
        var response =
                BoundedHttp.send(
                        http,
                        builder.POST(
                                        HttpRequest.BodyPublishers.ofString(
                                                json.writeValueAsString(body)))
                                .build(),
                        timeoutMs,
                        1_048_576);
        if (response.statusCode() == 429 || response.statusCode() >= 500)
            throw new ToolEngine.TransientFailure();
        if (response.statusCode() == 404) {
            initialized = false;
            session = "";
            throw new IllegalStateException(
                    "MCP session expired; current invocation is not automatically retried");
        }
        if (response.statusCode() < 200
                || response.statusCode() >= 300
                || response.statusCode() == 202 && responseRequired)
            throw new IllegalStateException("MCP HTTP request failed");
        var sessionHeader = response.headers().firstValue("Mcp-Session-Id");
        if (sessionHeader.isPresent()) {
            String value = sessionHeader.get();
            boolean initial =
                    body instanceof Map<?, ?> map && "initialize".equals(map.get("method"));
            if (!initial && !value.equals(session))
                throw new IllegalStateException("MCP session changed unexpectedly");
            if (value.isEmpty()
                    || value.length() > 256
                    || !value.chars().allMatch(c -> c >= 33 && c < 127))
                throw new IllegalStateException("invalid MCP session header");
            session = value;
        }
        if (!responseRequired) return List.of();
        String text =
                StandardCharsets.UTF_8
                        .newDecoder()
                        .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
                        .decode(java.nio.ByteBuffer.wrap(response.body()))
                        .toString();
        if (response.headers()
                .firstValue("Content-Type")
                .orElse("")
                .toLowerCase(Locale.ROOT)
                .startsWith("text/event-stream")) {
            var events = new ArrayList<JsonNode>();
            var data = new StringBuilder();
            for (String line :
                    ((text.startsWith("\uFEFF") ? text.substring(1) : text)
                                            .replace("\r\n", "\n")
                                            .replace('\r', '\n')
                                    + "\n\n")
                            .split("\n", -1)) {
                if (line.isEmpty()) {
                    if (!data.isEmpty()) {
                        events.add(json.readTree(data.toString()));
                        data.setLength(0);
                        if (events.size() > 128)
                            throw new IllegalStateException("MCP SSE event budget");
                    }
                } else if (line.startsWith("data:")) {
                    if (!data.isEmpty()) data.append('\n');
                    String value = line.substring(5);
                    data.append(value.startsWith(" ") ? value.substring(1) : value);
                }
            }
            return events;
        }
        if (!response.headers()
                .firstValue("Content-Type")
                .orElse("")
                .toLowerCase(Locale.ROOT)
                .startsWith("application/json"))
            throw new IllegalStateException("unsupported MCP response media type");
        return List.of(json.readTree(text));
    }

    @Override
    public void close() {
        if (session.isEmpty()) return;
        try {
            var builder =
                    HttpRequest.newBuilder(endpoint)
                            .timeout(Duration.ofSeconds(2))
                            .header("Mcp-Session-Id", session)
                            .header("MCP-Protocol-Version", version);
            if (!token.isEmpty()) builder.header("Authorization", "Bearer " + token);
            BoundedHttp.send(http, builder.DELETE().build(), 2000, 8192);
        } catch (Exception ignored) {
        } finally {
            session = "";
            initialized = false;
        }
    }
}
