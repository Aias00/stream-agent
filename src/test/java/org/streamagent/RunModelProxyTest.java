package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.worker.engine.RunModelProxy;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.time.Duration;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

class RunModelProxyTest {
    @Test
    void targetResolutionUsesDeploymentRouteAndRejectsUnsupportedProtocol() {
        var settings = new org.streamagent.domain.model.ModelSettings();
        settings.setMode("compatible");
        settings.setBaseUrl("https://example.org/v1");
        settings.setApiKey("private-test-key");
        var binding =
                new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                        "test", 1, "test", true, "default", "test-model");
        assertFalse(
                RunModelProxy.Target.forBinding(settings, binding)
                        .toString()
                        .contains("private-test-key"));
        for (String supported :
                java.util.List.of("openai-chat", "openai-responses", "anthropic", "gemini")) {
            settings.setProtocol(supported);
            var target = RunModelProxy.Target.forBinding(settings, binding);
            assertFalse(target.toString().contains("private-test-key"));
            assertEquals(supported, target.protocol().id());
        }
        settings.setProtocol("unsupported-protocol");
        assertThrows(
                IllegalArgumentException.class,
                () -> RunModelProxy.Target.forBinding(settings, binding));
    }

    @Test
    void concurrentCallsAreRejectedAndRevocationStopsTheActiveRequest() throws Exception {
        var entered = new java.util.concurrent.CountDownLatch(1);
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .handle(
                                (req, res) -> {
                                    entered.countDown();
                                    return Mono.never();
                                })
                        .bindNow();
        try (var proxy = new RunModelProxy(new ObjectMapper());
                var grant =
                        proxy.grant(
                                context(new ExecutionCancellation()),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/chat/completions"),
                                        "key",
                                        "test-model"))) {
            var pending =
                    HttpClient.newHttpClient()
                            .sendAsync(
                                    HttpRequest.newBuilder(
                                                    URI.create(
                                                            grant.baseUrl() + "/chat/completions"))
                                            .timeout(Duration.ofSeconds(3))
                                            .header("Authorization", "Bearer " + grant.token())
                                            .POST(HttpRequest.BodyPublishers.ofString(BODY))
                                            .build(),
                                    HttpResponse.BodyHandlers.ofString());
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertEquals(429, send(grant.baseUrl(), grant.token(), BODY).statusCode());
            grant.close();
            assertEquals(403, pending.get(2, TimeUnit.SECONDS).statusCode());
        } finally {
            upstream.disposeNow();
        }
    }

    static ExecutionContext context(ExecutionCancellation cancel) {
        return new ExecutionContext(
                "run",
                "session",
                1,
                "",
                cancel,
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                () -> {});
    }

    HttpResponse<String> send(String base, String token, String body) throws Exception {
        return HttpClient.newHttpClient()
                .send(
                        HttpRequest.newBuilder(URI.create(base + "/chat/completions"))
                                .timeout(Duration.ofSeconds(3))
                                .header("Authorization", "Bearer " + token)
                                .POST(HttpRequest.BodyPublishers.ofString(body))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    static final String BODY =
            "{\"model\":\"test-model\",\"stream\":true,\"messages\":[{\"role\":\"user\",\"content\":\"hello\"}]}";

    @Test
    void streamingPreservesBodyAndOnlyUpstreamReceivesRealCredential() throws Exception {
        var auth = new AtomicReference<String>();
        var body = new AtomicReference<String>();
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .handle(
                                (request, response) -> {
                                    auth.set(request.requestHeaders().get("Authorization"));
                                    return request.receive()
                                            .aggregate()
                                            .asString()
                                            .flatMap(
                                                    text -> {
                                                        body.set(text);
                                                        return response.sendString(
                                                                        Mono.just(
                                                                                "data:"
                                                                                    + " {\"ok\":true}\n\n"
                                                                                    + "data:"
                                                                                    + " [DONE]\n\n"))
                                                                .then();
                                                    });
                                })
                        .bindNow();
        try (var proxy = new RunModelProxy(new ObjectMapper());
                var grant =
                        proxy.grant(
                                context(new ExecutionCancellation()),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/chat/completions"),
                                        "private-test-key",
                                        "test-model"))) {
            var result = send(grant.baseUrl(), grant.token(), BODY);
            assertEquals(200, result.statusCode());
            assertEquals(BODY, body.get());
            assertEquals("Bearer private-test-key", auth.get());
            assertEquals("data: {\"ok\":true}\n\ndata: [DONE]\n\n", result.body());
            assertFalse(grant.toString().contains(grant.token()));
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void wrongTokenWrongModelAndToolEscalationNeverReachUpstream() throws Exception {
        var calls = new AtomicInteger();
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .handle(
                                (req, res) -> {
                                    calls.incrementAndGet();
                                    return res.sendString(Mono.just("bad"));
                                })
                        .bindNow();
        try (var proxy = new RunModelProxy(new ObjectMapper());
                var grant =
                        proxy.grant(
                                context(new ExecutionCancellation()),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/chat/completions"),
                                        "test-key",
                                        "test-model"))) {
            assertEquals(401, send(grant.baseUrl(), "invalid", BODY).statusCode());
            assertEquals(
                    400,
                    send(grant.baseUrl(), grant.token(), BODY.replace("test-model", "other-model"))
                            .statusCode());
            assertEquals(
                    400,
                    send(
                                    grant.baseUrl(),
                                    grant.token(),
                                    "{\"model\":\"test-model\",\"stream\":true,\"tools\":[{}]}")
                            .statusCode());
            assertEquals(0, calls.get());
            grant.close();
            assertEquals(401, send(grant.baseUrl(), grant.token(), BODY).statusCode());
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void cancelledRunAndUnsafeDestinationsAreDenied() throws Exception {
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RunModelProxy.Target(
                                URI.create("http://public.example/v1/chat/completions"),
                                "key",
                                "model"));
        assertThrows(
                IllegalArgumentException.class,
                () ->
                        new RunModelProxy.Target(
                                URI.create("https://user:pass@example.org/v1/chat/completions"),
                                "key",
                                "model"));
        var cancel = new ExecutionCancellation();
        try (var proxy = new RunModelProxy(new ObjectMapper());
                var grant =
                        proxy.grant(
                                context(cancel),
                                new RunModelProxy.Target(
                                        URI.create("http://127.0.0.1:1/v1/chat/completions"),
                                        "key",
                                        "test-model"))) {
            cancel.cancel();
            assertEquals(403, send(grant.baseUrl(), grant.token(), BODY).statusCode());
        }
    }
}
