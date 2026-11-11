package org.streamagent.infrastructure.validation;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.networknt.schema.*;

/** Local, bounded schema dialect. Never resolves remote or recursive references. */
public final class BoundedJsonSchema {
    private static final String DIALECT = "https://json-schema.org/draft/2020-12/schema";
    // The validator bundles the dialect and its vocabulary documents. Permit only
    // classpath loading, then stop before the library's default URI loader.
    private static final JsonSchemaFactory FACTORY =
            JsonSchemaFactory.getInstance(
                    SpecVersion.VersionFlag.V202012,
                    builder ->
                            builder.schemaLoaders(
                                    loaders ->
                                            loaders.values(
                                                    values -> {
                                                        values.clear();
                                                        values.add(
                                                                new com.networknt.schema.resource
                                                                        .ClasspathSchemaLoader());
                                                        values.add(
                                                                com.networknt.schema.resource
                                                                        .DisallowSchemaLoader
                                                                        .getInstance());
                                                    })));
    private static final JsonSchema META_SCHEMA =
            FACTORY.getSchema(SchemaLocation.of(DIALECT), configuration());
    private static final ObjectMapper JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(24)
                                                    .maxStringLength(65536)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JsonSchema schema;
    private final JsonNode definition;

    public BoundedJsonSchema(JsonNode definition) {
        if (definition == null
                || !definition.isObject()
                || !definition.path("type").asText().equals("object")
                || definition.toString().length() > 16000)
            throw new IllegalArgumentException("bounded object schema required");
        if (!definition.findValues("$ref").isEmpty()
                || !definition.findValues("$dynamicRef").isEmpty()
                || !definition.findValues("$recursiveRef").isEmpty())
            throw new IllegalArgumentException("schema references unsupported");
        if (definition.has("$schema") && !definition.path("$schema").asText().equals(DIALECT))
            throw new IllegalArgumentException("unsupported schema dialect");
        depth(definition, 0);
        this.definition = definition.deepCopy();
        try {
            if (!META_SCHEMA.validate(definition).isEmpty())
                throw new IllegalArgumentException("invalid JSON schema");
            schema = FACTORY.getSchema(definition, configuration());
            // Some nested validators initialize lazily. Reject invalid RE2 patterns
            // at publication rather than on the first business task.
            schema.initializeValidators();
        } catch (JsonSchemaException | com.google.re2j.PatternSyntaxException invalid) {
            throw new IllegalArgumentException("invalid JSON schema");
        }
    }

    private static SchemaValidatorsConfig configuration() {
        var config = new SchemaValidatorsConfig();
        config.setRegularExpressionFactory(
                pattern -> {
                    var compiled = com.google.re2j.Pattern.compile(pattern);
                    return value -> compiled.matcher(value).find();
                });
        return config;
    }

    public JsonNode parse(String text, int maxBytes) {
        var value = parseObject(text, maxBytes);
        if (!schema.validate(value).isEmpty())
            throw new IllegalArgumentException("schema mismatch");
        return value;
    }

    /**
     * Finite keyword counts only: never export provider values or untrusted JSON property names.
     */
    public java.util.Map<String, Long> violations(String text, int maxBytes) {
        final JsonNode value;
        try {
            value = parseObject(text, maxBytes);
        } catch (IllegalArgumentException invalid) {
            return java.util.Map.of("invalid_json", 1L);
        }
        var counts = new java.util.TreeMap<String, Long>();
        var allowed =
                java.util.Set.of(
                        "type",
                        "required",
                        "additionalProperties",
                        "enum",
                        "minLength",
                        "maxLength",
                        "minItems",
                        "maxItems",
                        "minimum",
                        "maximum",
                        "pattern",
                        "anyOf",
                        "oneOf",
                        "allOf");
        for (var error : schema.validate(value)) {
            String keyword = allowed.contains(error.getType()) ? error.getType() : "other";
            String key = safePath(error.getInstanceLocation()) + ":" + keyword;
            if (!counts.containsKey(key) && counts.size() >= 32) key = "$:additional_violations";
            counts.merge(key, 1L, Long::sum);
        }
        return java.util.Map.copyOf(counts);
    }

    private String safePath(com.networknt.schema.JsonNodePath location) {
        var current = definition;
        var path = new StringBuilder("$");
        for (int i = 0; i < location.getNameCount() && i < 24; i++) {
            Object element = location.getElement(i);
            if (element instanceof Number number && current.path("type").asText().equals("array")) {
                path.append("[").append(number.intValue()).append("]");
                current = current.path("items");
            } else if (element instanceof String name
                    && name.matches("[A-Za-z_][A-Za-z0-9_]{0,63}")
                    && current.path("properties").has(name)) {
                path.append('.').append(name);
                current = current.path("properties").get(name);
            } else break;
            if (path.length() > 256) return "$";
        }
        return path.toString();
    }

    /** Bound untrusted input before canonicalization, independently of capability availability. */
    public static JsonNode parseObject(String text, int maxBytes) {
        if (text == null
                || text.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > maxBytes)
            throw new IllegalArgumentException("JSON size exceeded");
        try {
            var value = JSON.readTree(text);
            if (value == null || !value.isObject())
                throw new IllegalArgumentException("object required");
            depth(value, 0);
            return value;
        } catch (java.io.IOException invalid) {
            throw new IllegalArgumentException("invalid JSON");
        }
    }

    private static void depth(JsonNode node, int level) {
        if (level > 24) throw new IllegalArgumentException("JSON depth exceeded");
        for (var child : node) depth(child, level + 1);
    }
}
