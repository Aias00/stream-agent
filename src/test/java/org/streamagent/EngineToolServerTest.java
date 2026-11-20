package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.worker.engine.EngineToolServer;

import java.net.URI;
import java.net.http.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

class EngineToolServerTest {
    @Test
    void largeUnicodeResultsFailExplicitlyInsteadOfBeingSilentlyTruncated() throws Exception {
        var context =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                        () -> {});
        try (var calls =
                        new EngineToolCalls(
                                Map.of(
                                        "resource_read",
                                        new EngineToolCalls.Definition(
                                                "read",
                                                new ObjectMapper()
                                                        .createObjectNode()
                                                        .put("type", "object"))),
                                context,
                                r -> "中".repeat(10000));
                var server = new EngineToolServer(calls, new ObjectMapper())) {
            var next = new java.util.concurrent.atomic.AtomicReference<EngineEvent.ToolRequested>();
            var queued = new java.util.concurrent.CountDownLatch(1);
            calls.events()
                    .subscribe(
                            event -> {
                                next.set((EngineEvent.ToolRequested) event);
                                queued.countDown();
                            });
            var config = server.manifest();
            var response =
                    HttpClient.newHttpClient()
                            .sendAsync(
                                    HttpRequest.newBuilder(URI.create((String) config.get("url")))
                                            .header(
                                                    "Authorization",
                                                    "Bearer " + config.get("token"))
                                            .POST(
                                                    HttpRequest.BodyPublishers.ofString(
                                                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"resource_read\",\"arguments\":{}}}"))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
            assertTrue(queued.await(1, TimeUnit.SECONDS));
            calls.execute(next.get());
            var body = new ObjectMapper().readTree(response.get(2, TimeUnit.SECONDS).body());
            assertTrue(body.path("result").path("isError").asBoolean());
            assertTrue(
                    body.path("result")
                            .path("content")
                            .get(0)
                            .path("text")
                            .asText()
                            .contains("no evidence was delivered"));
        }
    }

    @Test
    void noCredentialAndToolEscalationCannotReachTheWorker() throws Exception {
        var context =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                        () -> {});
        try (var calls =
                        new EngineToolCalls(
                                Map.of(
                                        "resource_read",
                                        new EngineToolCalls.Definition(
                                                "read",
                                                new ObjectMapper()
                                                        .createObjectNode()
                                                        .put("type", "object"))),
                                context,
                                r -> {
                                    throw new AssertionError("must not execute");
                                });
                var server = new EngineToolServer(calls, new ObjectMapper())) {
            var manifest = server.manifest();
            var client = HttpClient.newHttpClient();
            try (var standard =
                    new org.streamagent.worker.tools.McpClient(
                            (String) manifest.get("url"),
                            (String) manifest.get("token"),
                            new ObjectMapper())) {
                standard.initialize(2000);
                var definitions = standard.tools(2000);
                assertEquals(1, definitions.size());
                assertEquals("resource_read", definitions.getFirst().path("name").asText());
            }
            String body =
                    "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"bash\",\"arguments\":{}}}";
            var denied =
                    client.send(
                            HttpRequest.newBuilder(URI.create((String) manifest.get("url")))
                                    .POST(HttpRequest.BodyPublishers.ofString(body))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(401, denied.statusCode());
            denied =
                    client.send(
                            HttpRequest.newBuilder(URI.create((String) manifest.get("url")))
                                    .header("Authorization", "Bearer " + manifest.get("token"))
                                    .POST(HttpRequest.BodyPublishers.ofString(body))
                                    .build(),
                            HttpResponse.BodyHandlers.ofString());
            assertEquals(200, denied.statusCode());
            assertEquals(
                    -32602,
                    new ObjectMapper().readTree(denied.body()).path("error").path("code").asInt());
            assertFalse(server.toString().contains((String) manifest.get("token")));
        }
    }
}
