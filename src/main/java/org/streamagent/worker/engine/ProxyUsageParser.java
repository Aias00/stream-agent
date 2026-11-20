package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;

/** Bounded SSE side channel. Never retains model text or changes forwarded bytes. */
public final class ProxyUsageParser {
    public record Usage(Long input, Long output, Long cacheRead, boolean done, boolean valid) {}

    public record Observation(boolean done, boolean errorKey, String finishReason, boolean valid) {}

    private final ObjectMapper json;
    private final ByteArrayOutputStream line = new ByteArrayOutputStream();
    private final StringBuilder data = new StringBuilder();
    private Long input, output, cacheRead;
    private boolean done, invalid;
    private boolean errorKey;
    private String finishReason = "missing";

    public ProxyUsageParser(ObjectMapper json) {
        this.json = json;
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
        if (done) {
            invalid = true;
            return;
        }
        if (data.toString().equals("[DONE]")) {
            done = true;
            return;
        }
        var record =
                json.reader()
                        .with(
                                com.fasterxml.jackson.databind.DeserializationFeature
                                        .FAIL_ON_TRAILING_TOKENS)
                        .readTree(data.toString());
        if (record.has("error")) {
            errorKey = true;
            invalid = true;
            return;
        }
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
        cacheRead = cached.isMissingNode() ? null : counter(cached);
        if (input == null
                || output == null
                || !cached.isMissingNode() && cacheRead == null
                || cacheRead != null && cacheRead > input) invalid = true;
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
                done,
                !invalid && line.size() == 0 && data.isEmpty());
    }

    public Observation observation() {
        return new Observation(done, errorKey, finishReason, finish().valid());
    }
}
