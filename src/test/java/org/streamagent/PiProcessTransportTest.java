package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.execution.ExternalEngineExecutor;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

class PiProcessTransportTest {
    @TempDir Path root;

    ExecutionEngine.StartSpec spec() {
        return new ExecutionEngine.StartSpec(
                new ExecutionEngineSelection("pi", "1.5.2", null),
                new ExecutionSelection.ModelBinding(
                        "test", 1, "test", true, "default", "test-model"),
                List.of(new Models.Message("user", "hello")),
                Set.of());
    }

    ExecutionContext context() {
        return new ExecutionContext(
                "run",
                "session",
                1,
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                () -> {});
    }

    PiProcessEngine engine(RunModelProxy proxy) {
        return new PiProcessEngine(
                        List.of(root.resolve("native-must-not-run").toString()),
                        root.resolve("runs"),
                        Map.of(),
                        new ObjectMapper(),
                        1024)
                .withModelProxy(
                        proxy,
                        binding ->
                                new RunModelProxy.Target(
                                        URI.create("http://127.0.0.1:1/v1/chat/completions"),
                                        "fixture-secret",
                                        "test-model"));
    }

    @Test
    void physicalTransportOwnsStopAndCleanupAndSurvivesFluentConfiguration() throws Exception {
        var script = root.resolve("rpc.sh");
        Files.writeString(
                script,
                """
                read -r state
                echo '{"type":"response","id":"state","command":"get_state","success":true}'
                read -r prompt
                echo '{"type":"response","id":"prompt","command":"prompt","success":true,"data":{"disposition":"started"}}'
                echo '{"type":"message_end","message":{"role":"assistant","stopReason":"stop","content":[{"type":"text","text":"transport-ok"}]}}'
                echo '{"type":"agent_settled","aborted":false}'
                while read -r remaining; do :; done
                """);
        var stopped = new AtomicBoolean();
        var cleaned = new AtomicBoolean();
        var grant = new AtomicReference<RunModelProxy.Grant>();
        try (var proxy = new RunModelProxy(new ObjectMapper())) {
            var engine =
                    engine(proxy)
                            .withProcessTransport(
                                    (nativeCommand,
                                            directory,
                                            model,
                                            access,
                                            tools,
                                            names,
                                            context) -> {
                                        grant.set(access);
                                        assertEquals("test-model", model);
                                        var child =
                                                new ProcessBuilder("/bin/sh", script.toString())
                                                        .start();
                                        return new PiProcessTransport.Handle() {
                                            public Process process() {
                                                return child;
                                            }

                                            public boolean stop() {
                                                stopped.set(true);
                                                child.destroyForcibly();
                                                try {
                                                    return child.waitFor(1, TimeUnit.SECONDS);
                                                } catch (InterruptedException e) {
                                                    Thread.currentThread().interrupt();
                                                    return false;
                                                }
                                            }

                                            public void close() {
                                                cleaned.set(true);
                                            }
                                        };
                                    })
                            .withStartupTimeout(java.time.Duration.ofSeconds(2))
                            .withResourceTools();
            assertEquals(
                    "transport-ok",
                    new ExternalEngineExecutor(8, 1500)
                            .execute(engine, spec(), context(), ignored -> {}));
            assertTrue(stopped.get());
            assertTrue(cleaned.get());
            var response =
                    java.net.http.HttpClient.newHttpClient()
                            .send(
                                    java.net.http.HttpRequest.newBuilder(
                                                    URI.create(
                                                            proxy.baseUrl() + "/chat/completions"))
                                            .header(
                                                    "Authorization",
                                                    "Bearer " + grant.get().token())
                                            .POST(
                                                    java.net.http.HttpRequest.BodyPublishers
                                                            .ofString("{}"))
                                            .build(),
                                    java.net.http.HttpResponse.BodyHandlers.discarding());
            assertEquals(401, response.statusCode());
            try (var dirs = Files.list(root.resolve("runs"))) {
                assertEquals(0, dirs.count());
            }
        }
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void truncatedFrameUsesOomOnlyWhenThePhysicalProbeConfirmsIt(boolean confirmed)
            throws Exception {
        Path script = root.resolve("partial.sh");
        Files.writeString(
                script,
                """
                read -r state
                echo '{"type":"response","id":"state","command":"get_state","success":true}'
                read -r prompt
                echo '{"type":"response","id":"prompt","command":"prompt","success":true,"data":{"disposition":"started"}}'
                printf '{"type":'
                exit 137
                """);
        try (var proxy = new RunModelProxy(new ObjectMapper())) {
            var engine =
                    engine(proxy)
                            .withProcessTransport(
                                    (a, b, c, d, e, f, g) -> {
                                        var child =
                                                new ProcessBuilder("/bin/sh", script.toString())
                                                        .start();
                                        return new PiProcessTransport.Handle() {
                                            public Process process() {
                                                return child;
                                            }

                                            public EngineEvent.Code exitFailure() {
                                                return confirmed
                                                        ? EngineEvent.Code.OOM
                                                        : EngineEvent.Code.EXITED;
                                            }

                                            public boolean stop() {
                                                child.destroyForcibly();
                                                try {
                                                    return child.waitFor(1, TimeUnit.SECONDS);
                                                } catch (InterruptedException interrupted) {
                                                    Thread.currentThread().interrupt();
                                                    return false;
                                                }
                                            }

                                            public void close() {}
                                        };
                                    });
            var error =
                    assertThrows(
                            EngineEvent.Failure.class,
                            () ->
                                    new ExternalEngineExecutor(8, 1500)
                                            .execute(engine, spec(), context(), ignored -> {}));
            assertEquals(
                    confirmed ? EngineEvent.Code.OOM : EngineEvent.Code.PROTOCOL, error.code());
        }
    }

    @Test
    void missingTransportHandleNeverFallsBackToHostProcess() {
        try (var proxy = new RunModelProxy(new ObjectMapper())) {
            var engine = engine(proxy).withProcessTransport((a, b, c, d, e, f, g) -> null);
            assertThrows(NullPointerException.class, () -> engine.start(spec(), context()));
        }
    }
}
