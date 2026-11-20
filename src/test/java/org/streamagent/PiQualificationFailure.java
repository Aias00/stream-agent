package org.streamagent;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.Map;

/** Test-only terminal-state evidence. Never retain the API body or an untrusted error string. */
final class PiQualificationFailure extends IllegalStateException {
    private final Map<String, String> observation;
    private Map<String, Object> resultObservation = Map.of();

    PiQualificationFailure(
            String checkpoint, String task, String expected, String observed, String errorCode) {
        this(checkpoint, task, expected, observed, errorCode, null);
    }

    PiQualificationFailure(
            String checkpoint, String task, String expected, String observed, String errorCode,
            String run) {
        super("unexpected qualification task state");
        var values = new java.util.HashMap<>(Map.of(
                "checkpoint_sha256", hash(checkpoint),
                "task_sha256", hash(task),
                "expected_status_sha256", hash(expected),
                "observed_status_sha256", hash(observed),
                "error_code_sha256", hash(errorCode)));
        if (run != null) values.put("run_sha256", hash(run));
        observation = Map.copyOf(values);
    }

    Map<String, String> observation() {
        return observation;
    }

    PiQualificationFailure result(String output, com.fasterxml.jackson.databind.JsonNode schema) {
        // Only the disposable fixture's final answer is inspected, never model events,
        // hidden reasoning, request bodies or production data. Retain no source text.
        var values = new java.util.LinkedHashMap<String, Object>();
        values.put("output_present", output != null);
        values.put("schema_sha256", hash(schema.toString()));
        values.put("output_characters", output == null ? 0 : output.length());
        values.put("output_utf8_bytes", output == null ? 0 : output.getBytes(StandardCharsets.UTF_8).length);
        values.put("output_sha256", hash(output == null ? "" : output));
        values.put("matches_fixture_burst", ("{\"answer\":\"" + "x".repeat(2048) + "\"}").equals(output));
        values.put("matches_fixture_normal", "{\"answer\":\"http pi ok\"}".equals(output));
        values.put("starts_with_object", output != null && output.stripLeading().startsWith("{"));
        values.put("ends_with_object", output != null && output.stripTrailing().endsWith("}"));
        boolean object = false, valid = false;
        int answerCharacters = 0;
        boolean answerAllX = false;
        try {
            var value = org.streamagent.infrastructure.validation.BoundedJsonSchema.parseObject(output, 65536);
            object = true;
            if (value.path("answer").isTextual()) {
                String answer = value.path("answer").asText();
                answerCharacters = answer.length();
                answerAllX = !answer.isEmpty() && answer.chars().allMatch(c -> c == 'x');
            }
            new org.streamagent.infrastructure.validation.BoundedJsonSchema(schema).parse(output, 65536);
            valid = true;
        } catch (IllegalArgumentException invalid) {
            // No exception messages, parse excerpts, JSON keys or values escape.
        }
        values.put("valid_json_object", object);
        values.put("matches_result_schema", valid);
        values.put("answer_characters", answerCharacters);
        values.put("answer_all_fixture_x", answerAllX);
        resultObservation = Map.copyOf(values);
        return this;
    }

    Map<String, Object> resultObservation() {
        return resultObservation;
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException("SHA-256 unavailable");
        }
    }
}
