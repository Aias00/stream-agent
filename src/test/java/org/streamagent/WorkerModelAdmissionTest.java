package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.context.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.*;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;

class WorkerModelAdmissionTest {
    private static final String FINISH =
            "data:"
                + " {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f = new DurableStoreTest.Fixture("h2");
        final ObjectMapper json = new ObjectMapper();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final AtomicInteger requests = new AtomicInteger();
        final Sinks.Empty<Void> finish = Sinks.empty();
        final DisposableServer server;
        final ModelSettings models = new ModelSettings();

        Fixture(boolean held) {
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
                                                                                        requests
                                                                                                .incrementAndGet();
                                                                                        Flux<String>
                                                                                                body =
                                                                                                        held
                                                                                                                ? Flux
                                                                                                                        .just(
                                                                                                                                "data:"
                                                                                                                                    + " {\"choices\":[{\"delta\":{\"content\":\"working\"}}]}\n\n")
                                                                                                                        .concatWith(
                                                                                                                                finish.asMono()
                                                                                                                                        .thenMany(
                                                                                                                                                Flux
                                                                                                                                                        .just(
                                                                                                                                                                FINISH)))
                                                                                                                : Flux
                                                                                                                        .just(
                                                                                                                                FINISH);
                                                                                        return response.header(
                                                                                                        "Content-Type",
                                                                                                        "text/event-stream")
                                                                                                .sendString(
                                                                                                        body)
                                                                                                .then();
                                                                                    }))))
                            .bindNow();
            models.setMode("compatible");
            models.setChatModel("fixture");
            models.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
        }

        Node node(String name, int concurrent, boolean enabled) {
            var store =
                    new DurableStore(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            json);
            var limits = new ModelCapacitySettings();
            limits.setEnabled(enabled);
            limits.getBuckets().get("default").setMaxConcurrent(concurrent);
            var capacity = spy(new ModelCapacity(f.db, store, limits, models, telemetry));
            var budget = new ModelBudget(f.db, store, models);
            ReflectionTestUtils.setField(budget, "capacity", capacity);
            var provider = new CompatibleModels(models, json, null, capacity);
            var memory = new MemoryService(f.db, store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, store, json);
            var context =
                    new ContextService(
                            knowledge, memory, store, f.db, telemetry, false, false, 16000, json);
            var settings =
                    new ToolSettings(
                            false, false, List.of("clock_now"), 8, 3, 20000, 8000, 24000, "");
            var registry = new ToolRegistry(settings, store, knowledge, memory, json);
            var engine =
                    new ToolEngine(
                            new ToolLedger(f.db, store),
                            store,
                            settings,
                            telemetry,
                            new ToolConcurrency(
                                    f.db, store, new ToolConcurrencySettings(), telemetry));
            var tools =
                    new AgentTools(
                            provider, registry, engine, settings, store, telemetry, null, null);
            AudioStorage audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent event) {
                            return event;
                        }

                        public ServerEvent hydrate(ServerEvent event) {
                            return event;
                        }
                    };
            return new Node(
                    new RunWorker(
                            store, provider, audio, 10000, telemetry, name, 0, 2, context, tools,
                            budget),
                    capacity,
                    store);
        }

        String submit() {
            var binding = DurableStoreTest.bind(f.store);
            return f.store.accept(binding, DurableStoreTest.command(1, "fixture")).runId();
        }

        void pending(String id) {
            var run = f.store.run(id);
            assertEquals("CREATED", run.status());
            assertEquals(0, run.epoch());
            assertNull(run.owner());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            id));
        }

        void complete(Node node, String id) {
            await().atMost(Duration.ofSeconds(6))
                    .until(
                            () -> {
                                node.worker.poll();
                                return "COMPLETED".equals(f.store.run(id).status());
                            });
        }

        public void close() {
            finish.tryEmitEmpty();
            server.disposeNow();
            meters.close();
            f.close();
        }
    }

    private record Node(RunWorker worker, ModelCapacity capacity, DurableStore store)
            implements AutoCloseable {
        void paused() {
            await().atMost(Duration.ofSeconds(3))
                    .until(
                            () ->
                                    Boolean.TRUE.equals(
                                            ReflectionTestUtils.getField(
                                                    worker, "modelConfigurationUnavailable")));
        }

        public void close() {
            worker.close();
        }
    }

    @Test
    void mismatchedWorkerLeavesTheRunUnclaimedForAHealthyWorker() {
        try (var f = new Fixture(false);
                var healthy = f.node("healthy", 1, true);
                var wrong = f.node("wrong", 2, true)) {
            healthy.capacity.checkConfiguration();
            assertThrows(ModelCapacity.Limited.class, wrong.capacity::checkConfiguration);
            String id = f.submit();
            wrong.worker.start();
            wrong.paused();
            f.pending(id);
            assertEquals(0, f.requests.get());
            healthy.worker.start();
            f.complete(healthy, id);
            assertEquals("healthy", f.f.store.run(id).owner());
            assertEquals(1, f.requests.get());
            assertEquals(
                    0,
                    f.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE status='FAILED'", Integer.class));
        }
    }

    @Test
    void aLocallyDisabledWorkerCannotClaimAgainstAnEnabledSharedPolicy() {
        try (var f = new Fixture(false);
                var healthy = f.node("healthy", 1, true);
                var wrong = f.node("disabled", 1, false)) {
            healthy.capacity.checkConfiguration();
            String id = f.submit();
            wrong.worker.start();
            wrong.paused();
            f.pending(id);
            assertEquals(0, f.requests.get());
        }
    }

    @Test
    void repeatedPolicyFailuresDoNotKeepSkippingCandidatePages() {
        try (var f = new Fixture(false);
                var healthy = f.node("healthy", 1, true);
                var wrong = f.node("wrong", 2, true)) {
            healthy.capacity.checkConfiguration();
            var queued = new java.util.ArrayList<String>();
            for (int i = 0; i < 40; i++) queued.add(f.submit());
            var checks = new AtomicInteger();
            doAnswer(
                            call -> {
                                checks.incrementAndGet();
                                return call.callRealMethod();
                            })
                    .when(wrong.capacity)
                    .checkConfiguration();
            wrong.worker.start();
            wrong.paused();
            Object cursor = ReflectionTestUtils.getField(wrong.store, "candidateCursor");
            await().atMost(Duration.ofSeconds(4))
                    .until(
                            () -> {
                                wrong.worker.poll();
                                return checks.get() >= 3;
                            });
            assertEquals(
                    cursor,
                    ReflectionTestUtils.getField(wrong.store, "candidateCursor"),
                    "unavailable retries must not skip more queued pages");
            queued.forEach(f::pending);
            assertEquals(0, f.requests.get());
        }
    }

    @Test
    void correctedSharedPolicyResumesTheSameQueuedRunWithoutANewEpochOrResubmission() {
        try (var f = new Fixture(false);
                var original = f.node("original", 1, true);
                var replacement = f.node("replacement", 2, true)) {
            original.capacity.checkConfiguration();
            String id = f.submit();
            replacement.worker.start();
            replacement.paused();
            f.pending(id);
            f.f.store.transaction(
                    () -> {
                        f.f.db.queryForList(
                                "SELECT lock_id FROM agent_model_capacity_lock WHERE lock_id=1 FOR"
                                        + " UPDATE");
                        String policy =
                                f.f.db.queryForObject(
                                        "SELECT policy_json FROM agent_model_capacity_policy WHERE"
                                                + " policy_id=1 FOR UPDATE",
                                        String.class);
                        assertTrue(policy.contains("\"concurrent\":1"));
                        assertEquals(
                                1,
                                f.f.db.update(
                                        "UPDATE agent_model_capacity_policy SET"
                                            + " policy_json=?,revision=revision+1 WHERE policy_id=1"
                                            + " AND revision=1",
                                        policy.replace("\"concurrent\":1", "\"concurrent\":2")));
                        return null;
                    });
            f.complete(replacement, id);
            assertEquals(1, f.f.store.run(id).epoch());
            assertEquals(1, f.requests.get());
        }
    }

    @Test
    void temporaryPolicyDatabaseFailureDefersClaimWithoutFailingTheTask() {
        try (var f = new Fixture(false);
                var node = f.node("temporary", 1, true)) {
            node.capacity.checkConfiguration();
            doThrow(
                            new org.springframework.dao.DataAccessResourceFailureException(
                                    "fixture unavailable"))
                    .doCallRealMethod()
                    .when(node.capacity)
                    .checkConfiguration();
            String id = f.submit();
            node.worker.start();
            node.paused();
            f.pending(id);
            assertEquals(0, f.requests.get());
            f.complete(node, id);
            assertEquals(1, f.f.store.run(id).epoch());
            assertEquals(1, f.requests.get());
        }
    }

    @Test
    void alreadyRunningStreamsKeepRenewingAndCanCompleteWhileNewClaimsArePaused() {
        try (var f = new Fixture(true);
                var node = f.node("active", 1, true)) {
            node.capacity.checkConfiguration();
            String first = f.submit();
            node.worker.start();
            await().atMost(Duration.ofSeconds(3)).until(() -> f.requests.get() == 1);
            doThrow(
                            new org.springframework.dao.DataAccessResourceFailureException(
                                    "fixture unavailable"))
                    .when(node.capacity)
                    .checkConfiguration();
            String second = f.submit();
            node.worker.poll();
            node.paused();
            f.pending(second);
            f.f.db.update(
                    "UPDATE agent_run SET lease_until=? WHERE run_id=?",
                    f.f.store.now() + 2000,
                    first);
            node.worker.renew();
            await().atMost(Duration.ofSeconds(2))
                    .until(() -> f.f.store.run(first).lease() > f.f.store.now() + 5000);
            f.finish.tryEmitEmpty();
            f.complete(node, first);
            f.pending(second);
            assertEquals(1, f.requests.get());
        }
    }
}
