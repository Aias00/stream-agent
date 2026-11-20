package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.execution.EngineToolCalls;
import org.streamagent.domain.execution.EngineToolPolicy;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.execution.ExecutionEngine;
import org.streamagent.domain.execution.ExecutionEngineSelection;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelFailure;
import org.streamagent.domain.model.Models;
import org.streamagent.worker.execution.ExternalEngineExecutor;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Real end-to-end integration tests driving {@link AcpContainerEngine} + {@link
 * ExternalEngineExecutor} + {@link RunModelProxy} + {@link EngineToolServer} against {@code
 * integrations/engines/acpx-container-bridge.mjs} and {@code Aias00/acpx}.
 */
class AcpContainerEngineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Path BRIDGE_SCRIPT =
            Path.of("integrations/engines/acpx-container-bridge.mjs").toAbsolutePath();
    private static final Path MOCK_PEER =
            Path.of("integrations/engines/acp-mock-peer.mjs").toAbsolutePath();
    private static final Path ACPX_RUNTIME = Path.of("/Volumes/data/acpx/dist/runtime.js");

    private static String nodeBinary() {
        for (String candidate :
                List.of("/opt/homebrew/bin/node", "/usr/local/bin/node", "/usr/bin/node")) {
            if (Files.isExecutable(Path.of(candidate))) return candidate;
        }
        return "node";
    }

    private static void assumeBridgeArtifactsPresent() {
        Assumptions.assumeTrue(Files.isRegularFile(BRIDGE_SCRIPT), "bridge script missing");
        Assumptions.assumeTrue(Files.isRegularFile(MOCK_PEER), "mock peer missing");
        Assumptions.assumeTrue(Files.isRegularFile(ACPX_RUNTIME), "acpx dist/runtime.js missing");
    }

    private static ExecutionContext context(String runId) {
        return new ExecutionContext(
                runId,
                "sess-" + runId,
                1,
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(30),
                () -> {});
    }

    private static DisposableServer startMockUpstream(
            String path, String expectedAuthHeader, String expectedAuthValue, String ssePayload) {
        return HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .route(
                        routes ->
                                routes.post(
                                        path,
                                        (req, res) -> {
                                            String actual =
                                                    req.requestHeaders().get(expectedAuthHeader);
                                            if (!expectedAuthValue.equals(actual))
                                                return res.status(401).send();
                                            return res.status(200)
                                                    .header("Content-Type", "text/event-stream")
                                                    .sendString(Mono.just(ssePayload));
                                        }))
                .bindNow(Duration.ofSeconds(5));
    }

    @Test
    void executesOpenAiChatWithReadOnlyMcpToolAndMultiTurnSegmentReset(@TempDir Path workRoot)
            throws Exception {
        assumeBridgeArtifactsPresent();
        String upstreamSecret = "sk-upstream-openai-secret";
        String openaiSse =
                "data:"
                    + " {\"id\":\"c1\",\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}\n\n"
                    + "data:"
                    + " {\"id\":\"c1\",\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":4}}\n\n"
                    + "data: [DONE]\n\n";
        var upstream =
                startMockUpstream(
                        "/v1/chat/completions",
                        "Authorization",
                        "Bearer " + upstreamSecret,
                        openaiSse);
        try (var proxy = new RunModelProxy(JSON)) {
            var model =
                    new ExecutionSelection.ModelBinding(
                            "m1", 1, "OpenAI Chat", true, "default", "gpt-4o-mini");
            var engine =
                    new AcpContainerEngine(
                            AcpEngineProfile.PI,
                            AcpContainerEngine.BridgeTransport.localNodeBridge(
                                    Path.of(nodeBinary()),
                                    BRIDGE_SCRIPT,
                                    ACPX_RUNTIME,
                                    List.of(nodeBinary(), MOCK_PEER.toString())),
                            workRoot,
                            JSON,
                            proxy,
                            binding ->
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1/chat/completions"),
                                            upstreamSecret,
                                            binding.model(),
                                            ProxyProtocol.OPENAI_CHAT),
                            model,
                            EngineToolPolicy.resourceOnly(),
                            true,
                            Duration.ofSeconds(10));

            var ctx = context("run-e2e-openai-tool");
            var toolExecuted = new ArrayList<String>();
            var def =
                    new EngineToolCalls.Definition(
                            "Read resource",
                            JSON.readTree(
                                    "{\"type\":\"object\",\"properties\":{\"path\":{\"type\":\"string\"}}}"));
            try (var toolCalls =
                    new EngineToolCalls(
                            Map.of("resource_read", def),
                            ctx,
                            req -> {
                                toolExecuted.add(req.name() + ":" + req.arguments());
                                return "evidence-from-worker";
                            },
                            EngineToolPolicy.resourceOnly())) {
                var executor = new ExternalEngineExecutor(64, 2000);
                var previews = new ArrayList<String>();
                String answer =
                        executor.execute(
                                engine,
                                new ExecutionEngine.StartSpec(
                                        new ExecutionEngineSelection("pi", "1.5.2", null),
                                        model,
                                        List.of(
                                                new Models.Message(
                                                        "user",
                                                        "pretext:"
                                                            + " tool:mcp__streamagent__resource_read"
                                                            + " call_mcp proxy:openai")),
                                        Set.of("resource_read"),
                                        toolCalls),
                                ctx,
                                previews::add);

                // Rule 1: Only post-tool text is returned as authoritative answer (PRE_TOOL_PROSE
                // excluded).
                assertEquals("POST_TOOL_FINAL:evidence-from-worker", answer);
                assertEquals(1, toolExecuted.size());
                assertTrue(toolExecuted.getFirst().startsWith("resource_read:"));
                assertEquals(1, toolCalls.callCount());
                assertFalse(toolCalls.hasDanglingCalls());
            }
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void executesAnthropicMessagesProfileThroughHostProxy(@TempDir Path workRoot) throws Exception {
        assumeBridgeArtifactsPresent();
        String upstreamSecret = "sk-ant-upstream-secret";
        String anthropicSse =
                "event: message_start\n"
                    + "data:"
                    + " {\"type\":\"message_start\",\"message\":{\"id\":\"m1\",\"usage\":{\"input_tokens\":21,\"cache_read_input_tokens\":5}}}\n\n"
                    + "event: message_delta\n"
                    + "data:"
                    + " {\"type\":\"message_delta\",\"delta\":{\"stop_reason\":\"end_turn\"},\"usage\":{\"output_tokens\":9}}\n\n"
                    + "event: message_stop\n"
                    + "data: {\"type\":\"message_stop\"}\n\n";
        var upstream = startMockUpstream("/v1/messages", "x-api-key", upstreamSecret, anthropicSse);
        try (var proxy = new RunModelProxy(JSON)) {
            var model =
                    new ExecutionSelection.ModelBinding(
                            "m-ant", 1, "Claude", true, "default", "claude-sonnet-4-5");
            var engine =
                    new AcpContainerEngine(
                            AcpEngineProfile.CLAUDE_CODE,
                            AcpContainerEngine.BridgeTransport.localNodeBridge(
                                    Path.of(nodeBinary()),
                                    BRIDGE_SCRIPT,
                                    ACPX_RUNTIME,
                                    List.of(nodeBinary(), MOCK_PEER.toString())),
                            workRoot,
                            JSON,
                            proxy,
                            binding ->
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1/messages"),
                                            upstreamSecret,
                                            binding.model(),
                                            ProxyProtocol.ANTHROPIC_MESSAGES),
                            model,
                            EngineToolPolicy.resourceOnly(),
                            true,
                            Duration.ofSeconds(10));

            var executor = new ExternalEngineExecutor(64, 2000);
            String answer =
                    executor.execute(
                            engine,
                            new ExecutionEngine.StartSpec(
                                    new ExecutionEngineSelection("claude-code", "1", null),
                                    model,
                                    List.of(new Models.Message("user", "thought: proxy:anthropic")),
                                    Set.of()),
                            context("run-e2e-claude"),
                            ignored -> {});

            assertEquals("PUBLIC_ANSWER", answer);
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void rejectsSpoofedCompletionWithoutProxyCallAndMapsLengthToModelOutputLimit(
            @TempDir Path workRoot) throws Exception {
        assumeBridgeArtifactsPresent();
        String upstreamSecret = "sk-upstream-length";
        String lengthSse =
                "data:"
                    + " {\"id\":\"c2\",\"choices\":[{\"delta\":{\"content\":\"cut\"},\"finish_reason\":\"length\"}],\"usage\":{\"prompt_tokens\":10,\"completion_tokens\":100}}\n\n"
                    + "data: [DONE]\n\n";
        var upstream =
                startMockUpstream(
                        "/v1/chat/completions",
                        "Authorization",
                        "Bearer " + upstreamSecret,
                        lengthSse);
        try (var proxy = new RunModelProxy(JSON)) {
            var model =
                    new ExecutionSelection.ModelBinding(
                            "m2", 1, "OpenAI Chat", true, "default", "gpt-4o-mini");
            var engine =
                    new AcpContainerEngine(
                            AcpEngineProfile.OPENCODE,
                            AcpContainerEngine.BridgeTransport.localNodeBridge(
                                    Path.of(nodeBinary()),
                                    BRIDGE_SCRIPT,
                                    ACPX_RUNTIME,
                                    List.of(nodeBinary(), MOCK_PEER.toString())),
                            workRoot,
                            JSON,
                            proxy,
                            binding ->
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1/chat/completions"),
                                            upstreamSecret,
                                            binding.model(),
                                            ProxyProtocol.OPENAI_CHAT),
                            model,
                            EngineToolPolicy.resourceOnly(),
                            true,
                            Duration.ofSeconds(10));

            var executor = new ExternalEngineExecutor(64, 2000);

            // 1. Peer claims end_turn without calling RunModelProxy -> Layer 3 rejects PROTOCOL
            var spoofFailure =
                    assertThrows(
                            EngineEvent.Failure.class,
                            () ->
                                    executor.execute(
                                            engine,
                                            new ExecutionEngine.StartSpec(
                                                    new ExecutionEngineSelection(
                                                            "opencode", "1", null),
                                                    model,
                                                    List.of(
                                                            new Models.Message(
                                                                    "user", "no-proxy-call")),
                                                    Set.of()),
                                            context("run-spoof"),
                                            ignored -> {}));
            assertEquals(EngineEvent.Code.PROTOCOL, spoofFailure.code());

            // 2. Upstream returns finish_reason="length" while peer still claims end_turn ->
            // MODEL_OUTPUT_LIMIT
            var lengthFailure =
                    assertThrows(
                            ModelFailure.class,
                            () ->
                                    executor.execute(
                                            engine,
                                            new ExecutionEngine.StartSpec(
                                                    new ExecutionEngineSelection(
                                                            "opencode", "1", null),
                                                    model,
                                                    List.of(
                                                            new Models.Message(
                                                                    "user", "proxy:openai")),
                                                    Set.of()),
                                            context("run-length"),
                                            ignored -> {}));
            assertEquals("MODEL_OUTPUT_LIMIT", lengthFailure.code());
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void rejectsUnauthorizedToolCallAndProvesSideEffectFreePreDispatchFailure(
            @TempDir Path workRoot) throws Exception {
        assumeBridgeArtifactsPresent();
        String upstreamSecret = "sk-upstream-unauth";
        String okSse =
                "data:"
                    + " {\"id\":\"c3\",\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":\"stop\"}],\"usage\":{\"prompt_tokens\":5,\"completion_tokens\":2}}\n\n"
                    + "data: [DONE]\n\n";
        var upstream =
                startMockUpstream(
                        "/v1/chat/completions", "Authorization", "Bearer " + upstreamSecret, okSse);
        try (var proxy = new RunModelProxy(JSON)) {
            var model =
                    new ExecutionSelection.ModelBinding(
                            "m3", 1, "OpenAI Chat", true, "default", "gpt-4o-mini");

            // Dual-guard unauthorized tool rejection
            var engineWithPeer =
                    new AcpContainerEngine(
                            AcpEngineProfile.CODEX,
                            AcpContainerEngine.BridgeTransport.localNodeBridge(
                                    Path.of(nodeBinary()),
                                    BRIDGE_SCRIPT,
                                    ACPX_RUNTIME,
                                    List.of(nodeBinary(), MOCK_PEER.toString())),
                            workRoot,
                            JSON,
                            proxy,
                            binding ->
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1/chat/completions"),
                                            upstreamSecret,
                                            binding.model(),
                                            ProxyProtocol.OPENAI_CHAT),
                            model,
                            EngineToolPolicy.resourceOnly(),
                            true,
                            Duration.ofSeconds(10));

            var executor = new ExternalEngineExecutor(64, 2000);
            var unauth =
                    assertThrows(
                            EngineEvent.Failure.class,
                            () ->
                                    executor.execute(
                                            engineWithPeer,
                                            new ExecutionEngine.StartSpec(
                                                    new ExecutionEngineSelection(
                                                            "codex", "1", null),
                                                    model,
                                                    List.of(
                                                            new Models.Message(
                                                                    "user",
                                                                    "tool:bash proxy:openai")),
                                                    Set.of()),
                                            context("run-unauth-tool"),
                                            ignored -> {}));
            assertEquals(EngineEvent.Code.PROTOCOL, unauth.code());

            // Offline fail-closed package-exec-only agent ("mux") proves zero-side-effect
            // pre-dispatch failure
            var muxProfile =
                    new AcpEngineProfile(
                            "mux-test", "1", "mux", ProxyProtocol.OPENAI_CHAT, 1, Map.of());
            var engineLocked =
                    new AcpContainerEngine(
                            muxProfile,
                            AcpContainerEngine.BridgeTransport.localNodeBridge(
                                    Path.of(nodeBinary()), BRIDGE_SCRIPT, ACPX_RUNTIME, List.of()),
                            workRoot,
                            JSON,
                            proxy,
                            binding ->
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1/chat/completions"),
                                            upstreamSecret,
                                            binding.model(),
                                            ProxyProtocol.OPENAI_CHAT),
                            model,
                            EngineToolPolicy.resourceOnly(),
                            true,
                            Duration.ofSeconds(10));
            var capturedRun = new AtomicReference<AcpContainerEngine.AcpRun>();
            var run =
                    (AcpContainerEngine.AcpRun)
                            engineLocked.start(
                                    new ExecutionEngine.StartSpec(
                                            new ExecutionEngineSelection("mux-test", "1", null),
                                            model,
                                            List.of(new Models.Message("user", "hello")),
                                            Set.of()),
                                    context("run-offline-mux"));
            capturedRun.set(run);
            var events = run.events().collectList().block(Duration.ofSeconds(10));
            assertNotNull(events);
            assertTrue(
                    events.stream()
                            .anyMatch(
                                    e ->
                                            e instanceof EngineEvent.Failed f
                                                    && f.code() == EngineEvent.Code.STARTUP));
            assertTrue(capturedRun.get().isProvenSideEffectFree());
            run.stop(ExecutionEngine.CancelReason.FAILURE, ExecutionEngine.CancelStage.KILL)
                    .block(Duration.ofSeconds(5));
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void executesGeminiGenerateProfileOverUnixDomainSocketBridge(@TempDir Path workRoot)
            throws Exception {
        assumeBridgeArtifactsPresent();
        String upstreamSecret = "AIza-upstream-gemini-secret";
        String geminiSse =
                "data:"
                    + " {\"candidates\":[{\"content\":{\"parts\":[{\"text\":\"ok\"}]},\"finishReason\":\"STOP\"}],\"usageMetadata\":{\"promptTokenCount\":14,\"candidatesTokenCount\":6,\"cachedContentTokenCount\":3}}\n\n";
        var upstream =
                startMockUpstream(
                        "/v1beta/models/gemini-2.5-pro:streamGenerateContent",
                        "x-goog-api-key",
                        upstreamSecret,
                        geminiSse);
        Path socketPath = workRoot.resolve("acp-bridge.sock");
        var bridgeProc =
                new ProcessBuilder(
                                nodeBinary(),
                                BRIDGE_SCRIPT.toString(),
                                "--socket",
                                socketPath.toString(),
                                "--allow-command-override")
                        .directory(workRoot.toFile())
                        .redirectError(ProcessBuilder.Redirect.DISCARD);
        bridgeProc
                .environment()
                .put("ACPX_RUNTIME_MODULE", ACPX_RUNTIME.toAbsolutePath().toString());
        bridgeProc
                .environment()
                .put(
                        "ACPX_BRIDGE_AGENT_OVERRIDES",
                        JSON.writeValueAsString(
                                Map.of("gemini", List.of(nodeBinary(), MOCK_PEER.toString()))));
        Process socketDaemon = bridgeProc.start();
        try (var proxy = new RunModelProxy(JSON)) {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (!Files.exists(socketPath) && System.nanoTime() < deadline) {
                Thread.sleep(25);
            }
            assertTrue(Files.exists(socketPath), "bridge unix socket did not bind");

            var model =
                    new ExecutionSelection.ModelBinding(
                            "m-gem", 1, "Gemini", true, "default", "gemini-2.5-pro");
            var engine =
                    new AcpContainerEngine(
                            AcpEngineProfile.GEMINI_CLI,
                            AcpContainerEngine.BridgeTransport.unixSocket(socketPath),
                            workRoot,
                            JSON,
                            proxy,
                            binding ->
                                    new RunModelProxy.Target(
                                            URI.create(
                                                    "http://127.0.0.1:"
                                                            + upstream.port()
                                                            + "/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"),
                                            upstreamSecret,
                                            binding.model(),
                                            ProxyProtocol.GEMINI_GENERATE),
                            model,
                            EngineToolPolicy.resourceOnly(),
                            true,
                            Duration.ofSeconds(10));

            var executor = new ExternalEngineExecutor(64, 2000);
            String answer =
                    executor.execute(
                            engine,
                            new ExecutionEngine.StartSpec(
                                    new ExecutionEngineSelection("gemini-cli", "1", null),
                                    model,
                                    List.of(new Models.Message("user", "thought: proxy:gemini")),
                                    Set.of()),
                            context("run-e2e-gemini-sock"),
                            ignored -> {});

            assertEquals("PUBLIC_ANSWER", answer);
        } finally {
            socketDaemon.descendants().forEach(ProcessHandle::destroyForcibly);
            socketDaemon.destroyForcibly();
            socketDaemon.waitFor(2, TimeUnit.SECONDS);
            upstream.disposeNow();
        }
    }
}
