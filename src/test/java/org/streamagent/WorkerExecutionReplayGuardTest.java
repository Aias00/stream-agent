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
import org.streamagent.domain.execution.AgentRuntime;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.execution.ExecutionProcessors;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.NativeAgentRuntime;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.CompatibleModels;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.Mono;
import reactor.core.publisher.Sinks;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

/** Real worker ownership transitions; callbacks are paused before any model reservation. */
class WorkerExecutionReplayGuardTest {
    private static final String FINISH =
            "data:"
                + " {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";

    private static final class Gate implements AutoCloseable {
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1);

        void enter() {
            entered.countDown();
            try {
                if (!release.await(10, TimeUnit.SECONDS))
                    throw new IllegalStateException("fixture callback release timed out");
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new IllegalStateException(interrupted);
            }
        }

        void reached() throws Exception {
            assertTrue(
                    entered.await(5, TimeUnit.SECONDS),
                    "worker did not reach the fixture callback");
        }

        public void close() {
            release.countDown();
        }
    }

    private static class EmptySkills implements Skills {
        public Scope open(DurableStore.Run run) {
            return () -> {};
        }

        public List<Models.Message> messages(String session) {
            return List.of();
        }

        public List<Applied> provenance(String session) {
            return List.of();
        }

        public void checkActive(String session) {}
    }

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture base = new DurableStoreTest.Fixture("h2");
        final ObjectMapper json = new ObjectMapper();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final AtomicInteger chatRequests = new AtomicInteger(),
                asrRequests = new AtomicInteger(),
                asrCancellations = new AtomicInteger();
        final Sinks.One<String> asrReply = Sinks.one();
        final ModelSettings settings = new ModelSettings();
        final DisposableServer server;

        Fixture() {
            server =
                    HttpServer.create()
                            .host("127.0.0.1")
                            .port(0)
                            .route(
                                    routes -> {
                                        routes.post(
                                                "/v1/chat/completions",
                                                (request, response) ->
                                                        request.receive()
                                                                .aggregate()
                                                                .then(
                                                                        Mono.defer(
                                                                                () -> {
                                                                                    chatRequests
                                                                                            .incrementAndGet();
                                                                                    return response.header(
                                                                                                    "Content-Type",
                                                                                                    "text/event-stream")
                                                                                            .sendString(
                                                                                                    Mono
                                                                                                            .just(
                                                                                                                    FINISH))
                                                                                            .then();
                                                                                })));
                                        routes.post(
                                                "/v1/audio/transcriptions",
                                                (request, response) ->
                                                        request.receive()
                                                                .aggregate()
                                                                .then(
                                                                        Mono.defer(
                                                                                () -> {
                                                                                    asrRequests
                                                                                            .incrementAndGet();
                                                                                    return response.header(
                                                                                                    "Content-Type",
                                                                                                    "application/json")
                                                                                            .sendString(
                                                                                                    asrReply.asMono()
                                                                                                            .doOnCancel(
                                                                                                                    asrCancellations
                                                                                                                            ::incrementAndGet))
                                                                                            .then();
                                                                                })));
                                    })
                            .bindNow();
            settings.setMode("compatible");
            settings.setChatModel("replay-fixture");
            settings.setAsrModel("asr-fixture");
            settings.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
        }

        Node node() {
            return node(null, nativeRuntime -> nativeRuntime);
        }

        Node node(
                KnowledgeService retriever,
                Function<NativeAgentRuntime, AgentRuntime> runtimeFactory) {
            var store =
                    spy(
                            new DurableStore(
                                    base.db,
                                    new TransactionTemplate(
                                            new DataSourceTransactionManager(
                                                    base.db.getDataSource())),
                                    json));
            var model = new CompatibleModels(settings, json);
            var budget = new ModelBudget(base.db, store, settings);
            var knowledge =
                    retriever == null ? new KnowledgeService(base.db, store, json) : retriever;
            var memory = new MemoryService(base.db, store, new DeploymentSettings("all"));
            var context =
                    new ContextService(
                            knowledge,
                            memory,
                            store,
                            base.db,
                            telemetry,
                            retriever != null,
                            false,
                            16000,
                            json);
            var toolSettings =
                    new ToolSettings(
                            false, false, List.of("clock_now"), 8, 3, 20000, 8000, 24000, "");
            var registry = new ToolRegistry(toolSettings, store, knowledge, memory, json);
            var engine =
                    new ToolEngine(
                            new ToolLedger(base.db, store),
                            store,
                            toolSettings,
                            telemetry,
                            new ToolConcurrency(
                                    base.db, store, new ToolConcurrencySettings(), telemetry));
            var tools =
                    new AgentTools(
                            model, registry, engine, toolSettings, store, telemetry, null, null);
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
                            store,
                            model,
                            audio,
                            60000,
                            telemetry,
                            "replay-" + UUID.randomUUID().toString().substring(0, 8),
                            0,
                            1,
                            context,
                            runtimeFactory.apply(new NativeAgentRuntime(tools, store)),
                            budget);
            // These tests explicitly expire ownership. A scheduled renewal must not race the
            // fixture.
            ReflectionTestUtils.setField(worker, "renewMs", 55000L);
            ReflectionTestUtils.setField(
                    worker,
                    "processors",
                    new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED));
            return new Node(worker, store, budget, context);
        }

        String submit() {
            return base.store
                    .accept(
                            DurableStoreTest.bind(base.store),
                            DurableStoreTest.command(1, "fixture input"))
                    .runId();
        }

        String audio() {
            return base.store
                    .accept(
                            DurableStoreTest.bind(base.store),
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(),
                                    1,
                                    "audio.end",
                                    "",
                                    "",
                                    new byte[640]))
                    .runId();
        }

        String mode(String run) {
            return base.db.queryForObject(
                    "SELECT recovery_mode FROM agent_run WHERE run_id=?", String.class, run);
        }

        int usage(String run) {
            return base.db.queryForObject(
                    "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?", Integer.class, run);
        }

        void expireAndRecover(String run) {
            base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run);
            assertEquals(1, base.store.recoverExpired(32, 250, 2));
        }

        void blocked(String run) {
            assertEquals("RECOVERY_REQUIRED", base.store.run(run).status());
            assertEquals(
                    0,
                    base.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            run));
            var events = base.store.events(base.store.run(run).sessionId(), 0, 100);
            assertEquals(
                    1,
                    events.stream()
                            .filter(event -> event.getType().equals("run.recovery_required"))
                            .count());
            assertFalse(events.stream().anyMatch(event -> event.getType().equals("run.requeued")));
        }

        void idle(Node node) {
            await().atMost(Duration.ofSeconds(3))
                    .until(
                            () ->
                                    ((Map<?, ?>)
                                                    ReflectionTestUtils.getField(
                                                            node.worker, "running"))
                                            .isEmpty());
        }

        public void close() {
            asrReply.tryEmitValue("{\"text\":\"fixture transcript\"}");
            server.disposeNow();
            meters.close();
            base.close();
        }
    }

    private record Node(
            RunWorker worker, DurableStore store, ModelBudget budget, ContextService context)
            implements AutoCloseable {
        public void close() {
            worker.close();
        }
    }

    @Test
    void theReplayBarrierCommitsBeforeAnUnclassifiedSkillOpens() throws Exception {
        var gate = new Gate();
        var opens = new AtomicInteger();
        var closes = new AtomicInteger();
        var modeAtOpen = new AtomicReference<String>();
        try (var f = new Fixture();
                var node = f.node();
                gate) {
            Skills custom =
                    new EmptySkills() {
                        public Scope open(DurableStore.Run run) {
                            opens.incrementAndGet();
                            modeAtOpen.set(f.mode(run.id()));
                            gate.enter();
                            return closes::incrementAndGet;
                        }
                    };
            ReflectionTestUtils.setField(node.budget, "skills", custom);
            String run = f.submit();
            node.worker.start();
            gate.reached();
            assertEquals("PREPARING", modeAtOpen.get());
            assertEquals(0, f.usage(run));
            assertEquals(0, f.chatRequests.get());
            f.expireAndRecover(run);
            f.blocked(run);
            gate.close();
            f.idle(node);
            node.worker.poll();
            assertEquals(1, opens.get());
            assertEquals(1, closes.get());
            assertEquals("PREPARING", f.mode(run));
            assertEquals(0, f.chatRequests.get());
            assertNull(node.store.claim(run, "replacement", 60000));
        }
    }

    @Test
    void aVerifiedReadOnlyContextCanRecoverBeforeTheFirstModelAdmission() throws Exception {
        var gate = new Gate();
        var calls = new AtomicInteger();
        try (var f = new Fixture()) {
            var knowledge = spy(new KnowledgeService(f.base.db, f.base.store, f.json));
            doAnswer(
                            invocation -> {
                                if (calls.getAndIncrement() == 0) gate.enter();
                                return invocation.callRealMethod();
                            })
                    .when(knowledge)
                    .retrieve(anyString(), anyString(), anyInt(), anyInt());
            try (var old = f.node(knowledge, nativeRuntime -> nativeRuntime);
                    var replacement = f.node();
                    gate) {
                String run = f.submit();
                old.worker.start();
                gate.reached();
                assertEquals("REPLAYABLE", f.mode(run));
                assertEquals(0, f.usage(run));
                assertEquals(0, f.chatRequests.get());
                var oldClaim = f.base.store.run(run);
                f.expireAndRecover(run);
                assertEquals("CREATED", f.base.store.run(run).status());
                replacement.worker.start();
                await().atMost(Duration.ofSeconds(5))
                        .until(
                                () -> {
                                    replacement.worker.poll();
                                    return "COMPLETED".equals(f.base.store.run(run).status());
                                });
                gate.close();
                f.idle(old);
                assertEquals(1, f.chatRequests.get());
                assertEquals(1, f.usage(run));
                assertEquals("done", f.base.store.run(run).output());
                assertFalse(f.base.store.renew(oldClaim, 60000));
                f.base.store.complete(oldClaim, "stale");
                assertEquals("done", f.base.store.run(run).output());
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                                Integer.class,
                                run));
            }
        }
    }

    @Test
    void aLiveAsrRequestWithoutChatUsageCannotBeAutomaticallyRepeated() {
        try (var f = new Fixture();
                var node = f.node()) {
            String run = f.audio();
            node.worker.start();
            await().atMost(Duration.ofSeconds(5)).until(() -> f.asrRequests.get() == 1);
            assertEquals("PREPARING", f.mode(run));
            assertEquals(0, f.usage(run));
            f.expireAndRecover(run);
            f.blocked(run);
            node.worker.reconcile();
            f.idle(node);
            await().atMost(Duration.ofSeconds(3)).until(() -> f.asrCancellations.get() == 1);
            node.worker.poll();
            assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
            assertEquals(1, f.asrRequests.get());
            assertEquals(0, f.chatRequests.get());
            assertEquals(0, f.usage(run));
            assertEquals("", f.base.store.run(run).text());
            assertNull(node.store.claim(run, "replacement", 60000));
        }
    }

    @Test
    void losingTheBeginExecutionFencePreventsAllExtensionCallbacks() {
        var opened = new AtomicInteger();
        var runtimeOpened = new AtomicInteger();
        try (var f = new Fixture();
                var node =
                        f.node(
                                null,
                                nativeRuntime ->
                                        new AgentRuntime() {
                                            public Descriptor descriptor() {
                                                return NATIVE_DESCRIPTOR;
                                            }

                                            public Conversation open(
                                                    ExecutionContext context,
                                                    List<Models.Message> messages) {
                                                runtimeOpened.incrementAndGet();
                                                return nativeRuntime.open(context, messages);
                                            }
                                        })) {
            ReflectionTestUtils.setField(
                    node.budget,
                    "skills",
                    new EmptySkills() {
                        public Scope open(DurableStore.Run run) {
                            opened.incrementAndGet();
                            return () -> {};
                        }
                    });
            doAnswer(
                            invocation -> {
                                DurableStore.Run run = invocation.getArgument(0);
                                f.base.store.revoke(run.sessionId());
                                return invocation.callRealMethod();
                            })
                    .when(node.store)
                    .beginExecution(any());
            String run = f.submit();
            node.worker.start();
            await().atMost(Duration.ofSeconds(5))
                    .until(() -> "CANCELLED".equals(f.base.store.run(run).status()));
            f.idle(node);
            verify(node.store, times(1)).beginExecution(any());
            assertEquals(0, opened.get());
            assertEquals(0, runtimeOpened.get());
            assertEquals(0, f.chatRequests.get());
            assertEquals(0, f.asrRequests.get());
            assertEquals(0, f.usage(run));
        }
    }

    @Test
    void unsafeRuntimeCleanupRetainsTheBarrierUntilItsOldAttemptIsFenced() throws Exception {
        var cleanup = new Gate();
        var opens = new AtomicInteger();
        var closes = new AtomicInteger();
        var runtimeMode = new AtomicReference<String>();
        try (var f = new Fixture();
                var node =
                        f.node(
                                null,
                                nativeRuntime ->
                                        new AgentRuntime() {
                                            public Descriptor descriptor() {
                                                return NATIVE_DESCRIPTOR;
                                            }

                                            public Conversation open(
                                                    ExecutionContext context,
                                                    List<Models.Message> messages) {
                                                opens.incrementAndGet();
                                                runtimeMode.set(f.mode(context.runId()));
                                                throw new IllegalStateException(
                                                        "fixture runtime failure before model");
                                            }
                                        });
                cleanup) {
            ReflectionTestUtils.setField(
                    node.budget,
                    "skills",
                    new EmptySkills() {
                        public boolean replaySafeBeforeModelAdmission() {
                            return true;
                        }

                        public Scope open(DurableStore.Run run) {
                            return () -> {
                                closes.incrementAndGet();
                                cleanup.enter();
                                throw new IllegalStateException("fixture scope cleanup failure");
                            };
                        }
                    });
            String run = f.submit();
            node.worker.start();
            cleanup.reached();
            assertEquals("PREPARING", runtimeMode.get());
            assertEquals("PREPARING", f.mode(run));
            assertEquals(0, f.usage(run));
            f.expireAndRecover(run);
            f.blocked(run);
            cleanup.close();
            f.idle(node);
            node.worker.poll();
            assertEquals(1, opens.get());
            assertEquals(1, closes.get());
            assertEquals(0, f.chatRequests.get());
            assertEquals("PREPARING", f.mode(run));
            assertEquals("RECOVERY_REQUIRED", f.base.store.run(run).status());
        }
    }
}
