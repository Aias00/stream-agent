package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.Objects;

/** Bounded multi-protocol SSE side channel. Never retains model text or changes forwarded bytes. */
public final class ProxyUsageParser {
    public record Usage(
            Long input, Long output, Long cacheRead, Long cacheWrite, boolean done, boolean valid) {
        public Usage(Long input, Long output, Long cacheRead, boolean done, boolean valid) {
            this(input, output, cacheRead, null, done, valid);
        }
    }

    public record Observation(boolean done, boolean errorKey, String finishReason, boolean valid) {}

    private final ObjectMapper json;
    private final ProxyProtocol protocol;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder data = new StringBuilder();
    private Long input, output, cacheRead, cacheWrite;
    private boolean done, invalid;
    private boolean errorKey;
    private boolean sawMessageStart;
    private boolean sawToolCall;
    private boolean sawResponsesDoneSentinel;
    private String finishReason = "missing";

    public ProxyUsageParser(ObjectMapper json) {
        this(json, ProxyProtocol.OPENAI_CHAT);
    }

    public ProxyUsageParser(ObjectMapper json, ProxyProtocol protocol) {
        this.json = Objects.requireNonNull(json, "json");
        this.protocol = Objects.requireNonNull(protocol, "protocol");
    }

    public void accept(ByteBuffer bytes) {
        while (bytes.hasRemaining()) {
            int value = Byte.toUnsignedInt(bytes.get());
            if (value == 10) {
                consumeLine();
                line.reset();
            } else if (line.size() < 65536) line.write(value);
            else invalid = true;
        }
    }

    private void consumeLine() {
        if (invalid) return;
        try {
            String text =
                    StandardCharsets.UTF_8
                            .newDecoder()
                            .decode(ByteBuffer.wrap(line.toByteArray()))
                            .toString();
            if (text.endsWith("\r")) text = text.substring(0, text.length() - 1);
            if (text.isEmpty()) {
                consumeEvent();
                data.setLength(0);
            } else if (text.startsWith("data:")) {
                String value = text.substring(5);
                if (value.startsWith(" ")) value = value.substring(1);
                if (data.length() + value.length() > 65536) {
                    invalid = true;
                    return;
                }
                if (!data.isEmpty()) data.append('\n');
                data.append(value);
            }
        } catch (Exception failure) {
            invalid = true;
        }
    }

    private void consumeEvent() throws Exception {
        if (data.isEmpty()) return;
        String payload = data.toString();
        if (payload.equals("[DONE]")) {
            if (protocol == ProxyProtocol.OPENAI_CHAT) {
                if (done) {
                    invalid = true;
                    return;
                }
                done = true;
                return;
            }
            if (protocol == ProxyProtocol.OPENAI_RESPONSES && !sawResponsesDoneSentinel) {
                sawResponsesDoneSentinel = true;
                done = true;
                return;
            }
            invalid = true;
            return;
        }
        if (done && protocol != ProxyProtocol.GEMINI_GENERATE) {
            invalid = true;
            return;
        }
        var record =
                json.reader()
                        .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS)
                        .readTree(payload);
        if (!record.isObject()) {
            invalid = true;
            return;
        }
        if (record.hasNonNull("error")) {
            errorKey = true;
            invalid = true;
            return;
        }
        switch (protocol) {
            case OPENAI_CHAT -> acceptOpenAiChat(record);
            case OPENAI_RESPONSES -> acceptOpenAiResponses(record);
            case ANTHROPIC_MESSAGES -> acceptAnthropic(record);
            case GEMINI_GENERATE -> acceptGemini(record);
        }
    }

    private void acceptOpenAiChat(JsonNode record) {
        for (var choice : record.path("choices")) {
            var finish = choice.path("finish_reason");
            if (finish.isTextual() && !finish.textValue().isEmpty())
                finishReason =
                        switch (finish.textValue()) {
                            case "stop",
                                    "length",
                                    "tool_calls",
                                    "content_filter",
                                    "network_error" ->
                                    finish.textValue();
                            default -> "other";
                        };
        }
        var usage = record.path("usage");
        if (usage.isMissingNode() || usage.isNull()) return;
        if (input != null || output != null) {
            invalid = true;
            return;
        }
        input = counter(usage.path("prompt_tokens"));
        output = counter(usage.path("completion_tokens"));
        var cached = usage.path("prompt_tokens_details").path("cached_tokens");
        cacheRead = cached.isMissingNode() || cached.isNull() ? null : counter(cached);
        if (input == null
                || output == null
                || !(cached.isMissingNode() || cached.isNull()) && cacheRead == null
                || cacheRead != null && cacheRead > input) invalid = true;
    }

    private void acceptOpenAiResponses(JsonNode record) {
        String type = record.path("type").asText("");
        if ("error".equals(type) || "response.failed".equals(type)) {
            errorKey = true;
            invalid = true;
            return;
        }
        if ("response.output_item.added".equals(type) || "response.output_item.done".equals(type)) {
            if ("function_call".equals(record.path("item").path("type").asText("")))
                sawToolCall = true;
            return;
        }
        if (!"response.completed".equals(type) && !"response.incomplete".equals(type)) return;
        JsonNode response = record.path("response");
        if (!response.isObject()) {
            invalid = true;
            return;
        }
        if (response.hasNonNull("error")) {
            errorKey = true;
            invalid = true;
            return;
        }
        done = true;
        if ("response.incomplete".equals(type)
                || "incomplete".equals(response.path("status").asText(""))) {
            String reason = response.path("incomplete_details").path("reason").asText("");
            finishReason =
                    switch (reason) {
                        case "max_output_tokens" -> "length";
                        case "content_filter" -> "content_filter";
                        default -> "other";
                    };
        } else {
            boolean hasFunctionCall = sawToolCall;
            if (response.path("output").isArray()) {
                for (var item : response.path("output")) {
                    if ("function_call".equals(item.path("type").asText("")))
                        hasFunctionCall = true;
                }
            }
            String status = response.path("status").asText("");
            if (hasFunctionCall) finishReason = "tool_calls";
            else if ("completed".equals(status)) finishReason = "stop";
            else finishReason = "other";
        }
        var usage = response.path("usage");
        if (usage.isMissingNode() || usage.isNull()) return;
        if (!usage.isObject() || input != null || output != null) {
            invalid = true;
            return;
        }
        input = counter(usage.path("input_tokens"));
        output = counter(usage.path("output_tokens"));
        var cached = usage.path("input_tokens_details").path("cached_tokens");
        cacheRead = cached.isMissingNode() || cached.isNull() ? null : counter(cached);
        if (input == null
                || output == null
                || !(cached.isMissingNode() || cached.isNull()) && cacheRead == null
                || cacheRead != null && cacheRead > input) invalid = true;
    }

    private void acceptAnthropic(JsonNode record) {
        String type = record.path("type").asText("");
        if ("error".equals(type)) {
            errorKey = true;
            invalid = true;
            return;
        }
        switch (type) {
            case "message_start" -> {
                if (sawMessageStart) {
                    invalid = true;
                    return;
                }
                sawMessageStart = true;
                var usage = record.path("message").path("usage");
                if (usage.isMissingNode() || usage.isNull()) return;
                if (!usage.isObject()) {
                    invalid = true;
                    return;
                }
                Long baseIn = counter(usage.path("input_tokens"));
                var readNode = usage.path("cache_read_input_tokens");
                var writeNode = usage.path("cache_creation_input_tokens");
                Long read =
                        readNode.isMissingNode() || readNode.isNull() ? null : counter(readNode);
                Long write =
                        writeNode.isMissingNode() || writeNode.isNull() ? null : counter(writeNode);
                if (baseIn == null
                        || !(readNode.isMissingNode() || readNode.isNull()) && read == null
                        || !(writeNode.isMissingNode() || writeNode.isNull()) && write == null) {
                    invalid = true;
                    return;
                }
                try {
                    long totalIn =
                            Math.addExact(
                                    baseIn,
                                    Math.addExact(
                                            read == null ? 0L : read, write == null ? 0L : write));
                    input = totalIn;
                    cacheRead = read;
                    cacheWrite = write;
                } catch (ArithmeticException overflow) {
                    invalid = true;
                    return;
                }
                var outNode = usage.path("output_tokens");
                if (!(outNode.isMissingNode() || outNode.isNull())) {
                    Long out = counter(outNode);
                    if (out == null) {
                        invalid = true;
                        return;
                    }
                    output = out;
                }
            }
            case "message_delta" -> {
                var stop = record.path("delta").path("stop_reason");
                if (stop.isTextual() && !stop.textValue().isEmpty()) {
                    finishReason =
                            switch (stop.textValue()) {
                                case "end_turn", "stop_sequence" -> "stop";
                                case "tool_use" -> "tool_calls";
                                case "max_tokens" -> "length";
                                case "refusal" -> "content_filter";
                                default -> "other";
                            };
                }
                var usage = record.path("usage");
                if (usage.isMissingNode() || usage.isNull()) return;
                if (!usage.isObject()) {
                    invalid = true;
                    return;
                }
                var outNode = usage.path("output_tokens");
                if (!(outNode.isMissingNode() || outNode.isNull())) {
                    Long out = counter(outNode);
                    if (out == null || output != null && out < output) {
                        invalid = true;
                        return;
                    }
                    output = out;
                }
            }
            case "message_stop" -> done = true;
            default -> {}
        }
    }

    private void acceptGemini(JsonNode record) {
        var block = record.path("promptFeedback").path("blockReason");
        if (block.isTextual() && !block.textValue().isEmpty()) {
            finishReason = "content_filter";
            done = true;
        }
        var candidates = record.path("candidates");
        if (candidates.isArray() && !candidates.isEmpty()) {
            if (done) {
                invalid = true;
                return;
            }
            for (var candidate : candidates) {
                var parts = candidate.path("content").path("parts");
                if (parts.isArray()) {
                    for (var part : parts) {
                        if (part.hasNonNull("functionCall")) sawToolCall = true;
                    }
                }
                var finish = candidate.path("finishReason");
                if (finish.isTextual() && !finish.textValue().isEmpty()) {
                    finishReason =
                            switch (finish.textValue()) {
                                case "STOP" -> sawToolCall ? "tool_calls" : "stop";
                                case "MAX_TOKENS" -> "length";
                                case "SAFETY",
                                        "RECITATION",
                                        "BLOCKLIST",
                                        "PROHIBITED_CONTENT",
                                        "SPII" ->
                                        "content_filter";
                                default -> "other";
                            };
                    done = true;
                }
            }
        }
        var usage = record.path("usageMetadata");
        if (usage.isMissingNode() || usage.isNull()) return;
        if (!usage.isObject()) {
            invalid = true;
            return;
        }
        var promptNode = usage.path("promptTokenCount");
        if (!(promptNode.isMissingNode() || promptNode.isNull())) {
            Long in = counter(promptNode);
            if (in == null) {
                invalid = true;
                return;
            }
            input = in;
        }
        var candNode = usage.path("candidatesTokenCount");
        if (!(candNode.isMissingNode() || candNode.isNull())) {
            Long cand = counter(candNode);
            var thoughtsNode = usage.path("thoughtsTokenCount");
            Long thoughts =
                    thoughtsNode.isMissingNode() || thoughtsNode.isNull()
                            ? 0L
                            : counter(thoughtsNode);
            if (cand == null || thoughts == null) {
                invalid = true;
                return;
            }
            try {
                long out = Math.addExact(cand, thoughts);
                if (output != null && out < output) {
                    invalid = true;
                    return;
                }
                output = out;
            } catch (ArithmeticException overflow) {
                invalid = true;
                return;
            }
        }
        var cachedNode = usage.path("cachedContentTokenCount");
        if (!(cachedNode.isMissingNode() || cachedNode.isNull())) {
            Long cached = counter(cachedNode);
            if (cached == null) {
                invalid = true;
                return;
            }
            cacheRead = cached;
        }
        if (cacheRead != null && input != null && cacheRead > input) invalid = true;
    }

    private static Long counter(JsonNode node) {
        return node.isIntegralNumber() && node.canConvertToLong() && node.longValue() >= 0
                ? node.longValue()
                : null;
    }

    public Usage finish() {
        return new Usage(
                invalid ? null : input,
                invalid ? null : output,
                invalid ? null : cacheRead,
                invalid ? null : cacheWrite,
                done,
                !invalid && line.size() == 0 && data.isEmpty());
    }

    public Observation observation() {
        return new Observation(done, errorKey, finishReason, finish().valid());
    }
}
