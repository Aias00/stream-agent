package org.streamagent.domain.execution;

import com.fasterxml.jackson.databind.JsonNode;

import java.util.*;

/**
 * Read-only publication contract. Validation must never call models, tools or processors' execution
 * hooks.
 */
public record ProcessorPublication(
        JsonNode resultSchema, Set<String> toolNames, AgentRuntime.Descriptor runtime) {
    public ProcessorPublication {
        Objects.requireNonNull(resultSchema);
        Objects.requireNonNull(toolNames);
        Objects.requireNonNull(runtime);
        if (!resultSchema.isObject() || !"object".equals(resultSchema.path("type").asText()))
            throw new IllegalArgumentException("object result contract required");
        resultSchema = resultSchema.deepCopy();
        toolNames = Set.copyOf(toolNames);
    }

    @Override
    public JsonNode resultSchema() {
        return resultSchema.deepCopy();
    }

    public void requireRuntime() {
        var capabilities = runtime.capabilities();
        if (!capabilities.structuredResult()
                || !capabilities.cancellation()
                || !toolNames.isEmpty() && !capabilities.toolCalling())
            throw new IllegalArgumentException(
                    "runtime cannot implement the published execution contract");
    }

    /**
     * Reject only contradictions we can prove, rather than treating a schema as a complete static
     * type system.
     */
    public boolean forbidsNonNullResultField(String field) {
        return forbids(resultSchema, field);
    }

    private static boolean forbids(JsonNode schema, String field) {
        if (schema.isBoolean()) return !schema.booleanValue();
        if (!schema.isObject()) return false;
        var property = schema.path("properties").get(field);
        boolean declared = property != null;
        if (declared && forbidsNonNull(property)) return true;
        var patterns = schema.path("patternProperties").fields();
        boolean matched = false;
        while (patterns.hasNext()) {
            var entry = patterns.next();
            if (com.google.re2j.Pattern.compile(entry.getKey()).matcher(field).find()) {
                matched = true;
                if (forbidsNonNull(entry.getValue())) return true;
            }
        }
        var additional = schema.get("additionalProperties");
        if (!declared && !matched && additional != null && forbidsNonNull(additional)) return true;
        var all = schema.get("allOf");
        if (all != null && all.isArray())
            for (var clause : all) if (forbids(clause, field)) return true;
        return false;
    }

    private static boolean forbidsNonNull(JsonNode schema) {
        if (schema.isBoolean()) return !schema.booleanValue();
        if (!schema.isObject()) return false;
        if (schema.has("const") && schema.get("const").isNull()) return true;
        if (schema.has("enum") && schema.get("enum").isArray()) {
            boolean possible = false;
            for (var choice : schema.get("enum")) if (!choice.isNull()) possible = true;
            if (!possible) return true;
        }
        var type = schema.get("type");
        if (type != null) {
            if (type.isTextual() && type.textValue().equals("null")) return true;
            if (type.isArray()) {
                boolean possible = false;
                for (var choice : type) if (!choice.asText().equals("null")) possible = true;
                if (!possible) return true;
            }
        }
        var all = schema.get("allOf");
        if (all != null && all.isArray())
            for (var clause : all) if (forbidsNonNull(clause)) return true;
        return false;
    }
}
