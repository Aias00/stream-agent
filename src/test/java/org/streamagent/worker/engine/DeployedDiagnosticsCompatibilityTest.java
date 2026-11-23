package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.domain.execution.*;

import java.nio.charset.MalformedInputException;
import java.nio.file.*;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/** Runs against each assembled role's classes, as well as canonical sources. */
class DeployedDiagnosticsCompatibilityTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final String id = "550e8400-e29b-41d4-a716-446655440000";

    PiProtocolDiagnostics diagnostics() {
        return new PiProtocolDiagnostics(
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                        () -> {}),
                1024,
                Set.of());
    }

    @Test
    void jsonFailureRetainsOnlyCategoryAndNumericLocation() throws Exception {
        var d = diagnostics();
        d.branch("frame_json");
        try {
            json.readTree("{SECRET-token");
            fail("invalid JSON expected");
        } catch (com.fasterxml.jackson.core.JsonProcessingException failure) {
            d.failure(failure);
        }
        d.persist(root, null, id, "PROTOCOL", "engine_stream");
        String body = Files.readString(root.resolve(id + "-terminal.json"));
        var record = json.readTree(body);
        assertEquals("invalid_json_or_trailing_tokens", record.path("failureCategory").asText());
        assertEquals("JsonProcessingException", record.path("exceptionClass").asText());
        assertTrue(record.path("jsonLine").asLong() > 0);
        assertTrue(record.path("jsonColumn").asLong() > 0);
        assertFalse(body.contains("SECRET"));
    }

    @Test
    void cleanupCannotFreezeTerminalFailureAndUtf8DoesNotLeakMessages() throws Exception {
        var d = diagnostics();
        d.persist(root, null, id, "external_cleanup", "external_cleanup");
        assertFalse(Files.exists(root.resolve(id + "-terminal.json")));
        d.branch("frame_utf8");
        d.failure(new MalformedInputException(1));
        d.persist(root, null, id, "PROTOCOL", "engine_stream");
        var record = json.readTree(root.resolve(id + "-terminal.json").toFile());
        assertEquals("invalid_utf8", record.path("failureCategory").asText());
        assertEquals("CharacterCodingException", record.path("exceptionClass").asText());
        assertEquals(-1, record.path("jsonLine").asLong());
        byte[] first = Files.readAllBytes(root.resolve(id + "-terminal.json"));
        d.persist(root, null, id, "SUCCESS", "engine_stream");
        assertArrayEquals(first, Files.readAllBytes(root.resolve(id + "-terminal.json")));
    }

    @Test
    void failedPersistenceCanRetryWithoutClaimingSuccess() throws Exception {
        var d = diagnostics();
        Path blocked = root.resolve("blocked");
        Files.writeString(blocked, "not a directory");
        d.persist(blocked, null, id, "CANCELLED", "stop");
        Files.delete(blocked);
        d.persist(blocked, null, id, "CANCELLED", "stop");
        var record = json.readTree(blocked.resolve(id + "-terminal.json").toFile());
        assertEquals("cancelled", record.path("failureCategory").asText());
        assertEquals(
                "unknown_see_identity_checked_cleanup_record",
                record.path("cleanupStatus").asText());
    }
}
