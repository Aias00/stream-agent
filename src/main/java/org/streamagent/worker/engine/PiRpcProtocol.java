package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.execution.EngineEvent;

import java.util.List;

/**
 * Strict RPC subset with explicitly granted resource reads pinned to the Pi source revision
 * documented in the design.
 */
public final class PiRpcProtocol {
    private final java.util.Set<String> allowedTools;
    private final java.util.function.Consumer<String> rejected;

    public PiRpcProtocol() {
        this(java.util.Set.of());
    }

    public PiRpcProtocol(java.util.Set<String> allowedTools) {
        this(allowedTools, ignored -> {});
    }

    PiRpcProtocol(
            java.util.Set<String> allowedTools, java.util.function.Consumer<String> rejected) {
        this(
                allowedTools,
                rejected,
                org.streamagent.domain.execution.EngineToolPolicy.resourceOnly());
    }

    PiRpcProtocol(
            java.util.Set<String> allowedTools,
            java.util.function.Consumer<String> rejected,
            org.streamagent.domain.execution.EngineToolPolicy policy) {
        if (!java.util.Objects.requireNonNull(policy, "policy").allowsAllNames(allowedTools))
            throw new IllegalArgumentException("unsupported resource tools");
        this.allowedTools = java.util.Set.copyOf(allowedTools);
        this.rejected = rejected;
    }

    private boolean started;
    private String stopReason;
    private int attempt;
    private int activeChat;
    private int activeCompaction;

    public List<EngineEvent> accept(JsonNode record) {
        if (!record.isObject() || !record.path("type").isTextual()) return fail("record_shape");
        String type = record.path("type").asText();
        if (type.equals("compaction_start")) {
            if (activeCompaction != 0) return fail("compaction_overlap");
            activeCompaction = ++attempt;
            return List.of(new EngineEvent.ModelStarted(activeCompaction, "compaction"));
        }
        if (type.equals("compaction_end")) {
            if (activeCompaction == 0) return fail("compaction_end_without_start");
            var usage = record.path("result").path("usage");
            var event =
                    new EngineEvent.ModelCompleted(
                            activeCompaction,
                            "compaction",
                            count(usage.path("input")),
                            count(usage.path("output")),
                            count(usage.path("cacheRead")),
                            count(usage.path("cacheWrite")));
            activeCompaction = 0;
            return List.of(event);
        }
        if (type.equals("message_start")
                && record.path("message").path("role").asText().equals("assistant")) {
            if (activeChat != 0) return fail("assistant_overlap");
            activeChat = ++attempt;
            stopReason = null;
            return List.of(new EngineEvent.ModelStarted(activeChat, "chat"));
        }
        if (type.equals("response")) {
            if (!record.path("success").isBoolean() || !record.path("success").asBoolean())
                return fail("response_rejected");
            if (record.path("id").asText().equals("prompt")) {
                if (started
                        || !record.path("command").asText().equals("prompt")
                        || !record.path("data").path("disposition").asText().equals("started"))
                    return fail("prompt_acceptance");
                started = true;
            }
            return List.of();
        }
        if (type.startsWith("tool_execution_")) {
            if (!allowedTools.contains(
                    org.streamagent.domain.execution.EngineToolCalls.canonicalName(
                            record.path("toolName").asText()))) return fail("tool_not_allowed");
            return List.of();
        }
        if (type.equals("extension_error") || type.equals("extension_ui_request"))
            return fail("extension_record");
        if (type.equals("message_update")) {
            var update = record.path("assistantMessageEvent");
            if (update.path("type").asText().equals("text_delta")) {
                if (!update.path("delta").isTextual()) return fail("text_delta_shape");
                try {
                    return List.of(new EngineEvent.TextDelta(update.path("delta").asText()));
                } catch (IllegalArgumentException invalid) {
                    rejected.accept("text_delta_validation");
                    throw invalid;
                }
            }
            // Thinking is never exposed. Tool calls are rejected before execution as well.
            if (update.path("type").asText().startsWith("toolcall_") && allowedTools.isEmpty())
                return fail("toolcall_not_allowed");
        }
        if (type.equals("message_end")
                && record.path("message").path("role").asText().equals("assistant")) {
            var message = record.path("message");
            // Preserve support for recorded streams that omit message_start, but never duplicate
            // usage.
            var result = new java.util.ArrayList<EngineEvent>();
            if (activeChat == 0) {
                activeChat = ++attempt;
                result.add(new EngineEvent.ModelStarted(activeChat, "chat"));
            }
            var usage = message.path("usage");
            result.add(
                    new EngineEvent.ModelCompleted(
                            activeChat,
                            "chat",
                            count(usage.path("input")),
                            count(usage.path("output")),
                            count(usage.path("cacheRead")),
                            count(usage.path("cacheWrite"))));
            activeChat = 0;
            stopReason = message.path("stopReason").asText();
            if (!message.path("content").isArray()) return fail("assistant_content_shape");
            var text = new StringBuilder();
            for (var block : message.path("content")) {
                if (block.path("type").asText().equals("toolCall")
                        && !allowedTools.contains(
                                org.streamagent.domain.execution.EngineToolCalls.canonicalName(
                                        block.path("name").asText())))
                    return fail("assistant_tool_not_allowed");
                if (block.path("type").asText().equals("text")) {
                    if (!block.path("text").isTextual()) return fail("assistant_text_shape");
                    text.append(block.path("text").asText());
                }
            }
            // An errored attempt may be followed by an automatic retry. Never retain it as success.
            if (stopReason.equals("stop") && !text.isEmpty()) {
                try {
                    result.add(new EngineEvent.AssistantCompleted(text.toString()));
                } catch (IllegalArgumentException invalid) {
                    rejected.accept("assistant_answer_validation");
                    throw invalid;
                }
            }
            return List.copyOf(result);
        }
        if (type.equals("agent_settled")) {
            if (!record.path("aborted").isBoolean()) return fail("settled_aborted_shape");
            boolean aborted = record.path("aborted").asBoolean();
            if (!aborted && (!started || !"stop".equals(stopReason)))
                return fail(
                        started && "error".equals(stopReason)
                                ? "settled_model_error"
                                : "settled_without_successful_stop");
            return List.of(new EngineEvent.Settled(aborted));
        }
        return List.of();
    }

    private List<EngineEvent> fail(String branch) {
        rejected.accept(branch);
        throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
    }

    private static Long count(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0
                ? value.longValue()
                : null;
    }
}
