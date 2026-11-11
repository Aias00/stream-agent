package org.streamagent.domain.tools;

import com.fasterxml.jackson.core.*;
import com.fasterxml.jackson.databind.*;
import com.networknt.schema.*;

/** No external schema resolution; bounded schemas and input trees. */
public final class ArgumentsValidator {
    private final ObjectMapper json =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private final JsonSchema schema;

    public ArgumentsValidator(JsonNode definition) {
        this(definition, true);
    }

    ArgumentsValidator(JsonNode definition, boolean requireObject) {
        if (definition.toString().length() > 32000
                || requireObject && !definition.path("type").asText().equals("object"))
            throw new IllegalArgumentException("tool schema must be a bounded object");
        if (!definition.findValues("$ref").isEmpty()
                || !definition.findValues("$dynamicRef").isEmpty()
                || !definition.findValues("$recursiveRef").isEmpty())
            throw new IllegalArgumentException("tool schema references are unsupported");
        var schemaId = definition.get("$schema");
        if (schemaId != null
                && !java.util.Set.of(
                                "https://json-schema.org/draft/2020-12/schema",
                                "http://json-schema.org/draft-07/schema#")
                        .contains(schemaId.asText()))
            throw new IllegalArgumentException("unsupported tool schema dialect");
        depth(definition, 0);
        var config = new SchemaValidatorsConfig();
        config.setRegularExpressionFactory(
                pattern -> {
                    var compiled = com.google.re2j.Pattern.compile(pattern);
                    return value -> compiled.matcher(value).find();
                });
        schema =
                JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                        .getSchema(definition, config);
    }

    public JsonNode parse(String arguments) {
        if (arguments == null
                || arguments.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > 16384)
            throw new IllegalArgumentException("tool arguments too large");
        try {
            JsonNode value = json.readTree(arguments);
            if (value == null || !value.isObject())
                throw new IllegalArgumentException("tool arguments must be an object");
            depth(value, 0);
            if (!schema.validate(value).isEmpty())
                throw new IllegalArgumentException("tool argument schema mismatch");
            return value;
        } catch (java.io.IOException ex) {
            throw new IllegalArgumentException("invalid tool argument JSON");
        }
    }

    private static void depth(JsonNode node, int level) {
        if (level > 24) throw new IllegalArgumentException("tool JSON nesting limit");
        if (node.isContainerNode()) for (var child : node) depth(child, level + 1);
    }
}
