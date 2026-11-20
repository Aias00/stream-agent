package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.execution.*;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class ProxySourceDiagnosticsTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    final String secret = "PRIVATE_payload_header_error_url";

    ExecutionContext context(String run) {
        return new ExecutionContext(
                run,
                "fixture",
                7,
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                () -> {});
    }

    HttpRequest request(RunModelProxy.Grant grant) {
        return HttpRequest.newBuilder(URI.create(grant.baseUrl() + "/chat/completions"))
                .timeout(Duration.ofSeconds(5))
                .header("Authorization", "Bearer " + grant.token())
                .header("Content-Type", "application/json")
                .POST(
                        HttpRequest.BodyPublishers.ofString(
                                "{\"model\":\"fixture\",\"stream\":true,\"messages\":[]}"))
                .build();
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "success",
                "empty_eof",
                "sse_error",
                "content_filter",
                "after_headers_abort",
                "http429"
            })
    void realProxyPreservesBehaviorButDiscriminatesSourcesBeforePersistence(String scenario)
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
                                                    if (scenario.equals("http429"))
                                                        return res.status(429)
                                                                .sendString(Mono.just(secret));
                                                    res.status(200)
                                                            .header(
                                                                    "Content-Type",
                                                                    "text/event-stream")
                                                            .header("X-Private", secret);
                                                    if (scenario.equals("after_headers_abort"))
                                                        return res.sendHeaders()
                                                                .then(
                                                                        res.sendString(
                                                                                        Flux.concat(
                                                                                                Mono
                                                                                                        .just(
                                                                                                                ": fixture\n\n"),
                                                                                                Mono
                                                                                                        .delay(
                                                                                                                Duration
                                                                                                                        .ofMillis(
                                                                                                                                30))
                                                                                                        .then(
                                                                                                                Mono
                                                                                                                        .error(
                                                                                                                                new IllegalStateException(
                                                                                                                                        secret)))))
                                                                                .then());
                                                    String body =
                                                            scenario.equals("sse_error")
                                                                    ? "data:"
                                                                          + " {\"error\":{\"message\":\""
                                                                            + secret
                                                                            + "\"}}\n\n"
                                                                    : scenario.equals("empty_eof")
                                                                            ? ": fixture\n\n"
                                                                            : "data:"
                                                                                  + " {\"choices\":[{\"index\":0,\"delta\":{},\"finish_reason\":\""
                                                                                    + (scenario
                                                                                                    .equals(
                                                                                                            "content_filter")
                                                                                            ? "content_filter"
                                                                                            : "stop")
                                                                                    + "\"}]}\n\n"
                                                                                    + "data:"
                                                                                    + " [DONE]\n\n";
                                                    return res.sendString(Mono.just(body));
                                                }))
                        .bindNow();
        String run = UUID.randomUUID().toString(), physical = UUID.randomUUID().toString();
        var context = context(run);
        try (var proxy = new RunModelProxy(json);
                var grant =
                        proxy.grant(
                                context,
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/chat/completions"),
                                        secret,
                                        "fixture"));
                var client = HttpClient.newHttpClient()) {
            var response = client.send(request(grant), HttpResponse.BodyHandlers.ofString());
            assertEquals(scenario.equals("http429") ? 429 : 200, response.statusCode());
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(2))
                    .until(() -> !grant.diagnostics().get("terminal").equals("ACTIVE"));
            var snapshot = grant.diagnostics();
            assertEquals(true, snapshot.get("responseHeadersCommittedAtTerminal"));
            assertEquals(run, snapshot.get("runId"));
            assertEquals(7L, snapshot.get("epoch"));
            assertEquals(1L, snapshot.get("requestOrdinal"));
            assertEquals(
                    scenario.equals("http429") ? 429 : 200,
                    snapshot.get("configuredUpstreamStatus"));
            assertEquals(
                    scenario.equals("after_headers_abort")
                            ? "PEER_TRANSPORT_EXCEPTION"
                            : scenario.equals("http429") ? "UPSTREAM_HTTP_REJECT" : "COMPLETE",
                    snapshot.get("terminal"));
            assertEquals(scenario.equals("sse_error"), snapshot.get("sseErrorKeySeen"));
            assertEquals(
                    scenario.equals("success")
                            ? "stop"
                            : scenario.equals("content_filter") ? "content_filter" : "missing",
                    snapshot.get("finishReason"));
            var diagnostics = new PiProtocolDiagnostics(context, 1048576, Set.of());
            diagnostics.proxy(grant);
            diagnostics.persist(root.resolve("safe"), null, physical, "PROTOCOL", "engine_stream");
            String saved =
                    Files.readString(root.resolve("safe").resolve(physical + "-terminal.json"));
            assertFalse(saved.contains(secret));
            assertFalse(saved.contains(grant.token()));
            var record = json.readTree(saved);
            assertEquals(physical, record.path("executionId").asText());
            assertEquals(run, record.path("modelProxy").path("runId").asText());
            assertEquals("unknown", record.path("upstreamHttpStatus").asText());
            assertEquals(
                    "unavailable",
                    snapshot.get("accountingCallId"),
                    "unmetered call must not invent a SQL id");
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void overlappingRequestCannotReplaceActiveIdentityAndSequentialRequestGetsNewOrdinal()
            throws Exception {
        var release = reactor.core.publisher.Sinks.one();
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (req, res) ->
                                                        res.sendString(
                                                                release.asMono()
                                                                        .thenReturn(
                                                                                "data:"
                                                                                    + " [DONE]\n\n"))))
                        .bindNow();
        try (var proxy = new RunModelProxy(json);
                var grant =
                        proxy.grant(
                                context("run"),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/chat/completions"),
                                        secret,
                                        "fixture"));
                var client = HttpClient.newHttpClient()) {
            var first = client.sendAsync(request(grant), HttpResponse.BodyHandlers.ofString());
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(2))
                    .until(() -> grant.diagnostics().get("requestOrdinal").equals(1L));
            assertEquals(
                    429,
                    client.send(request(grant), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(1L, grant.diagnostics().get("requestOrdinal"));
            release.tryEmitEmpty();
            first.get(3, TimeUnit.SECONDS);
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(2))
                    .until(() -> grant.diagnostics().get("terminal").equals("COMPLETE"));
            assertEquals(
                    200,
                    client.send(request(grant), HttpResponse.BodyHandlers.ofString()).statusCode());
            assertEquals(2L, grant.diagnostics().get("requestOrdinal"));
        } finally {
            release.tryEmitEmpty();
            upstream.disposeNow();
        }
    }

    @Test
    void lateOldCallbacksAndOtherGrantsCannotOverwriteNewRequestOrExposeText() {
        var first = new ProxyDiagnostics();
        var second = new ProxyDiagnostics();
        var old = first.begin();
        old.upstream(200);
        var latest = first.begin();
        latest.upstream(429);
        latest.complete();
        old.failure(new IllegalStateException(secret));
        assertEquals(429, first.snapshot("run", 7).get("configuredUpstreamStatus"));
        assertEquals("UPSTREAM_HTTP_REJECT", first.snapshot("run", 7).get("terminal"));
        assertNull(second.snapshot("other", 8).get("configuredUpstreamStatus"));
        assertEquals("UNKNOWN", second.snapshot("other", 8).get("terminal"));
        var invalid = second.begin();
        invalid.call(null);
        invalid.call(secret);
        invalid.upstream(600);
        invalid.local(-1);
        invalid.observe(new ProxyUsageParser.Observation(false, false, secret, true));
        var invalidSnapshot = second.snapshot("other", 8);
        assertNull(invalidSnapshot.get("configuredUpstreamStatus"));
        assertNull(invalidSnapshot.get("locallyGeneratedStatus"));
        assertEquals("other", invalidSnapshot.get("finishReason"));
        assertEquals(false, invalidSnapshot.get("sseObservationValid"));
        assertFalse(invalidSnapshot.toString().contains(secret));
        assertEquals(
                "ACTIVE",
                invalidSnapshot.get("terminal"),
                "out-of-range status must not be classified as an observed HTTP rejection");
        assertFalse(first.snapshot("run", 7).toString().contains(secret));
        second.begin().failure(new IllegalStateException("429 content_filter " + secret));
        assertEquals("OTHER_EXCEPTION", second.snapshot("other", 8).get("terminal"));
        assertNull(second.snapshot("other", 8).get("configuredUpstreamStatus"));
    }

    @Test
    void noResponseKeepsUpstreamUnknownAndRecordsOnlyLocal502() throws Exception {
        int unused;
        try (var socket =
                new java.net.ServerSocket(0, 0, java.net.InetAddress.getLoopbackAddress())) {
            unused = socket.getLocalPort();
        }
        try (var proxy = new RunModelProxy(json);
                var grant =
                        proxy.grant(
                                context("run"),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + unused
                                                        + "/v1/chat/completions"),
                                        secret,
                                        "fixture"));
                var client = HttpClient.newHttpClient()) {
            assertEquals(
                    502,
                    client.send(request(grant), HttpResponse.BodyHandlers.ofString()).statusCode());
            var value = grant.diagnostics();
            assertNull(value.get("configuredUpstreamStatus"));
            assertEquals(502, value.get("locallyGeneratedStatus"));
            assertEquals("IO_EXCEPTION", value.get("terminal"));
            assertEquals(
                    false,
                    value.get("responseHeadersCommittedAtTerminal"),
                    "headers were not committed before the original failure; later local502 is"
                            + " separate");
            assertFalse(value.toString().contains(secret));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void deadlineAndRevocationRemainFailClosedWithoutChanging200AfterHeaders(boolean revoke)
            throws Exception {
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (req, res) ->
                                                        res.status(200)
                                                                .sendHeaders()
                                                                .then(
                                                                        res.sendString(
                                                                                        Flux.concat(
                                                                                                Mono
                                                                                                        .just(
                                                                                                                ": fixture\n\n"),
                                                                                                Flux
                                                                                                        .never()))
                                                                                .then())))
                        .bindNow();
        var context =
                new ExecutionContext(
                        "run",
                        "fixture",
                        7,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(revoke ? 10 : 1),
                        () -> {});
        try (var proxy = new RunModelProxy(json);
                var grant =
                        proxy.grant(
                                context,
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + upstream.port()
                                                        + "/v1/chat/completions"),
                                        secret,
                                        "fixture"));
                var client = HttpClient.newHttpClient()) {
            var response = client.send(request(grant), HttpResponse.BodyHandlers.ofInputStream());
            assertEquals(200, response.statusCode());
            if (revoke) grant.close();
            try (var body = response.body()) {
                body.readNBytes(128);
            }
            assertEquals("CANCEL_EXCEPTION", grant.diagnostics().get("terminal"));
            assertEquals(200, grant.diagnostics().get("configuredUpstreamStatus"));
            assertNull(grant.diagnostics().get("locallyGeneratedStatus"));
            assertEquals(revoke, grant.diagnostics().get("grantRevokedAtSnapshot"));
            assertEquals(true, grant.diagnostics().get("responseHeadersCommittedAtTerminal"));
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void wrongRunOrEpochSnapshotIsNotAttached() throws Exception {
        for (var mismatch :
                List.of(
                        context("different"),
                        context("invalid\nGrant"),
                        new ExecutionContext(
                                "run",
                                "fixture",
                                8,
                                "",
                                new ExecutionCancellation(),
                                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                                () -> {}))) {
            try (var proxy = new RunModelProxy(json);
                    var grant =
                            proxy.grant(
                                    mismatch,
                                    new RunModelProxy.Target(
                                            URI.create("http://127.0.0.1:1/v1/chat/completions"),
                                            secret,
                                            "fixture"))) {
                var owner = context(mismatch.runId().contains("\n") ? "invalid\nCapture" : "run");
                var diagnostic = new PiProtocolDiagnostics(owner, 1048576, Set.of());
                diagnostic.proxy(grant);
                String physical = UUID.randomUUID().toString();
                diagnostic.persist(root.resolve("safe"), null, physical, "STARTUP", "startup");
                assertTrue(
                        json.readTree(
                                        root.resolve("safe")
                                                .resolve(physical + "-terminal.json")
                                                .toFile())
                                .path("modelProxy")
                                .isNull());
            }
        }
    }

    @Test
    void simultaneousRealGrantsKeepStatusesAndRunIdentitiesSeparate() throws Exception {
        var reject =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (req, res) ->
                                                        res.status(429)
                                                                .sendString(Mono.just("fixture"))))
                        .bindNow();
        var success =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (req, res) ->
                                                        res.status(200)
                                                                .sendString(
                                                                        Mono.delay(
                                                                                        Duration
                                                                                                .ofMillis(
                                                                                                        50))
                                                                                .thenReturn(
                                                                                        "data:"
                                                                                            + " [DONE]\n\n"))))
                        .bindNow();
        try (var proxy = new RunModelProxy(json);
                var a =
                        proxy.grant(
                                context("runA"),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + reject.port()
                                                        + "/v1/chat/completions"),
                                        secret,
                                        "fixture"));
                var b =
                        proxy.grant(
                                context("runB"),
                                new RunModelProxy.Target(
                                        URI.create(
                                                "http://127.0.0.1:"
                                                        + success.port()
                                                        + "/v1/chat/completions"),
                                        secret,
                                        "fixture"));
                var client = HttpClient.newHttpClient()) {
            var first = client.sendAsync(request(a), HttpResponse.BodyHandlers.ofString());
            var second = client.sendAsync(request(b), HttpResponse.BodyHandlers.ofString());
            assertEquals(429, first.get(3, TimeUnit.SECONDS).statusCode());
            assertEquals(200, second.get(3, TimeUnit.SECONDS).statusCode());
            assertEquals("runA", a.diagnostics().get("runId"));
            assertEquals("runB", b.diagnostics().get("runId"));
            assertEquals(429, a.diagnostics().get("configuredUpstreamStatus"));
            assertEquals(200, b.diagnostics().get("configuredUpstreamStatus"));
            assertEquals("UPSTREAM_HTTP_REJECT", a.diagnostics().get("terminal"));
            assertEquals("COMPLETE", b.diagnostics().get("terminal"));
            assertThrows(
                    UnsupportedOperationException.class,
                    () -> a.diagnostics().put("terminal", "SECRET"));
        } finally {
            reject.disposeNow();
            success.disposeNow();
        }
    }
}
