package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.tools.ArgumentsValidator;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.worker.tools.Calculator;
import org.streamagent.worker.tools.DockerSandbox;
import org.streamagent.worker.tools.SandboxSettings;
import org.streamagent.worker.tools.ToolRegistry;

class ToolValidationTest {
    final ObjectMapper json = new ObjectMapper();

    @Test
    void clockReturnsReadableTimesFromOneDatabaseInstant() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var settings =
                    new ToolSettings(
                            true,
                            false,
                            java.util.List.of("clock_now"),
                            8,
                            3,
                            20000,
                            8000,
                            24000,
                            "");
            var registry = new ToolRegistry(settings, f.store, null, null, json);
            var clock = registry.snapshot().get("clock_now");
            long before = f.store.now();
            var result =
                    clock.resultValidator()
                            .validate(
                                    clock.invoker().invoke(null, json.createObjectNode()),
                                    json,
                                    8000);
            long epoch = result.path("epoch_ms").asLong();
            assertTrue(epoch >= before && epoch <= f.store.now());
            var instant = java.time.Instant.ofEpochMilli(epoch);
            assertEquals(instant, java.time.Instant.parse(result.path("utc_time").asText()));
            assertEquals(
                    instant,
                    java.time.OffsetDateTime.parse(result.path("server_time").asText())
                            .toInstant());
            assertEquals(
                    java.time.ZoneId.systemDefault().getId(),
                    result.path("server_timezone").asText());
            assertFalse(clock.writes());
        }
    }

    @Test
    void rejectsReferencesDuplicateFieldsAndExcessiveNesting() throws Exception {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new ArgumentsValidator(
                                json.readTree(
                                        "{\"type\":\"object\",\"properties\":{\"x\":{\"$ref\":\"https://invalid.example/schema\"}}}")));
        var validator = new ArgumentsValidator(json.readTree("{\"type\":\"object\"}"));
        assertThrows(IllegalArgumentException.class, () -> validator.parse("{\"x\":1,\"x\":2}"));
        assertThrows(
                IllegalArgumentException.class,
                () -> validator.parse("{\"x\":" + "[".repeat(30) + "0" + "]".repeat(30) + "}"));
        var pattern =
                new ArgumentsValidator(
                        json.readTree(
                                "{\"type\":\"object\",\"properties\":{\"value\":{\"type\":\"string\",\"pattern\":\"^(a+)+$\"}}}"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        pattern.parse(
                                json.writeValueAsString(
                                        java.util.Map.of("value", "a".repeat(10000) + "!"))));
    }

    @Test
    void arithmeticHasNoCodeEvaluationPath() {
        assertEquals("42", Calculator.calculate("6 * (5 + 2)"));
        assertEquals("0.5", Calculator.calculate("1 / 2"));
        assertThrows(
                IllegalArgumentException.class, () -> Calculator.calculate("__import__('os')"));
        assertThrows(IllegalArgumentException.class, () -> Calculator.calculate("2; rm -rf /"));
        assertThrows(ArithmeticException.class, () -> Calculator.calculate("1 / 0"));
        var disabled =
                new DockerSandbox(
                        new SandboxSettings(
                                false, "does-not-exist", "python:3.12-alpine", "", 1000, 1024, 1));
        var failure = assertThrows(ToolFailure.class, () -> disabled.execute("print(42)", null));
        assertEquals("sandbox_disabled", failure.code());
    }
}
