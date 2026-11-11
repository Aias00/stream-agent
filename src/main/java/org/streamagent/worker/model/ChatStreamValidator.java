package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.model.Models.*;

import java.util.*;

/** Bounded canonical turn validation, shared by direct and converted protocols. */
final class ChatStreamValidator {
    private static final com.fasterxml.jackson.databind.ObjectReader ARGUMENTS =
            new com.fasterxml.jackson.databind.ObjectMapper(
                            com.fasterxml.jackson.core.JsonFactory.builder()
                                    .enable(
                                            com.fasterxml.jackson.core.StreamReadFeature
                                                    .STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            com.fasterxml.jackson.core.StreamReadConstraints
                                                    .builder()
                                                    .maxNestingDepth(32)
                                                    .build())
                                    .build())
                    .readerFor(JsonNode.class)
                    .with(
                            com.fasterxml.jackson.databind.DeserializationFeature
                                    .FAIL_ON_TRAILING_TOKENS);
    final boolean toolsAllowed;
    final int maxCalls;
    final SortedMap<Integer, CallParts> calls = new TreeMap<>();
    boolean done;
    String finishReason = "";
    int textLength;

    ChatStreamValidator(boolean toolsAllowed) {
        this(toolsAllowed, 64);
    }

    ChatStreamValidator(boolean toolsAllowed, int maxCalls) {
        if (maxCalls < 1 || maxCalls > 256)
            throw new IllegalArgumentException("invalid tool proposal limit");
        this.toolsAllowed = toolsAllowed;
        this.maxCalls = maxCalls;
    }

    String accept(JsonNode choice) {
        if (choice.isMissingNode()) return ""; // Usage-only SSE chunk.
        if (choice.path("index").asInt(0) != 0)
            throw new IllegalStateException("unexpected choice");
        var delta = choice.path("delta");
        String text = delta.path("content").asText("");
        var fragments = delta.path("tool_calls");
        if (!finishReason.isEmpty()
                && (!text.isEmpty()
                        || !fragments.isMissingNode()
                                && !fragments.isNull()
                                && (!fragments.isArray() || !fragments.isEmpty())))
            throw new org.streamagent.domain.model.ModelProtocolViolation("DELTA_AFTER_COMPLETION");
        textLength += text.length();
        if (textLength > 65536) throw new IllegalStateException("oversized model turn");
        if (!fragments.isMissingNode()
                && !fragments.isNull()
                && !(fragments.isArray() && fragments.isEmpty())) {
            if (!toolsAllowed || !fragments.isArray() || fragments.size() > maxCalls)
                throw new IllegalStateException("invalid tool calls");
            for (var fragment : fragments) {
                var index = fragment.path("index");
                int slot;
                if (index.isMissingNode() || index.isNull()) {
                    // Some Chat gateways omit index on a single initial call or
                    // argument-only continuation. Never guess among parallel calls.
                    if (fragments.size() == 1 && calls.isEmpty()) slot = 0;
                    else if (fragments.size() == 1
                            && calls.size() == 1
                            && calls.get(calls.firstKey()).sameMetadata(fragment))
                        slot = calls.firstKey();
                    else
                        throw new org.streamagent.domain.model.ModelProtocolViolation(
                                "AMBIGUOUS_TOOL_INDEX");
                } else if (index.isIntegralNumber() && index.canConvertToInt())
                    slot = index.intValue();
                else if (index.isTextual() && index.textValue().matches("0|[1-9][0-9]{0,9}")) {
                    try {
                        slot = Integer.parseInt(index.textValue());
                    } catch (NumberFormatException invalid) {
                        throw new org.streamagent.domain.model.ModelProtocolViolation(
                                "TOOL_INDEX_OUT_OF_RANGE");
                    }
                } else
                    throw new org.streamagent.domain.model.ModelProtocolViolation(
                            "INVALID_TOOL_INDEX_TYPE");
                if (slot < 0)
                    throw new org.streamagent.domain.model.ModelProtocolViolation(
                            "TOOL_INDEX_OUT_OF_RANGE");
                // Some gateways retain sparse or cumulative indexes across turns.
                // Bound distinct calls rather than the numerical wire identifier.
                if (!calls.containsKey(slot) && calls.size() >= maxCalls)
                    throw new IllegalStateException("too many tool calls");
                var call = calls.computeIfAbsent(slot, ignored -> new CallParts());
                call.append(fragment);
            }
        }
        String reason = choice.path("finish_reason").asText("");
        if (!reason.isEmpty()) {
            if (reason.equals("length"))
                throw new org.streamagent.domain.model.ModelFailure(
                        org.streamagent.domain.model.ModelFailure.Kind.MODEL_OUTPUT_LIMIT);
            if (reason.equals("content_filter"))
                throw new org.streamagent.domain.model.ModelFailure(
                        org.streamagent.domain.model.ModelFailure.Kind.MODEL_CONTENT_FILTERED);
            if (!finishReason.isEmpty()) {
                if (finishReason.equals(reason))
                    return ""; // Identical terminal echo; no content or tool deltas.
                throw new org.streamagent.domain.model.ModelProtocolViolation(
                        "CONFLICTING_FINISH_REASON");
            }
            if (!Set.of("stop", "tool_calls").contains(reason))
                throw new org.streamagent.domain.model.ModelProtocolViolation(
                        "UNSUPPORTED_FINISH_REASON");
            finishReason = reason;
        }
        return text;
    }

    List<ToolCall> finish() {
        if (!done && finishReason.isEmpty())
            throw new org.streamagent.domain.model.ModelProtocolViolation(
                    "MISSING_TURN_COMPLETION");
        if (finishReason.equals("tool_calls") != !calls.isEmpty())
            throw new org.streamagent.domain.model.ModelProtocolViolation("INCOMPLETE_TOOL_TURN");
        var result = new ArrayList<ToolCall>();
        var ids = new HashSet<String>();
        for (var entry : calls.entrySet()) {
            var call = entry.getValue().build();
            if (!ids.add(call.id())) throw new IllegalStateException("duplicate tool-call id");
            result.add(call);
        }
        return List.copyOf(result);
    }

    private static final class CallParts {
        final StringBuilder id = new StringBuilder(),
                type = new StringBuilder(),
                name = new StringBuilder(),
                arguments = new StringBuilder();

        boolean sameMetadata(JsonNode delta) {
            return same(id, delta.path("id"))
                    && same(type, delta.path("type"))
                    && same(name, delta.path("function").path("name"));
        }

        static boolean same(StringBuilder target, JsonNode value) {
            return value.isMissingNode()
                    || value.isNull()
                    || value.isTextual()
                            && target.length() > 0
                            && target.toString().equals(value.textValue());
        }

        void append(JsonNode delta) {
            boolean echo =
                    type.toString().equals("function")
                            && delta.path("type").asText().equals("function")
                            && sameMetadata(delta);
            if (!echo) {
                append(id, delta.path("id"), 128);
                append(type, delta.path("type"), 16);
                append(name, delta.path("function").path("name"), 64);
            }
            // Arguments are deltas, never de-duplicated: repeated text may be valid JSON data.
            append(arguments, delta.path("function").path("arguments"), 16384);
        }

        static void append(StringBuilder target, JsonNode part, int limit) {
            if (part.isMissingNode() || part.isNull()) return;
            if (!part.isTextual() || target.length() + part.textValue().length() > limit)
                throw new IllegalStateException("invalid tool call fragment");
            target.append(part.textValue());
        }

        ToolCall build() {
            if (!id.toString().matches("[A-Za-z0-9_-]{1,128}")
                    || !type.toString().equals("function")
                    || !name.toString().matches("[A-Za-z0-9_-]{1,64}"))
                throw new IllegalStateException("invalid tool call metadata");
            try {
                JsonNode parsed = ARGUMENTS.readValue(arguments.toString());
                if (parsed == null || !parsed.isObject())
                    throw new IllegalStateException("tool arguments must be a JSON object");
            } catch (java.io.IOException invalid) {
                throw new IllegalStateException("invalid or incomplete tool arguments");
            }
            return new ToolCall(
                    id.toString(),
                    type.toString(),
                    new FunctionCall(name.toString(), arguments.toString()));
        }
    }
}
