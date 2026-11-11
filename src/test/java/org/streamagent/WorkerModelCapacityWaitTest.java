package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import org.streamagent.worker.context.HistorySummarySettings;
import org.streamagent.worker.context.RollingConversationHistory;
import org.streamagent.worker.execution.NativeAgentRuntime;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.*;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;

class WorkerModelCapacityWaitTest {
    private static final String FINISH =
            "data:"
                + " {\"choices\":[{\"delta\":{\"content\":\"done\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";
    private static final String TOOL =
            "data:"
                + " {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"clock_1\",\"type\":\"function\",\"function\":{\"name\":\"clock_now\",\"arguments\":\"{}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\n"
                + "data: [DONE]\n\n";

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f = new DurableStoreTest.Fixture("h2");
        final ObjectMapper json = new ObjectMapper();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger cancelledResponses = new AtomicInteger();
        final ModelSettings models = new ModelSettings();
        final DisposableServer server;

        Fixture() {
            this(false);
        }

        Fixture(boolean toolReply) {
            this(toolReply, false);
        }

        Fixture(boolean toolReply, boolean continuous) {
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
                                                                                        Flux<String>
                                                                                                body =
                                                                                                        continuous
                                                                                                                ? Flux
                                                                                                                        .interval(
                                                                                                                                Duration
                                                                                                                                        .ofMillis(
                                                                                                                                                80))
                                                                                                                        .map(
                                                                                                                                tick ->
                                                                                                                                        "data:"
                                                                                                                                            + " {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n")
                                                                                                                        .doOnCancel(
                                                                                                                                cancelledResponses
                                                                                                                                        ::incrementAndGet)
                                                                                                                : Flux
                                                                                                                        .just(
                                                                                                                                toolReply
                                                                                                                                                && ordinal
                                                                                                                                                        == 1
                                                                                                                                        ? TOOL
                                                                                                                                        : FINISH);
                                                                                        return response.header(
                                                                                                        "Content-Type",
                                                                                                        "text/event-stream")
                                                                                                .sendString(
                                                                                                        body)
                                                                                                .then();
                                                                                    }))))
                            .bindNow();
            models.setMode("compatible");
            models.setChatModel("wait-fixture");
            models.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
            models.setMaxInputTokens(8192);
            models.setMaxOutputTokens(256);
            models.setMaxRunTokens(20000);
        }

        Node node() {
            return node(0, 0, false, null, nativeRuntime -> nativeRuntime);
        }

        Node node(
                long rpm,
                long tpm,
                boolean toolsEnabled,
                Retriever replacement,
                Function<NativeAgentRuntime, AgentRuntime> runtimeFactory) {
            return node(rpm, tpm, toolsEnabled, replacement, runtimeFactory, provider -> provider);
        }

        Node node(
                long rpm,
                long tpm,
                boolean toolsEnabled,
                Retriever replacement,
                Function<NativeAgentRuntime, AgentRuntime> runtimeFactory,
                Function<CompatibleModels, Models> modelFactory) {
            var store =
                    new DurableStore(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            json);
            var limits = new ModelCapacitySettings();
            limits.setEnabled(true);
            var bucket = limits.getBuckets().get("default");
            bucket.setMaxConcurrent(1);
            bucket.setRequestsPerMinute(rpm);
            bucket.setTokensPerMinute(tpm);
            var capacity = spy(new ModelCapacity(f.db, store, limits, models, telemetry));
            var budget = new ModelBudget(f.db, store, models);
            ReflectionTestUtils.setField(budget, "capacity", capacity);
            var provider = new CompatibleModels(models, json, null, capacity);
            var selected = modelFactory.apply(provider);
            var memory = new MemoryService(f.db, store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, store, json);
            var context =
                    new ContextService(
                            replacement == null ? knowledge : replacement,
                            memory,
                            store,
                            f.db,
                            telemetry,
                            replacement != null,
                            false,
                            16000,
                            json);
            ReflectionTestUtils.setField(context, "modelMode", "compatible");
            var settings =
                    new ToolSettings(
                            toolsEnabled,
                            false,
                            List.of("clock_now"),
                            8,
                            3,
                            20000,
                            8000,
                            24000,
                            "");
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
                            selected, registry, engine, settings, store, telemetry, null, null);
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
                            selected,
                            audio,
                            10000,
                            telemetry,
                            "capacity-wait",
                            0,
                            1,
                            context,
                            runtimeFactory.apply(new NativeAgentRuntime(tools, store)),
                            budget);
            ReflectionTestUtils.setField(
                    worker,
                    "processors",
                    new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED));
            return new Node(worker, capacity, store, budget, provider, context);
        }

        String submit() {
            return submit(DurableStoreTest.bind(f.store), 1);
        }

        String submit(DurableStore.Binding binding, long sequence) {
            return f.store
                    .accept(binding, DurableStoreTest.command(sequence, "fixture question"))
                    .runId();
        }

        Hold hold(Node node) {
            var run = node.store.claim(submit(), "permit-holder", 60000);
            var permit = new AtomicReference<ModelCapacity.Permit>();
            assertTrue(
                    node.store.fenced(
                            run,
                            () ->
                                    permit.set(
                                            node.capacity.admit(
                                                    run,
                                                    UUID.randomUUID().toString(),
                                                    "default",
                                                    "default",
                                                    1))));
            return new Hold(permit.get(), node.store, run);
        }

        long value(String column, String id) {
            return f.db.queryForObject(
                    "SELECT " + column + " FROM agent_run WHERE run_id=?", Long.class, id);
        }

        int usage(String id) {
            return f.db.queryForObject(
                    "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?", Integer.class, id);
        }

        void due(String id) {
            f.db.update("UPDATE agent_run SET model_not_before=0 WHERE run_id=?", id);
        }

        void waiting(Node node, String id, int attempts) {
            await().atMost(Duration.ofSeconds(5))
                    .until(
                            () -> {
                                node.worker.poll();
                                return "CREATED".equals(f.store.run(id).status())
                                        && value("model_wait_attempts", id) >= attempts;
                            });
            await().atMost(Duration.ofSeconds(3))
                    .until(
                            () ->
                                    ((Map<?, ?>)
                                                    ReflectionTestUtils.getField(
                                                            node.worker, "running"))
                                            .isEmpty());
        }

        void terminal(Node node, String id, String status) {
            await().atMost(Duration.ofSeconds(5))
                    .until(
                            () -> {
                                node.worker.poll();
                                return status.equals(f.store.run(id).status());
                            });
        }

        void noReplay(String id) {
            assertEquals(0, value("model_wait_attempts", id));
            assertEquals(0, f.store.modelCapacityDeadline(id));
            assertFalse(
                    f.store.events(f.store.run(id).sessionId(), 0, 100).stream()
                            .anyMatch(
                                    event ->
                                            event.getGenerationId().equals(id)
                                                    && event.getType().equals("run.requeued")));
        }

        void pinQuotaWindow() {
            // Hold the fixed window across a wall-clock minute boundary on slow CI hosts.
            long minute = Math.floorDiv(f.store.now(), 60000L) * 60000L + 120000L;
            f.db.update(
                    "INSERT INTO"
                        + " agent_model_capacity_window(bucket_id,minute_start,request_count,reserved_tokens)"
                        + " VALUES('default',?,0,0)",
                    minute);
        }

        public void close() {
            server.disposeNow();
            meters.close();
            f.close();
        }
    }

    private record Hold(ModelCapacity.Permit permit, DurableStore store, DurableStore.Run run)
            implements AutoCloseable {
        public void close() {
            permit.close();
            store.fail(run, "fixture holder released");
        }
    }

    private record Node(
            RunWorker worker,
            ModelCapacity capacity,
            DurableStore store,
            ModelBudget budget,
            CompatibleModels provider,
            ContextService context)
            implements AutoCloseable {
        public void close() {
            worker.close();
        }
    }

    @Test
    void firstAdmissionParksWithoutHttpOrUsageAndAPlainScanResumesTheSameRun() {
        try (var f = new Fixture();
                var node = f.node();
                var held = f.hold(node)) {
            String id = f.submit();
            node.worker.start();
            f.waiting(node, id, 1);
            var parked = f.f.store.run(id);
            assertNull(parked.owner());
            assertEquals(0, parked.lease());
            assertTrue(parked.epoch() > 1);
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
            assertEquals(0, f.value("output_seq", id));
            assertFalse(node.store.candidates().contains(id));
            assertNull(node.store.claim(id, "too-early", 10000));
            assertTrue(
                    f.f.store.events(parked.sessionId(), 0, 100).stream()
                            .anyMatch(event -> event.getType().equals("run.requeued")));
            long deadline = node.store.modelCapacityDeadline(id);
            assertTrue(deadline > f.f.store.now());
            held.close();
            f.due(id);
            // No notification adapter is installed: the periodic polling entry point must suffice.
            f.terminal(node, id, "COMPLETED");
            assertEquals(1, f.requests.get());
            assertEquals(1, f.usage(id));
            assertTrue(f.f.store.run(id).epoch() > parked.epoch());
            assertEquals(deadline, node.store.modelCapacityDeadline(id));
            assertEquals(
                    1,
                    f.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE run_id=?", Integer.class, id));
        }
    }

    @Test
    void eachRejectedClaimReleasesItsSlotAndCannotResetTheOriginalWaitDeadline() {
        try (var f = new Fixture();
                var node = f.node();
                var held = f.hold(node)) {
            String first = f.submit();
            node.worker.start();
            f.waiting(node, first, 1);
            long deadline = node.store.modelCapacityDeadline(first),
                    epoch = f.f.store.run(first).epoch();
            String second = f.submit();
            f.waiting(node, second, 1);
            assertEquals(
                    "CREATED",
                    f.f.store.run(first).status(),
                    "the waiting run must not occupy the single worker slot");
            f.due(first);
            f.waiting(node, first, 2);
            assertTrue(f.f.store.run(first).epoch() > epoch);
            assertEquals(deadline, node.store.modelCapacityDeadline(first));
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(first));
            assertEquals(0, f.usage(second));
        }
    }

    @Test
    void aResumedLiveHttpStreamStillExpiresAtTheFrozenWaitDeadline() {
        try (var f = new Fixture(false, true);
                var node = f.node();
                var held = f.hold(node)) {
            String id = f.submit();
            node.worker.start();
            f.waiting(node, id, 1);
            long deadline = f.f.store.now() + 3000L;
            // Shorten the already persisted clock; re-claim must consume its remaining time.
            f.f.db.update(
                    "UPDATE agent_run SET model_wait_deadline=? WHERE run_id=?", deadline, id);
            held.close();
            f.due(id);
            node.worker.poll();
            await().atMost(Duration.ofSeconds(2))
                    .until(() -> f.requests.get() == 1 && f.value("output_seq", id) > 0);
            assertEquals("RUNNING", f.f.store.run(id).status());
            assertEquals(deadline, node.store.modelCapacityDeadline(id));
            await().atMost(Duration.ofSeconds(5))
                    .until(() -> "FAILED".equals(f.f.store.run(id).status()));
            long finished = f.value("finished_at", id);
            assertTrue(
                    finished >= deadline - 250,
                    "continuous chunks must not end the stream before the absolute deadline");
            assertTrue(
                    finished <= deadline + 2000,
                    "re-claim must not grant a fresh 90-second generation budget");
            await().atMost(Duration.ofSeconds(2)).until(() -> f.cancelledResponses.get() == 1);
            assertEquals(1, f.requests.get());
            assertEquals(1, f.usage(id));
            assertEquals(1, f.value("model_wait_attempts", id));
            assertEquals(
                    0,
                    f.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_permit WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    @Test
    void aReplaySafeSkillWhoseCleanupFailsCannotConvertTheOriginalRejectionIntoAReplay() {
        var opened = new AtomicInteger();
        var closed = new AtomicInteger();
        var rejection = new AtomicReference<ModelCapacity.Limited>();
        var cleanupFailure = new IllegalStateException("fixture skill scope cleanup failed");
        Skills skills =
                new Skills() {
                    public boolean replaySafeBeforeModelAdmission() {
                        return true;
                    }

                    public Scope open(DurableStore.Run run) {
                        opened.incrementAndGet();
                        return () -> {
                            closed.incrementAndGet();
                            throw cleanupFailure;
                        };
                    }

                    public List<Models.Message> messages(String session) {
                        return List.of();
                    }

                    public List<Applied> provenance(String session) {
                        return List.of();
                    }

                    public void checkActive(String session) {}
                };
        try (var f = new Fixture();
                var node = f.node();
                var held = f.hold(node)) {
            ReflectionTestUtils.setField(node.budget, "skills", skills);
            assertTrue(node.budget.replaySafeBeforeModelAdmission());
            doAnswer(
                            invocation -> {
                                try {
                                    return invocation.callRealMethod();
                                } catch (ModelCapacity.Limited failure) {
                                    rejection.set(failure);
                                    throw failure;
                                }
                            })
                    .when(node.capacity)
                    .admit(any(), anyString(), anyString(), anyString(), anyLong());
            String id = f.submit();
            node.worker.start();
            f.terminal(node, id, "FAILED");
            assertEquals(1, opened.get());
            assertEquals(1, closed.get());
            assertNotNull(rejection.get());
            assertTrue(rejection.get().temporary());
            assertArrayEquals(new Throwable[] {cleanupFailure}, rejection.get().getSuppressed());
            f.noReplay(id);
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
        }
    }

    @Test
    void impossibleSingleRequestTokenCapacityFailsWithoutEnteringWait() {
        try (var f = new Fixture();
                var node = f.node(0, 1, false, null, nativeRuntime -> nativeRuntime)) {
            String id = f.submit();
            node.worker.start();
            f.terminal(node, id, "FAILED");
            f.noReplay(id);
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
        }
    }

    @Test
    void aSecondModelTurnAfterAToolNeverReplaysTheFirstModelOrTool() {
        try (var f = new Fixture(true);
                var node = f.node(1, 0, true, null, nativeRuntime -> nativeRuntime)) {
            f.pinQuotaWindow();
            String id = f.submit();
            node.worker.start();
            f.terminal(node, id, "FAILED");
            f.noReplay(id);
            assertEquals(1, f.requests.get());
            assertEquals(1, f.usage(id));
            assertEquals(0, f.value("output_seq", id));
            assertEquals(
                    1,
                    f.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=? AND"
                                    + " status='COMPLETED'",
                            Integer.class,
                            id));
        }
    }

    @Test
    void anAlreadyGeneratedHistorySummaryBlocksWholeRunReplayEvenWithoutOutputOrTools() {
        try (var f = new Fixture();
                var node = f.node(1, 0, false, null, nativeRuntime -> nativeRuntime)) {
            f.pinQuotaWindow();
            var settings = new HistorySummarySettings();
            settings.setEnabled(true);
            settings.setBatchTurns(2);
            settings.setTimeoutSeconds(1);
            var history =
                    new RollingConversationHistory(
                            f.f.db,
                            node.store,
                            node.provider,
                            f.models,
                            node.budget,
                            settings,
                            f.telemetry,
                            f.json);
            ReflectionTestUtils.setField(node.context, "conversationHistory", history);
            var binding = DurableStoreTest.bind(f.f.store);
            for (int sequence = 1; sequence <= 12; sequence++) {
                var old = f.f.store.claim(f.submit(binding, sequence), "history-fixture", 30000);
                f.f.store.complete(old, "previous answer");
                f.f.db.update(
                        "INSERT INTO"
                            + " agent_run_context(run_id,session_id,provenance,context_characters,created_at)"
                            + " VALUES(?,?,?,?,?)",
                        old.id(),
                        old.sessionId(),
                        "{\"model_mode\":\"compatible\"}",
                        16,
                        f.f.store.now());
            }
            String id = f.submit(binding, 13);
            node.worker.start();
            f.terminal(node, id, "FAILED");
            f.noReplay(id);
            assertEquals(1, f.requests.get());
            assertEquals(1, f.usage(id));
            assertEquals(0, f.value("output_seq", id));
            assertEquals(
                    1,
                    f.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_conversation_summary WHERE session_id=?",
                            Integer.class,
                            binding.sessionId()));
            assertEquals(
                    0,
                    f.f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    @Test
    void aCustomRuntimeCannotOptIntoReplayByClaimingTheNativeDescriptor() {
        var opened = new AtomicInteger();
        try (var f = new Fixture();
                var node =
                        f.node(
                                0,
                                0,
                                false,
                                null,
                                nativeRuntime ->
                                        new AgentRuntime() {
                                            public Descriptor descriptor() {
                                                return AgentRuntime.NATIVE_DESCRIPTOR;
                                            }

                                            public Conversation open(
                                                    ExecutionContext context,
                                                    List<Models.Message> messages) {
                                                opened.incrementAndGet();
                                                return nativeRuntime.open(context, messages);
                                            }
                                        });
                var held = f.hold(node)) {
            String id = f.submit();
            node.worker.start();
            f.terminal(node, id, "FAILED");
            assertEquals(1, opened.get());
            f.noReplay(id);
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
        }
    }

    @Test
    void anUnclassifiedContextExtensionIsNeverInvokedTwiceForCapacityWaiting() {
        var reads = new AtomicInteger();
        Retriever custom =
                (session, query, topK, budget) -> {
                    reads.incrementAndGet();
                    return List.of();
                };
        try (var f = new Fixture();
                var node = f.node(0, 0, false, custom, nativeRuntime -> nativeRuntime);
                var held = f.hold(node)) {
            String id = f.submit();
            node.worker.start();
            f.terminal(node, id, "FAILED");
            assertEquals(1, reads.get());
            f.noReplay(id);
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
        }
    }

    @Test
    void aCustomModelAdapterWithEffectsBeforeReservationIsNotReplayedByTheNativeRuntime() {
        var invocations = new AtomicInteger();
        try (var f = new Fixture();
                var node =
                        f.node(
                                0,
                                0,
                                false,
                                null,
                                nativeRuntime -> nativeRuntime,
                                provider ->
                                        new Models() {
                                            public Flux<String> chat(List<Message> messages) {
                                                invocations.incrementAndGet();
                                                return provider.chat(messages);
                                            }

                                            public Mono<String> transcribe(byte[] pcm) {
                                                return provider.transcribe(pcm);
                                            }

                                            public Flux<byte[]> synthesize(String text) {
                                                return provider.synthesize(text);
                                            }

                                            public String mode() {
                                                return provider.mode();
                                            }
                                        });
                var held = f.hold(node)) {
            String id = f.submit();
            node.worker.start();
            f.terminal(node, id, "FAILED");
            assertEquals(1, invocations.get());
            f.noReplay(id);
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationOrSessionRevocationDuringWaitingPreventsAnyLaterModelRequest(boolean revoke) {
        try (var f = new Fixture();
                var node = f.node();
                var held = f.hold(node)) {
            var binding = DurableStoreTest.bind(f.f.store);
            String id = f.submit(binding, 1);
            node.worker.start();
            f.waiting(node, id, 1);
            if (revoke) f.f.store.revoke(binding.sessionId());
            else
                f.f.store.accept(
                        binding,
                        new DurableStore.Command(
                                UUID.randomUUID().toString(), 2, "interrupt", "", id, null));
            held.close();
            f.due(id);
            node.worker.poll();
            node.worker.recover();
            assertEquals("CANCELLED", f.f.store.run(id).status());
            assertNull(node.store.claim(id, "late-worker", 10000));
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
        }
    }

    @Test
    void maintenanceExpiresWaitingRunsEvenWhileModelPolicyPreventsNewClaims() {
        try (var f = new Fixture();
                var node = f.node();
                var held = f.hold(node)) {
            String id = f.submit();
            node.worker.start();
            f.waiting(node, id, 1);
            doThrow(new ModelCapacity.Limited("model_capacity_policy_mismatch"))
                    .when(node.capacity)
                    .checkConfiguration();
            f.f.db.update(
                    "UPDATE agent_run SET model_wait_deadline=?,model_not_before=0 WHERE run_id=?",
                    f.f.store.now() - 1,
                    id);
            await().atMost(Duration.ofSeconds(3))
                    .until(
                            () -> {
                                node.worker.poll();
                                return Boolean.TRUE.equals(
                                        ReflectionTestUtils.getField(
                                                node.worker, "modelConfigurationUnavailable"));
                            });
            assertEquals("CREATED", f.f.store.run(id).status());
            node.worker.recover();
            assertEquals("FAILED", f.f.store.run(id).status());
            assertEquals(0, f.requests.get());
            assertEquals(0, f.usage(id));
            assertEquals(
                    1,
                    f.f.store.events(f.f.store.run(id).sessionId(), 0, 100).stream()
                            .filter(event -> event.getType().equals("generation.failed"))
                            .count());
        }
    }
}
