package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.tools.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

/**
 * Verifies EngineToolPolicy lifting of RESOURCE_READS hardcodes while keeping write tools blocked.
 */
class EngineToolPolicyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    @TempDir Path tempDir;

    private static ExecutionContext context() {
        return new ExecutionContext(
                "run-policy",
                "session-policy",
                1,
                "trace-1",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                () -> {});
    }

    private static DurableStore.Run run() {
        return new DurableStore.Run(
                "run-policy",
                "session-policy",
                "command",
                "RUNNING",
                "",
                null,
                "",
                1,
                "owner",
                System.currentTimeMillis() + 60000);
    }

    @Test
    void modeParsingIsFailClosedAndResourceOnlyRemainsDefault() {
        assertEquals(EngineToolPolicy.Mode.RESOURCE_ONLY, EngineToolPolicy.resourceOnly().mode());
        assertEquals(
                EngineToolPolicy.Mode.READ_ONLY_REGISTERED,
                new EngineToolPolicy("read-only-registered").mode());
        assertThrows(IllegalArgumentException.class, () -> new EngineToolPolicy("allow-all"));
        assertThrows(IllegalArgumentException.class, () -> new EngineToolPolicy(""));

        var ro = EngineToolPolicy.resourceOnly();
        assertTrue(ro.allowsAllNames(Set.of("resource_read", "resource_diff")));
        assertFalse(ro.allowsToolName("knowledge_search"));
        assertFalse(ro.allowsToolName("mcp_docs_search"));
        assertFalse(ro.allowsToolName("context_resource_read"));

        var registered = EngineToolPolicy.readOnlyRegistered();
        assertTrue(registered.allowsDefinition("knowledge_search", false));
        assertTrue(registered.allowsDefinition("mcp_docs_search", false));
        assertTrue(registered.allowsDefinition("context_resource_read", false));
        assertFalse(registered.allowsDefinition("memory_put", true));
        assertFalse(registered.allowsDefinition("mcp_ticket_create", true));
        assertFalse(registered.allowsToolName("BadName!"));
    }

    @Test
    void readOnlyRegisteredModeAllowsReadOnlyRegisteredAndMcpToolsAcrossAllEngineBoundaries()
            throws Exception {
        var registry = mock(ToolRegistry.class);
        var toolEngine = mock(ToolEngine.class);
        var schema = JSON.createObjectNode().put("type", "object");

        var knowledgeDef = mock(ToolRegistry.Definition.class);
        when(knowledgeDef.description()).thenReturn("Search knowledge");
        when(knowledgeDef.parameters()).thenReturn(schema);
        when(knowledgeDef.writes()).thenReturn(false);

        var mcpReadDef = mock(ToolRegistry.Definition.class);
        when(mcpReadDef.description()).thenReturn("Read-only HTTP MCP tool");
        when(mcpReadDef.parameters()).thenReturn(schema);
        when(mcpReadDef.writes()).thenReturn(false);

        var writeDef = mock(ToolRegistry.Definition.class);
        when(writeDef.description()).thenReturn("Mutating tool");
        when(writeDef.parameters()).thenReturn(schema);
        when(writeDef.writes()).thenReturn(true);

        var activeRun = run();
        when(registry.snapshot("session-policy"))
                .thenReturn(
                        Map.of(
                                "knowledge_search", knowledgeDef,
                                "mcp_docs_search", mcpReadDef,
                                "memory_put", writeDef));
        when(toolEngine.execute(eq(activeRun), any(), anyInt(), anyMap(), anyLong(), eq("trace-1")))
                .thenReturn("{\"hits\":[\"doc-1\"]}");

        var policy = EngineToolPolicy.readOnlyRegistered();
        var allowedSet = Set.of("knowledge_search", "mcp_docs_search");

        // 1. Default resource-only WorkerEngineTools still blocks non-resource tools.
        assertThrows(
                ExecutionCapabilities.Unavailable.class,
                () ->
                        new WorkerEngineTools(registry, toolEngine)
                                .open(activeRun, allowedSet, context()));

        // 2. read-only-registered WorkerEngineTools admits read-only tools & blocks
        // writes/unregistered.
        var workerTools = new WorkerEngineTools(registry, toolEngine, null, policy);
        assertThrows(
                ExecutionCapabilities.Unavailable.class,
                () -> workerTools.open(activeRun, Set.of("memory_put"), context()));
        assertThrows(
                ExecutionCapabilities.Unavailable.class,
                () -> workerTools.open(activeRun, Set.of("bash"), context()));

        var ctx = context();
        try (var calls = workerTools.open(activeRun, allowedSet, ctx);
                var mcpServer = new EngineToolServer(calls, JSON);
                var proxy = new RunModelProxy(JSON, null, policy);
                var grant =
                        proxy.grant(
                                ctx,
                                new RunModelProxy.Target(
                                        URI.create("http://127.0.0.1:1/v1/chat/completions"),
                                        "secret",
                                        "model-a"),
                                calls.definitions())) {
            // 3. EngineToolCalls & RunModelProxy accepted non-resource read-only tools.
            assertEquals(allowedSet, calls.definitions().keySet());
            assertNotNull(grant.token());

            // 4. PiProcessEngine & PiAcpProtocol validateTools accept read-only tools under policy.
            var pi =
                    new PiProcessEngine(List.of("/bin/sh"), tempDir, Map.of(), JSON, 1024 * 1024)
                            .withModelProxy(
                                    proxy,
                                    b ->
                                            new RunModelProxy.Target(
                                                    URI.create(
                                                            "http://127.0.0.1:1/v1/chat/completions"),
                                                    "secret",
                                                    b.model()))
                            .withToolPolicy(policy);
            assertDoesNotThrow(() -> pi.validateTools(allowedSet));
            assertThrows(
                    ExecutionCapabilities.Unavailable.class,
                    () -> pi.validateTools(Set.of("BadTool!")));

            var acp = new PiAcpProtocol(allowedSet, ignored -> {}, ignored -> {}, policy);
            assertNotNull(acp);

            // 5. Execute mcp_docs_search through real EngineToolServer -> Worker owning thread.
            var queued = new LinkedBlockingQueue<EngineEvent.ToolRequested>();
            calls.events().subscribe(e -> queued.add((EngineEvent.ToolRequested) e));

            var manifest = mcpServer.manifest();
            var http = HttpClient.newHttpClient();
            var callFuture =
                    http.sendAsync(
                            HttpRequest.newBuilder(URI.create((String) manifest.get("url")))
                                    .timeout(Duration.ofSeconds(5))
                                    .header("Authorization", "Bearer " + manifest.get("token"))
                                    .header("Content-Type", "application/json")
                                    .POST(
                                            HttpRequest.BodyPublishers.ofString(
                                                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\","
                                                        + "\"params\":{\"name\":\"mcp_docs_search\",\"arguments\":{}}}"))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());

            var req = queued.poll(5, TimeUnit.SECONDS);
            assertNotNull(req);
            assertEquals("mcp_docs_search", req.name());
            calls.execute(req);

            var response = callFuture.get(5, TimeUnit.SECONDS);
            assertEquals(200, response.statusCode());
            assertTrue(response.body().contains("doc-1"));

            var captor = org.mockito.ArgumentCaptor.forClass(Models.ToolCall.class);
            verify(toolEngine)
                    .execute(
                            eq(activeRun),
                            captor.capture(),
                            eq(1),
                            anyMap(),
                            eq(ctx.deadlineNanos()),
                            eq("trace-1"));
            assertEquals("mcp_docs_search", captor.getValue().function().name());
        }
    }

    @Test
    void runModelProxyWithDefaultResourceOnlyPolicyStillRejectsNonResourceTools() {
        var schema = JSON.createObjectNode().put("type", "object");
        var defs = Map.of("knowledge_search", new EngineToolCalls.Definition("Search", schema));
        try (var proxy = new RunModelProxy(JSON)) {
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            proxy.grant(
                                    context(),
                                    new RunModelProxy.Target(
                                            URI.create("http://127.0.0.1:1/v1/chat/completions"),
                                            "secret",
                                            "model-a"),
                                    defs));
        }
    }
}
