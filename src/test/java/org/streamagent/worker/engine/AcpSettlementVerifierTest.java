package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.model.ModelFailure;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

class AcpSettlementVerifierTest {

    private static AcpBridgeProtocol.TurnResult completedEndTurn() {
        return new AcpBridgeProtocol.TurnResult("completed", "end_turn", null, null);
    }

    private static AcpBridgeProtocol.Assurance finishedAssurance() {
        return new AcpBridgeProtocol.Assurance(
                "finished",
                "response",
                "completed",
                "none",
                "owned_close_settled",
                false,
                false,
                false,
                120.0);
    }

    private static Map<String, Object> validProxyDiagnostics() {
        var map = new LinkedHashMap<String, Object>();
        map.put("requestOrdinal", 1L);
        map.put("failedRequests", 0L);
        map.put("inFlight", false);
        map.put("configuredUpstreamStatus", 200);
        map.put("terminal", "COMPLETE");
        map.put("sseDoneSeen", true);
        map.put("sseErrorKeySeen", false);
        map.put("sseObservationValid", true);
        map.put("finishReason", "stop");
        return map;
    }

    private static AcpBridgeProtocol.SettlementReceipt validReceipt(String text) {
        return new AcpBridgeProtocol.SettlementReceipt(
                "req-1", completedEndTurn(), finishedAssurance(), text, false, List.of(), null);
    }

    private static AcpSettlementVerifier.ToolLedgerView cleanLedger(Set<String> allowed) {
        return new AcpSettlementVerifier.ToolLedgerView(0, false, Set.of(), allowed);
    }

    @Test
    void acceptsWhenAllFourLayersSucceed() {
        var verdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                validReceipt("Verified final answer."),
                                new AcpBridgeProtocol.ObservationSummary(3, 0, false, false),
                                validProxyDiagnostics(),
                                false,
                                cleanLedger(Set.of("resource_read"))));

        assertEquals(new AcpSettlementVerifier.Verdict.Accepted("Verified final answer."), verdict);
    }

    @Test
    void rejectsLayer1AssuranceFailuresAndMapsCancellationAndCleanupTimeout() {
        // Missing assurance
        var missing =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                new AcpBridgeProtocol.SettlementReceipt(
                                        "req-1",
                                        completedEndTurn(),
                                        null,
                                        "ok",
                                        false,
                                        List.of(),
                                        null),
                                null,
                                validProxyDiagnostics(),
                                false,
                                cleanLedger(Set.of())));
        assertInstanceOf(AcpSettlementVerifier.Verdict.RejectedEngine.class, missing);
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) missing).code());

        // Pre-dispatch unsent -> STARTUP
        var unsent =
                new AcpBridgeProtocol.Assurance(
                        "unsent",
                        "not_dispatched",
                        "failed",
                        "before_dispatch",
                        "not_started",
                        false,
                        false,
                        false,
                        5.0);
        var preDispatch =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                new AcpBridgeProtocol.SettlementReceipt(
                                        "req-1",
                                        new AcpBridgeProtocol.TurnResult(
                                                "failed", null, "ERR", null),
                                        unsent,
                                        "",
                                        false,
                                        List.of(),
                                        null),
                                null,
                                Map.of("requestOrdinal", 0L),
                                false,
                                cleanLedger(Set.of())));
        assertEquals(
                EngineEvent.Code.STARTUP,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) preDispatch).code());

        // Process-group cleanup timeout -> STOP_FAILED
        var timedOutCleanup =
                new AcpBridgeProtocol.Assurance(
                        "finished",
                        "response",
                        "completed",
                        "none",
                        "cleanup_timed_out",
                        false,
                        false,
                        false,
                        100.0);
        var cleanupVerdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                new AcpBridgeProtocol.SettlementReceipt(
                                        "req-1",
                                        completedEndTurn(),
                                        timedOutCleanup,
                                        "ok",
                                        false,
                                        List.of(),
                                        null),
                                null,
                                validProxyDiagnostics(),
                                false,
                                cleanLedger(Set.of())));
        assertEquals(
                EngineEvent.Code.STOP_FAILED,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) cleanupVerdict).code());

        // Disconnected unknown delivery -> PROTOCOL
        var unknownDelivery =
                new AcpBridgeProtocol.Assurance(
                        "unknown",
                        "no_response",
                        "failed",
                        "transport_or_client",
                        "owned_close_settled",
                        false,
                        false,
                        false,
                        50.0);
        var unknownVerdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                new AcpBridgeProtocol.SettlementReceipt(
                                        "req-1",
                                        completedEndTurn(),
                                        unknownDelivery,
                                        "ok",
                                        false,
                                        List.of(),
                                        null),
                                null,
                                validProxyDiagnostics(),
                                false,
                                cleanLedger(Set.of())));
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) unknownVerdict).code());

        // Cancellation -> Aborted
        var cancelled =
                new AcpBridgeProtocol.Assurance(
                        "finished",
                        "response",
                        "cancelled",
                        "none",
                        "owned_close_settled",
                        true,
                        true,
                        true,
                        40.0);
        var abortVerdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                new AcpBridgeProtocol.SettlementReceipt(
                                        "req-1",
                                        new AcpBridgeProtocol.TurnResult(
                                                "cancelled", "cancelled", null, null),
                                        cancelled,
                                        "",
                                        false,
                                        List.of(),
                                        null),
                                null,
                                validProxyDiagnostics(),
                                false,
                                cleanLedger(Set.of())));
        assertInstanceOf(AcpSettlementVerifier.Verdict.Aborted.class, abortVerdict);
    }

    @Test
    void rejectsLayer2NonEndTurnCompletion() {
        var verdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                new AcpBridgeProtocol.SettlementReceipt(
                                        "req-1",
                                        new AcpBridgeProtocol.TurnResult(
                                                "completed", "max_tokens", null, null),
                                        finishedAssurance(),
                                        "truncated",
                                        false,
                                        List.of(),
                                        null),
                                null,
                                validProxyDiagnostics(),
                                false,
                                cleanLedger(Set.of())));
        assertInstanceOf(AcpSettlementVerifier.Verdict.RejectedEngine.class, verdict);
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) verdict).code());
    }

    @Test
    void layer3RejectsSpoofedAcpEndTurnAndMapsProxyFinishReasons() {
        // Zero proxy requests (CLI fabricated response without hitting RunModelProxy)
        var zeroReq = validProxyDiagnostics();
        zeroReq.put("requestOrdinal", 0L);
        assertEngineCode(EngineEvent.Code.PROTOCOL, validReceipt("spoof"), zeroReq, false);

        // Request still in flight
        assertEngineCode(
                EngineEvent.Code.PROTOCOL, validReceipt("early"), validProxyDiagnostics(), true);

        // Failed background/main requests > 0
        var withFailure = validProxyDiagnostics();
        withFailure.put("failedRequests", 1L);
        assertEngineCode(EngineEvent.Code.PROTOCOL, validReceipt("ok"), withFailure, false);

        // Upstream status not 2xx
        var upstream500 = validProxyDiagnostics();
        upstream500.put("configuredUpstreamStatus", 500);
        assertEngineCode(EngineEvent.Code.PROTOCOL, validReceipt("ok"), upstream500, false);

        // Terminal not COMPLETE
        var incomplete = validProxyDiagnostics();
        incomplete.put("terminal", "PEER_TRANSPORT_EXCEPTION");
        assertEngineCode(EngineEvent.Code.PROTOCOL, validReceipt("ok"), incomplete, false);

        // SSE done missing / error key seen / invalid observation
        var noDone = validProxyDiagnostics();
        noDone.put("sseDoneSeen", false);
        assertEngineCode(EngineEvent.Code.PROTOCOL, validReceipt("ok"), noDone, false);

        var errKey = validProxyDiagnostics();
        errKey.put("sseErrorKeySeen", true);
        assertEngineCode(EngineEvent.Code.PROTOCOL, validReceipt("ok"), errKey, false);

        var invalidObs = validProxyDiagnostics();
        invalidObs.put("sseObservationValid", false);
        assertEngineCode(EngineEvent.Code.PROTOCOL, validReceipt("ok"), invalidObs, false);

        // finishReason == "length" -> MODEL_OUTPUT_LIMIT (even if CLI claimed end_turn!)
        var lengthProxy = validProxyDiagnostics();
        lengthProxy.put("finishReason", "length");
        var lengthVerdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                validReceipt("truncated"),
                                null,
                                lengthProxy,
                                false,
                                cleanLedger(Set.of())));
        assertInstanceOf(AcpSettlementVerifier.Verdict.RejectedModel.class, lengthVerdict);
        assertEquals(
                ModelFailure.Kind.MODEL_OUTPUT_LIMIT,
                ((AcpSettlementVerifier.Verdict.RejectedModel) lengthVerdict).kind());

        // finishReason == "content_filter" -> MODEL_CONTENT_FILTERED
        var filterProxy = validProxyDiagnostics();
        filterProxy.put("finishReason", "content_filter");
        var filterVerdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                validReceipt("filtered"),
                                null,
                                filterProxy,
                                false,
                                cleanLedger(Set.of())));
        assertInstanceOf(AcpSettlementVerifier.Verdict.RejectedModel.class, filterVerdict);
        assertEquals(
                ModelFailure.Kind.MODEL_CONTENT_FILTERED,
                ((AcpSettlementVerifier.Verdict.RejectedModel) filterVerdict).kind());

        // finishReason == "tool_calls" -> EXECUTION_ENGINE_PROTOCOL
        var toolCallsProxy = validProxyDiagnostics();
        toolCallsProxy.put("finishReason", "tool_calls");
        assertEngineCode(
                EngineEvent.Code.PROTOCOL, validReceipt("unfinished"), toolCallsProxy, false);
    }

    @Test
    void layer4RejectsDanglingToolsUnauthorizedToolsInvalidOutputAndQueueViolations() {
        // Dangling tool call
        var dangling =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                validReceipt("ok"),
                                null,
                                validProxyDiagnostics(),
                                false,
                                new AcpSettlementVerifier.ToolLedgerView(
                                        1,
                                        true,
                                        Set.of("resource_read"),
                                        Set.of("resource_read"))));
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) dangling).code());

        // Unauthorized tool in ledger
        var unauthLedger =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                validReceipt("ok"),
                                null,
                                validProxyDiagnostics(),
                                false,
                                new AcpSettlementVerifier.ToolLedgerView(
                                        1, false, Set.of("bash"), Set.of("resource_read"))));
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) unauthLedger).code());

        // Unauthorized tool in bridge audit
        var unauthAudit =
                new AcpBridgeProtocol.SettlementReceipt(
                        "req-1",
                        completedEndTurn(),
                        finishedAssurance(),
                        "ok",
                        false,
                        List.of(
                                new AcpBridgeProtocol.ToolAuditEntry(
                                        "tc-1", "bash", "call", "in_progress", false)),
                        null);
        assertEngineCode(EngineEvent.Code.PROTOCOL, unauthAudit, validProxyDiagnostics(), false);

        // Queue violation -> BACKPRESSURE
        var queueLimit =
                new AcpBridgeProtocol.SettlementReceipt(
                        "req-1",
                        completedEndTurn(),
                        finishedAssurance(),
                        "",
                        false,
                        List.of(),
                        "QUEUE_LIMIT");
        assertEngineCode(EngineEvent.Code.BACKPRESSURE, queueLimit, validProxyDiagnostics(), false);

        // Blank and oversized assistantText
        assertEngineCode(
                EngineEvent.Code.PROTOCOL, validReceipt("   "), validProxyDiagnostics(), false);
        assertEngineCode(
                EngineEvent.Code.PROTOCOL,
                validReceipt("x".repeat(65537)),
                validProxyDiagnostics(),
                false);
        var overflow =
                new AcpBridgeProtocol.SettlementReceipt(
                        "req-1",
                        completedEndTurn(),
                        finishedAssurance(),
                        "ok",
                        true,
                        List.of(),
                        null);
        assertEngineCode(EngineEvent.Code.PROTOCOL, overflow, validProxyDiagnostics(), false);

        // Invalid observation schema
        var badObs =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                validReceipt("ok"),
                                new AcpBridgeProtocol.ObservationSummary(1, 0, false, true),
                                validProxyDiagnostics(),
                                false,
                                cleanLedger(Set.of())));
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                ((AcpSettlementVerifier.Verdict.RejectedEngine) badObs).code());
    }

    @Test
    void provesSideEffectFreeOnlyForUnsentWithZeroProxyRequestsAndZeroTools() {
        var unsent =
                new AcpBridgeProtocol.Assurance(
                        "unsent",
                        "not_dispatched",
                        "failed",
                        "before_dispatch",
                        "not_started",
                        false,
                        false,
                        false,
                        2.0);
        var unknown =
                new AcpBridgeProtocol.Assurance(
                        "unknown",
                        "no_response",
                        "failed",
                        "transport_or_client",
                        "owned_close_settled",
                        false,
                        false,
                        false,
                        2.0);
        var submitted =
                new AcpBridgeProtocol.Assurance(
                        "submitted",
                        "no_response",
                        "pending",
                        "none",
                        "not_started",
                        false,
                        false,
                        false,
                        2.0);

        assertTrue(
                AcpSettlementVerifier.isProvenSideEffectFree(
                        unsent, Map.of("requestOrdinal", 0L), 0));
        assertFalse(
                AcpSettlementVerifier.isProvenSideEffectFree(
                        unknown, Map.of("requestOrdinal", 0L), 0));
        assertFalse(
                AcpSettlementVerifier.isProvenSideEffectFree(
                        submitted, Map.of("requestOrdinal", 0L), 0));
        assertFalse(
                AcpSettlementVerifier.isProvenSideEffectFree(
                        unsent, Map.of("requestOrdinal", 1L), 0));
        assertFalse(
                AcpSettlementVerifier.isProvenSideEffectFree(
                        unsent, Map.of("requestOrdinal", 0L), 1));
    }

    private static void assertEngineCode(
            EngineEvent.Code expected,
            AcpBridgeProtocol.SettlementReceipt receipt,
            Map<String, Object> proxy,
            boolean inFlight) {
        var verdict =
                AcpSettlementVerifier.verify(
                        new AcpSettlementVerifier.Evidence(
                                receipt, null, proxy, inFlight, cleanLedger(Set.of())));
        assertInstanceOf(AcpSettlementVerifier.Verdict.RejectedEngine.class, verdict);
        assertEquals(expected, ((AcpSettlementVerifier.Verdict.RejectedEngine) verdict).code());
    }
}
