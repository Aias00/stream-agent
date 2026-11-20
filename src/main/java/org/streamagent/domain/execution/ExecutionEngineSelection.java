package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.util.ArrayDeque;

/** A versioned deployment reference, never a command, provider URL or credential. */
public record ExecutionEngineSelection(String id, String version, JsonNode config) {
    public ExecutionEngineSelection {
        if (id == null
                || !id.matches("[a-z][a-z0-9_.-]{0,63}")
                || version == null
                || !version.matches("[A-Za-z0-9_.-]{1,32}"))
            throw new IllegalArgumentException("invalid execution engine reference");
        config = config == null ? JsonNodeFactory.instance.objectNode() : config;
        if (!config.isObject())
            throw new IllegalArgumentException("engine config must be an object");
        record Entry(JsonNode node, int depth) {}
        var queue = new ArrayDeque<Entry>();
        queue.add(new Entry(config, 0));
        int nodes = 0;
        while (!queue.isEmpty()) {
            var next = queue.removeFirst();
            if (++nodes > 1024
                    || next.depth() > 16
                    || next.node().isPojo()
                    || next.node().isBinary())
                throw new IllegalArgumentException("engine config exceeds structural limits");
            next.node()
                    .elements()
                    .forEachRemaining(child -> queue.add(new Entry(child, next.depth() + 1)));
        }
        if (config.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 16384)
            throw new IllegalArgumentException("engine config exceeds byte limit");
        config = config.deepCopy();
        if (id.equals("native") && (!version.equals("1") || !config.isEmpty()))
            throw new IllegalArgumentException("native engine has no private configuration");
    }

    @Override
    public JsonNode config() {
        return config.deepCopy();
    }

    public boolean external() {
        return !id.equals("native");
    }

    public String key() {
        return id + "@" + version;
    }
}
