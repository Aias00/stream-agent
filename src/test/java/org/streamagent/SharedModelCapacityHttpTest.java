package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.CompatibleModels;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.model.ModelCapacity;
import org.streamagent.worker.model.ModelCapacitySettings;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

class SharedModelCapacityHttpTest {
    private static final List<Models.Message> MESSAGES =
            List.of(new Models.Message("user", "hello"));

    private enum Reply {
        NEVER,
        HEARTBEATS,
        TOOL
    }

    private static final String FINISH =
            "data:"
                + " {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    private static final String TOOL =
            "data:"
                + " {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"clock_1\",\"type\":\"function\",\"function\":{\"name\":\"clock_now\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture db = new DurableStoreTest.Fixture("h2");
        final ObjectMapper json = new ObjectMapper();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final AtomicInteger requests = new AtomicInteger();
        final CountDownLatch requested = new CountDownLatch(1), cancelled = new CountDownLatch(1);
        final DisposableServer server;
        final ModelSettings models = new ModelSettings();
        final ModelCapacitySettings limits = new ModelCapacitySettings();
        final ModelCapacity capacity;
        final ModelBudget budget;
        final CompatibleModels client;

        Fixture(Reply reply, int seconds) {
            server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .route(
                                    routes ->
                                            routes.post(
                                                    "/v1/chat/completions",
                                                    (request, response) ->
                                                            request.receive()
                                                                    .aggregate()
                                                                    .then(
                                                                            Mono.defer(
                                                                                    () -> {
                                                                                        int
                                                                                                ordinal =
                                                                                                        requests
                                                                                                                .incrementAndGet();
                                                                                        requested
                                                                                                .countDown();
                                                                                        Flux<String>
                                                                                                body =
                                                                                                        switch (reply) {
                                                                                                            case NEVER ->
                                                                                                                    Flux
                                                                                                                            .never();
                                                                                                            case HEARTBEATS ->
                                                                                                                    Flux
                                                                                                                            .interval(
                                                                                                                                    Duration
                                                                                                                                            .ofMillis(
                                                                                                                                                    50))
                                                                                                                            .map(
                                                                                                                                    ignored ->
                                                                                                                                            "data:"
                                                                                                                                                + " {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n");
                                                                                                            case TOOL ->
                                                                                                                    Flux
                                                                                                                            .just(
                                                                                                                                    ordinal
                                                                                                                                                    == 1
                                                                                                                                            ? TOOL
                                                                                                                                            : FINISH);
                                                                                                        };
                                                                                        return response.header(
                                                                                                        "Content-Type",
                                                                                                        "text/event-stream")
                                                                                                .sendString(
                                                                                                        body
                                                                                                                .doOnCancel(
                                                                                                                        cancelled
                                                                                                                                ::countDown))
                                                                                                .then();
                                                                                    }))))
                            .bindNow();
            models.setMode("compatible");
            models.setChatModel("fixture");
            models.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
            limits.setEnabled(true);
            limits.setMaxCallSeconds(seconds);
            limits.getBuckets().get("default").setMaxConcurrent(1);
            capacity = new ModelCapacity(db.db, db.store, limits, models, telemetry);
            budget = new ModelBudget(db.db, db.store, models);
            ReflectionTestUtils.setField(budget, "capacity", capacity);
            client = new CompatibleModels(models, json, null, capacity);
        }

        DurableStore.Run run() {
            var binding = DurableStoreTest.bind(db.store);
            return db.store.claim(
                    db.store.accept(binding, DurableStoreTest.command(1, "hello")).runId(),
                    "model-capacity-http",
                    30000);
        }

        int permits() {
            return db.db.queryForObject("SELECT COUNT(*) FROM agent_model_permit", Integer.class);
        }

        int usage() {
            return db.db.queryForObject("SELECT COUNT(*) FROM agent_model_usage", Integer.class);
        }

        @Override
        public void close() {
            server.disposeNow();
            db.close();
            meters.close();
        }
    }

    @Test
    void rejectedCapacityAndUnscopedCallsNeverReachHttp() {
        try (var f = new Fixture(Reply.NEVER, 10)) {
            assertEquals(
                    "model_capacity_requires_run_scope",
                    assertThrows(IllegalStateException.class, () -> f.client.chat(MESSAGES))
                            .getMessage());
            try (var scope = f.budget.open(f.run())) {
                f.client.chat(MESSAGES);
                assertEquals(1, f.permits());
                assertEquals(
                        "model_capacity_exceeded",
                        assertThrows(ModelCapacity.Limited.class, () -> f.client.chat(MESSAGES))
                                .code());
                assertEquals(
                        1,
                        f.usage(),
                        "rejected admission must roll back the run budget reservation");
                assertEquals(0, f.requests.get());
            }
            assertEquals(
                    0, f.permits(), "an unstarted request must be cleaned when its scope closes");
        }
    }

    @Test
    void duplicateSubscriptionDoesNotRetireAnActiveRequestAndScopeCloseCancelsIt()
            throws Exception {
        try (var f = new Fixture(Reply.NEVER, 10)) {
            Flux<String> stream;
            try (var scope = f.budget.open(f.run())) {
                stream = f.client.chat(MESSAGES);
                var subscription = stream.subscribe(ignored -> {}, ignored -> {});
                try {
                    assertTrue(f.requested.await(3, TimeUnit.SECONDS));
                    assertEquals(
                            "model_request_unavailable_or_resubscribed",
                            assertThrows(
                                            IllegalStateException.class,
                                            () -> stream.collectList().block(Duration.ofSeconds(2)))
                                    .getMessage());
                    assertEquals(
                            "model_capacity_exceeded",
                            assertThrows(ModelCapacity.Limited.class, () -> f.client.chat(MESSAGES))
                                    .code(),
                            "a rejected second subscription must not release the first");
                    assertEquals(1, f.requests.get());
                    assertEquals(1, f.permits());
                    // Scope release must own cancellation even when a wrapper subscribed
                    // separately.
                    scope.close();
                    assertTrue(f.cancelled.await(3, TimeUnit.SECONDS));
                    assertEquals(0, f.permits());
                } finally {
                    subscription.dispose();
                }
            }
            assertThrows(
                    IllegalStateException.class,
                    () -> stream.collectList().block(Duration.ofSeconds(2)));
            assertEquals(1, f.requests.get());
        }
    }

    @Test
    void scopeCloseRetiresARequestThatWasNeverSubscribed() {
        try (var f = new Fixture(Reply.NEVER, 10)) {
            Flux<String> stream;
            try (var scope = f.budget.open(f.run())) {
                stream = f.client.chat(MESSAGES);
            }
            assertEquals(0, f.permits());
            assertThrows(
                    IllegalStateException.class,
                    () -> stream.collectList().block(Duration.ofSeconds(2)));
            assertEquals(0, f.requests.get());
        }
    }

    @Test
    void anOuterTransactionCannotStartAnUncommittedModelRequest() {
        try (var f = new Fixture(Reply.NEVER, 10);
                var scope = f.budget.open(f.run())) {
            var failure =
                    assertThrows(
                            IllegalStateException.class,
                            () -> f.db.store.transaction(() -> f.client.chat(MESSAGES)));
            assertEquals(
                    "model invocation cannot hold an outer database transaction",
                    failure.getMessage());
            assertEquals(0, f.usage());
            assertEquals(0, f.permits());
            assertEquals(0, f.requests.get());
        }
    }

    @Test
    void retiringBetweenSubscriptionAndTransportAttachmentPreventsLateHttp() throws Exception {
        var preparing = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var mapper =
                new ObjectMapper() {
                    @Override
                    public <T extends com.fasterxml.jackson.databind.JsonNode> T valueToTree(
                            Object value) {
                        preparing.countDown();
                        try {
                            if (!resume.await(3, TimeUnit.SECONDS))
                                throw new IllegalStateException("test preparation timed out");
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException(interrupted);
                        }
                        return super.valueToTree(value);
                    }
                };
        try (var f = new Fixture(Reply.NEVER, 10);
                var scope = f.budget.open(f.run());
                var subscribers = Executors.newVirtualThreadPerTaskExecutor()) {
            var client = new CompatibleModels(f.models, mapper, null, f.capacity);
            var stream = client.chat(MESSAGES);
            var result = subscribers.submit(() -> stream.subscribe(ignored -> {}, ignored -> {}));
            try {
                assertTrue(preparing.await(3, TimeUnit.SECONDS));
                scope.releaseTurn();
                assertEquals(0, f.permits());
            } finally {
                resume.countDown();
            }
            var subscription = result.get(3, TimeUnit.SECONDS);
            try {
                assertEquals(0, f.requests.get());
            } finally {
                subscription.dispose();
            }
        } finally {
            resume.countDown();
        }
    }

    @Test
    void hardDeadlineStopsAContinuouslyProducingUpstream() throws Exception {
        try (var f = new Fixture(Reply.HEARTBEATS, 1);
                var scope = f.budget.open(f.run())) {
            var seen = new AtomicInteger();
            var failure =
                    assertThrows(
                            ModelCapacity.Limited.class,
                            () ->
                                    f.client
                                            .chat(MESSAGES)
                                            .doOnNext(ignored -> seen.incrementAndGet())
                                            .collectList()
                                            .block(Duration.ofSeconds(5)));
            assertEquals("model_capacity_call_expired", failure.code());
            assertTrue(seen.get() > 0, "active deltas must not reset the total call deadline");
            assertTrue(f.cancelled.await(3, TimeUnit.SECONDS));
            scope.releaseTurn();
            assertEquals(0, f.permits());
        }
    }

    @Test
    void admissionDeadlineIncludesTimeBeforeSubscription() throws Exception {
        try (var f = new Fixture(Reply.NEVER, 1);
                var scope = f.budget.open(f.run())) {
            var stream = f.client.chat(MESSAGES);
            Thread.sleep(1100);
            assertEquals(
                    "model_capacity_call_expired",
                    assertThrows(
                                    ModelCapacity.Limited.class,
                                    () -> stream.collectList().block(Duration.ofSeconds(3)))
                            .code());
            assertEquals(0, f.requests.get());
            scope.releaseTurn();
            assertEquals(0, f.permits());
        }
    }

    @Test
    void aDisabledWorkerCannotBypassTheSharedEnabledPolicy() {
        try (var f = new Fixture(Reply.NEVER, 10)) {
            f.capacity.checkConfiguration();
            var disabled =
                    new ModelCapacity(
                            f.db.db,
                            f.db.store,
                            new ModelCapacitySettings(),
                            f.models,
                            f.telemetry);
            var client = new CompatibleModels(f.models, f.json, null, disabled);
            assertEquals(
                    "model_capacity_policy_mismatch",
                    assertThrows(ModelCapacity.Limited.class, () -> client.chat(MESSAGES)).code());
            assertEquals(0, f.requests.get());
        }
    }

    @Test
    void workerReleasesChatCapacityBeforeExecutingToolsAndTheNextTurn() throws Exception {
        try (var f = new Fixture(Reply.TOOL, 10)) {
            var memory = new MemoryService(f.db.db, f.db.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db.db, f.db.store, f.json);
            var context =
                    new ContextService(
                            knowledge,
                            memory,
                            f.db.store,
                            f.db.db,
                            f.telemetry,
                            false,
                            false,
                            16000,
                            f.json);
            var toolSettings =
                    new ToolSettings(
                            true, false, List.of("clock_now"), 8, 3, 20000, 8000, 24000, "");
            var registry = new ToolRegistry(toolSettings, f.db.store, knowledge, memory, f.json);
            var observed = new AtomicInteger(-1);
            var engine =
                    new ToolEngine(
                            new ToolLedger(f.db.db, f.db.store),
                            f.db.store,
                            toolSettings,
                            f.telemetry,
                            new ToolConcurrency(
                                    f.db.db,
                                    f.db.store,
                                    new ToolConcurrencySettings(),
                                    f.telemetry)) {
                        @Override
                        public String execute(
                                DurableStore.Run run,
                                Models.ToolCall call,
                                int ordinal,
                                Map<String, ToolRegistry.Definition> available,
                                long deadline,
                                String traceParent) {
                            observed.set(f.permits());
                            return super.execute(
                                    run, call, ordinal, available, deadline, traceParent);
                        }
                    };
            var tools =
                    new AgentTools(
                            f.client,
                            registry,
                            engine,
                            toolSettings,
                            f.db.store,
                            f.telemetry,
                            null,
                            null);
            AudioStorage audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent event) {
                            return event;
                        }

                        public ServerEvent hydrate(ServerEvent event) {
                            return event;
                        }
                    };
            var worker =
                    new RunWorker(
                            f.db.store,
                            f.client,
                            audio,
                            10000,
                            f.telemetry,
                            "capacity-tool-worker",
                            0,
                            1,
                            context,
                            tools,
                            f.budget);
            try {
                worker.start();
                var binding = DurableStoreTest.bind(f.db.store);
                String run =
                        f.db.store.accept(binding, DurableStoreTest.command(1, "hello")).runId();
                long deadline = System.nanoTime() + Duration.ofSeconds(8).toNanos();
                while (!f.db.store.run(run).status().equals("COMPLETED")
                        && System.nanoTime() < deadline) {
                    worker.poll();
                    Thread.sleep(20);
                }
                assertEquals("COMPLETED", f.db.store.run(run).status());
                assertEquals("done", f.db.store.run(run).output());
                assertEquals(
                        0, observed.get(), "tools must not hold an already finished chat permit");
                assertEquals(2, f.requests.get());
                assertEquals(2, f.usage());
                assertEquals(0, f.permits());
            } finally {
                worker.close();
            }
        }
    }
}
