package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.context.TextTerms;

import java.util.*;

/**
 * Ordered, immutable processor references. Stored in the Agent definition and frozen into published
 * capabilities.
 */
public record ProcessorPlan(List<Binding> bindings) {
    private static final ObjectMapper JSON = new ObjectMapper();

    public enum Kind {
        CONTEXT,
        MODEL,
        TOOL_POLICY,
        RESULT
    }

    public record Binding(Kind kind, String id, String version, JsonNode config) {
        public Binding {
            if (kind == null
                    || id == null
                    || !id.matches("[a-z][a-z0-9_.-]{0,63}")
                    || version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}")
                    || config == null
                    || !config.isObject()
                    || config.toString().length() > 8192)
                throw new IllegalArgumentException("invalid processor binding");
            depth(config, 0);
            config = config.deepCopy();
        }

        @Override
        public JsonNode config() {
            return config.deepCopy();
        }

        public String key() {
            return id + "@" + version;
        }

        public String configHash() {
            return TextTerms.hash(canonical(config).toString());
        }
    }

    public ProcessorPlan {
        if (bindings == null
                || bindings.isEmpty()
                || bindings.size() > 16
                || bindings.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("processor plan requires 1 to 16 bindings");
        var keys = new HashSet<String>();
        for (var binding : bindings)
            if (!keys.add(binding.key()))
                throw new IllegalArgumentException("duplicate processor binding");
        if (bindings.stream().mapToInt(b -> b.config().toString().length()).sum() > 24000)
            throw new IllegalArgumentException("processor configuration budget exceeded");
        bindings = List.copyOf(bindings);
    }

    public String fingerprint() {
        return TextTerms.hash(canonical(JSON.valueToTree(this)).toString());
    }

    public List<Map<String, Object>> provenance() {
        var result = new ArrayList<Map<String, Object>>();
        for (int i = 0; i < bindings.size(); i++) {
            var b = bindings.get(i);
            result.add(
                    Map.of(
                            "order",
                            i,
                            "kind",
                            b.kind().name(),
                            "id",
                            b.id(),
                            "version",
                            b.version(),
                            "config_sha256",
                            b.configHash()));
        }
        return List.copyOf(result);
    }

    private static void depth(JsonNode value, int depth) {
        if (depth > 8)
            throw new IllegalArgumentException("processor configuration nesting exceeded");
        if (value.isContainerNode()) for (var child : value) depth(child, depth + 1);
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var sorted = JSON.createObjectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (var name : names) sorted.set(name, canonical(value.get(name)));
            return sorted;
        }
        if (value.isArray()) {
            var array = JSON.createArrayNode();
            for (var child : value) array.add(canonical(child));
            return array;
        }
        return value.deepCopy();
    }
}
