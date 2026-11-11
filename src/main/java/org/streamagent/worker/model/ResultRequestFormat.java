package org.streamagent.worker.model;

import com.fasterxml.jackson.databind.JsonNode;

import org.streamagent.domain.model.*;

import java.util.*;

/**
 * Opt-in provider contract. A valid bounded JSON Schema need not belong to the provider's strict
 * subset.
 */
final class ResultRequestFormat {
    static void apply(Map<String, Object> body, ModelSettings settings, boolean finalAnswer) {
        JsonNode schema = ResultOutput.schema();
        if (schema == null || !finalAnswer || settings.getStructuredOutput().equals("prompt"))
            return;
        if (!settings.getProtocol().equals("openai-chat")
                || !settings.getProviderProfile().equals("none"))
            throw new IllegalArgumentException("unsupported structured output protocol");
        if (settings.getStructuredOutput().equals("json_object"))
            body.put("response_format", Map.of("type", "json_object"));
        else {
            requireStrict(schema);
            body.put(
                    "response_format",
                    Map.of(
                            "type",
                            "json_schema",
                            "json_schema",
                            Map.of("name", "agent_result", "strict", true, "schema", schema)));
        }
    }

    private static void requireStrict(JsonNode schema) {
        if (!schema.isObject())
            throw new IllegalArgumentException("unsupported strict result schema");
        var allowed =
                Set.of(
                        "type",
                        "properties",
                        "required",
                        "additionalProperties",
                        "items",
                        "enum",
                        "description",
                        "title");
        schema.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!allowed.contains(k))
                                throw new IllegalArgumentException(
                                        "unsupported strict result schema");
                        });
        String type = schema.path("type").asText();
        if (!Set.of("object", "array", "string", "integer", "number", "boolean").contains(type))
            throw new IllegalArgumentException("unsupported strict result schema");
        if (type.equals("object")) {
            if (!schema.path("properties").isObject()
                    || !schema.path("additionalProperties").isBoolean()
                    || schema.path("additionalProperties").booleanValue())
                throw new IllegalArgumentException("strict result object must be closed");
            var required = new HashSet<String>();
            schema.path("required").forEach(x -> required.add(x.asText()));
            var keys = new HashSet<String>();
            schema.path("properties").fieldNames().forEachRemaining(keys::add);
            if (!required.equals(keys))
                throw new IllegalArgumentException(
                        "strict result object must require every property");
            schema.path("properties").forEach(ResultRequestFormat::requireStrict);
        } else if (type.equals("array")) requireStrict(schema.path("items"));
    }
}
