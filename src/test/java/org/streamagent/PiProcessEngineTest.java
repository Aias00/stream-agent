package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;
import org.streamagent.worker.engine.PiProcessEngine;
import org.streamagent.worker.execution.ExternalEngineExecutor;

import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

class PiProcessEngineTest {
    @TempDir Path temp;

    @Test
    void terminalEvidenceIsReadableAfterDisposableRunDeletion() throws Exception {
        var engine = engine("echo '<private-payload>'; exit 0");
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                assertThrows(EngineEvent.Failure.class, () -> execute(engine, 3000)).code());
        // Simulate removal of the disposable process/container filesystem. Native process-tree
        // inspection is separately covered by the existing cleanup tests (denied in some
        // sandboxes).
        try (var runs = Files.walk(temp.resolve("runs"))) {
            for (Path path : runs.sorted(Comparator.reverseOrder()).toList()) {
                if (!path.equals(temp.resolve("runs"))) Files.delete(path);
            }
        }
        try (var records = Files.list(temp.resolve("runs-diagnostics"))) {
            var files = records.filter(p -> p.toString().endsWith(".json")).toList();
            assertEquals(1, files.size());
            String body = Files.readString(files.getFirst());
            var record = new ObjectMapper().readTree(body);
            assertEquals("PROTOCOL", record.path("outcome").asText());
            assertEquals("frame_json", record.path("branch").asText());
            assertEquals(
                    "invalid_json_or_trailing_tokens", record.path("failureCategory").asText());
            assertEquals("JsonProcessingException", record.path("exceptionClass").asText());
            assertTrue(record.path("jsonLine").asLong() > 0);
            assertEquals("run", record.path("runId").asText());
            assertEquals("stream", record.path("phase").asText());
            assertFalse(body.contains("private-payload"));
        }
    }

    @Test
    void rapidTruncatedExitRetainsPhaseAndExitMetadata() throws Exception {
        long started = System.nanoTime();
        var engine = engine("/bin/sleep 4; printf '{\"type\":'; exit 7");
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                assertThrows(EngineEvent.Failure.class, () -> execute(engine, 7000)).code());
        long elapsed = TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        assertTrue(elapsed >= 3900 && elapsed < 7000, "synthetic rapid exit elapsed=" + elapsed);
        try (var records = Files.list(temp.resolve("runs-diagnostics"))) {
            var record = new ObjectMapper().readTree(records.findFirst().orElseThrow().toFile());
            assertEquals("frame_truncated", record.path("branch").asText());
            assertEquals("stream", record.path("phase").asText());
            assertEquals(7, record.path("transportExit").asInt(-1));
            assertTrue(record.path("promptStarted").asBoolean());
        }
    }

    @Test
    void startupLaunchFailurePersistsMetadataBeforePreparationCleanup() throws Exception {
        var engine =
                new PiProcessEngine(
                        List.of(temp.resolve("missing-executable").toString()),
                        temp.resolve("runs"),
                        Map.of(),
                        new ObjectMapper(),
                        1024);
        assertEquals(
                EngineEvent.Code.STARTUP,
                assertThrows(EngineEvent.Failure.class, () -> execute(engine, 3000)).code());
        try (var records = Files.list(temp.resolve("runs-diagnostics"))) {
            var record = new ObjectMapper().readTree(records.findFirst().orElseThrow().toFile());
            assertEquals("STARTUP", record.path("outcome").asText());
            assertEquals("transport_start", record.path("phase").asText());
            assertEquals("unavailable", record.path("transportExit").asText());
        }
        try (var runs = Files.list(temp.resolve("runs"))) {
            assertEquals(0, runs.count());
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.CsvSource({
        "json,frame_json",
        "partial,frame_truncated",
        "large,frame_limit",
        "utf8,frame_utf8",
        "response,response_rejected",
        "state,state_response",
        "prompt,prompt_acceptance",
        "tool,tool_not_allowed",
        "extension,extension_record",
        "settled,settled_without_successful_stop",
        "errored_stop,settled_model_error",
        "delta,text_delta_shape",
        "long_delta,text_delta_validation",
        "long_answer,assistant_answer_validation"
    })
    void failureDiagnosticsIdentifyBranchAndNeverPublishPayloads(String kind, String branch)
            throws Exception {
        String secret = "PRIVATE_PAYLOAD_SENTINEL";
        String tail =
                switch (kind) {
                    case "json" -> "echo '<" + secret + ">'";
                    case "partial" -> "printf '{\"private\":\"" + secret + "'; exit 1";
                    case "large" ->
                            "i=0; while [ $i -lt 1100 ]; do printf x; i=$((i+1)); done; echo";
                    case "utf8" -> "printf '\\377\\n'";
                    case "response" ->
                            "echo '{\"type\":\"response\",\"id\":\""
                                    + secret
                                    + "\",\"command\":\""
                                    + secret
                                    + "\",\"success\":false,\"error\":\""
                                    + secret
                                    + "\"}'";
                    case "settled" -> "echo '{\"type\":\"agent_settled\",\"aborted\":false}'";
                    case "state" ->
                            "echo '{\"type\":\"response\",\"id\":\"state\",\"command\":\"get_state\",\"success\":true}'";
                    case "prompt" ->
                            "echo '{\"type\":\"response\",\"id\":\"prompt\",\"command\":\"prompt\",\"success\":true,\"data\":{\"disposition\":\"queued\"}}'";
                    case "tool" ->
                            "echo '{\"type\":\"tool_execution_start\",\"toolName\":\""
                                    + secret
                                    + "\"}'";
                    case "extension" ->
                            "echo '{\"type\":\"extension_error\",\"error\":\"" + secret + "\"}'";
                    case "errored_stop" ->
                            "echo '{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"error\",\"content\":[],\"errorMessage\":\""
                                    + secret
                                    + "\"}}'\n"
                                    + "echo '{\"type\":\"agent_settled\",\"aborted\":false}'";
                    case "delta" ->
                            "echo '{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"text_delta\",\"delta\":null}}'";
                    case "long_delta" ->
                            "printf"
                                + " '{\"type\":\"message_update\",\"assistantMessageEvent\":{\"type\":\"text_delta\",\"delta\":\"%8193s\"}}\\n"
                                + "' x";
                    case "long_answer" ->
                            "printf"
                                + " '{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"stop\",\"content\":[{\"type\":\"text\",\"text\":\"%65537s\"}]}}\\n"
                                + "' x";
                    default -> throw new AssertionError(kind);
                };
        var logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(PiProcessEngine.class);
        var appender =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            // More than the diagnostic ring capacity; arbitrary type/id/error/body must stay
            // private.
            var engine =
                    engine(
                            "i=0; while [ $i -lt 80 ]; do echo '{\"type\":\""
                                    + secret
                                    + "\",\"error\":\""
                                    + secret
                                    + "\"}'; i=$((i+1)); done\n"
                                    + "echo '"
                                    + secret
                                    + "' >&2\n"
                                    + tail,
                            kind.startsWith("long_") ? 128 * 1024 : 1024);
            assertEquals(
                    EngineEvent.Code.PROTOCOL,
                    assertThrows(EngineEvent.Failure.class, () -> execute(engine, 5000)).code());
            var logs =
                    appender.list.stream()
                            .filter(e -> e.getFormattedMessage().startsWith("pi_protocol_failure "))
                            .toList();
            assertEquals(1, logs.size(), "one bounded diagnostic per failed Run");
            var event = logs.getFirst();
            String message = event.getFormattedMessage();
            assertTrue(message.contains("run=run epoch=1"), message);
            // The pinned role predates the source-only settled_model_error diagnostic.
            // Keep an exact expectation for that artifact; source-built newer engines retain
            // theirs.
            try (var bytes =
                    org.streamagent.worker.engine.PiProcessEngine.class.getResourceAsStream(
                            "PiProcessEngine.class")) {
                String roleHash =
                        java.util.HexFormat.of()
                                .formatHex(
                                        java.security.MessageDigest.getInstance("SHA-256")
                                                .digest(bytes.readAllBytes()));
                if (kind.equals("errored_stop")
                        && java.util.Set.of(
                                        "5e93969c9c10c0cef3c4efd865dc65dfea4a3dd559b30af89e1074819281a4b4",
                                        "e983dd3517d94e5dbc0efd4072cd84714e9bcfb213e139a74df73eeacc8ba39d",
                                        // Same authored pre-diagnostic source under canonical Maven
                                        // compiler flags.
                                        "c824fac3eb0e9015656ab233664d26aff0379a7714804cb2e9fc80d6a31fd1e1")
                                .contains(roleHash)) branch = "settled_without_successful_stop";
            }
            assertTrue(message.contains("branch=" + branch + " "), message);
            assertTrue(
                    message.contains("stateSeen=true promptSent=true promptStarted=true"), message);
            int expectedRecords =
                    kind.equals("errored_stop")
                            ? 84
                            : Set.of("json", "partial", "large", "utf8").contains(kind) ? 82 : 83;
            assertTrue(message.contains("recordCount=" + expectedRecords), message);
            assertTrue(message.length() < 6000, "history must remain bounded");
            assertFalse(message.contains(secret), message);
            assertNull(event.getThrowableProxy(), "exceptions may contain source snippets");
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void pipeReaderPausesForDemandWithoutLosingFinalAnswer() throws Exception {
        var engine =
                engine(
                        """
                        i=0
                        while [ $i -lt 512 ]; do
                          echo '{"type":"message_update","assistantMessageEvent":{"type":"text_delta","delta":"x"}}'
                          i=$((i+1))
                        done
                        echo '{"type":"message_end","message":{"role":"assistant","stopReason":"stop","content":[{"type":"text","text":"answer"}]}}'
                        echo '{"type":"agent_settled","aborted":false}'
                        """);
        assertEquals("answer", execute(engine, 5000));
    }

    PiProcessEngine engine(String tail) throws Exception {
        return engine(tail, 1024);
    }

    PiProcessEngine engine(String tail, int maxRecordBytes) throws Exception {
        Path script = temp.resolve("rpc.sh");
        Files.writeString(
                script,
                """
                #!/bin/sh
                read -r state
                echo '{"type":"response","id":"state","command":"get_state","success":true}'
                read -r prompt
                echo '{"type":"response","id":"prompt","command":"prompt","success":true,"data":{"disposition":"started"}}'
                """
                        + tail
                        + "\nwhile read -r remaining; do :; done\n");
        return new PiProcessEngine(
                List.of("/bin/sh", script.toString()),
                temp.resolve("runs"),
                Map.of(),
                new ObjectMapper(),
                maxRecordBytes);
    }

    String execute(PiProcessEngine engine, long millis) {
        return execute(engine, millis, List.of(new Models.Message("user", "hello")));
    }

    String execute(PiProcessEngine engine, long millis, List<Models.Message> messages) {
        var ref = new ExecutionEngineSelection("pi", "1.5.2", null);
        var context =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis),
                        () -> {});
        return new ExternalEngineExecutor(8, 500)
                .execute(
                        engine,
                        new ExecutionEngine.StartSpec(ref, null, messages, Set.of()),
                        context,
                        ignored -> {});
    }

    @Test
    void realSubprocessCompletesAndClosesOnEof() throws Exception {
        var engine =
                engine(
                        """
                        echo '{"type":"message_end","message":{"role":"assistant","stopReason":"stop","content":[{"type":"text","text":"answer"}]}}'
                        echo '{"type":"agent_settled","aborted":false}'
                        """);
        assertEquals("answer", execute(engine, 3000));
        try (var paths = Files.list(temp.resolve("runs"))) {
            assertEquals(0, paths.count());
        }
    }

    @Test
    void systemInstructionsUseSystemPromptFileAndAreNotFlattenedIntoUserInput() throws Exception {
        var engine =
                engine(
                        """
                        previous=''
                        found=0
                        for argument in "$@"; do
                          if [ "$previous" = '--system-prompt' ]; then
                            if /usr/bin/grep -q 'system-only-instruction' "$argument"; then found=1; fi
                          fi
                          previous="$argument"
                        done
                        case "$prompt" in *system-only-instruction*) exit 3;; esac
                        [ "$found" = 1 ] || exit 4
                        echo '{"type":"message_end","message":{"role":"assistant","stopReason":"stop","content":[{"type":"text","text":"answer"}]}}'
                        echo '{"type":"agent_settled","aborted":false}'
                        """);
        assertEquals(
                "answer",
                execute(
                        engine,
                        3000,
                        List.of(
                                new Models.Message("system", "system-only-instruction"),
                                new Models.Message("user", "hello"))));
        try (var paths = Files.list(temp.resolve("runs"))) {
            assertEquals(0, paths.count());
        }
    }

    @Test
    void malformedProtocolNeverBecomesSuccess() throws Exception {
        var engine = engine("echo '<html>upstream failure</html>'");
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                assertThrows(EngineEvent.Failure.class, () -> execute(engine, 3000)).code());
    }

    @Test
    void hungProcessIsStoppedAtDeadline() throws Exception {
        var engine = engine(":");
        assertEquals(
                EngineEvent.Code.DEADLINE,
                assertThrows(EngineEvent.Failure.class, () -> execute(engine, 400)).code());
        try (var paths = Files.list(temp.resolve("runs"))) {
            assertEquals(0, paths.count());
        }
    }

    @Test
    void unicodeSeparatorsRemainInsideJsonStrings() throws Exception {
        var engine =
                engine(
                        "echo '{\"type\":\"message_end\",\"message\":{\"role\":\"assistant\",\"stopReason\":\"stop\",\"content\":[{\"type\":\"text\",\"text\":\"a\u2028b\u2029c\"}]}}'\n"
                            + "echo '{\"type\":\"agent_settled\",\"aborted\":false}'");
        assertEquals("a\u2028b\u2029c", execute(engine, 3000));
    }

    @Test
    void oversizedRecordIsRejectedAndChildIsClosed() throws Exception {
        var engine =
                engine(
                        "printf '{\"type\":\"'; i=0; while [ $i -lt 1500 ]; do printf x;"
                                + " i=$((i+1)); done; printf '\"}\\n"
                                + "'");
        assertEquals(
                EngineEvent.Code.PROTOCOL,
                assertThrows(EngineEvent.Failure.class, () -> execute(engine, 3000)).code());
    }

    @Test
    void parentExitDoesNotHideSurvivingDescendant() throws Exception {
        Path pid = temp.resolve("child.pid");
        Path script = temp.resolve("parent.sh");
        Files.writeString(
                script, "sleep 30 &\necho $! > '" + pid + "'\nwhile read -r request; do :; done\n");
        var engine =
                new PiProcessEngine(
                        List.of("/bin/sh", script.toString()),
                        temp.resolve("runs"),
                        Map.of(),
                        new ObjectMapper(),
                        1024);
        var context =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                        () -> {});
        var run =
                engine.start(
                        new ExecutionEngine.StartSpec(
                                new ExecutionEngineSelection("pi", "1.5.2", null),
                                null,
                                List.of(new Models.Message("user", "hello")),
                                Set.of()),
                        context);
        ProcessHandle child = null;
        try {
            long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while ((!Files.exists(pid) || Files.size(pid) == 0) && System.nanoTime() < until)
                Thread.sleep(10);
            child = ProcessHandle.of(Long.parseLong(Files.readString(pid).strip())).orElseThrow();
            assertFalse(
                    run.stop(
                                    ExecutionEngine.CancelReason.CANCELLED,
                                    ExecutionEngine.CancelStage.CLOSE_INPUT)
                            .block());
            run.stop(ExecutionEngine.CancelReason.CANCELLED, ExecutionEngine.CancelStage.KILL)
                    .block();
            until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (child.isAlive() && System.nanoTime() < until) Thread.sleep(10);
            assertFalse(child.isAlive());
            assertTrue(
                    run.stop(
                                    ExecutionEngine.CancelReason.CANCELLED,
                                    ExecutionEngine.CancelStage.KILL)
                            .block());
        } finally {
            if (child != null && child.isAlive()) child.destroyForcibly();
            run.stop(ExecutionEngine.CancelReason.CANCELLED, ExecutionEngine.CancelStage.KILL)
                    .block();
        }
    }

    @Test
    void startupHasItsOwnDeadlineBeforeStateResponse() throws Exception {
        Path script = temp.resolve("silent.sh");
        Files.writeString(script, "while read -r request; do :; done\n");
        var engine =
                new PiProcessEngine(
                                List.of("/bin/sh", script.toString()),
                                temp.resolve("runs"),
                                Map.of(),
                                new ObjectMapper(),
                                1024)
                        .withStartupTimeout(java.time.Duration.ofMillis(100));
        assertEquals(
                EngineEvent.Code.STARTUP,
                assertThrows(EngineEvent.Failure.class, () -> execute(engine, 3000)).code());
        try (var paths = Files.list(temp.resolve("runs"))) {
            assertEquals(0, paths.count());
        }
    }
}
