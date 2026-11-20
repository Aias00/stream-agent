package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.Models;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.execution.ExternalEngineExecutor;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Opt-in real pinned CLI; native child process, not Linux container ownership qualification. */
@EnabledIfEnvironmentVariable(named = "PI_TEST_CLI", matches = ".+")
class PiProxyDiagnosticCliTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();

    @ParameterizedTest
    @ValueSource(strings = {"success", "empty_eof", "http400"})
    void realCliEngineCapturesSourceSnapshotBeforeNativeProcessCleanup(String scenario)
            throws Exception {
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (req, res) -> {
                                                    if (scenario.equals("http400"))
                                                        return res.status(400)
                                                                .sendString(Mono.just("fixture"));
                                                    String body =
                                                            scenario.equals("empty_eof")
                                                                    ? ": fixture\n\n"
                                                                    : "data:"
                                                                          + " {\"choices\":[{\"index\":0,\"delta\":{\"role\":\"assistant\",\"content\":\"fixture\"},\"finish_reason\":null}]}\n\n"
                                                                          + "data:"
                                                                          + " {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                                                                          + "data: [DONE]\n\n";
                                                    return res.status(200)
                                                            .header(
                                                                    "Content-Type",
                                                                    "text/event-stream")
                                                            .sendString(Mono.just(body));
                                                }))
                        .bindNow();
        String runId = UUID.randomUUID().toString();
        var context =
                new ExecutionContext(
                        runId,
                        "fixture",
                        3,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(15),
                        () -> {});
        try (var proxy = new RunModelProxy(json)) {
            var engine =
                    new PiProcessEngine(
                                    List.of(
                                            System.getenv("PI_TEST_NODE"),
                                            System.getenv("PI_TEST_CLI")),
                                    root.resolve("runs"),
                                    Map.of(),
                                    json,
                                    1048576)
                            .withModelProxy(
                                    proxy,
                                    binding ->
                                            new RunModelProxy.Target(
                                                    URI.create(
                                                            "http://127.0.0.1:"
                                                                    + upstream.port()
                                                                    + "/v1/chat/completions"),
                                                    "fixture-secret",
                                                    "fixture"));
            var spec =
                    new ExecutionEngine.StartSpec(
                            new ExecutionEngineSelection("pi", "1.5.2", null),
                            new ExecutionSelection.ModelBinding(
                                    "fixture", 1, "fixture", true, "default", "fixture"),
                            List.of(new Models.Message("user", "fixture")),
                            Set.of());
            var executor = new ExternalEngineExecutor(8, 500);
            if (scenario.equals("success"))
                assertEquals("fixture", executor.execute(engine, spec, context, ignored -> {}));
            else
                assertEquals(
                        EngineEvent.Code.PROTOCOL,
                        assertThrows(
                                        EngineEvent.Failure.class,
                                        () ->
                                                executor.execute(
                                                        engine, spec, context, ignored -> {}))
                                .code());
            try (var files = Files.list(root.resolve("runs-diagnostics"))) {
                var captures = files.filter(f -> f.toString().endsWith("-terminal.json")).toList();
                assertEquals(1, captures.size());
                var capture = json.readTree(captures.getFirst().toFile());
                assertEquals(runId, capture.path("runId").asText());
                assertEquals(3, capture.path("epoch").asInt());
                assertEquals("local_capture", capture.path("executionIdentity").asText());
                assertEquals(runId, capture.path("modelProxy").path("runId").asText());
                assertEquals(3, capture.path("modelProxy").path("epoch").asInt());
                assertEquals(
                        scenario.equals("http400") ? 400 : 200,
                        capture.path("modelProxy").path("configuredUpstreamStatus").asInt());
                assertEquals(
                        scenario.equals("http400") ? "UPSTREAM_HTTP_REJECT" : "COMPLETE",
                        capture.path("modelProxy").path("terminal").asText());
                assertEquals(
                        scenario.equals("success") ? "stop" : "missing",
                        capture.path("modelProxy").path("finishReason").asText());
                assertFalse(Files.readString(captures.getFirst()).contains("fixture-secret"));
            }
            // Pi may create additional private cache files. The existing conservative cleanup
            // deliberately does not recursively delete unknown engine-created paths.
            try (var files = Files.walk(root.resolve("runs"))) {
                assertTrue(
                        files.noneMatch(
                                file ->
                                        Set.of("models.json", "mcp.json", "system-prompt.txt")
                                                .contains(file.getFileName().toString())),
                        "per-run credentials/prompts must be removed");
            }
        } finally {
            upstream.disposeNow();
        }
    }
}
