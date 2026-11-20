package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.worker.engine.*;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;

class PiProxyLifecycleTest {
    @Test
    void mismatchedCapacityRouteIsRejectedBeforeProcessStart() throws Exception {
        try (var proxy = new RunModelProxy(new ObjectMapper())) {
            var engine =
                    new PiProcessEngine(
                                    List.of(root.resolve("must-not-start").toString()),
                                    root.resolve("runs"),
                                    Map.of(),
                                    new ObjectMapper(),
                                    1024)
                            .withModelProxy(
                                    proxy,
                                    binding ->
                                            new RunModelProxy.Target(
                                                    URI.create(
                                                            "http://127.0.0.1:1/v1/chat/completions"),
                                                    "key",
                                                    "test-model",
                                                    "other",
                                                    "default"));
            assertThrows(
                    ExecutionCapabilities.Unavailable.class, () -> engine.start(spec(), context()));
            try (var paths = Files.list(root.resolve("runs"))) {
                assertEquals(0, paths.count());
            }
        }
    }

    @TempDir Path root;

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

    ExecutionEngine.StartSpec spec() {
        return new ExecutionEngine.StartSpec(
                new ExecutionEngineSelection("pi", "1.5.2", null),
                new ExecutionSelection.ModelBinding(
                        "test", 1, "test", true, "default", "test-model"),
                List.of(new Models.Message("user", "hello")),
                Set.of());
    }

    RunModelProxy.Target target() {
        return new RunModelProxy.Target(
                URI.create("http://127.0.0.1:1/v1/chat/completions"),
                "provider-test-secret",
                "test-model");
    }

    @Test
    void stoppingRevokesTokenDeletesCatalogAndDoesNotInheritProviderCredentials() throws Exception {
        var json = new ObjectMapper();
        var script = root.resolve("child.sh");
        var marker = root.resolve("environment.txt");
        Files.writeString(
                script,
                "printf '%s' \"${OPENAI_API_KEY-unset}\" > '"
                        + marker
                        + "'\nwhile read -r request; do :; done\n");
        try (var proxy = new RunModelProxy(json)) {
            var engine =
                    new PiProcessEngine(
                                    List.of("/bin/sh", script.toString()),
                                    root.resolve("runs"),
                                    Map.of("OPENAI_API_KEY", "must-not-inherit"),
                                    json,
                                    1024)
                            .withModelProxy(proxy, binding -> target());
            var run = engine.start(spec(), context());
            try {
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(1))
                        .until(() -> Files.exists(marker));
                assertEquals("unset", Files.readString(marker));
                Path catalog;
                try (var paths = Files.walk(root.resolve("runs"))) {
                    catalog =
                            paths.filter(p -> p.getFileName().toString().equals("models.json"))
                                    .findFirst()
                                    .orElseThrow();
                }
                String text = Files.readString(catalog);
                assertFalse(text.contains("provider-test-secret"));
                var provider = json.readTree(text).path("providers").path("stream-agent");
                String token = provider.path("apiKey").asText();
                assertTrue(
                        Boolean.TRUE.equals(
                                run.stop(
                                                ExecutionEngine.CancelReason.CANCELLED,
                                                ExecutionEngine.CancelStage.CLOSE_INPUT)
                                        .block(Duration.ofSeconds(1))));
                assertFalse(Files.exists(catalog));
                var response =
                        HttpClient.newHttpClient()
                                .send(
                                        HttpRequest.newBuilder(
                                                        URI.create(
                                                                provider.path("baseUrl").asText()
                                                                        + "/chat/completions"))
                                                .header("Authorization", "Bearer " + token)
                                                .POST(HttpRequest.BodyPublishers.ofString("{}"))
                                                .build(),
                                        HttpResponse.BodyHandlers.ofString());
                assertEquals(401, response.statusCode());
            } finally {
                run.stop(ExecutionEngine.CancelReason.FAILURE, ExecutionEngine.CancelStage.KILL)
                        .block(Duration.ofSeconds(1));
            }
        }
    }

    @Test
    void failedProcessStartReturnsItsGrantCapacity() throws Exception {
        try (var proxy = new RunModelProxy(new ObjectMapper())) {
            var engine =
                    new PiProcessEngine(
                                    List.of(root.resolve("missing-executable").toString()),
                                    root.resolve("runs"),
                                    Map.of(),
                                    new ObjectMapper(),
                                    1024)
                            .withModelProxy(proxy, binding -> target());
            assertThrows(EngineEvent.Failure.class, () -> engine.start(spec(), context()));
            var grants = new ArrayList<RunModelProxy.Grant>();
            try {
                for (int i = 0; i < 64; i++) grants.add(proxy.grant(context(), target()));
            } finally {
                grants.forEach(RunModelProxy.Grant::close);
            }
            try (var paths = Files.list(root.resolve("runs"))) {
                assertEquals(0, paths.count());
            }
        }
    }
}
