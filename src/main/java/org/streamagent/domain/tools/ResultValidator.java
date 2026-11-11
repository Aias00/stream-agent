package org.streamagent.domain.tools;

import com.fasterxml.jackson.databind.*;
import com.networknt.schema.*;

/** Tool results are bounded JSON data; schema validation is independent of input validation. */
public final class ResultValidator {
    private final JsonSchema schema;
    private final JsonNode definition;

    public ResultValidator(JsonNode definition) {
        this.definition = definition.deepCopy();
        // Reuse strict local-only schema checks, including bounded depth and RE2 expressions.
        new ArgumentsValidator(this.definition, false);
        var config = new SchemaValidatorsConfig();
        config.setRegularExpressionFactory(
                pattern -> {
                    var compiled = com.google.re2j.Pattern.compile(pattern);
                    return value -> compiled.matcher(value).find();
                });
        schema =
                JsonSchemaFactory.getInstance(SpecVersion.VersionFlag.V202012)
                        .getSchema(this.definition, config);
    }

    public JsonNode definition() {
        return definition.deepCopy();
    }

    public JsonNode validate(Object value, ObjectMapper json, int limit) {
        try {
            String encoded = json.writeValueAsString(value);
            if (encoded.getBytes(java.nio.charset.StandardCharsets.UTF_8).length > limit * 4L)
                throw new IllegalArgumentException("tool result byte limit");
            JsonNode node = json.readTree(encoded);
            depth(node, 0);
            if (!schema.validate(node).isEmpty())
                throw new IllegalArgumentException("tool result schema mismatch");
            return node;
        } catch (java.io.IOException ex) {
            throw new IllegalArgumentException("tool result is not valid JSON");
        }
    }

    public static void depth(JsonNode node, int level) {
        if (node == null
                || level > 24
                || node.isFloatingPointNumber() && !Double.isFinite(node.doubleValue()))
            throw new IllegalArgumentException("invalid tool result tree");
        if (node.isContainerNode()) for (var child : node) depth(child, level + 1);
    }
}
