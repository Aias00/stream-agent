package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;
import com.sun.net.httpserver.HttpServer;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.*;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.context.annotation.*;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.tools.McpClient;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.*;

import java.net.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

@org.springframework.test.annotation.DirtiesContext(
        classMode = org.springframework.test.annotation.DirtiesContext.ClassMode.AFTER_CLASS)
@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "agent.grpc.port=0",
            "spring.datasource.url=jdbc:h2:mem:mcp-integration;MODE=MySQL;DB_CLOSE_DELAY=-1",
            "agent.tools.enabled=true",
            "agent.tools.allowed=mcp_fixture_echo"
        })
@Import(McpIntegrationTest.Planner.class)
class McpIntegrationTest {
    @Autowired org.streamagent.domain.security.AgentAcl agentAcl;
    @Autowired org.streamagent.domain.tools.ToolSettings aclToolSettings;

    @org.junit.jupiter.api.BeforeEach
    void authorizeAclFixture() {
        AgentAclTestSupport.grant(agentAcl, "default", "", "", aclToolSettings.allowed());
        AgentAclTestSupport.data(
                agentAcl,
                "default",
                "",
                "",
                new org.streamagent.domain.security.AgentAcl.Permission(
                        "knowledge:session:self", Set.of("read")),
                new org.streamagent.domain.security.AgentAcl.Permission(
                        "memory:session:self", Set.of("read")));
    }

    static final ObjectMapper JSON = new ObjectMapper();
    static final Set<String> SESSIONS = ConcurrentHashMap.newKeySet();
    static final List<JsonNode> CALLS = new CopyOnWriteArrayList<>();
    static final AtomicInteger FORBIDDEN = new AtomicInteger();
    static final ExecutorService THREADS = Executors.newVirtualThreadPerTaskExecutor();
    static final HttpServer SERVER;
    static final Path CONFIG;

    static {
        try {
            SERVER = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            SERVER.setExecutor(THREADS);
            SERVER.createContext(
                    "/mcp",
                    exchange -> {
                        try {
                            if (exchange.getRequestURI().getPath().endsWith("redirect")) {
                                exchange.getResponseHeaders()
                                        .set(
                                                "Location",
                                                "http://127.0.0.1:"
                                                        + SERVER.getAddress().getPort()
                                                        + "/mcp/forbidden");
                                exchange.sendResponseHeaders(302, -1);
                                return;
                            }
                            if (exchange.getRequestURI().getPath().endsWith("forbidden")) {
                                FORBIDDEN.incrementAndGet();
                                exchange.sendResponseHeaders(500, -1);
                                return;
                            }
                            if (!"Bearer fixture-token"
                                    .equals(
                                            exchange.getRequestHeaders()
                                                    .getFirst("Authorization"))) {
                                exchange.sendResponseHeaders(401, -1);
                                return;
                            }
                            if (exchange.getRequestMethod().equals("DELETE")) {
                                SESSIONS.remove(
                                        exchange.getRequestHeaders().getFirst("Mcp-Session-Id"));
                                exchange.sendResponseHeaders(204, -1);
                                return;
                            }
                            JsonNode request =
                                    JSON.readTree(exchange.getRequestBody().readNBytes(65536));
                            String method = request.path("method").asText();
                            Object result;
                            assertTrue(
                                    exchange.getRequestHeaders()
                                            .getFirst("Accept")
                                            .contains("text/event-stream"));
                            assertEquals(
                                    McpClient.VERSION,
                                    exchange.getRequestHeaders().getFirst("MCP-Protocol-Version"));
                            if (method.equals("initialize")) {
                                String session = UUID.randomUUID().toString();
                                SESSIONS.add(session);
                                exchange.getResponseHeaders().set("Mcp-Session-Id", session);
                                result =
                                        Map.of(
                                                "protocolVersion",
                                                McpClient.VERSION,
                                                "capabilities",
                                                Map.of("tools", Map.of()),
                                                "serverInfo",
                                                Map.of("name", "fixture", "version", "1"));
                            } else {
                                if (!SESSIONS.contains(
                                        exchange.getRequestHeaders().getFirst("Mcp-Session-Id"))) {
                                    exchange.sendResponseHeaders(404, -1);
                                    return;
                                }
                                if (method.equals("notifications/initialized")) {
                                    exchange.sendResponseHeaders(202, -1);
                                    return;
                                }
                                if (method.equals("tools/list")) {
                                    result =
                                            request.path("params").has("cursor")
                                                    ? Map.of("tools", List.of())
                                                    : Map.of(
                                                            "tools",
                                                            List.of(
                                                                    Map.of(
                                                                            "name",
                                                                            "echo",
                                                                            "description",
                                                                            "Echo a fixture"
                                                                                    + " message",
                                                                            "inputSchema",
                                                                            Map.of(
                                                                                    "type",
                                                                                    "object",
                                                                                    "properties",
                                                                                    Map.of(
                                                                                            "message",
                                                                                            Map.of(
                                                                                                    "type",
                                                                                                    "string",
                                                                                                    "maxLength",
                                                                                                    100)),
                                                                                    "required",
                                                                                    List.of(
                                                                                            "message"),
                                                                                    "additionalProperties",
                                                                                    false))),
                                                            "nextCursor",
                                                            "page-2");
                                } else {
                                    CALLS.add(request);
                                    String message =
                                            request.path("params")
                                                    .path("arguments")
                                                    .path("message")
                                                    .asText();
                                    if (message.equals("hang")) {
                                        exchange.getResponseHeaders()
                                                .set("Content-Type", "application/json");
                                        exchange.sendResponseHeaders(200, 0);
                                        Thread.sleep(2000);
                                        return;
                                    }
                                    if (message.equals("large")) {
                                        byte[] bytes =
                                                ("x".repeat(1_050_000))
                                                        .getBytes(StandardCharsets.UTF_8);
                                        exchange.getResponseHeaders()
                                                .set("Content-Type", "application/json");
                                        exchange.sendResponseHeaders(200, bytes.length);
                                        exchange.getResponseBody().write(bytes);
                                        return;
                                    }
                                    result =
                                            Map.of(
                                                    "content",
                                                    List.of(
                                                            Map.of(
                                                                    "type",
                                                                    message.equals("image")
                                                                            ? "image"
                                                                            : "text",
                                                                    "text",
                                                                    "echo:" + message)),
                                                    "isError",
                                                    false);
                                }
                            }
                            Object id =
                                    request.path("params")
                                                    .path("arguments")
                                                    .path("message")
                                                    .asText()
                                                    .equals("bad-id")
                                            ? 999999
                                            : request.get("id");
                            String body =
                                    JSON.writeValueAsString(
                                            Map.of("jsonrpc", "2.0", "id", id, "result", result));
                            boolean sse = method.equals("tools/call");
                            if (sse)
                                body =
                                        "\uFEFF: fixture\r"
                                            + "data:"
                                            + " {\"jsonrpc\":\"2.0\",\"method\":\"notifications/progress\",\"params\":{}}\r\r"
                                            + "data: "
                                                + body
                                                + "\r\r";
                            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
                            exchange.getResponseHeaders()
                                    .set(
                                            "Content-Type",
                                            sse ? "text/event-stream" : "application/json");
                            exchange.sendResponseHeaders(200, bytes.length);
                            exchange.getResponseBody().write(bytes);
                        } catch (Exception ignored) {
                        } finally {
                            exchange.close();
                        }
                    });
            SERVER.start();
            CONFIG = Files.createTempFile("stream-agent-mcp-", ".json");
            Files.writeString(
                    CONFIG,
                    JSON.writeValueAsString(
                            Map.of(
                                    "servers",
                                    List.of(
                                            Map.of(
                                                    "name",
                                                    "fixture",
                                                    "url",
                                                    endpoint(),
                                                    "token_env",
                                                    "MCP_FIXTURE_TOKEN",
                                                    "allowed_tools",
                                                    List.of("echo"),
                                                    "read_only_tools",
                                                    List.of("echo"),
                                                    "required",
                                                    true)))));
        } catch (Exception ex) {
            throw new ExceptionInInitializerError(ex);
        }
    }

    static String endpoint() {
        return "http://127.0.0.1:" + SERVER.getAddress().getPort() + "/mcp";
    }

    @DynamicPropertySource
    static void config(DynamicPropertyRegistry properties) {
        properties.add("agent.tools.mcp-config", () -> CONFIG.toString());
        properties.add("MCP_FIXTURE_TOKEN", () -> "fixture-token");
    }

    @AfterAll
    static void close() throws Exception {
        SERVER.stop(0);
        THREADS.shutdownNow();
        Files.deleteIfExists(CONFIG);
    }

    @TestConfiguration
    static class Planner {
        @Bean
        @Primary
        Models mcpPlanner() {
            return new Models() {
                public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                    if (messages.stream().anyMatch(m -> m.role().equals("tool")))
                        return chat(messages).map(text -> new ChatChunk(text, List.of()));
                    return Flux.just(
                            new ChatChunk(
                                    "",
                                    List.of(
                                            new ToolCall(
                                                    "call_mcp",
                                                    "function",
                                                    new FunctionCall(
                                                            "mcp_fixture_echo",
                                                            "{\"message\":\"hello\"}")))));
                }

                public Flux<String> chat(List<Message> messages) {
                    assertTrue(
                            messages.stream()
                                    .anyMatch(
                                            m ->
                                                    m.role().equals("system")
                                                            && m.content().contains("manual://mcp")
                                                            && m.content().contains("简体中文")));
                    return Flux.just("MCP fixture complete");
                }

                public Mono<String> transcribe(byte[] pcm) {
                    return Mono.just("text");
                }

                public Flux<byte[]> synthesize(String text) {
                    return Flux.empty();
                }

                public String mode() {
                    return "test";
                }
            };
        }
    }

    @LocalServerPort int port;
    @Autowired ToolLedger ledger;
    @Autowired org.streamagent.domain.context.KnowledgeService knowledge;
    @Autowired org.streamagent.domain.context.MemoryService memory;

    static ToolRegistry.Invocation invocation(long milliseconds) {
        return new ToolRegistry.Invocation(
                new DurableStore.Run(
                        UUID.randomUUID().toString(),
                        "session-fixture",
                        "command",
                        "RUNNING",
                        "text",
                        null,
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE),
                UUID.randomUUID().toString(),
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(milliseconds),
                "");
    }

    @Test
    void modelInvokesConfiguredMcpWithImmutableScopeMetadata() throws Exception {
        try (var peer = new WirePeer(port)) {
            String session = peer.credentials.path("session_id").asText();
            knowledge.ingest(
                    session,
                    "MCP facts",
                    "manual://mcp",
                    "MCP echo returns a fixture message and preserves session metadata.");
            memory.put(session, "language", "简体中文", 1.0, 0L);
            peer.text("MCP call");
            String run = peer.await("generation.started").path("run_id").asText();
            peer.await("generation.completed");
            var calls = ledger.calls(peer.credentials.path("session_id").asText(), run);
            assertEquals(1, calls.size());
            assertEquals("COMPLETED", calls.getFirst().get("status"));
            assertTrue(calls.getFirst().get("result_json").toString().contains("echo:hello"));
            var request =
                    CALLS.stream()
                            .filter(
                                    n ->
                                            n.path("params")
                                                    .path("_meta")
                                                    .path("stream-agent/run-id")
                                                    .asText()
                                                    .equals(run))
                            .findFirst()
                            .orElseThrow();
            assertEquals(
                    peer.credentials.path("session_id").asText(),
                    request.path("params").path("_meta").path("stream-agent/session-id").asText());
            assertFalse(calls.toString().contains("fixture-token"));
        }
    }

    @Test
    void validatesSseCorrelationBodiesTimeoutsAndEndpoints() throws Exception {
        try (var client = new McpClient(endpoint(), "fixture-token", JSON)) {
            assertEquals(1, client.tools(5000).size());
            assertTrue(
                    client.call("echo", JSON.readTree("{\"message\":\"hello\"}"), invocation(5000))
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText()
                            .contains("hello"));
            for (String message : List.of("bad-id", "image", "large"))
                assertThrows(
                        Exception.class,
                        () ->
                                client.call(
                                        "echo",
                                        JSON.valueToTree(Map.of("message", message)),
                                        invocation(5000)));
            long started = System.nanoTime();
            assertThrows(
                    Exception.class,
                    () ->
                            client.call(
                                    "echo",
                                    JSON.valueToTree(Map.of("message", "hang")),
                                    invocation(200)));
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(2));
        }
        try (var redirect = new McpClient(endpoint() + "/redirect", "fixture-token", JSON)) {
            assertThrows(Exception.class, () -> redirect.initialize(1000));
        }
        assertEquals(0, FORBIDDEN.get());
        assertThrows(
                IllegalArgumentException.class,
                () -> new McpClient("http://remote.example/mcp", "", JSON));
        assertThrows(
                IllegalArgumentException.class,
                () -> new McpClient("https://user:secret@remote.example/mcp", "", JSON));
    }
}
