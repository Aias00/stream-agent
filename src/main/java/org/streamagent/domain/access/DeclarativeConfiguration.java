package org.streamagent.domain.access;

import com.fasterxml.jackson.core.JsonFactory;
import com.fasterxml.jackson.core.StreamReadConstraints;
import com.fasterxml.jackson.core.StreamReadFeature;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;

/** Private, bounded parser for deployment declarations; never include file content in errors. */
final class DeclarativeConfiguration {
    static final int MAX_BYTES = 256 * 1024;
    private static final ObjectMapper JSON =
            new ObjectMapper(
                            JsonFactory.builder()
                                    .enable(StreamReadFeature.STRICT_DUPLICATE_DETECTION)
                                    .streamReadConstraints(
                                            StreamReadConstraints.builder()
                                                    .maxNestingDepth(32)
                                                    .build())
                                    .build())
                    .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);

    private DeclarativeConfiguration() {}

    /** Only the empty path disables loading. A configured file must contain 1..128 records. */
    static JsonNode records(String file, String field) {
        if (file == null) throw invalid();
        if (file.isEmpty()) return JSON.createArrayNode();
        try {
            var path = Path.of(file);
            if (!path.isAbsolute() || !Files.isRegularFile(path) || Files.size(path) > MAX_BYTES)
                throw invalid();
            byte[] bytes;
            try (var input = Files.newInputStream(path)) {
                // Also bound reads if the file grows after the size check.
                bytes = input.readNBytes(MAX_BYTES + 1);
            }
            if (bytes.length > MAX_BYTES) throw invalid();
            var root = JSON.readTree(bytes);
            fields(root, Set.of("schema_version", field), Set.of("schema_version", field));
            if (integer(root, "schema_version") != 1) throw invalid();
            var records = root.get(field);
            if (!records.isArray() || records.isEmpty() || records.size() > 128) throw invalid();
            return records;
        } catch (IOException | InvalidPathException | SecurityException invalid) {
            // Jackson errors can quote secrets, including forbidden plaintext credential fields.
            throw invalid();
        }
    }

    static void fields(JsonNode value, Set<String> allowed, Set<String> required) {
        if (value == null || !value.isObject()) throw invalid();
        value.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!allowed.contains(name)) throw invalid();
                        });
        for (var name : required) if (!value.has(name)) throw invalid();
    }

    static String text(JsonNode value, String field) {
        var child = value.get(field);
        if (child == null || !child.isTextual()) throw invalid();
        return child.textValue();
    }

    static long integer(JsonNode value, String field) {
        var child = value.get(field);
        if (child == null || !child.isIntegralNumber() || !child.canConvertToLong())
            throw invalid();
        return child.longValue();
    }

    static boolean bool(JsonNode value, String field) {
        var child = value.get(field);
        if (child == null || !child.isBoolean()) throw invalid();
        return child.booleanValue();
    }

    static Set<String> strings(JsonNode value, String field, String pattern, int maximum) {
        var child = value.get(field);
        if (child == null || !child.isArray() || child.size() > maximum) throw invalid();
        var result = new HashSet<String>();
        for (var entry : child) {
            if (!entry.isTextual()
                    || !entry.textValue().matches(pattern)
                    || !result.add(entry.textValue())) throw invalid();
        }
        return Set.copyOf(result);
    }

    static IllegalArgumentException invalid() {
        return new IllegalArgumentException("invalid declarative deployment configuration");
    }
}
