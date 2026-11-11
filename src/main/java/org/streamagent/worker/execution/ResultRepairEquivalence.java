package org.streamagent.worker.execution;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.core.json.JsonReadFeature;
import com.fasterxml.jackson.databind.*;

/**
 * Permissive syntax reading is NOT result acceptance. Repairs cannot replace or invent declared
 * facts.
 */
final class ResultRepairEquivalence {
    /** Apply only changes already permitted by the published contract; never coerce values. */
    static JsonNode project(JsonNode value, JsonNode schema) {
        if (value == null) return null;
        int remaining =
                65536 - value.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
        if (remaining < 0) return null;
        try {
            return project(value, schema, new int[] {remaining});
        } catch (IllegalArgumentException limited) {
            return null;
        }
    }

    private static JsonNode project(JsonNode value, JsonNode schema, int[] remaining) {
        var copy = value.deepCopy();
        if (copy.isObject()) {
            var object = (com.fasterxml.jackson.databind.node.ObjectNode) copy;
            var properties = schema.path("properties");
            var names = new java.util.ArrayList<String>();
            object.fieldNames().forEachRemaining(names::add);
            for (String key : names) {
                if (!properties.has(key)
                        && schema.path("additionalProperties").isBoolean()
                        && !schema.path("additionalProperties").booleanValue()) object.remove(key);
                else
                    object.set(
                            key,
                            project(
                                    object.get(key),
                                    properties.has(key)
                                            ? properties.get(key)
                                            : schema.path("additionalProperties"),
                                    remaining));
            }
            for (var required : schema.path("required")) {
                String key = required.asText();
                var property = properties.path(key);
                if (!object.has(key) && property.has("default")) {
                    remaining[0] -=
                            property.get("default").toString().length() + key.length() * 6 + 4;
                    if (remaining[0] < 0)
                        throw new IllegalArgumentException("projection size exceeded");
                    object.set(key, property.get("default").deepCopy());
                }
            }
        } else if (copy.isArray()) {
            var array = (com.fasterxml.jackson.databind.node.ArrayNode) copy;
            for (int i = 0; i < array.size(); i++)
                array.set(i, project(array.get(i), schema.path("items"), remaining));
        }
        return copy;
    }

    /** Missing required facts without explicit defaults cannot be invented by a model. */
    static boolean missingFacts(JsonNode value, JsonNode schema) {
        // Composition can provide defaults in another branch; leave those cases to validation.
        for (String keyword :
                java.util.List.of("allOf", "anyOf", "oneOf", "if", "then", "else", "not"))
            if (schema.has(keyword)) return false;
        if (value.isObject()) {
            var properties = schema.path("properties");
            for (var required : schema.path("required"))
                if (!value.has(required.asText())
                        && !properties.path(required.asText()).has("default")) return true;
            var fields = value.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                if (properties.has(field.getKey())
                        && missingFacts(field.getValue(), properties.get(field.getKey())))
                    return true;
            }
        } else if (value.isArray())
            for (var item : value) if (missingFacts(item, schema.path("items"))) return true;
        return false;
    }

    /** String length cannot change while preserving an existing declared value exactly. */
    static boolean valueConstraint(JsonNode value, JsonNode schema) {
        if (value == null) return false;
        if (value.isTextual()) {
            String text = value.textValue();
            int length = text.codePointCount(0, text.length());
            if (schema.path("maxLength").isIntegralNumber()
                    && schema.path("maxLength").canConvertToInt()
                    && length > schema.path("maxLength").intValue()) return true;
            if (schema.path("minLength").isIntegralNumber()
                    && schema.path("minLength").canConvertToInt()
                    && length < schema.path("minLength").intValue()) return true;
        }
        if (value.isObject()) {
            var fields = value.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                var properties = schema.path("properties");
                var child =
                        properties.has(field.getKey())
                                ? properties.get(field.getKey())
                                : schema.path("additionalProperties");
                if (child.isObject() && valueConstraint(field.getValue(), child)) return true;
            }
        } else if (value.isArray())
            for (var item : value) if (valueConstraint(item, schema.path("items"))) return true;
        for (var conjunct : schema.path("allOf")) if (valueConstraint(value, conjunct)) return true;
        return false;
    }

    private static final ObjectReader READER =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .enable(
                                            JsonReadFeature.ALLOW_TRAILING_COMMA,
                                            JsonReadFeature.ALLOW_SINGLE_QUOTES,
                                            JsonReadFeature.ALLOW_UNQUOTED_FIELD_NAMES)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(32)
                                                    .maxStringLength(65536)
                                                    .build())
                                    .build())
                    .readerFor(JsonNode.class)
                    .with(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    /**
     * Only one complete outer object is eligible; nested objects are never independent candidates.
     */
    static JsonNode uniqueObject(String text) {
        if (text == null || text.length() > 65536) return null;
        JsonNode found = null;
        int starts = 0;
        for (int i = 0; i < text.length(); i++) {
            if (text.charAt(i) != '{') continue;
            if (++starts > 32) return null;
            int start = i, depth = 0;
            boolean quoted = false, escaped = false;
            int end = -1;
            for (; i < text.length(); i++) {
                char c = text.charAt(i);
                if (quoted) {
                    if (escaped) escaped = false;
                    else if (c == '\\') escaped = true;
                    else if (c == '"') quoted = false;
                    continue;
                }
                if (c == '"') {
                    quoted = true;
                    continue;
                }
                if (c == '{') depth++;
                else if (c == '}' && --depth == 0) {
                    end = i + 1;
                    break;
                }
            }
            if (end < 0) return null;
            JsonNode value = read(text.substring(start, end));
            if (value == null || found != null) return null;
            found = value;
        }
        return found;
    }

    static JsonNode read(String candidate) {
        try {
            if (candidate == null
                    || candidate.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 65536)
                return null;
            JsonNode value = READER.readValue(candidate);
            return value != null && value.isObject() ? value : null;
        } catch (Exception invalid) {
            return null;
        }
    }

    static boolean preserves(JsonNode before, JsonNode after, JsonNode schema) {
        if (before == null || after == null) return false;
        if (before.isObject() && after.isObject()) {
            var properties = schema.path("properties");
            var fields = before.fields();
            while (fields.hasNext()) {
                var field = fields.next();
                String key = field.getKey();
                if (!properties.has(key)
                        && schema.path("additionalProperties").isBoolean()
                        && !schema.path("additionalProperties").booleanValue()) continue;
                JsonNode child =
                        properties.has(key)
                                ? properties.get(key)
                                : schema.path("additionalProperties");
                if (!after.has(key) || !preserves(field.getValue(), after.get(key), child))
                    return false;
            }
            var added = after.fields();
            while (added.hasNext()) {
                var field = added.next();
                if (!before.has(field.getKey())
                        && !field.getValue().equals(properties.path(field.getKey()).get("default")))
                    return false;
            }
            return true;
        }
        if (before.isArray() && after.isArray()) {
            if (before.size() != after.size()) return false;
            for (int i = 0; i < before.size(); i++)
                if (!preserves(before.get(i), after.get(i), schema.path("items"))) return false;
            return true;
        }
        return before.equals(after);
    }
}
