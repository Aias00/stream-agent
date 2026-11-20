package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.execution.EngineToolPolicy;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.execution.ExecutionContext;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

class AcpBridgeProtocolTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    @Test
    void definesFiveCliProfilesInRolloutOrderWithStandardPoolPartitionsAndKeylessEnv()
            throws Exception {
        var rollout = AcpEngineProfile.rolloutOrder();
        assertEquals(
                List.of("pi", "opencode", "codex", "claude-code", "gemini-cli"),
                rollout.stream().map(AcpEngineProfile::engineId).toList());
        assertEquals("pi-resident-acp-v1", AcpEngineProfile.PI.poolPartition());
        assertEquals("opencode-resident-acp-v1", AcpEngineProfile.OPENCODE.poolPartition());
        assertEquals("codex-resident-acp-v1", AcpEngineProfile.CODEX.poolPartition());
        assertEquals(
                "claude-code-resident-acp-v2",
                AcpEngineProfile.CLAUDE_CODE.withPoolRevision(2).poolPartition());
        assertEquals("gemini-cli-resident-acp-v1", AcpEngineProfile.GEMINI_CLI.poolPartition());

        String upstreamSecret = "sk-live-upstream-never-in-container";
        var ctx =
                new ExecutionContext(
                        "run-profile",
                        "sess-profile",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                        () -> {});
        try (var proxy = new RunModelProxy(JSON);
                var anthropicGrant =
                        proxy.grant(
                                ctx,
                                new RunModelProxy.Target(
                                        URI.create("http://127.0.0.1:9999/v1/messages"),
                                        upstreamSecret,
                                        "claude-sonnet-4-5",
                                        ProxyProtocol.ANTHROPIC_MESSAGES));
                var geminiGrant =
                        proxy.grant(
                                ctx,
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:9999/v1beta/models/gemini-2.5-pro:streamGenerateContent?alt=sse"),
                                        upstreamSecret,
                                        "gemini-2.5-pro",
                                        ProxyProtocol.GEMINI_GENERATE))) {
            var claudeEnv =
                    AcpEngineProfile.CLAUDE_CODE.buildContainerEnv(
                            anthropicGrant, "claude-sonnet-4-5");
            assertEquals(anthropicGrant.baseUrl(), claudeEnv.get("ANTHROPIC_BASE_URL"));
            assertEquals(anthropicGrant.token(), claudeEnv.get("ANTHROPIC_API_KEY"));
            assertEquals("1", claudeEnv.get("CLAUDE_CODE_DISABLE_NONESSENTIAL_TRAFFIC"));
            assertFalse(claudeEnv.values().contains(upstreamSecret));

            var geminiEnv =
                    AcpEngineProfile.GEMINI_CLI.buildContainerEnv(geminiGrant, "gemini-2.5-pro");
            assertEquals(geminiGrant.baseUrl(), geminiEnv.get("GEMINI_BASE_URL"));
            assertEquals(geminiGrant.token(), geminiEnv.get("GEMINI_API_KEY"));
            assertEquals("false", geminiEnv.get("GEMINI_TELEMETRY_ENABLED"));
            assertFalse(geminiEnv.values().contains(upstreamSecret));
        }
    }

    @Test
    void enforcesFrameLimitOrderingAndHostSideUnauthorizedToolRejection() throws Exception {
        var rejections = new ArrayList<String>();
        var protocol =
                new AcpBridgeProtocol(
                        JSON,
                        Set.of("resource_read"),
                        EngineToolPolicy.resourceOnly(),
                        rejections::add);

        // Oversized > 1 MiB frame rejected fail-closed
        byte[] oversized = new byte[AcpBridgeProtocol.MAX_FRAME_BYTES + 1];
        var overFail =
                assertThrows(EngineEvent.Failure.class, () -> protocol.acceptLine(oversized));
        assertEquals(EngineEvent.Code.PROTOCOL, overFail.code());
        assertEquals("bridge_frame_limit", rejections.getLast());

        // Delta before ready rejected
        var earlyDelta =
                assertThrows(
                        EngineEvent.Failure.class,
                        () ->
                                protocol.acceptLine(
                                        "{\"type\":\"delta\",\"text\":\"hi\"}"
                                                .getBytes(StandardCharsets.UTF_8)));
        assertEquals(EngineEvent.Code.PROTOCOL, earlyDelta.code());
        assertEquals("bridge_delta_before_ready", rejections.getLast());

        // Ready succeeds once
        var readyEvents =
                protocol.acceptLine(
                        "{\"type\":\"ready\",\"requestId\":\"req-1\"}"
                                .getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(new EngineEvent.Ready()), readyEvents);

        // Duplicate ready rejected
        assertThrows(
                EngineEvent.Failure.class,
                () ->
                        protocol.acceptLine(
                                "{\"type\":\"ready\",\"requestId\":\"req-1\"}"
                                        .getBytes(StandardCharsets.UTF_8)));

        // Delta succeeds
        var deltaEvents =
                protocol.acceptLine(
                        "{\"type\":\"delta\",\"text\":\"hello\"}".getBytes(StandardCharsets.UTF_8));
        assertEquals(List.of(new EngineEvent.TextDelta("hello")), deltaEvents);

        // Observation tracked cleanly
        protocol.acceptLine(
                "{\"type\":\"observation\",\"observation\":{\"schemaVersion\":1,\"dropped\":0,\"trackingTruncated\":false}}"
                        .getBytes(StandardCharsets.UTF_8));
        assertEquals(1, protocol.observationSummary().totalReceived());
        assertFalse(protocol.observationSummary().invalidSchemaSeen());

        // Authorized tool_audit accepted
        assertTrue(
                protocol.acceptLine(
                                "{\"type\":\"tool_audit\",\"toolCallId\":\"t1\",\"name\":\"mcp__streamagent__resource_read\",\"phase\":\"call\",\"status\":\"in_progress\",\"allowed\":true}"
                                        .getBytes(StandardCharsets.UTF_8))
                        .isEmpty());

        // Unauthorized tool_audit immediately throws PROTOCOL (host dual-guard)
        var unauth =
                assertThrows(
                        EngineEvent.Failure.class,
                        () ->
                                protocol.acceptLine(
                                        "{\"type\":\"tool_audit\",\"toolCallId\":\"t2\",\"name\":\"bash\",\"phase\":\"call\",\"status\":\"in_progress\",\"allowed\":true}"
                                                .getBytes(StandardCharsets.UTF_8)));
        assertEquals(EngineEvent.Code.PROTOCOL, unauth.code());
        assertEquals("bridge_unauthorized_tool_call", rejections.getLast());

        // Settled parses full receipt and rejects subsequent frames
        String settledJson =
                JSON.writeValueAsString(
                        Map.of(
                                "type",
                                "settled",
                                "requestId",
                                "req-1",
                                "turnResult",
                                Map.of("status", "completed", "stopReason", "end_turn"),
                                "assurance",
                                Map.of(
                                        "delivery",
                                        "finished",
                                        "transport",
                                        "response",
                                        "turnStatus",
                                        "completed",
                                        "failureCategory",
                                        "none",
                                        "cleanup",
                                        "owned_close_settled",
                                        "cancellation",
                                        Map.of(
                                                "requested",
                                                false,
                                                "notificationWritten",
                                                false,
                                                "acknowledged",
                                                false),
                                        "durationMs",
                                        42.5),
                                "assistantText",
                                "final answer",
                                "assistantTextOverflow",
                                false,
                                "toolAudit",
                                List.of(
                                        Map.of(
                                                "toolCallId",
                                                "t1",
                                                "name",
                                                "resource_read",
                                                "phase",
                                                "call",
                                                "status",
                                                "completed",
                                                "allowed",
                                                true))));
        protocol.acceptLine(settledJson.getBytes(StandardCharsets.UTF_8));
        assertTrue(protocol.settledSeen());
        assertNotNull(protocol.receipt());
        assertEquals("final answer", protocol.receipt().assistantText());
        assertEquals("end_turn", protocol.receipt().turnResult().stopReason());
        assertEquals("finished", protocol.receipt().assurance().delivery());

        assertThrows(
                EngineEvent.Failure.class,
                () ->
                        protocol.acceptLine(
                                "{\"type\":\"delta\",\"text\":\"late\"}"
                                        .getBytes(StandardCharsets.UTF_8)));
    }

    @Test
    void acpEngineConfigurationRequiresVersionPinnedAllowlistAndValidPaths(
            @org.junit.jupiter.api.io.TempDir java.nio.file.Path tempDir) {
        var props = new org.streamagent.bootstrap.engine.AcpEngineProperties();
        props.setEnabled(true);
        props.setProfile("claude-code");
        props.setVersion("1");
        props.setWorkingRoot(tempDir.toAbsolutePath().toString());
        props.setSocketPath(tempDir.resolve("bridge.sock").toAbsolutePath().toString());

        var missingAllowlist = new org.springframework.mock.env.MockEnvironment();
        missingAllowlist.setProperty("agent.execution.engines.enabled", "true");
        missingAllowlist.setProperty("agent.execution.engines.allowed", "pi@1.5.2");
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new org.streamagent.bootstrap.engine.AcpEngineConfiguration(
                                props, missingAllowlist));

        var allowed = new org.springframework.mock.env.MockEnvironment();
        allowed.setProperty("agent.execution.engines.enabled", "true");
        allowed.setProperty("agent.execution.engines.allowed", "pi@1.5.2,claude-code@1");
        assertDoesNotThrow(
                () -> new org.streamagent.bootstrap.engine.AcpEngineConfiguration(props, allowed));
    }
}
