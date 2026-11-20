package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;

class PiQualificationFailureTest {
    @Test
    void resultEvidenceDistinguishesTruncationAndSchemaMismatchWithoutRetainingBodies() throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var schema = json.readTree("""
                {"type":"object","properties":{"answer":{"type":"string"}},
                 "required":["answer"],"additionalProperties":false}
                """);
        String burst = "{\"answer\":\"" + "x".repeat(2048) + "\"}";
        var correct = new PiQualificationFailure("burst", "private-task", "COMPLETED", "FAILED", "error")
                .result(burst, schema).resultObservation();
        assertEquals(true, correct.get("matches_fixture_burst"));
        assertEquals(true, correct.get("matches_result_schema"));
        assertEquals(2048, correct.get("answer_characters"));
        assertEquals(true, correct.get("answer_all_fixture_x"));
        var incomplete = new PiQualificationFailure("burst", "private-task", "COMPLETED", "FAILED", "error")
                .result(burst.substring(0, burst.length() - 1), schema).resultObservation();
        assertEquals(false, incomplete.get("ends_with_object"));
        assertEquals(false, incomplete.get("valid_json_object"));
        assertEquals(false, incomplete.get("matches_result_schema"));
        assertNotEquals(correct.get("output_sha256"), incomplete.get("output_sha256"));
        var invalid = new PiQualificationFailure("burst", "private-task", "COMPLETED", "FAILED", "error")
                .result("{\"private-key\":\"private-body\"}", schema).resultObservation();
        assertEquals(true, invalid.get("valid_json_object"));
        assertEquals(false, invalid.get("matches_result_schema"));
        assertFalse(invalid.toString().contains("private"));
        assertFalse(invalid.toString().contains("answer\""));
        assertEquals(13, invalid.size());
        assertThrows(UnsupportedOperationException.class, () -> invalid.put("body", "private"));
        var missing = new PiQualificationFailure("burst", "private-task", "COMPLETED", "FAILED", "error")
                .result(null, schema).resultObservation();
        assertEquals(false, missing.get("output_present"));
        assertEquals(0, missing.get("output_characters"));
    }

    @Test
    void terminalEvidenceRetainsOnlyHashesEvenForUntrustedErrorFields() {
        var failure = new PiQualificationFailure(
                "burst", "private-task", "COMPLETED", "FAILED", "private-upstream-body");
        assertEquals(5, failure.observation().size());
        assertTrue(failure.observation().values().stream().allMatch(v -> v.matches("[a-f0-9]{64}")));
        assertFalse(failure.toString().contains("private"));
        assertFalse(failure.observation().toString().contains("private"));
        assertNotEquals(failure.observation().get("expected_status_sha256"),
                failure.observation().get("observed_status_sha256"));
        assertEquals(new PiQualificationFailure("burst", "private-task", "COMPLETED", "FAILED",
                "private-upstream-body").observation(), failure.observation());
        assertThrows(UnsupportedOperationException.class,
                () -> failure.observation().put("body", "private-upstream-body"));
        var correlated = new PiQualificationFailure("burst", "private-task", "COMPLETED", "FAILED",
                "private-upstream-body", "private-run");
        assertEquals(6, correlated.observation().size());
        assertEquals(64, correlated.observation().get("run_sha256").length());
        assertFalse(correlated.observation().toString().contains("private"));
    }
}
