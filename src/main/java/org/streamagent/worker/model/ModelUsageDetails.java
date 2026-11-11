package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.*;

/** Per-call usage accumulator. Retains known counters, never text or provider payloads. */
final class ModelUsageDetails {
    private JsonNode read = MissingNode.getInstance(), write = MissingNode.getInstance();

    JsonNode merge(JsonNode usage) {
        JsonNode latest = usage.path("prompt_tokens_details").path("cached_tokens");
        if (latest.isMissingNode())
            latest = usage.path("input_tokens_details").path("cached_tokens");
        if (latest.isMissingNode()) latest = usage.path("prompt_cache_hit_tokens");
        if (latest.isMissingNode()) latest = usage.path("cache_read_input_tokens");
        if (!latest.isMissingNode()) read = counter(latest);
        latest = usage.path("cache_write_input_tokens");
        if (!latest.isMissingNode()) write = counter(latest);
        var result = JsonNodeFactory.instance.objectNode();
        result.set("prompt_tokens", usage.path("prompt_tokens"));
        result.set("completion_tokens", usage.path("completion_tokens"));
        if (!read.isMissingNode())
            result.set(
                    "prompt_tokens_details",
                    JsonNodeFactory.instance.objectNode().set("cached_tokens", read));
        if (!write.isMissingNode()) result.set("cache_write_input_tokens", write);
        return result;
    }

    // Explicit malformed counters invalidate accounting rather than reviving older valid data.
    private static JsonNode counter(JsonNode value) {
        return value.isIntegralNumber() && value.canConvertToLong() && value.longValue() >= 0
                ? LongNode.valueOf(value.longValue())
                : NullNode.getInstance();
    }
}
