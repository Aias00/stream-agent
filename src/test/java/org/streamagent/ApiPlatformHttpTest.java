package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;

import java.net.*;
import java.net.http.*;
import java.time.Duration;
import java.util.*;

@SpringBootTest(
        webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties = {
            "server.address=127.0.0.1",
            "agent.grpc.port=0",
            "agent.api.enabled=true",
            "agent.api.allow-insecure-loopback=true",
            "agent.auth.enabled=true",
            "agent.auth.jwt-secret=",
            "agent.auth.issuer=",
            "agent.auth.audience=",
            "agent.auth.jwk-set-uri=",
            "agent.models.mode=compatible",
            "agent.models.chat-model=api-fixture",
            "agent.models.api-key=default-fixture-secret",
            "agent.login.enabled=false",
            "agent.admin.console-enabled=true",
            "agent.admin.cookie-secure=false",
            "agent.admin.key=" + AdminConsoleSecurityTest.KEY,
            "spring.datasource.url=jdbc:h2:mem:api-platform-http;MODE=MySQL;DB_CLOSE_DELAY=-1"
        })
class ApiPlatformHttpTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final List<Map<String, String>> modelRequests =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    static final reactor.netty.DisposableServer upstream =
            reactor.netty.http.server.HttpServer.create()
                    .host("127.0.0.1")
                    .port(0)
                    .route(
                            routes ->
                                    routes.post(
                                            "/v1/chat/completions",
                                            (req, res) ->
                                                    req.receive()
                                                            .aggregate()
                                                            .asString()
                                                            .flatMapMany(
                                                                    body -> {
                                                                        modelRequests.add(
                                                                                Map.of(
                                                                                        "body",
                                                                                        body,
                                                                                        "authorization",
                                                                                        Objects
                                                                                                .toString(
                                                                                                        req.requestHeaders()
                                                                                                                .get(
                                                                                                                        "Authorization"),
                                                                                                        "")));
                                                                        String answer =
                                                                                body.contains(
                                                                                                "invalid-output")
                                                                                        ? "not-json"
                                                                                        : "{\"answer\":\"generated\"}";
                                                                        if (body.contains(
                                                                                "stream-preview")) {
                                                                            try {
                                                                                var frames =
                                                                                        new ArrayList<
                                                                                                String>();
                                                                                for (String part :
                                                                                        List.of(
                                                                                                "{\"answer\":",
                                                                                                "\"streamed\"",
                                                                                                "}"))
                                                                                    frames.add(
                                                                                            "data: "
                                                                                                    + JSON
                                                                                                            .writeValueAsString(
                                                                                                                    Map
                                                                                                                            .of(
                                                                                                                                    "choices",
                                                                                                                                    List
                                                                                                                                            .of(
                                                                                                                                                    Map
                                                                                                                                                            .of(
                                                                                                                                                                    "delta",
                                                                                                                                                                    Map
                                                                                                                                                                            .of(
                                                                                                                                                                                    "content",
                                                                                                                                                                                    part)))))
                                                                                                    + "\n\n");
                                                                                frames.add(
                                                                                        "data:"
                                                                                            + " [DONE]\n\n");
                                                                                return res.header(
                                                                                                "Content-Type",
                                                                                                "text/event-stream")
                                                                                        .sendString(
                                                                                                reactor
                                                                                                        .core
                                                                                                        .publisher
                                                                                                        .Flux
                                                                                                        .fromIterable(
                                                                                                                frames)
                                                                                                        .delayElements(
                                                                                                                Duration
                                                                                                                        .ofMillis(
                                                                                                                                400)));
                                                                            } catch (
                                                                                    Exception
                                                                                            impossible) {
                                                                                throw new IllegalStateException(
                                                                                        impossible);
                                                                            }
                                                                        }
                                                                        try {
                                                                            return res.header(
                                                                                            "Content-Type",
                                                                                            "text/event-stream")
                                                                                    .sendString(
                                                                                            reactor
                                                                                                    .core
                                                                                                    .publisher
                                                                                                    .Flux
                                                                                                    .just(
                                                                                                            "data:"
                                                                                                                + " "
                                                                                                                    + JSON
                                                                                                                            .writeValueAsString(
                                                                                                                                    Map
                                                                                                                                            .of(
                                                                                                                                                    "choices",
                                                                                                                                                    List
                                                                                                                                                            .of(
                                                                                                                                                                    Map
                                                                                                                                                                            .of(
                                                                                                                                                                                    "delta",
                                                                                                                                                                                    Map
                                                                                                                                                                                            .of(
                                                                                                                                                                                                    "content",
                                                                                                                                                                                                    answer)))))
                                                                                                                    + "\n\n",
                                                                                                            "data:"
                                                                                                                + " [DONE]\n\n")
                                                                                                    .delaySubscription(
                                                                                                            body
                                                                                                                            .contains(
                                                                                                                                    "slow-profile")
                                                                                                                    ? Duration
                                                                                                                            .ofSeconds(
                                                                                                                                    3)
                                                                                                                    : Duration
                                                                                                                            .ZERO));
                                                                        } catch (
                                                                                Exception
                                                                                        impossible) {
                                                                            throw new IllegalStateException(
                                                                                    impossible);
                                                                        }
                                                                    })))
                    .bindNow();

    @org.springframework.test.context.DynamicPropertySource
    static void provider(org.springframework.test.context.DynamicPropertyRegistry registry) {
        registry.add("agent.models.base-url", () -> "http://127.0.0.1:" + upstream.port() + "/v1");
        registry.add(
                "agent.models.routes.secondary.base-url",
                () -> "http://127.0.0.1:" + upstream.port() + "/v1");
        registry.add("agent.models.routes.secondary.api-key", () -> "secondary-fixture-secret");
    }

    @AfterAll
    static void closeProvider() {
        upstream.disposeNow();
    }

    @LocalServerPort int port;
    @Autowired ApiAccess access;
    @Autowired AgentConfiguration agents;
    @Autowired org.streamagent.domain.admin.ExecutionCatalog catalog;

    record SseTask(String id, String client, ApiAccess.Issued credential) {}

    SseTask sseTask(String prefix, String input) throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        prefix,
                        0,
                        "SSE API",
                        "Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "test-admin");
        var schema = JSON.readTree("{\"type\":\"object\",\"additionalProperties\":true}");
        access.register(
                new ApiAccess.Capability(prefix, "1", prefix, schema, schema, 120), "test-admin");
        access.save(
                new ApiAccess.Client(
                        prefix,
                        prefix,
                        "test",
                        true,
                        0,
                        Set.of(prefix + "@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        var key =
                access.issue(
                        prefix,
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test-admin");
        var response =
                request(
                        "POST",
                        "/api/v1/tasks",
                        key.apiKey(),
                        prefix,
                        Map.of(
                                "capability_id",
                                prefix,
                                "capability_version",
                                "1",
                                "input",
                                Map.of("text", input)));
        assertEquals(202, response.statusCode(), response.body());
        return new SseTask(JSON.readTree(response.body()).path("id").asText(), prefix, key);
    }

    reactor.core.publisher.Flux<org.springframework.http.codec.ServerSentEvent<JsonNode>> subscribe(
            SseTask task, boolean preview, String cursor) {
        return subscribe(task, preview, cursor, null);
    }

    reactor.core.publisher.Flux<org.springframework.http.codec.ServerSentEvent<JsonNode>> subscribe(
            SseTask task, boolean preview, String cursor, String consumer) {
        var request =
                org.springframework.web.reactive.function.client.WebClient.create(
                                "http://127.0.0.1:" + port)
                        .get()
                        .uri(
                                "/api/v1/tasks/"
                                        + task.id()
                                        + "/events?preview="
                                        + preview
                                        + (consumer == null ? "" : "&consumer=" + consumer))
                        .header("X-API-Key", task.credential().apiKey())
                        .accept(org.springframework.http.MediaType.TEXT_EVENT_STREAM);
        if (cursor != null) request.header("Last-Event-ID", cursor);
        return request.retrieve()
                .bodyToFlux(
                        new org.springframework.core.ParameterizedTypeReference<
                                org.springframework.http.codec.ServerSentEvent<JsonNode>>() {});
    }

    @Test
    void durableConsumerOnlyAdvancesAfterExplicitBusinessAcknowledgement() throws Exception {
        var task = sseTask("consumer-http", "stream-preview");
        String key = task.credential().apiKey(),
                root = "/api/v1/tasks/" + task.id(),
                checkpoint = root + "/consumers/food";
        assertEquals(404, request("GET", checkpoint, key, null, null).statusCode());
        var frames =
                subscribe(task, false, null, "food")
                        .filter(e -> e.id() != null)
                        .collectList()
                        .block(Duration.ofSeconds(20));
        assertNotNull(frames);
        assertFalse(frames.isEmpty());
        assertTrue(frames.stream().noneMatch(e -> "task.preview".equals(e.event())));
        var state = JSON.readTree(request("GET", checkpoint, key, null, null).body());
        assertEquals("0", state.path("last_ack_seq").asText());
        assertTrue(state.path("last_ack_event_id").isNull());
        String first = frames.getFirst().id(), last = frames.getLast().id();
        var replay =
                subscribe(task, false, last, "food")
                        .filter(e -> e.id() != null)
                        .collectList()
                        .block(Duration.ofSeconds(10));
        assertNotNull(replay);
        assertEquals(
                first, replay.getFirst().id(), "Last-Event-ID cannot acknowledge business work");
        var readKey =
                access.issue(
                        task.client(),
                        new ApiAccess.KeyRequest(
                                Set.of("tasks:read"), System.currentTimeMillis() + 3600000),
                        "test-admin");
        for (String event : List.of(last, last, first)) {
            var ack =
                    request(
                            "POST",
                            checkpoint + "/ack",
                            readKey.apiKey(),
                            null,
                            Map.of("event_id", event));
            assertEquals(200, ack.statusCode(), ack.body());
            assertEquals(last, JSON.readTree(ack.body()).path("last_ack_event_id").asText());
        }
        var snapshot =
                subscribe(task, false, first, "food")
                        .filter(e -> e.data() != null)
                        .collectList()
                        .block(Duration.ofSeconds(10));
        assertNotNull(snapshot);
        assertEquals(1, snapshot.size());
        assertEquals("task.snapshot", snapshot.getFirst().event());
        var mismatch = request("GET", root + "/events?preview=true&consumer=food", key, null, null);
        assertEquals(409, mismatch.statusCode());
        assertTrue(mismatch.body().contains("CONSUMER_OPTIONS_MISMATCH"));
        assertEquals(
                400, request("GET", root + "/events?consumer=Food", key, null, null).statusCode());
        assertEquals(
                400,
                request(
                                "POST",
                                checkpoint + "/ack",
                                key,
                                null,
                                Map.of("event_id", task.id() + ":999999"))
                        .statusCode());
        assertEquals(
                400,
                request(
                                "POST",
                                checkpoint + "/ack",
                                key,
                                null,
                                Map.of("event_id", UUID.randomUUID() + ":1"))
                        .statusCode());
        for (String raw :
                List.of(
                        "{\"event_id\":\"" + last + "\",\"extra\":true}",
                        "{\"event_id\":\"" + last + "\",\"event_id\":\"" + last + "\"}",
                        "{\"event_id\":\"" + last + "\"} {}")) {
            var req =
                    HttpRequest.newBuilder(
                                    URI.create("http://127.0.0.1:" + port + checkpoint + "/ack"))
                            .header("X-API-Key", key)
                            .header("Content-Type", "application/json")
                            .POST(HttpRequest.BodyPublishers.ofString(raw))
                            .build();
            var bad = HttpClient.newHttpClient().send(req, HttpResponse.BodyHandlers.ofString());
            assertEquals(400, bad.statusCode());
            assertTrue(bad.body().contains("INVALID_EVENT_ACK"));
        }
        assertEquals(401, request("GET", checkpoint, null, null, null).statusCode());
        access.revoke(task.client(), task.credential().credential().id(), "test-admin");
        assertEquals(
                401,
                request("POST", checkpoint + "/ack", key, null, Map.of("event_id", last))
                        .statusCode());
    }

    @Test
    void sseStreamsBeforeCompletionAndReplaysWithTaskScopedCursors() throws Exception {
        var task = sseTask("http-sse", "stream-preview");
        var firstPreview = new java.util.concurrent.atomic.AtomicLong();
        var completed = new java.util.concurrent.atomic.AtomicLong();
        var frames =
                subscribe(task, true, null)
                        .filter(event -> event.data() != null)
                        .doOnNext(
                                event -> {
                                    if ("task.preview".equals(event.event()))
                                        firstPreview.compareAndSet(0, System.nanoTime());
                                    if ("task.completed".equals(event.event()))
                                        completed.set(System.nanoTime());
                                })
                        .collectList()
                        .block(Duration.ofSeconds(20));
        assertNotNull(frames);
        assertEquals("task.accepted", frames.getFirst().event());
        assertEquals("task.completed", frames.getLast().event());
        assertTrue(firstPreview.get() > 0);
        assertTrue(
                completed.get() - firstPreview.get() > Duration.ofMillis(200).toNanos(),
                "Preview must arrive before final completion, not be buffered until the end");
        assertEquals(
                "streamed",
                frames.getLast().data().path("result").path("data").path("answer").asText());
        var preview =
                frames.stream()
                        .filter(event -> "task.preview".equals(event.event()))
                        .findFirst()
                        .orElseThrow();
        assertEquals("UNVALIDATED", preview.data().path("validation").asText());
        var replay =
                subscribe(task, true, preview.id())
                        .filter(event -> event.data() != null)
                        .collectList()
                        .block(Duration.ofSeconds(10));
        assertNotNull(replay);
        assertEquals("task.completed", replay.getLast().event());
        assertFalse(replay.stream().anyMatch(event -> Objects.equals(event.id(), preview.id())));
        var noPreview =
                subscribe(task, false, null)
                        .filter(event -> event.data() != null)
                        .collectList()
                        .block(Duration.ofSeconds(10));
        assertNotNull(noPreview);
        assertFalse(noPreview.stream().anyMatch(event -> "task.preview".equals(event.event())));
        var snapshot =
                subscribe(task, false, frames.getLast().id())
                        .filter(event -> event.data() != null)
                        .single()
                        .block(Duration.ofSeconds(10));
        assertNotNull(snapshot);
        assertEquals("task.snapshot", snapshot.event());
        assertNull(snapshot.id());
        assertEquals("COMPLETED", snapshot.data().path("task").path("status").asText());
        var invalid =
                assertThrows(
                        org.springframework.web.reactive.function.client.WebClientResponseException
                                .class,
                        () ->
                                subscribe(task, false, task.id() + ":999999")
                                        .collectList()
                                        .block(Duration.ofSeconds(10)));
        assertEquals(400, invalid.getStatusCode().value());
        access.save(
                new ApiAccess.Client(
                        "sse-other",
                        "Other",
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        var other =
                access.issue(
                        "sse-other",
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test-admin");
        var foreign =
                assertThrows(
                        org.springframework.web.reactive.function.client.WebClientResponseException
                                .class,
                        () ->
                                subscribe(new SseTask(task.id(), "sse-other", other), false, null)
                                        .collectList()
                                        .block(Duration.ofSeconds(10)));
        assertEquals(404, foreign.getStatusCode().value());
    }

    @Test
    void sseRevocationClosesWithSanitizedEventAndDisconnectDoesNotCancelTask() throws Exception {
        var task = sseTask("http-sse-revoke", "slow-profile");
        var revoked = new java.util.concurrent.atomic.AtomicBoolean();
        var frames =
                subscribe(task, false, null)
                        .filter(event -> event.data() != null)
                        .publishOn(reactor.core.scheduler.Schedulers.boundedElastic())
                        .doOnNext(
                                event -> {
                                    if (revoked.compareAndSet(false, true))
                                        access.revoke(
                                                task.client(),
                                                task.credential().credential().id(),
                                                "test-admin");
                                })
                        .collectList()
                        .block(Duration.ofSeconds(20));
        assertNotNull(frames);
        assertEquals("stream.error", frames.getLast().event());
        assertEquals("INVALID_API_KEY", frames.getLast().data().path("code").asText());
        assertFalse(frames.getLast().data().path("retryable").asBoolean());
        assertNull(frames.getLast().id());
        var replacement =
                access.issue(
                        task.client(),
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test-admin");
        subscribe(new SseTask(task.id(), task.client(), replacement), false, null)
                .filter(event -> event.data() != null)
                .take(1)
                .blockLast(Duration.ofSeconds(10));
        assertEquals(
                "COMPLETED", terminal(task.id(), replacement.apiKey()).path("status").asText());
    }

    @Test
    void taskSseAndNativeWebSocketRemainUsableOnTheSameGateway() throws Exception {
        var task = sseTask("http-sse-ws-coexist", "stream-preview");
        var frames =
                subscribe(task, true, null)
                        .filter(event -> event.data() != null)
                        .collectList()
                        .toFuture();
        var nativeReply = new java.util.concurrent.CompletableFuture<JsonNode>();
        var socket =
                HttpClient.newHttpClient()
                        .newWebSocketBuilder()
                        .buildAsync(
                                URI.create("ws://127.0.0.1:" + port + "/ws"),
                                new WebSocket.Listener() {
                                    private final StringBuilder text = new StringBuilder();

                                    @Override
                                    public void onOpen(WebSocket websocket) {
                                        websocket.request(1);
                                    }

                                    @Override
                                    public java.util.concurrent.CompletionStage<?> onText(
                                            WebSocket websocket, CharSequence part, boolean last) {
                                        text.append(part);
                                        if (last)
                                            try {
                                                nativeReply.complete(
                                                        JSON.readTree(text.toString()));
                                            } catch (Exception failure) {
                                                nativeReply.completeExceptionally(failure);
                                            }
                                        websocket.request(1);
                                        return null;
                                    }

                                    @Override
                                    public void onError(WebSocket websocket, Throwable failure) {
                                        nativeReply.completeExceptionally(failure);
                                    }
                                })
                        .get(5, java.util.concurrent.TimeUnit.SECONDS);
        try {
            // This API-only identity fixture cannot create a native user session. The native
            // protocol must still respond with its normal pre-resume rejection after upgrade.
            socket.sendText("{\"type\":\"heartbeat\",\"request_id\":\"coexist\"}", true)
                    .get(5, java.util.concurrent.TimeUnit.SECONDS);
            var reply = nativeReply.get(5, java.util.concurrent.TimeUnit.SECONDS);
            assertEquals("command.nack", reply.path("type").asText());
            assertEquals("resume_required", reply.path("text").asText());
            var events = frames.get(15, java.util.concurrent.TimeUnit.SECONDS);
            assertTrue(events.stream().anyMatch(event -> "task.preview".equals(event.event())));
            assertEquals("task.completed", events.getLast().event());
        } finally {
            socket.abort();
            frames.cancel(true);
        }
        assertEquals(
                "COMPLETED",
                terminal(task.id(), task.credential().apiKey()).path("status").asText());
    }

    HttpResponse<String> request(String method, String path, String key, String idem, Object body)
            throws Exception {
        var builder =
                HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + path))
                        .timeout(Duration.ofSeconds(10));
        if (key != null) builder.header("X-API-Key", key);
        if (idem != null) builder.header("Idempotency-Key", idem);
        if (body != null) builder.header("Content-Type", "application/json");
        return HttpClient.newHttpClient()
                .send(
                        builder.method(
                                        method,
                                        body == null
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofString(
                                                        JSON.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    JsonNode terminal(String id, String key) throws Exception {
        long end = System.nanoTime() + Duration.ofSeconds(20).toNanos();
        while (System.nanoTime() < end) {
            var response = request("GET", "/api/v1/tasks/" + id, key, null, null);
            assertEquals(200, response.statusCode(), response.body());
            var task = JSON.readTree(response.body());
            if (!Set.of("QUEUED", "RUNNING").contains(task.path("status").asText())) return task;
            Thread.sleep(100);
        }
        throw new AssertionError("Worker did not finish task " + id);
    }

    HttpResponse<String> admin(String method, String path, Object body, String cookie, String csrf)
            throws Exception {
        String origin = "http://127.0.0.1:" + port;
        var builder =
                HttpRequest.newBuilder(URI.create(origin + "/api/admin/console" + path))
                        .timeout(Duration.ofSeconds(10))
                        .header("Origin", origin);
        if (cookie != null) builder.header("Cookie", cookie);
        if (csrf != null) builder.header("X-CSRF-Token", csrf);
        if (body != null) builder.header("Content-Type", "application/json");
        return HttpClient.newHttpClient()
                .send(
                        builder.method(
                                        method,
                                        body == null
                                                ? HttpRequest.BodyPublishers.noBody()
                                                : HttpRequest.BodyPublishers.ofString(
                                                        JSON.writeValueAsString(body)))
                                .build(),
                        HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void malformedCapabilitySchemasAreRejectedBeforePublicationOverHttp() throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        "schema-http",
                        0,
                        "Schema API",
                        "Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "test-admin");
        var login =
                admin("POST", "/login", Map.of("key", AdminConsoleSecurityTest.KEY), null, null);
        assertEquals(200, login.statusCode(), login.body());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var valid =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"]}");
        var malformed =
                List.of(
                        JSON.readTree("{\"type\":\"object\",\"required\":\"answer\"}"),
                        JSON.readTree(
                                "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"integer\",\"minimum\":\"zero\"}}}"));
        for (int i = 0; i < malformed.size(); i++) {
            String id = "schema.http." + i;
            var capability =
                    new ApiAccess.Capability(
                            id,
                            "1",
                            "schema-http",
                            i == 0 ? valid : malformed.get(i),
                            i == 0 ? malformed.get(i) : valid,
                            120);
            var response = admin("POST", "/integrations/capabilities", capability, cookie, csrf);
            assertEquals(400, response.statusCode(), response.body());
            assertTrue(
                    response.headers()
                            .firstValue("Content-Type")
                            .orElse("")
                            .contains("application/problem+json"));
            assertEquals("INVALID_REQUEST", JSON.readTree(response.body()).path("code").asText());
            assertFalse(response.body().contains("minimum"));
            assertFalse(response.body().contains("required"));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> access.definition(id, "1", false)).status);
        }
        var accepted =
                admin(
                        "POST",
                        "/integrations/capabilities",
                        new ApiAccess.Capability(
                                "schema.http.valid", "1", "schema-http", valid, valid, 120),
                        cookie,
                        csrf);
        assertEquals(200, accepted.statusCode(), accepted.body());
    }

    @Test
    void publicCapabilityListFiltersGrantsBeforeCatalogLimits() throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        "catalog-http",
                        0,
                        "Catalog API",
                        "Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "test-admin");
        var schema = JSON.readTree("{\"type\":\"object\"}");
        for (int i = 0; i < 100; i++)
            access.register(
                    new ApiAccess.Capability(
                            "a.catalog.http." + String.format(Locale.ROOT, "%03d", i),
                            "1",
                            "catalog-http",
                            schema,
                            schema,
                            120),
                    "test-admin");
        for (String version : List.of("1", "2", "3"))
            access.register(
                    new ApiAccess.Capability(
                            "z.catalog.http", version, "catalog-http", schema, schema, 120),
                    "test-admin");
        access.enableCapability("z.catalog.http", "3", false, "test-admin");
        access.save(
                new ApiAccess.Client(
                        "catalog-client",
                        "Catalog",
                        "test",
                        true,
                        0,
                        Set.of("z.catalog.http@1", "z.catalog.http@2", "z.catalog.http@3"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        var key =
                access.issue(
                        "catalog-client",
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test-admin");
        var response = request("GET", "/api/v1/capabilities", key.apiKey(), null, null);
        assertEquals(200, response.statusCode(), response.body());
        var items = JSON.readTree(response.body()).path("items");
        assertEquals(2, items.size(), response.body());
        var versions = new HashSet<String>();
        for (var item : items) {
            assertEquals("z.catalog.http", item.path("id").asText());
            versions.add(item.path("version").asText());
        }
        assertEquals(Set.of("1", "2"), versions);
        access.save(
                new ApiAccess.Client(
                        "catalog-empty",
                        "Empty",
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        var emptyKey =
                access.issue(
                        "catalog-empty",
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test-admin");
        var empty = request("GET", "/api/v1/capabilities", emptyKey.apiKey(), null, null);
        assertEquals(200, empty.statusCode(), empty.body());
        assertEquals(0, JSON.readTree(empty.body()).path("items").size());
    }

    @Test
    void administratorKeyListingShowsAllActiveCredentialsAndPaginatesHistory() throws Exception {
        access.save(
                new ApiAccess.Client(
                        "key-page-http",
                        "Key pages",
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        var historical = new HashSet<String>();
        var active = new HashSet<String>();
        for (int i = 0; i < 2; i++) {
            var issued =
                    access.issue(
                            "key-page-http",
                            new ApiAccess.KeyRequest(
                                    ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                            "test-admin");
            historical.add(issued.credential().id());
            access.revoke("key-page-http", issued.credential().id(), "test-admin");
        }
        for (int i = 0; i < 2; i++)
            active.add(
                    access.issue(
                                    "key-page-http",
                                    new ApiAccess.KeyRequest(
                                            ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                    "test-admin")
                            .credential()
                            .id());
        var login =
                admin("POST", "/login", Map.of("key", AdminConsoleSecurityTest.KEY), null, null);
        assertEquals(200, login.statusCode(), login.body());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0];
        String path = "/integrations/clients/key-page-http/keys";
        var response = admin("GET", path + "?limit=1", null, cookie, null);
        assertEquals(200, response.statusCode(), response.body());
        var first = JSON.readTree(response.body());
        assertEquals(3, first.path("items").size(), response.body());
        var seen = new HashSet<String>();
        for (var item : first.path("items")) seen.add(item.path("id").asText());
        assertTrue(seen.containsAll(active));
        String cursor = first.path("nextCursor").asText();
        assertFalse(cursor.isBlank());
        var more =
                admin(
                        "GET",
                        path
                                + "?limit=1&cursor="
                                + URLEncoder.encode(
                                        cursor, java.nio.charset.StandardCharsets.UTF_8),
                        null,
                        cookie,
                        null);
        assertEquals(200, more.statusCode(), more.body());
        var second = JSON.readTree(more.body());
        assertEquals(1, second.path("items").size());
        assertTrue(second.path("nextCursor").isNull());
        var last = second.path("items").get(0);
        assertTrue(last.path("revoked").asBoolean());
        assertTrue(seen.add(last.path("id").asText()));
        assertEquals(4, seen.size());
        assertTrue(seen.containsAll(historical));
        for (String query : List.of("?limit=0", "?limit=101", "?cursor=invalid"))
            assertEquals(400, admin("GET", path + query, null, cookie, null).statusCode(), query);
        access.save(
                new ApiAccess.Client(
                        "key-page-other",
                        "Other",
                        "test",
                        true,
                        0,
                        Set.of(),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        var foreign =
                admin(
                        "GET",
                        "/integrations/clients/key-page-other/keys?cursor="
                                + URLEncoder.encode(
                                        cursor, java.nio.charset.StandardCharsets.UTF_8),
                        null,
                        cookie,
                        null);
        assertEquals(400, foreign.statusCode(), foreign.body());
        assertEquals("INVALID_KEY_CURSOR", JSON.readTree(foreign.body()).path("code").asText());
    }

    @Test
    void executionManagementRequiresAdministratorCookieAndCsrfAndNeverRevealsRouteSecrets()
            throws Exception {
        String path = "/integrations/model-bindings";
        assertEquals(401, admin("GET", path, null, null, null).statusCode());
        var login =
                admin("POST", "/login", Map.of("key", AdminConsoleSecurityTest.KEY), null, null);
        assertEquals(200, login.statusCode(), login.body());
        String cookie = login.headers().firstValue("Set-Cookie").orElseThrow().split(";", 2)[0],
                csrf = JSON.readTree(login.body()).path("csrfToken").asText();
        var binding =
                new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                        "managed", 0, "Managed", true, "secondary", "managed-model");
        assertEquals(403, admin("PUT", path + "/managed", binding, cookie, null).statusCode());
        var saved = admin("PUT", path + "/managed", binding, cookie, csrf);
        assertEquals(200, saved.statusCode(), saved.body());
        assertEquals(1, JSON.readTree(saved.body()).path("revision").asInt());
        assertEquals(409, admin("PUT", path + "/managed", binding, cookie, csrf).statusCode());
        var list = admin("GET", path, null, cookie, null);
        assertEquals(200, list.statusCode());
        assertFalse(list.body().contains("fixture-secret"));
        var routes = admin("GET", "/integrations/model-routes", null, cookie, null);
        assertEquals(200, routes.statusCode());
        assertTrue(routes.body().contains("secondary"));
        assertFalse(routes.body().contains("http://"));
        var unavailable =
                new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                        "unavailable", 0, "Unavailable", false, "removed-route", "example-model");
        var disabled = admin("PUT", path + "/unavailable", unavailable, cookie, csrf);
        assertEquals(200, disabled.statusCode(), disabled.body());
        var reenabled =
                new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                        unavailable.id(),
                        1,
                        unavailable.name(),
                        true,
                        unavailable.route(),
                        unavailable.model());
        assertEquals(
                400, admin("PUT", path + "/unavailable", reenabled, cookie, csrf).statusCode());
        var replaced =
                new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                        unavailable.id(),
                        1,
                        unavailable.name(),
                        true,
                        "default",
                        unavailable.model());
        assertEquals(200, admin("PUT", path + "/unavailable", replaced, cookie, csrf).statusCode());
        var profile =
                new org.streamagent.domain.model.ExecutionSelection.ExecutionProfile(
                        "managed-profile", 0, "Managed", true, 120, 90, 15, 16000, 2048, 64000);
        assertEquals(
                200,
                admin(
                                "PUT",
                                "/integrations/execution-profiles/managed-profile",
                                profile,
                                cookie,
                                csrf)
                        .statusCode());
    }

    @Test
    void workerProducesValidatedResultsAndRejectsMalformedProviderOutputOverHttp()
            throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        "api-worker",
                        0,
                        "Worker API",
                        "Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "test-admin");
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"text\":{\"type\":\"string\"}},\"required\":[\"text\"],\"additionalProperties\":false}");
        var output =
                JSON.readTree(
                        "{\"type\":\"object\",\"properties\":{\"answer\":{\"type\":\"string\"}},\"required\":[\"answer\"],\"additionalProperties\":false}");
        access.register(
                new ApiAccess.Capability("worker.generate", "1", "api-worker", input, output, 120),
                "test-admin");
        access.save(
                new ApiAccess.Client(
                        "worker-client",
                        "Worker",
                        "test",
                        true,
                        0,
                        Set.of("worker.generate@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        String key =
                access.issue(
                                "worker-client",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "test-admin")
                        .apiKey();
        for (String text : List.of("valid-output", "invalid-output")) {
            var body =
                    Map.of(
                            "capability_id",
                            "worker.generate",
                            "capability_version",
                            "1",
                            "input",
                            Map.of("text", text));
            var submitted = request("POST", "/api/v1/tasks", key, text, body);
            assertEquals(202, submitted.statusCode(), submitted.body());
            String id = JSON.readTree(submitted.body()).path("id").asText();
            var task = terminal(id, key);
            var result = request("GET", "/api/v1/tasks/" + id + "/result", key, null, null);
            if (text.equals("valid-output")) {
                assertEquals("COMPLETED", task.path("status").asText(), task.toString());
                assertEquals(200, result.statusCode(), result.body());
                assertEquals(
                        "generated",
                        JSON.readTree(result.body()).path("data").path("answer").asText());
            } else {
                assertEquals("FAILED", task.path("status").asText(), task.toString());
                assertEquals(422, result.statusCode(), result.body());
                assertFalse(result.body().contains("not-json"));
            }
        }
    }

    @Test
    void modelAndCredentialsRoutePerPublishedCapabilityAndProfileDeadlineIsEnforced()
            throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        "api-routed",
                        0,
                        "Routed API",
                        "Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "test-admin");
        var schema = JSON.readTree("{\"type\":\"object\",\"additionalProperties\":true}");
        catalog.save(
                new org.streamagent.domain.model.ExecutionSelection.ExecutionProfile(
                        "short-profile", 0, "Short", true, 10, 1, 1, 16000, 128, 64000),
                "test-admin");
        for (String route : List.of("default", "secondary")) {
            catalog.save(
                    new org.streamagent.domain.model.ExecutionSelection.ModelBinding(
                            "model-" + route, 0, route, true, route, "selected-" + route),
                    "test-admin");
            access.register(
                    new ApiAccess.Capability(
                            "routed." + route,
                            "1",
                            "api-routed",
                            schema,
                            schema,
                            120,
                            "model-" + route,
                            null),
                    "test-admin");
        }
        access.register(
                new ApiAccess.Capability(
                        "routed.short",
                        "1",
                        "api-routed",
                        schema,
                        schema,
                        120,
                        "model-secondary",
                        "short-profile"),
                "test-admin");
        access.save(
                new ApiAccess.Client(
                        "routed-client",
                        "Routed",
                        "test",
                        true,
                        0,
                        Set.of("routed.default@1", "routed.secondary@1", "routed.short@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        String key =
                access.issue(
                                "routed-client",
                                new ApiAccess.KeyRequest(
                                        ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                                "test-admin")
                        .apiKey();
        var ids = new LinkedHashMap<String, String>();
        for (String route : List.of("default", "secondary", "short")) {
            var response =
                    request(
                            "POST",
                            "/api/v1/tasks",
                            key,
                            "routing-" + route,
                            Map.of(
                                    "capability_id",
                                    "routed." + route,
                                    "capability_version",
                                    "1",
                                    "input",
                                    Map.of(
                                            "text",
                                            route.equals("short")
                                                    ? "slow-profile"
                                                    : "routing-" + route)));
            assertEquals(202, response.statusCode(), response.body());
            ids.put(route, JSON.readTree(response.body()).path("id").asText());
        }
        for (var entry : ids.entrySet())
            assertEquals(
                    entry.getKey().equals("short") ? "FAILED" : "COMPLETED",
                    terminal(entry.getValue(), key).path("status").asText());
        for (String route : List.of("default", "secondary")) {
            var observed =
                    modelRequests.stream()
                            .filter(r -> r.get("body").contains("routing-" + route))
                            .findFirst()
                            .orElseThrow();
            assertEquals(
                    "selected-" + route,
                    JSON.readTree(observed.get("body")).path("model").asText());
            assertEquals(
                    "Bearer "
                            + (route.equals("default")
                                    ? "default-fixture-secret"
                                    : "secondary-fixture-secret"),
                    observed.get("authorization"));
        }
        var slow =
                modelRequests.stream()
                        .filter(r -> r.get("body").contains("slow-profile"))
                        .findFirst()
                        .orElseThrow();
        assertEquals(128, JSON.readTree(slow.get("body")).path("max_completion_tokens").asInt());
        assertFalse(access.encode(access.adminCapabilities()).contains("fixture-secret"));
    }

    @Test
    void standardHttpEntryAuthenticatesWithOnlyApiKeyAndNeverGrantsConsoleAccess()
            throws Exception {
        agents.create(
                new AgentConfiguration.Configuration(
                        "api-http",
                        0,
                        "HTTP API",
                        "Return JSON.",
                        true,
                        16000,
                        0,
                        1,
                        16000,
                        2048,
                        64000,
                        List.of(),
                        1,
                        0,
                        0),
                "test-admin");
        var schema = JSON.readTree("{\"type\":\"object\",\"additionalProperties\":true}");
        access.register(
                new ApiAccess.Capability("http.generate", "1", "api-http", schema, schema, 120),
                "test-admin");
        access.save(
                new ApiAccess.Client(
                        "http-client",
                        "HTTP",
                        "test",
                        true,
                        0,
                        Set.of("http.generate@1"),
                        ApiAccess.SCOPES,
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "test-admin");
        var issued =
                access.issue(
                        "http-client",
                        new ApiAccess.KeyRequest(
                                ApiAccess.SCOPES, System.currentTimeMillis() + 3600000),
                        "test-admin");
        var unauthorized = request("GET", "/api/v1/capabilities", null, null, null);
        assertEquals(401, unauthorized.statusCode());
        assertTrue(
                unauthorized
                        .headers()
                        .firstValue("Content-Type")
                        .orElse("")
                        .contains("application/problem+json"));
        assertEquals("no-store", unauthorized.headers().firstValue("Cache-Control").orElse(""));
        assertEquals(
                200,
                request("GET", "/api/v1/capabilities", issued.apiKey(), null, null).statusCode());
        var body =
                Map.of(
                        "capability_id",
                        "http.generate",
                        "capability_version",
                        "1",
                        "input",
                        Map.of("text", "hello"));
        var submitted = request("POST", "/api/v1/tasks", issued.apiKey(), "same-request", body);
        assertEquals(202, submitted.statusCode(), submitted.body());
        var task = JSON.readTree(submitted.body());
        String id = task.path("id").asText();
        assertFalse(id.isBlank());
        assertEquals(
                id,
                JSON.readTree(
                                request(
                                                "POST",
                                                "/api/v1/tasks",
                                                issued.apiKey(),
                                                "same-request",
                                                body)
                                        .body())
                        .path("id")
                        .asText());
        assertEquals(
                200,
                request("GET", "/api/v1/tasks/" + id, issued.apiKey(), null, null).statusCode());
        assertNotEquals(
                200,
                request(
                                "GET",
                                "/api/admin/console/integrations/clients",
                                issued.apiKey(),
                                null,
                                null)
                        .statusCode());
        access.revoke("http-client", issued.credential().id(), "test-admin");
        assertEquals(
                401,
                request("GET", "/api/v1/tasks/" + id, issued.apiKey(), null, null).statusCode());
    }
}
