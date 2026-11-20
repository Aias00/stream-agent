package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.execution.EngineToolCalls;
import org.streamagent.domain.execution.EngineToolPolicy;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Bounded NDJSON protocol state machine for {@code integrations/engines/acpx-container-bridge.mjs}.
 *
 * <p>Enforces the 1 MiB wire frame limit, strict frame ordering ({@code ready -> delta/observation/
 * tool_audit* -> settled}), and host-side fail-closed rejection of unauthorized tool events.
 */
public final class AcpBridgeProtocol {
    public static final int MAX_FRAME_BYTES = 1024 * 1024;
    private static final int MAX_OBSERVATIONS_RETAINED = 256;
    private static final int MAX_TOOL_AUDIT_RETAINED = 256;

    public record TurnResult(
            String status, String stopReason, String errorCode, String errorDetailCode) {}

    public record Assurance(
            String delivery,
            String transport,
            String turnStatus,
            String failureCategory,
            String cleanup,
            boolean cancellationRequested,
            boolean cancellationNotificationWritten,
            boolean cancellationAcknowledged,
            double durationMs) {}

    public record ToolAuditEntry(
            String toolCallId, String name, String phase, String status, boolean allowed) {}

    public record SettlementReceipt(
            String requestId,
            TurnResult turnResult,
            Assurance assurance,
            String assistantText,
            boolean assistantTextOverflow,
            List<ToolAuditEntry> toolAudit,
            String protocolViolation) {
        public SettlementReceipt {
            toolAudit = toolAudit == null ? List.of() : List.copyOf(toolAudit);
        }
    }

    public record ObservationSummary(
            int totalReceived,
            int maxDroppedReported,
            boolean trackingTruncated,
            boolean invalidSchemaSeen) {}

    private final ObjectMapper json;
    private final Set<String> allowedTools;
    private final EngineToolPolicy toolPolicy;
    private final Consumer<String> rejected;
    private final List<ToolAuditEntry> liveToolAudit = new ArrayList<>();
    private boolean readySeen;
    private boolean settledSeen;
    private SettlementReceipt receipt;
    private int observationCount;
    private int maxObservationDropped;
    private boolean observationTruncated;
    private boolean observationInvalidSchema;

    public AcpBridgeProtocol(
            ObjectMapper json,
            Set<String> allowedTools,
            EngineToolPolicy toolPolicy,
            Consumer<String> rejected) {
        this.json = Objects.requireNonNull(json, "json");
        this.toolPolicy = Objects.requireNonNull(toolPolicy, "toolPolicy");
        Objects.requireNonNull(allowedTools, "allowedTools");
        if (!toolPolicy.allowsAllNames(allowedTools))
            throw new IllegalArgumentException("unsupported ACP bridge tools");
        this.allowedTools =
                allowedTools.stream()
                        .map(EngineToolCalls::canonicalName)
                        .collect(java.util.stream.Collectors.toUnmodifiableSet());
        this.rejected = rejected == null ? ignored -> {} : rejected;
    }

    public Map<String, Object> startCommand(
            String requestId,
            String acpxAgent,
            String cwd,
            String prompt,
            String model,
            Map<String, Object> mcpManifest,
            Map<String, String> agentEnv,
            List<String> agentCommandOverride,
            long timeoutMs) {
        return startCommand(
                requestId,
                acpxAgent,
                cwd,
                prompt,
                null,
                model,
                mcpManifest,
                agentEnv,
                agentCommandOverride,
                timeoutMs);
    }

    public Map<String, Object> startCommand(
            String requestId,
            String acpxAgent,
            String cwd,
            String prompt,
            String systemPrompt,
            String model,
            Map<String, Object> mcpManifest,
            Map<String, String> agentEnv,
            List<String> agentCommandOverride,
            long timeoutMs) {
        if (requestId == null || requestId.isBlank())
            throw new IllegalArgumentException("requestId is required");
        if (acpxAgent == null || acpxAgent.isBlank())
            throw new IllegalArgumentException("acpxAgent is required");
        if (cwd == null || cwd.isBlank()) throw new IllegalArgumentException("cwd is required");
        if (prompt == null) throw new IllegalArgumentException("prompt is required");
        var cmd = new LinkedHashMap<String, Object>();
        cmd.put("type", "start");
        cmd.put("requestId", requestId);
        cmd.put("agent", acpxAgent);
        cmd.put("cwd", cwd);
        cmd.put("prompt", prompt);
        if (systemPrompt != null && !systemPrompt.isBlank()) cmd.put("systemPrompt", systemPrompt);
        if (model != null && !model.isBlank()) cmd.put("model", model);
        cmd.put("allowedTools", allowedTools.stream().sorted().toList());
        if (!allowedTools.isEmpty() && mcpManifest != null) cmd.put("mcpServer", mcpManifest);
        if (agentEnv != null && !agentEnv.isEmpty()) cmd.put("agentEnv", agentEnv);
        if (agentCommandOverride != null && !agentCommandOverride.isEmpty())
            cmd.put("agentCommand", List.copyOf(agentCommandOverride));
        if (timeoutMs > 0) cmd.put("timeoutMs", timeoutMs);
        cmd.put("maxMessageBytes", MAX_FRAME_BYTES);
        return Collections.unmodifiableMap(cmd);
    }

    public Map<String, Object> cancelCommand(String reason) {
        return Map.of(
                "type",
                "cancel",
                "reason",
                reason == null || reason.isBlank() ? "cancelled" : reason);
    }

    public Map<String, Object> shutdownCommand() {
        return Map.of("type", "shutdown");
    }

    public List<EngineEvent> acceptLine(byte[] rawLine) {
        if (rawLine == null || rawLine.length > MAX_FRAME_BYTES) throw fail("bridge_frame_limit");
        if (settledSeen) throw fail("bridge_frame_after_settled");
        JsonNode frame;
        try {
            frame = json.readTree(new String(rawLine, StandardCharsets.UTF_8));
        } catch (Exception invalid) {
            throw fail("bridge_invalid_json");
        }
        return acceptFrame(frame);
    }

    public List<EngineEvent> acceptFrame(JsonNode frame) {
        if (frame == null || !frame.isObject()) throw fail("bridge_frame_shape");
        if (settledSeen) throw fail("bridge_frame_after_settled");
        String type = frame.path("type").asText("");
        return switch (type) {
            case "ready" -> onReady(frame);
            case "delta" -> onDelta(frame);
            case "observation" -> onObservation(frame);
            case "tool_audit" -> onToolAudit(frame);
            case "settled" -> onSettled(frame);
            default -> throw fail("bridge_unknown_frame_type");
        };
    }

    private List<EngineEvent> onReady(JsonNode frame) {
        if (readySeen) throw fail("bridge_duplicate_ready");
        if (frame.path("requestId").asText("").isBlank()) throw fail("bridge_ready_missing_id");
        readySeen = true;
        return List.of(new EngineEvent.Ready());
    }

    private List<EngineEvent> onDelta(JsonNode frame) {
        if (!readySeen) throw fail("bridge_delta_before_ready");
        var textNode = frame.path("text");
        if (!textNode.isTextual()) throw fail("bridge_delta_shape");
        String text = textNode.asText();
        if (text.length() > 8192) throw fail("bridge_delta_limit");
        if (text.isEmpty()) return List.of();
        return List.of(new EngineEvent.TextDelta(text));
    }

    private List<EngineEvent> onObservation(JsonNode frame) {
        var obs = frame.path("observation");
        if (!obs.isObject()) {
            observationInvalidSchema = true;
            return List.of();
        }
        if (obs.path("schemaVersion").asInt(-1) != 1) {
            observationInvalidSchema = true;
            return List.of();
        }
        if (observationCount < MAX_OBSERVATIONS_RETAINED) observationCount++;
        int dropped = obs.path("dropped").asInt(0);
        if (dropped > maxObservationDropped) maxObservationDropped = dropped;
        if (obs.path("trackingTruncated").asBoolean(false)) observationTruncated = true;
        return List.of();
    }

    private List<EngineEvent> onToolAudit(JsonNode frame) {
        if (!readySeen) throw fail("bridge_tool_audit_before_ready");
        var entry = parseToolAuditEntry(frame);
        if (liveToolAudit.size() < MAX_TOOL_AUDIT_RETAINED) liveToolAudit.add(entry);
        // Host-side dual-guard: immediately fail closed if bridge observed any disallowed tool.
        if (!entry.allowed()
                || !allowedTools.contains(entry.name())
                || !toolPolicy.allowsAllNames(Set.of(entry.name()))) {
            throw fail("bridge_unauthorized_tool_call");
        }
        return List.of();
    }

    private List<EngineEvent> onSettled(JsonNode frame) {
        settledSeen = true;
        String requestId = frame.path("requestId").asText("");
        var turnNode = frame.path("turnResult");
        TurnResult turnResult = null;
        if (turnNode.isObject()) {
            var errorNode = turnNode.path("error");
            turnResult =
                    new TurnResult(
                            textOrNull(turnNode.path("status")),
                            textOrNull(turnNode.path("stopReason")),
                            errorNode.isObject() ? textOrNull(errorNode.path("code")) : null,
                            errorNode.isObject() ? textOrNull(errorNode.path("detailCode")) : null);
        }

        var assuranceNode = frame.path("assurance");
        Assurance assurance = null;
        if (assuranceNode.isObject()) {
            var cancelNode = assuranceNode.path("cancellation");
            assurance =
                    new Assurance(
                            textOrNull(assuranceNode.path("delivery")),
                            textOrNull(assuranceNode.path("transport")),
                            textOrNull(assuranceNode.path("turnStatus")),
                            textOrNull(assuranceNode.path("failureCategory")),
                            textOrNull(assuranceNode.path("cleanup")),
                            cancelNode.isObject() && cancelNode.path("requested").asBoolean(false),
                            cancelNode.isObject()
                                    && cancelNode.path("notificationWritten").asBoolean(false),
                            cancelNode.isObject()
                                    && cancelNode.path("acknowledged").asBoolean(false),
                            assuranceNode.path("durationMs").asDouble(0.0));
        }

        var auditEntries = new ArrayList<ToolAuditEntry>();
        var auditArray = frame.path("toolAudit");
        if (auditArray.isArray()) {
            for (var item : auditArray) {
                if (auditEntries.size() >= MAX_TOOL_AUDIT_RETAINED) break;
                if (item.isObject()) auditEntries.add(parseToolAuditEntry(item));
            }
        } else {
            auditEntries.addAll(liveToolAudit);
        }

        String assistantText =
                frame.path("assistantText").isTextual() ? frame.path("assistantText").asText() : "";
        boolean overflow = frame.path("assistantTextOverflow").asBoolean(false);
        String violation = textOrNull(frame.path("protocolViolation"));

        receipt =
                new SettlementReceipt(
                        requestId,
                        turnResult,
                        assurance,
                        assistantText,
                        overflow,
                        auditEntries,
                        violation);
        return List.of();
    }

    private static ToolAuditEntry parseToolAuditEntry(JsonNode node) {
        String rawName = textOrNull(node.path("name"));
        String canonical = rawName == null ? "<unknown>" : EngineToolCalls.canonicalName(rawName);
        return new ToolAuditEntry(
                textOrNull(node.path("toolCallId")),
                canonical,
                textOrNull(node.path("phase")),
                textOrNull(node.path("status")),
                node.path("allowed").asBoolean(false));
    }

    private static String textOrNull(JsonNode node) {
        if (node == null || !node.isTextual()) return null;
        String value = node.asText();
        return value.isBlank() ? null : value;
    }

    public boolean readySeen() {
        return readySeen;
    }

    public boolean settledSeen() {
        return settledSeen;
    }

    public SettlementReceipt receipt() {
        return receipt;
    }

    public ObservationSummary observationSummary() {
        return new ObservationSummary(
                observationCount,
                maxObservationDropped,
                observationTruncated,
                observationInvalidSchema);
    }

    private EngineEvent.Failure fail(String reason) {
        rejected.accept(reason);
        return new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
    }
}
