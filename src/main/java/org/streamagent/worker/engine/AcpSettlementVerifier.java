package org.streamagent.worker.engine;

import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.execution.EngineToolCalls;
import org.streamagent.domain.model.ModelFailure;

import java.util.Map;
import java.util.Objects;
import java.util.Set;

/**
 * Engine-agnostic four-layer authoritative settlement verifier for ACP container runs.
 *
 * <p>Replaces engine-private extension events ({@code _streamagent/pi_event}) with four orthogonal
 * host-verifiable evidence layers:
 *
 * <ol>
 *   <li>ACP transport & delivery assurance ({@code AcpTurnAssurance})
 *   <li>ACP turn completion result ({@code status == "completed" && stopReason == "end_turn"})
 *   <li>Host {@link RunModelProxy} unforgeable diagnostics ({@link ProxyDiagnostics})
 *   <li>Worker tool ledger ({@link EngineToolCalls}), bridge tool audit, and bounded output
 * </ol>
 */
public final class AcpSettlementVerifier {
    public static final int MAX_ASSISTANT_TEXT_CHARS = 65536;

    public record ToolLedgerView(
            int callCount,
            boolean hasDanglingCalls,
            Set<String> calledToolNames,
            Set<String> allowedTools) {
        public ToolLedgerView {
            calledToolNames = calledToolNames == null ? Set.of() : Set.copyOf(calledToolNames);
            allowedTools = allowedTools == null ? Set.of() : Set.copyOf(allowedTools);
        }

        public static ToolLedgerView from(EngineToolCalls calls, Set<String> allowedTools) {
            var canonicalAllowed =
                    allowedTools == null
                            ? Set.<String>of()
                            : allowedTools.stream()
                                    .map(EngineToolCalls::canonicalName)
                                    .collect(java.util.stream.Collectors.toUnmodifiableSet());
            if (calls == null) return new ToolLedgerView(0, false, Set.of(), canonicalAllowed);
            return new ToolLedgerView(
                    calls.callCount(),
                    calls.hasDanglingCalls(),
                    calls.calledToolNames(),
                    canonicalAllowed);
        }
    }

    public record Evidence(
            AcpBridgeProtocol.SettlementReceipt receipt,
            AcpBridgeProtocol.ObservationSummary observations,
            Map<String, Object> proxyDiagnostics,
            boolean proxyInFlight,
            ToolLedgerView toolLedger) {
        public Evidence {
            Objects.requireNonNull(toolLedger, "toolLedger");
        }
    }

    public sealed interface Verdict {
        record Accepted(String assistantText) implements Verdict {}

        record Aborted(String reason) implements Verdict {}

        record RejectedModel(ModelFailure.Kind kind, String reason) implements Verdict {}

        record RejectedEngine(EngineEvent.Code code, String reason) implements Verdict {}
    }

    private AcpSettlementVerifier() {}

    public static Verdict verify(Evidence evidence) {
        Objects.requireNonNull(evidence, "evidence");
        var receipt = evidence.receipt();
        if (receipt == null)
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "missing_settlement_receipt");

        // Fail closed on any bridge-detected protocol violation (unauthorized tool, frame/queue
        // limit, etc.).
        if (receipt.protocolViolation() != null) {
            if ("QUEUE_LIMIT".equals(receipt.protocolViolation()))
                return new Verdict.RejectedEngine(
                        EngineEvent.Code.BACKPRESSURE, "bridge_queue_limit");
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL,
                    "bridge_protocol_violation:" + receipt.protocolViolation());
        }

        var assurance = receipt.assurance();
        var turnResult = receipt.turnResult();
        var proxy = evidence.proxyDiagnostics();

        // Explicit cancellation settles as Aborted (never as silent success).
        if ((assurance != null && assurance.cancellationRequested())
                || (turnResult != null && "cancelled".equals(turnResult.status()))) {
            return new Verdict.Aborted("acp_turn_cancelled");
        }

        // Layer 3 early finishReason classification: map authoritative proxy truncation / filter /
        // unfinished tool calls even if the CLI reported a non-end_turn stopReason or spoofed
        // end_turn.
        if (proxy != null) {
            String finishReason = asString(proxy.get("finishReason"));
            if ("length".equals(finishReason))
                return new Verdict.RejectedModel(
                        ModelFailure.Kind.MODEL_OUTPUT_LIMIT, "proxy_finish_length");
            if ("content_filter".equals(finishReason))
                return new Verdict.RejectedModel(
                        ModelFailure.Kind.MODEL_CONTENT_FILTERED, "proxy_finish_content_filter");
            if ("tool_calls".equals(finishReason))
                return new Verdict.RejectedEngine(
                        EngineEvent.Code.PROTOCOL, "proxy_finish_tool_calls");
        }

        // Layer 1: ACP transport & delivery assurance.
        if (assurance == null)
            return new Verdict.RejectedEngine(EngineEvent.Code.PROTOCOL, "missing_acp_assurance");
        if ("unsent".equals(assurance.delivery())
                && "before_dispatch".equals(assurance.failureCategory())) {
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.STARTUP, "acp_failed_before_dispatch");
        }
        if ("cleanup_timed_out".equals(assurance.cleanup())) {
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.STOP_FAILED, "acp_process_group_cleanup_timed_out");
        }
        if (!"finished".equals(assurance.delivery())
                || !"response".equals(assurance.transport())
                || !"none".equals(assurance.failureCategory())
                || assurance.cancellationRequested()) {
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL,
                    "acp_assurance_unsettled:"
                            + assurance.delivery()
                            + "/"
                            + assurance.transport()
                            + "/"
                            + assurance.failureCategory());
        }

        // Layer 2: ACP turn completion result.
        if (turnResult == null
                || !"completed".equals(turnResult.status())
                || !"end_turn".equals(turnResult.stopReason())) {
            String detail =
                    turnResult == null
                            ? "null"
                            : turnResult.status() + "/" + turnResult.stopReason();
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "acp_turn_not_end_turn:" + detail);
        }

        // Layer 3: Host RunModelProxy unforgeable diagnostics.
        if (proxy == null)
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "missing_proxy_diagnostics");
        if (evidence.proxyInFlight() || Boolean.TRUE.equals(proxy.get("inFlight")))
            return new Verdict.RejectedEngine(EngineEvent.Code.PROTOCOL, "proxy_request_in_flight");

        long requestOrdinal = asLong(proxy.get("requestOrdinal"));
        if (requestOrdinal < 1)
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "proxy_zero_model_requests");

        long failedRequests = asLong(proxy.get("failedRequests"));
        if (failedRequests > 0)
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "proxy_failed_requests_present:" + failedRequests);

        Integer upstreamStatus = asInt(proxy.get("configuredUpstreamStatus"));
        if (upstreamStatus == null || upstreamStatus < 200 || upstreamStatus >= 300)
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "proxy_upstream_not_2xx:" + upstreamStatus);

        if (!"COMPLETE".equals(asString(proxy.get("terminal"))))
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL,
                    "proxy_terminal_not_complete:" + asString(proxy.get("terminal")));

        if (!Boolean.TRUE.equals(proxy.get("sseDoneSeen")))
            return new Verdict.RejectedEngine(EngineEvent.Code.PROTOCOL, "proxy_sse_done_missing");

        if (!Boolean.FALSE.equals(proxy.get("sseErrorKeySeen")))
            return new Verdict.RejectedEngine(EngineEvent.Code.PROTOCOL, "proxy_sse_error_seen");

        if (!Boolean.TRUE.equals(proxy.get("sseObservationValid")))
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "proxy_sse_observation_invalid");

        if (!"stop".equals(asString(proxy.get("finishReason"))))
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL,
                    "proxy_finish_reason_not_stop:" + asString(proxy.get("finishReason")));

        // Layer 4: Worker tool ledger, bridge tool audit, safe observations, and assistant text.
        var ledger = evidence.toolLedger();
        if (ledger.hasDanglingCalls())
            return new Verdict.RejectedEngine(EngineEvent.Code.PROTOCOL, "dangling_tool_calls");

        for (String called : ledger.calledToolNames()) {
            if (!ledger.allowedTools().contains(EngineToolCalls.canonicalName(called)))
                return new Verdict.RejectedEngine(
                        EngineEvent.Code.PROTOCOL, "ledger_unauthorized_tool:" + called);
        }

        for (var entry : receipt.toolAudit()) {
            if (!entry.allowed()
                    || !ledger.allowedTools().contains(EngineToolCalls.canonicalName(entry.name())))
                return new Verdict.RejectedEngine(
                        EngineEvent.Code.PROTOCOL, "bridge_unauthorized_tool:" + entry.name());
        }

        if (evidence.observations() != null && evidence.observations().invalidSchemaSeen())
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "invalid_safe_observation_schema");

        if (receipt.assistantTextOverflow())
            return new Verdict.RejectedEngine(
                    EngineEvent.Code.PROTOCOL, "assistant_text_exceeds_limit");

        String answer = receipt.assistantText();
        if (answer == null || answer.isBlank() || answer.length() > MAX_ASSISTANT_TEXT_CHARS)
            return new Verdict.RejectedEngine(EngineEvent.Code.PROTOCOL, "assistant_text_invalid");

        return new Verdict.Accepted(answer);
    }

    /**
     * Zero-side-effect retry proof: returns {@code true} ONLY when ACP proves the prompt was never
     * dispatched ({@code delivery == "unsent"}), the host proxy admitted zero model requests
     * ({@code requestOrdinal == 0}), AND the Worker admitted zero tool calls ({@code toolCount ==
     * 0}).
     *
     * <p>Disconnected {@code unknown} or {@code submitted} deliveries NEVER qualify for blind
     * replay.
     */
    public static boolean isProvenSideEffectFree(
            AcpBridgeProtocol.Assurance assurance,
            Map<String, Object> proxyDiagnostics,
            int toolCount) {
        if (assurance == null || proxyDiagnostics == null || toolCount != 0) return false;
        if (!"unsent".equals(assurance.delivery())) return false;
        if (!"not_dispatched".equals(assurance.transport())) return false;
        return asLong(proxyDiagnostics.get("requestOrdinal")) == 0L;
    }

    private static String asString(Object value) {
        return value instanceof String s ? s : null;
    }

    private static long asLong(Object value) {
        if (value instanceof Number n) return n.longValue();
        return -1L;
    }

    private static Integer asInt(Object value) {
        if (value instanceof Number n) return n.intValue();
        return null;
    }
}
