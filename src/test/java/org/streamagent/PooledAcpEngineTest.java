package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;
import org.streamagent.bootstrap.engine.AcpEngineConfiguration;
import org.streamagent.bootstrap.engine.AcpEngineProperties;
import org.streamagent.bootstrap.engine.EngineHostPoolConfiguration;
import org.streamagent.bootstrap.engine.PiEngineConfiguration;
import org.streamagent.domain.accounting.CostPolicy;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.TokenBudgetPolicy;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.EngineHostPoolStore.*;
import org.streamagent.infrastructure.persistence.ModelUsageRetries;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.execution.ExternalEngineExecutor;
import org.streamagent.worker.model.ModelCapacity;
import org.streamagent.worker.model.ModelCapacitySettings;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.io.*;
import java.net.StandardProtocolFamily;
import java.net.URI;
import java.net.UnixDomainSocketAddress;
import java.net.http.*;
import java.nio.channels.Channels;
import java.nio.channels.ServerSocketChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Adapter integration with real H2 authority, HTTP proxy/accounting and tool dispatch. Only the
 * physical container boundary is injected; these tests do not claim native process-group proof.
 * Socket tests intentionally remain enabled for the scheduler's unrestricted frozen check.
 */
class PooledAcpEngineTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final EngineToolPolicy TOOLS = EngineToolPolicy.resourceOnly();
    private static final String SYNTHETIC_SECRET = "fixture-upstream-only";
    private static final String SSE =
            "data: {\"choices\":[{\"delta\":{\"content\":\"ok\"},\"finish_reason\":null}]}\n\n"
                    + "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}],"
                    + "\"usage\":{\"prompt_tokens\":2,\"completion_tokens\":1}}\n\n"
                    + "data: [DONE]\n\n";

    @Test
    void defaultsLoadNoEngineOrPoolAndIgnoreInactivePoolPaths() {
        new ApplicationContextRunner()
                .withUserConfiguration(
                        AcpEngineConfiguration.class,
                        EngineHostPoolConfiguration.class,
                        PiEngineConfiguration.class)
                .withPropertyValues("agent.execution.host-pool.root=/inactive/invalid/long/path")
                .run(
                        c -> {
                            assertNull(c.getStartupFailure());
                            assertTrue(c.getBeansOfType(ExecutionEngine.class).isEmpty());
                            assertTrue(c.getBeansOfType(EngineHostPool.class).isEmpty());
                            assertTrue(c.getBeansOfType(RunModelProxy.class).isEmpty());
                        });
    }

    private static MockEnvironment optedIn() {
        return new MockEnvironment()
                .withProperty("agent.execution.host-pool.enabled", "true")
                .withProperty("agent.execution.host-pool.image", "sha256:" + "a".repeat(64))
                .withProperty("agent.execution.acp.enabled", "true")
                .withProperty("agent.execution.engines.enabled", "true")
                .withProperty("agent.execution.engines.allowed", "pi@1.5.2");
    }

    @Test
    void poolOptInRejectsMissingAllowlistLegacyMixExternalSocketAndUnsupportedVendors() {
        for (var mutation :
                List.of(
                        Map.entry("agent.execution.acp.enabled", "false"),
                        Map.entry("agent.execution.engines.enabled", "false"),
                        Map.entry("agent.execution.engines.allowed", "pi"),
                        Map.entry("agent.execution.engines.allowed", "pi@1.5.3"),
                        Map.entry("agent.execution.pi.enabled", "true"),
                        Map.entry("agent.execution.pi.pool.enabled", "true"),
                        Map.entry("agent.execution.acp.socket-path", "/unowned.sock"),
                        Map.entry("agent.execution.acp.version", "1.5.3"),
                        Map.entry("agent.execution.acp.profile", "opencode"),
                        Map.entry("agent.execution.acp.profile", "codex"),
                        Map.entry("agent.execution.acp.profile", "claude-code"),
                        Map.entry("agent.execution.acp.profile", "gemini-cli"))) {
            var env = optedIn().withProperty(mutation.getKey(), mutation.getValue());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new EngineHostPoolConfiguration(env),
                    mutation.toString());
        }
        assertDoesNotThrow(() -> new EngineHostPoolConfiguration(optedIn()));
        // Profile/version normalization agrees with established ACP selection.
        assertDoesNotThrow(
                () ->
                        new EngineHostPoolConfiguration(
                                optedIn()
                                        .withProperty("agent.execution.acp.profile", " PI ")
                                        .withProperty("agent.execution.acp.version", " 1.5.2 ")));
    }

    @Test
    void unsupportedProfileFailsBeforeProxyOrDaemonBeansAndLegacyStillRequiresTransport(
            @TempDir Path root) {
        var properties = new AcpEngineProperties();
        properties.setWorkingRoot(root.toString());
        assertThrows(IllegalArgumentException.class, properties::validate);
        properties.validate(true);
        for (var p : AcpEngineProfile.rolloutOrder()) {
            properties.setProfile(p.engineId());
            var env = optedIn().withProperty("agent.execution.engines.allowed", p.key());
            if (p.equals(AcpEngineProfile.PI))
                assertDoesNotThrow(() -> new AcpEngineConfiguration(properties, env));
            else
                assertThrows(
                        IllegalArgumentException.class,
                        () -> new AcpEngineConfiguration(properties, env));
        }
    }

    @Test
    void springSelectsPooledAdapterOnlyWithExplicitOptInAndRetainsLegacyAcpSelection(
            @TempDir Path root) throws Exception {
        try (var x = new EngineHostPoolStoreTest.Fixture()) {
            var meters = new SimpleMeterRegistry();
            try {
                var models = new ModelSettings();
                models.setChatModel("synthetic");
                var costs = new CostPolicy(x.f.db, "");
                var capacity =
                        new ModelCapacity(
                                x.f.db,
                                x.f.store,
                                new ModelCapacitySettings(),
                                models,
                                new ExecutionTelemetry(Tracer.NOOP, meters));
                var runner =
                        new ApplicationContextRunner()
                                .withUserConfiguration(AcpEngineConfiguration.class)
                                .withBean(ObjectMapper.class, () -> JSON)
                                .withBean(JdbcTemplate.class, () -> x.f.db)
                                // The fixture's initialized store is shared as-is; this focused
                                // bootstrap test does not component-scan the full security graph.
                                .withInitializer(
                                        c ->
                                                c.getBeanFactory()
                                                        .registerSingleton(
                                                                "durableStore", x.f.store))
                                .withBean(ModelSettings.class, () -> models)
                                .withBean(ModelCapacity.class, () -> capacity)
                                .withBean(
                                        TokenBudgetPolicy.class,
                                        () -> new TokenBudgetPolicy(x.f.db, ""))
                                .withBean(
                                        ModelUsageRetries.class,
                                        () -> new ModelUsageRetries(x.f.db, meters))
                                .withBean(CostPolicy.class, () -> costs)
                                .withBean(EngineToolPolicy.class, () -> TOOLS)
                                .withPropertyValues(
                                        "agent.execution.acp.enabled=true",
                                        "agent.execution.engines.enabled=true",
                                        "agent.execution.acp.working-root=" + root,
                                        "agent.execution.engines.allowed=pi@1.5.2");
                var physical = new Physical();
                try (var pool = EngineHostPoolTest.pool(x, physical)) {
                    runner.withBean(EngineHostPool.class, () -> pool)
                            .withPropertyValues(
                                    "agent.execution.host-pool.enabled=true",
                                    "agent.execution.host-pool.image=sha256:" + "a".repeat(64))
                            .run(
                                    c -> {
                                        assertNull(c.getStartupFailure());
                                        assertInstanceOf(
                                                PooledAcpEngine.class,
                                                c.getBean(ExecutionEngine.class));
                                        assertEquals(
                                                "pi",
                                                c.getBean(ExecutionEngine.class).descriptor().id());
                                        assertEquals(0, physical.provisions.get());
                                    });
                }
                runner.withPropertyValues(
                                "agent.execution.host-pool.enabled=false",
                                "agent.execution.host-pool.root=/ignored/invalid/long/path",
                                "agent.execution.acp.socket-path=/unused.sock",
                                "agent.execution.acp.profile=opencode",
                                "agent.execution.engines.allowed=opencode@1")
                        .run(
                                c -> {
                                    assertNull(c.getStartupFailure());
                                    assertInstanceOf(
                                            AcpContainerEngine.class,
                                            c.getBean(ExecutionEngine.class));
                                    assertEquals(
                                            "opencode",
                                            c.getBean(ExecutionEngine.class).descriptor().id());
                                    assertTrue(c.getBeansOfType(EngineHostPool.class).isEmpty());
                                });
            } finally {
                meters.close();
            }
        }
    }

    /** A manually driven bridge peer; it neither grants model authority nor settles SQL itself. */
    private static final class Peer implements AcpContainerEngine.BridgeConnection {
        final Lease lease;
        final AcpContainerEngine.LaunchRequest request;
        final PipedInputStream input = new PipedInputStream(32768);
        final PipedOutputStream frames = new PipedOutputStream();
        final CompletableFuture<JsonNode> start = new CompletableFuture<>();
        final ByteArrayOutputStream command = new ByteArrayOutputStream();
        final OutputStream output =
                new OutputStream() {
                    public synchronized void write(int b) throws IOException {
                        if (b != '\n') {
                            command.write(b);
                            return;
                        }
                        JsonNode value = JSON.readTree(command.toByteArray());
                        command.reset();
                        if (value.path("type").asText().equals("start")) start.complete(value);
                    }
                };

        Peer(Lease lease, AcpContainerEngine.LaunchRequest request) throws IOException {
            this.lease = lease;
            this.request = request;
            frames.connect(input);
        }

        JsonNode started() throws Exception {
            return start.get(5, TimeUnit.SECONDS);
        }

        synchronized void send(Object frame) throws IOException {
            frames.write((JSON.writeValueAsString(frame) + "\n").getBytes(StandardCharsets.UTF_8));
            frames.flush();
        }

        void ready() throws Exception {
            send(Map.of("type", "ready", "requestId", started().path("requestId").asText()));
        }

        void complete(String text) throws Exception {
            send(
                    Map.of(
                            "type", "settled",
                            "requestId", started().path("requestId").asText(),
                            "turnResult", Map.of("status", "completed", "stopReason", "end_turn"),
                            "assurance",
                                    Map.of(
                                            "delivery", "finished",
                                            "transport", "response",
                                            "turnStatus", "completed",
                                            "failureCategory", "none",
                                            "cleanup", "owned_close_settled"),
                            "assistantText", text));
        }

        public InputStream input() {
            return input;
        }

        public OutputStream output() {
            return output;
        }

        public boolean isAlive() {
            return true;
        }

        public String workingDirectory() {
            return "/fixture/" + lease.id() + "/workspace";
        }

        public boolean stop(boolean force) {
            throw new AssertionError("physical stop must go through the lease-owning pool");
        }

        public void close() {
            try {
                frames.close();
                input.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class Physical extends EngineHostPoolTest.Physical {
        final Map<String, Peer> peers = new ConcurrentHashMap<>();

        @Override
        public AcpContainerEngine.BridgeConnection connect(
                Lease lease, AcpContainerEngine.LaunchRequest request) throws IOException {
            super.connect(lease, request);
            var peer = new Peer(lease, request);
            peers.put(lease.runId(), peer);
            return peer;
        }
    }

    private static ModelSettings models(DisposableServer upstream) {
        var models = new ModelSettings();
        models.setMode("compatible");
        models.setBaseUrl("http://127.0.0.1:" + upstream.port() + "/v1");
        models.setChatModel("synthetic");
        models.setApiKey(SYNTHETIC_SECRET);
        return models;
    }

    private static DisposableServer upstream(AtomicInteger status, AtomicInteger requests) {
        return HttpServer.create()
                .host("127.0.0.1")
                .port(0)
                .route(
                        routes ->
                                routes.post(
                                        "/v1/chat/completions",
                                        (req, res) -> {
                                            if (!("Bearer " + SYNTHETIC_SECRET)
                                                    .equals(
                                                            req.requestHeaders()
                                                                    .get("Authorization")))
                                                return res.status(401).send();
                                            requests.incrementAndGet();
                                            return req.receive()
                                                    .aggregate()
                                                    .then(
                                                            res.status(status.get())
                                                                    .header(
                                                                            "Content-Type",
                                                                            "text/event-stream")
                                                                    .sendString(
                                                                            Mono.just(
                                                                                    status.get()
                                                                                                    == 200
                                                                                            ? SSE
                                                                                            : "{\"error\":{\"message\":\"fixture-only\"}}"))
                                                                    .then());
                                        }))
                .bindNow(Duration.ofSeconds(5));
    }

    private static HttpResponse<String> post(HttpClient http, String url, String token, String body)
            throws Exception {
        return http.send(
                HttpRequest.newBuilder(URI.create(url))
                        .timeout(Duration.ofSeconds(5))
                        .header("Authorization", "Bearer " + token)
                        .header("Content-Type", "application/json")
                        .POST(HttpRequest.BodyPublishers.ofString(body))
                        .build(),
                HttpResponse.BodyHandlers.ofString());
    }

    private static void modelRequest(HttpClient http, Peer peer, int expectedStatus)
            throws Exception {
        var grant = peer.request.grant();
        assertEquals(
                expectedStatus,
                post(
                                http,
                                grant.baseUrl() + "/chat/completions",
                                grant.token(),
                                "{\"model\":\"synthetic\",\"messages\":[{\"role\":\"user\",\"content\":\"fixture-only\"}],\"stream\":true}")
                        .statusCode());
        await(() -> !grant.inFlight());
    }

    private static void await(BooleanSupplier condition) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) Thread.sleep(5);
        assertTrue(condition.getAsBoolean(), "bounded fixture condition did not complete");
    }

    private static ExecutionEngine.StartSpec spec(EngineToolCalls calls) {
        return new ExecutionEngine.StartSpec(
                new ExecutionEngineSelection("pi", "1.5.2", null),
                null,
                List.of(new Models.Message("user", "synthetic-only")),
                calls == null ? Set.of() : calls.definitions().keySet(),
                calls);
    }

    private static String outcome(
            EngineHostPoolStoreTest.Fixture x, DurableStore.Run run, String column) {
        assertTrue(Set.of("state", "outcome").contains(column));
        return x.f.db.queryForObject(
                "SELECT s."
                        + column
                        + " FROM agent_engine_pool_lease_state s JOIN"
                        + " agent_engine_pool_lease l ON l.lease_id=s.lease_id WHERE l.run_id=?",
                String.class,
                run.id());
    }

    private static PooledAcpEngine engine(
            EngineHostPool pool, Path root, RunModelProxy proxy, ModelSettings models) {
        return new PooledAcpEngine(
                AcpEngineProfile.PI,
                pool,
                root,
                JSON,
                proxy,
                models,
                false,
                TOOLS,
                true,
                Duration.ofSeconds(5));
    }

    @Test
    void independentRunsKeepTokensToolsWorkspacesAndKillDoesNotRevokeHealthyPeer(@TempDir Path root)
            throws Exception {
        var requests = new AtomicInteger();
        var upstream = upstream(new AtomicInteger(200), requests);
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON);
                var http = HttpClient.newHttpClient()) {
            var physical = new Physical();
            try (var pool = EngineHostPoolTest.pool(x, physical)) {
                var engine = engine(pool, root, proxy, models(upstream));
                var a = x.run();
                var b = x.run();
                var ctxA = EngineHostPoolTest.context(x, a);
                var ctxB = EngineHostPoolTest.context(x, b);
                var definition =
                        new EngineToolCalls.Definition(
                                "Fixture read", JSON.readTree("{\"type\":\"object\"}"));
                try (var toolsA =
                                new EngineToolCalls(
                                        Map.of("resource_read", definition),
                                        ctxA,
                                        request -> "evidence-a",
                                        TOOLS);
                        var toolsB =
                                new EngineToolCalls(
                                        Map.of("resource_read", definition),
                                        ctxB,
                                        request -> "evidence-b",
                                        TOOLS)) {
                    var runA = engine.start(spec(toolsA), ctxA);
                    var runB = engine.start(spec(toolsB), ctxB);
                    var eventsA = runA.events().collectList().toFuture();
                    var eventsB = runB.events().collectList().toFuture();
                    var peerA = physical.peers.get(a.id());
                    var peerB = physical.peers.get(b.id());
                    peerA.ready();
                    peerB.ready();
                    assertEquals(1, physical.provisions.get());
                    assertNotEquals(peerA.lease.slot(), peerB.lease.slot());
                    assertEquals(peerA.lease.partition(), peerB.lease.partition());
                    assertNotEquals(peerA.request.runDirectory(), peerB.request.runDirectory());
                    var third = x.run();
                    var thirdContext = EngineHostPoolTest.context(x, third);
                    try (var thirdTools =
                            new EngineToolCalls(
                                    Map.of("resource_read", definition),
                                    thirdContext,
                                    ignored -> "must-not-run",
                                    TOOLS)) {
                        var rejection =
                                assertThrows(
                                        EngineEvent.Failure.class,
                                        () -> engine.start(spec(thirdTools), thirdContext));
                        assertEquals(EngineEvent.Code.BACKPRESSURE, rejection.code());
                    }
                    assertEquals(2, physical.peers.size());
                    assertEquals(2, x.ledger.host(0).tasks());
                    assertTrue(Files.isDirectory(peerA.request.runDirectory()));
                    assertNotEquals(peerA.started().path("cwd"), peerB.started().path("cwd"));
                    assertNotEquals(peerA.request.grant().token(), peerB.request.grant().token());
                    var manifestA = peerA.request.toolServer().manifest();
                    var manifestB = peerB.request.toolServer().manifest();
                    assertNotEquals(manifestA.get("token"), manifestB.get("token"));
                    assertEquals(
                            peerB.request.grant().token(),
                            peerB.started().path("agentEnv").path("OPENAI_API_KEY").asText());
                    assertFalse(peerB.started().toString().contains(SYNTHETIC_SECRET));
                    assertFalse(peerB.started().has("agentCommand"));
                    // A tool token from the other run cannot dispatch a call on this server.
                    String call =
                            "{\"jsonrpc\":\"2.0\",\"id\":1,\"method\":\"tools/call\",\"params\":{\"name\":\"resource_read\",\"arguments\":{}}}";
                    assertEquals(
                            401,
                            post(
                                            http,
                                            (String) manifestB.get("url"),
                                            (String) manifestA.get("token"),
                                            call)
                                    .statusCode());
                    assertEquals(0, toolsB.callCount());
                    assertTrue(
                            runA.stop(
                                            ExecutionEngine.CancelReason.CANCELLED,
                                            ExecutionEngine.CancelStage.KILL)
                                    .block(Duration.ofSeconds(5)));
                    assertEquals(1, physical.stopped.size());
                    assertEquals("UNSETTLED", outcome(x, a, "outcome"));
                    assertEquals("CLEANED", outcome(x, a, "state"));
                    assertEquals(
                            false,
                            peerB.request.grant().diagnostics().get("grantRevokedAtSnapshot"));
                    assertFalse(Files.exists(peerA.request.runDirectory()));
                    assertTrue(Files.isDirectory(peerB.request.runDirectory()));
                    assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
                    modelRequest(http, peerB, 200);
                    // Use the actual Worker tool dispatch contract on the healthy peer.
                    var dispatch =
                            toolsB.events()
                                    .ofType(EngineEvent.ToolRequested.class)
                                    .subscribe(toolsB::execute);
                    try {
                        var response =
                                post(
                                        http,
                                        (String) manifestB.get("url"),
                                        (String) manifestB.get("token"),
                                        call);
                        assertEquals(200, response.statusCode());
                        assertTrue(response.body().contains("evidence-b"));
                        assertFalse(response.body().contains("evidence-a"));
                        assertEquals(1, toolsB.callCount());
                        assertEquals(0, toolsA.callCount());
                        peerB.complete("healthy-peer-final");
                        var events = eventsB.get(5, TimeUnit.SECONDS);
                        assertTrue(
                                events.contains(
                                        new EngineEvent.AssistantCompleted("healthy-peer-final")));
                        assertTrue(events.contains(new EngineEvent.Settled(false)));
                        assertEquals("ACCEPTED", outcome(x, b, "outcome"));
                    } finally {
                        dispatch.dispose();
                        assertTrue(
                                runB.stop(
                                                ExecutionEngine.CancelReason.FAILURE,
                                                ExecutionEngine.CancelStage.KILL)
                                        .block(Duration.ofSeconds(5)));
                        eventsA.get(5, TimeUnit.SECONDS);
                    }
                    assertEquals(1, requests.get());
                    assertEquals(0, x.ledger.activeCount(x.ledger.host(0)));
                    assertFalse(Files.exists(peerB.request.runDirectory()));
                    try (var children = Files.list(root)) {
                        assertTrue(children.findAny().isEmpty());
                    }
                }
            }
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void fourLayerSettlementRejectsForgedSuccessAndUpstreamErrorAndPreservesAccounting(
            @TempDir Path root) throws Exception {
        var status = new AtomicInteger(200);
        var requests = new AtomicInteger();
        var upstream = upstream(status, requests);
        var meters = new SimpleMeterRegistry();
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var retries = new ModelUsageRetries(x.f.db, meters);
                var http = HttpClient.newHttpClient()) {
            var models = models(upstream);
            var capacitySettings = new ModelCapacitySettings();
            capacitySettings.setEnabled(true);
            var capacity =
                    new ModelCapacity(
                            x.f.db,
                            x.f.store,
                            capacitySettings,
                            models,
                            new ExecutionTelemetry(Tracer.NOOP, meters));
            var tokens = new TokenBudgetPolicy(x.f.db, "", "", "observe-only");
            var physical = new Physical();
            try (var proxy =
                            new RunModelProxy(
                                    JSON,
                                    new ProxyModelAccounting(
                                            x.f.db, x.f.store, capacity, tokens, retries),
                                    TOOLS);
                    var pool = EngineHostPoolTest.pool(x, physical)) {
                var engine = engine(pool, root, proxy, models);
                assertFalse(engine.supportsModelOnlyReplay());
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                engine.validate(
                                        JSON.createObjectNode().put("agentCommand", "untrusted")));
                assertThrows(
                        ExecutionCapabilities.Unavailable.class,
                        () -> engine.validateTools(Set.of("bash")));
                // No model request, failed request, and genuine host-observed success respectively.
                for (int scenario : List.of(0, 401, 200)) {
                    status.set(scenario == 0 ? 200 : scenario);
                    var run = x.run();
                    var active = engine.start(spec(null), EngineHostPoolTest.context(x, run));
                    var result = active.events().collectList().toFuture();
                    var peer = physical.peers.get(run.id());
                    peer.ready();
                    assertTrue(peer.request.grant().metered());
                    if (scenario != 0) modelRequest(http, peer, scenario);
                    peer.complete("claimed-success");
                    var events = result.get(5, TimeUnit.SECONDS);
                    assertEquals(scenario == 200, events.contains(new EngineEvent.Settled(false)));
                    assertEquals(
                            scenario == 200 ? "ACCEPTED" : "REJECTED", outcome(x, run, "outcome"));
                    assertEquals(
                            scenario == 0 ? 0 : 1,
                            x.f.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                    Integer.class,
                                    run.id()));
                    if (scenario == 200) {
                        var usage =
                                x.f.db.queryForMap(
                                        "SELECT actual_input_tokens,actual_output_tokens FROM"
                                                + " agent_model_usage WHERE run_id=?",
                                        run.id());
                        assertEquals(2, ((Number) usage.get("actual_input_tokens")).intValue());
                        assertEquals(1, ((Number) usage.get("actual_output_tokens")).intValue());
                    }
                    if (scenario == 401)
                        assertNull(
                                x.f.db.queryForObject(
                                        "SELECT actual_output_tokens FROM agent_model_usage WHERE"
                                                + " run_id=?",
                                        Long.class,
                                        run.id()));
                    assertTrue(
                            active.stop(
                                            ExecutionEngine.CancelReason.FAILURE,
                                            ExecutionEngine.CancelStage.KILL)
                                    .block(Duration.ofSeconds(5)));
                    assertEquals("CLEANED", outcome(x, run, "state"));
                    assertEquals(
                            0,
                            x.f.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_model_permit", Integer.class));
                }
                assertEquals(2, requests.get());
                assertEquals(3, x.ledger.host(0).tasks());
            }
        } finally {
            meters.close();
            upstream.disposeNow();
        }
    }

    @Test
    void executorRefusesBusinessSuccessWhenPhysicalCleanupCannotBeProved(@TempDir Path root)
            throws Exception {
        var upstream = upstream(new AtomicInteger(200), new AtomicInteger());
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON);
                var http = HttpClient.newHttpClient();
                var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var physical = new Physical();
            physical.clean = false;
            try (var pool = EngineHostPoolTest.pool(x, physical)) {
                var engine = engine(pool, root, proxy, models(upstream));
                var run = x.run();
                var result =
                        executor.submit(
                                () ->
                                        new ExternalEngineExecutor(64, 1000)
                                                .execute(
                                                        engine,
                                                        spec(null),
                                                        EngineHostPoolTest.context(x, run),
                                                        ignored -> {}));
                await(() -> physical.peers.containsKey(run.id()));
                var peer = physical.peers.get(run.id());
                peer.ready();
                modelRequest(http, peer, 200);
                peer.complete("cannot-return-this-with-unknown-cleanup");
                var failure =
                        assertThrows(
                                ExecutionException.class, () -> result.get(10, TimeUnit.SECONDS));
                assertEquals(
                        EngineEvent.Code.STOP_FAILED,
                        assertInstanceOf(EngineEvent.Failure.class, failure.getCause()).code());
                assertEquals("ACCEPTED", outcome(x, run, "outcome"));
                assertEquals("RUNNING", outcome(x, run, "state"));
                assertEquals("QUARANTINED", x.ledger.host(0).state());
                assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
                assertEquals(1, physical.stopped.size());
                assertEquals(0, physical.disposals.get());
                assertThrows(
                        EngineEvent.Failure.class,
                        () -> engine.start(spec(null), EngineHostPoolTest.context(x, x.run())));
            }
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void staleEpochCannotPublishSuccessfulSettlementOrReleaseLease(@TempDir Path root)
            throws Exception {
        var upstream = upstream(new AtomicInteger(200), new AtomicInteger());
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var proxy = new RunModelProxy(JSON);
                var http = HttpClient.newHttpClient()) {
            var physical = new Physical();
            try (var pool = EngineHostPoolTest.pool(x, physical)) {
                var engine = engine(pool, root, proxy, models(upstream));
                var run = x.run();
                var active = engine.start(spec(null), EngineHostPoolTest.context(x, run));
                var result = active.events().collectList().toFuture();
                var peer = physical.peers.get(run.id());
                peer.ready();
                modelRequest(http, peer, 200);
                x.f.db.update(
                        "UPDATE agent_run SET execution_epoch=execution_epoch+1 WHERE run_id=?",
                        run.id());
                try {
                    peer.complete("stale-success");
                } catch (IOException closedByAuthorityWatchdog) {
                    // Maintenance may revoke the channel as soon as the epoch changes.
                }
                var events = result.get(5, TimeUnit.SECONDS);
                assertTrue(events.stream().anyMatch(EngineEvent.Failed.class::isInstance));
                assertFalse(events.contains(new EngineEvent.Settled(false)));
                assertFalse(
                        events.stream().anyMatch(EngineEvent.AssistantCompleted.class::isInstance));
                assertEquals("UNSETTLED", outcome(x, run, "outcome"));
                assertFalse(
                        active.stop(
                                        ExecutionEngine.CancelReason.FENCED,
                                        ExecutionEngine.CancelStage.KILL)
                                .block(Duration.ofSeconds(5)));
                assertEquals(1, x.ledger.activeCount(x.ledger.host(0)));
                assertEquals("QUARANTINED", x.ledger.host(0).state());
            }
        } finally {
            upstream.disposeNow();
        }
    }

    @Test
    void privateTransportIsDuplexAndRejectsMalformedTruncatedOversizedAndControlFrames()
            throws Exception {
        Path root = Files.createTempDirectory(Path.of("/tmp"), "eb-wire-");
        Path path = root.resolve("d-0-" + "a".repeat(24) + ".sock");
        try (var x = new EngineHostPoolStoreTest.Fixture();
                var executor = Executors.newVirtualThreadPerTaskExecutor();
                var server = ServerSocketChannel.open(StandardProtocolFamily.UNIX)) {
            var lease = x.running(x.run());
            assertEquals(0, lease.slot());
            var response =
                    JSON.createObjectNode()
                            .put("slot", lease.slot())
                            .put("runId", lease.runId())
                            .put("leaseGeneration", Long.toString(lease.generation()))
                            .put("dataPath", path.toString());
            var control = new EngineHostPoolControl(JSON);
            // These are refused before attempting to connect to the path.
            assertThrows(
                    IOException.class,
                    () ->
                            control.attach(
                                    root,
                                    response.deepCopy().put("leaseGeneration", "999"),
                                    lease));
            assertThrows(
                    IOException.class,
                    () ->
                            control.attach(
                                    root,
                                    response.deepCopy()
                                            .put(
                                                    "dataPath",
                                                    root.resolve("../unowned.sock").toString()),
                                    lease));
            assertThrows(
                    IOException.class,
                    () -> control.attach(root, response.deepCopy().put("slot", "0"), lease));
            server.bind(UnixDomainSocketAddress.of(path));
            var peer =
                    executor.submit(
                            () -> {
                                try (var socket = server.accept()) {
                                    String command =
                                            new BufferedReader(
                                                            new InputStreamReader(
                                                                    Channels.newInputStream(socket),
                                                                    StandardCharsets.UTF_8))
                                                    .readLine();
                                    JsonNode wire = JSON.readTree(command);
                                    assertEquals("2.0", wire.path("jsonrpc").asText());
                                    assertEquals(
                                            "streamagent/acp-bridge", wire.path("method").asText());
                                    assertEquals(
                                            "start", wire.path("params").path("type").asText());
                                    Channels.newOutputStream(socket)
                                            .write(
                                                    "{\"jsonrpc\":\"2.0\",\"method\":\"streamagent/acp-bridge\",\"params\":{\"type\":\"ready\",\"requestId\":\"wire\"}}\n"
                                                            .getBytes(StandardCharsets.UTF_8));
                                }
                                return null;
                            });
            try (var connection = control.attach(root, response, lease)) {
                var reading = executor.submit(() -> connection.input().readAllBytes());
                // A concurrent blocked read must not prevent the start command from being written.
                var writing =
                        executor.submit(
                                () -> {
                                    connection
                                            .output()
                                            .write(
                                                    "{\"type\":\"start\"}\n"
                                                            .getBytes(StandardCharsets.UTF_8));
                                    connection.output().flush();
                                    return null;
                                });
                writing.get(5, TimeUnit.SECONDS);
                var decoded = JSON.readTree(reading.get(5, TimeUnit.SECONDS));
                assertEquals("ready", decoded.path("type").asText());
                assertEquals("wire", decoded.path("requestId").asText());
                peer.get(5, TimeUnit.SECONDS);
            }
            String envelope =
                    "{\"jsonrpc\":\"2.0\",\"method\":\"streamagent/acp-bridge\",\"params\":{}}";
            for (String invalid :
                    List.of(
                            envelope + " {}\n",
                            envelope.substring(0, envelope.length() - 1) + ",\"params\":{}}\n",
                            envelope,
                            "{\"physicalOnly\":true,\"clean\":true}\n",
                            "{\"jsonrpc\":\"2.0\",\"method\":\"streamagent/acp-bridge\",\"params\":[]"
                                + " }\n",
                            "x".repeat(AcpBridgeProtocol.MAX_FRAME_BYTES + 1) + "\n")) {
                var sending =
                        executor.submit(
                                () -> {
                                    try (var socket = server.accept()) {
                                        Channels.newOutputStream(socket)
                                                .write(invalid.getBytes(StandardCharsets.UTF_8));
                                    } catch (IOException disconnectedAfterRejection) {
                                        // The client closes after refusing the bounded frame; no
                                        // cleanup is inferred.
                                    }
                                });
                try (var connection = control.attach(root, response, lease)) {
                    assertThrows(IOException.class, () -> connection.input().readAllBytes());
                }
                sending.get(5, TimeUnit.SECONDS);
            }
        } finally {
            Files.deleteIfExists(path);
            Files.delete(root);
        }
    }
}
