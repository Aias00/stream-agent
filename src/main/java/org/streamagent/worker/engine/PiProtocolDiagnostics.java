package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;

import org.slf4j.LoggerFactory;
import org.streamagent.domain.execution.EngineEvent;
import org.streamagent.domain.execution.EngineToolCalls;
import org.streamagent.domain.execution.ExecutionContext;

import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Metadata only: no raw records, stderr, exception messages, model names or tool arguments. */
final class PiProtocolDiagnostics {
    private final String run;
    private final long epoch;
    private final int limit;
    private final Set<String> tools;
    private final long started = System.nanoTime();
    private final ArrayDeque<String> history = new ArrayDeque<>();
    private final AtomicLong stderrBytes = new AtomicLong();
    private String phase = "created";
    private String branch = "none";
    private PiRpcProtocol.ToolRejection toolRejection;
    private String lastStop = "missing";
    private long records;
    private int frameBytes;
    private boolean stateSeen;
    private boolean promptSent;
    private boolean promptStarted;
    private boolean reported;
    private boolean captured;
    private String failureCode;
    private String failureCategory = "unknown";
    private String failureException = "unavailable";
    private long failureLine = -1, failureColumn = -1, failureOffset = -1;
    private Integer bridgeHttpStatus;
    private Map<String, Object> modelProxy;
    private final String localExecution = java.util.UUID.randomUUID().toString();

    PiProtocolDiagnostics(ExecutionContext context, int limit, Set<String> tools) {
        run = context.runId().matches("[A-Za-z0-9_-]{1,80}") ? context.runId() : "redacted";
        epoch = context.epoch();
        this.limit = limit;
        this.tools = tools;
    }

    synchronized void phase(String value) {
        phase = value;
        if (value.equals("send_prompt")) promptSent = true;
    }

    synchronized void branch(String value) {
        branch = value;
    }

    synchronized void toolRejection(PiRpcProtocol.ToolRejection reason) {
        toolRejection = reason;
    }

    synchronized void frame(int bytes) {
        frameBytes = bytes;
    }

    synchronized void proxy(RunModelProxy.Grant grant) {
        // A shared redaction label is not an ownership identity.
        if (grant == null || run.equals("redacted")) return;
        var snapshot = grant.diagnostics();
        if (run.equals(snapshot.get("runId")) && Long.valueOf(epoch).equals(snapshot.get("epoch")))
            modelProxy = snapshot;
    }

    void stderr(int bytes) {
        // Saturate metadata, but continue draining the pipe without retaining its contents.
        stderrBytes.updateAndGet(value -> Math.min(1L << 30, value + bytes));
    }

    synchronized void record(JsonNode record) {
        if (record.path("type").asText().equals("streamagent_transport_status")) {
            var status = record.path("status");
            if (record.path("peer").asText().equals("model_bridge")
                    && status.isIntegralNumber()
                    && status.canConvertToInt()
                    && status.intValue() >= 100
                    && status.intValue() <= 599) bridgeHttpStatus = status.intValue();
            return;
        }
        records = Math.min(1L << 30, records + 1);
        String type =
                label(
                        record.path("type"),
                        "response",
                        "agent_start",
                        "agent_end",
                        "agent_settled",
                        "turn_start",
                        "turn_end",
                        "message_start",
                        "message_update",
                        "message_end",
                        "compaction_start",
                        "compaction_end",
                        "auto_compaction_start",
                        "auto_compaction_end",
                        "auto_retry_start",
                        "auto_retry_end",
                        "tool_execution_start",
                        "tool_execution_update",
                        "tool_execution_end",
                        "extension_error",
                        "extension_ui_request");
        String detail = "";
        if (type.equals("response")) {
            String id = label(record.path("id"), "state", "prompt", "abort");
            String disposition =
                    label(record.path("data").path("disposition"), "started", "queued", "handled");
            String success = label(record.path("success"), "true", "false");
            detail =
                    ",id="
                            + id
                            + ",command="
                            + label(record.path("command"), "get_state", "prompt", "abort", "parse")
                            + ",success="
                            + success
                            + ",successBoolean="
                            + record.path("success").isBoolean()
                            + ",disposition="
                            + disposition;
            if (id.equals("state")) stateSeen = true;
            if (id.equals("prompt") && success.equals("true") && disposition.equals("started"))
                promptStarted = true;
        } else if (type.startsWith("message_")) {
            var message = record.path("message");
            detail =
                    ",role="
                            + label(message.path("role"), "assistant", "user", "toolResult")
                            + ",stop="
                            + label(
                                    message.path("stopReason"),
                                    "stop",
                                    "error",
                                    "aborted",
                                    "toolUse",
                                    "length");
            if (type.equals("message_end") && message.path("role").asText().equals("assistant"))
                lastStop =
                        label(
                                message.path("stopReason"),
                                "stop",
                                "error",
                                "aborted",
                                "toolUse",
                                "length");
            if (type.equals("message_update")) {
                var update = record.path("assistantMessageEvent");
                detail +=
                        ",update="
                                + label(
                                        update.path("type"),
                                        "text_delta",
                                        "thinking_delta",
                                        "toolcall_start",
                                        "toolcall_delta",
                                        "toolcall_end")
                                + ",deltaChars="
                                + (update.path("delta").isTextual()
                                        ? update.path("delta").textValue().length()
                                        : -1);
            } else if (type.equals("message_end")) {
                long textChars = 0;
                for (var block : message.path("content"))
                    if (block.path("type").asText().equals("text")
                            && block.path("text").isTextual())
                        textChars += block.path("text").textValue().length();
                detail +=
                        ",contentArray="
                                + message.path("content").isArray()
                                + ",textChars="
                                + textChars;
            }
        } else if (type.startsWith("tool_execution_")) {
            detail =
                    ",toolAllowed="
                            + tools.contains(
                                    EngineToolCalls.canonicalName(
                                            record.path("toolName").asText()));
        } else if (type.equals("agent_settled")) {
            detail =
                    ",aborted="
                            + label(record.path("aborted"), "true", "false")
                            + ",abortedBoolean="
                            + record.path("aborted").isBoolean();
        }
        if (history.size() == 16) history.removeFirst();
        history.addLast(records + ":" + type + ",bytes=" + frameBytes + detail);
    }

    // Never retain throwable messages, arbitrary class names, input text, or parser snippets.
    synchronized void failure(Throwable failure) {
        failureException =
                failure instanceof com.fasterxml.jackson.core.JsonProcessingException
                        ? "JsonProcessingException"
                        : failure instanceof java.nio.charset.CharacterCodingException
                                ? "CharacterCodingException"
                                : failure instanceof java.io.IOException
                                        ? "IOException"
                                        : failure instanceof EngineEvent.Failure
                                                ? "EngineFailure"
                                                : failure
                                                                instanceof
                                                                java.util.concurrent
                                                                        .CancellationException
                                                        ? "CancellationException"
                                                        : "other";
        failureCategory =
                failure instanceof java.util.concurrent.CancellationException
                        ? "cancelled"
                        : switch (branch) {
                            case "frame_limit" -> "frame_oversize";
                            case "frame_truncated" -> "frame_truncated";
                            case "frame_utf8" ->
                                    failure instanceof java.nio.charset.CharacterCodingException
                                            ? "invalid_utf8"
                                            : "unknown";
                            case "frame_json" ->
                                    failure
                                                    instanceof
                                                    com.fasterxml.jackson.core
                                                            .JsonProcessingException
                                            ? "invalid_json_or_trailing_tokens"
                                            : "unknown";
                            case "frame_read" -> "transport_read";
                            case "stdout_eof" -> "transport_eof";
                            case "state_response", "rpc_event_validation" -> "protocol_validation";
                            case "tool_not_allowed", "toolcall_not_allowed",
                                    "assistant_tool_not_allowed", "pi_acp_tool_not_allowed" ->
                                    "tool_policy_rejection";
                            case "state_write", "prompt_write" -> "transport_write";
                            case "startup_prepare", "transport_start" -> "startup";
                            default ->
                                    failure instanceof EngineEvent.Failure ef
                                                    && ef.code() == EngineEvent.Code.PROTOCOL
                                            ? "error".equals(lastStop)
                                                    ? "sdk_reported_model_error"
                                                    : "protocol_validation"
                                            : "unknown";
                        };
        failureLine = -1;
        failureColumn = -1;
        failureOffset = -1;
        if (failure instanceof com.fasterxml.jackson.core.JsonProcessingException jsonFailure) {
            var location = jsonFailure.getLocation();
            if (location != null) {
                failureLine = location.getLineNr();
                failureColumn = location.getColumnNr();
                failureOffset = location.getCharOffset();
            }
        }
    }

    synchronized void report(EngineEvent.Code code, Process process) {
        if (reported) return;
        reported = true;
        failureCode = code.name();
        String exit;
        try {
            exit = Integer.toString(process.exitValue());
        } catch (IllegalThreadStateException alive) {
            exit = "running";
        }
        LoggerFactory.getLogger(PiProcessEngine.class)
                .warn(
                        "pi_protocol_failure run={} epoch={} code={} branch={} phase={}"
                                + " elapsedMs={} stateSeen={} promptSent={} promptStarted={}"
                                + " lastStop={} recordCount={} frameBytes={} maxRecordBytes={}"
                                + " toolCount={} stderrBytesCapped={} transportExit={} history={}",
                        run,
                        epoch,
                        code,
                        branch,
                        phase,
                        (System.nanoTime() - started) / 1_000_000,
                        stateSeen,
                        promptSent,
                        promptStarted,
                        lastStop,
                        records,
                        frameBytes,
                        limit,
                        tools.size(),
                        stderrBytes.get(),
                        exit,
                        history);
    }

    synchronized void persist(
            Path root, Process process, String executionId, String outcome, String executorBranch) {
        Map<String, Object> record;
        String key;
        synchronized (this) {
            // Cleanup is a different observation, never the task terminal outcome.
            // The lifecycle writes its own identity-checked cleanup record. Let a racing
            // reader/stop path still persist the actual failure instead of freezing unknown.
            if ("external_cleanup".equals(outcome)) return;
            if (captured) return;
            captured = true;
            if (failureCategory.equals("unknown")) {
                if (outcome.equals("CANCELLED")) failureCategory = "cancelled";
                else if (outcome.equals("DEADLINE")) failureCategory = "deadline";
                else if (outcome.equals("STARTUP")) failureCategory = "startup";
            }
            key = executionId.matches("[a-f0-9-]{36}") ? executionId : localExecution;
            record = new LinkedHashMap<>();
            record.put("schema", 1);
            record.put("engine", "pi@1.5.2");
            record.put("runId", run);
            record.put("epoch", epoch);
            record.put("taskId", "unavailable_join_via_runId");
            record.put("executionId", key);
            record.put(
                    "executionIdentity",
                    key.equals(executionId) ? "physical_journal" : "local_capture");
            record.put("timestamp", java.time.Instant.now().toString());
            record.put("failureCategory", failureCategory);
            record.put(
                    "failureCategoryCertainty",
                    failureCategory.equals("unknown") ? "unknown" : "observed_boundary");
            record.put("exceptionClass", failureException);
            record.put("jsonLine", failureLine);
            record.put("jsonColumn", failureColumn);
            record.put("jsonCharOffset", failureOffset);
            record.put("cleanupStatus", "unknown_see_identity_checked_cleanup_record");
            record.put("phase", phase);
            record.put("branch", branch);
            if (toolRejection != null)
                record.put("toolRejection", toolRejection.name().toLowerCase(java.util.Locale.ROOT));
            record.put("executorBranch", safeBranch(executorBranch));
            record.put("outcome", failureCode == null ? safeOutcome(outcome) : failureCode);
            record.put("outcomeScope", "engine_before_cleanup_not_task_result");
            record.put("elapsedMs", (System.nanoTime() - started) / 1_000_000);
            record.put("stateSeen", stateSeen);
            record.put("promptSent", promptSent);
            record.put("promptStarted", promptStarted);
            record.put("lastStop", lastStop);
            record.put("bridgeHttpStatus", bridgeHttpStatus);
            record.put("bridgeStatusScope", "first_response_per_connection_not_upstream");
            record.put("upstreamHttpStatus", "unknown");
            record.put("modelProxy", modelProxy);
            record.put("recordCount", records);
            record.put("frameBytes", frameBytes);
            record.put("maxRecordBytes", limit);
            record.put("history", java.util.List.copyOf(history));
            record.put("historyTruncated", records > 16);
            record.put("stderrBytesCapped", stderrBytes.get());
            record.put("stderrRetainedBytes", 0);
            record.put("stderrSummary", "all_content_redacted");
            record.put("stderrTruncated", stderrBytes.get() > 4096);
            record.put("stderrCollection", "concurrent_drain_snapshot");
            Object exit = "unavailable";
            if (process != null)
                try {
                    exit = process.exitValue();
                } catch (IllegalThreadStateException running) {
                    exit = "running";
                }
            record.put("transportExit", exit);
            record.put("signal", "unavailable_no_signal_api");
            record.put("oomKilled", "unavailable_see_identity_checked_cleanup_record");
        }
        String status =
                PiDiagnosticPersistence.bounded(
                        () -> PiDiagnosticPersistence.write(root, key + "-terminal", record));
        if (!status.equals("persisted") && !status.equals("already_recorded")) {
            synchronized (this) {
                captured = false;
            }
        }
        LoggerFactory.getLogger(PiProcessEngine.class)
                .warn(
                        "pi_diagnostic_capture run={} epoch={} execution={} status={}",
                        run,
                        epoch,
                        key,
                        status);
    }

    private static String safeOutcome(String outcome) {
        return Set.of(
                                "SUCCESS",
                                "FAILURE",
                                "PROTOCOL",
                                "STARTUP",
                                "EXITED",
                                "OOM",
                                "DEADLINE",
                                "CANCELLED",
                                "FENCED",
                                "BACKPRESSURE",
                                "STOP_FAILED",
                                "external_cleanup")
                        .contains(outcome)
                ? outcome
                : "other";
    }

    private static String safeBranch(String branch) {
        return Set.of(
                                "engine_stream",
                                "tool_bridge_dispatch",
                                "model_attempt_duplicate",
                                "model_completion_unmatched",
                                "accounting_callback",
                                "settled_missing_answer",
                                "unexpected_engine_event",
                                "startup",
                                "external_cleanup",
                                "stop")
                        .contains(branch)
                ? branch
                : "other";
    }

    private static String label(JsonNode value, String... allowed) {
        if (value.isMissingNode()) return "missing";
        String text = value.asText();
        for (String candidate : allowed) if (candidate.equals(text)) return candidate;
        return "other";
    }
}
