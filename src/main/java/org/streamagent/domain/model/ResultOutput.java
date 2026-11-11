package org.streamagent.domain.model;

import com.fasterxml.jackson.databind.JsonNode;

/** Worker-scoped immutable published result contract; never reconstructed from prompt text. */
public final class ResultOutput implements AutoCloseable {
    private static final ThreadLocal<JsonNode> CURRENT = new ThreadLocal<>();

    private ResultOutput(JsonNode schema) {
        if (CURRENT.get() != null) throw new IllegalStateException("nested result contract");
        if (schema != null) CURRENT.set(schema.deepCopy());
    }

    public static ResultOutput open(JsonNode schema) {
        return new ResultOutput(schema);
    }

    public static JsonNode schema() {
        var schema = CURRENT.get();
        return schema == null ? null : schema.deepCopy();
    }

    public void close() {
        CURRENT.remove();
    }
}
