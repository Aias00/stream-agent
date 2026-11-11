package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.*;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.*;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

/**
 * Real Worker/native conversation, tool ledger and admission; deterministic model/provider
 * fixtures.
 */
class WorkerGenerationDeadlineTest {
    @Test
    void generationExpiryStopsLaterToolsEvenWhenTheFirstAdapterReturnsLate() throws Exception {
        try (var f = new Fixture(1, 20000, 0, true, false, 1200)) {
            f.execute();
            assertEquals("FAILED", f.db.store.run(f.id).status());
            assertEquals(1, f.first.get());
            assertEquals(0, f.following.get());
            assertTrue(
                    f.remainingAtDispatch.get() <= 1000,
                    "adapter must receive the generation budget, not twenty seconds");
            assertEquals(
                    1,
                    f.ledger.calls(f.session, f.id).size(),
                    "expired generation must not start a later tool call");
            assertEquals("FAILED", f.ledger.calls(f.session, f.id).getFirst().get("status"));
            assertEquals(1, f.turns.get());
        }
    }

    @Test
    void transientFailureCannotRetryAfterTheGenerationDeadline() throws Exception {
        try (var f = new Fixture(1, 20000, 0, false, true, 1200)) {
            f.execute();
            assertEquals("FAILED", f.db.store.run(f.id).status());
            assertEquals(
                    1,
                    f.first.get(),
                    "a retry after the shorter generation deadline must never invoke the adapter");
            assertEquals(
                    1,
                    ((Number) f.ledger.calls(f.session, f.id).getFirst().get("attempts"))
                            .intValue());
            assertTrue(f.remainingAtDispatch.get() <= 1000);
        }
    }

    @Test
    void shorterToolBudgetStillWins() throws Exception {
        try (var f = new Fixture(3, 200, 0, true, false, 300)) {
            f.execute();
            assertEquals("FAILED", f.db.store.run(f.id).status());
            assertEquals(1, f.first.get());
            assertEquals(0, f.following.get());
            assertTrue(f.remainingAtDispatch.get() <= 200);
        }
    }

    @Test
    void contextTimeIsNotGrantedAgainWhenTheRuntimeOpens() throws Exception {
        try (var f = new Fixture(2, 20000, 1000, false, false, 0)) {
            f.execute();
            assertEquals("COMPLETED", f.db.store.run(f.id).status());
            assertEquals(2, f.turns.get());
            assertEquals(1, f.first.get());
            assertTrue(
                    f.remainingAtDispatch.get() > 0 && f.remainingAtDispatch.get() <= 1100,
                    "one shared absolute deadline includes context construction");
            assertEquals("{\"answer\":\"ok\"}", f.db.store.run(f.id).output());
        }
    }

    @Test
    void runtimeReceivesPersistenceIndependentContextWithTheOriginalDeadline() {
        var conversation = mock(AgentRuntime.Conversation.class);
        var opened = new AtomicInteger();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
        var context =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "parent",
                        new ExecutionCancellation(),
                        deadline,
                        () -> {});
        AgentRuntime runtime =
                new AgentRuntime() {
                    public Descriptor descriptor() {
                        return NATIVE_DESCRIPTOR;
                    }

                    public Conversation open(
                            ExecutionContext received, List<Models.Message> messages) {
                        assertSame(context, received);
                        assertEquals(deadline, received.deadlineNanos());
                        opened.incrementAndGet();
                        return conversation;
                    }
                };
        assertSame(conversation, runtime.open(context, List.of()));
        assertEquals(1, opened.get());
    }

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture db = new DurableStoreTest.Fixture("h2");
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ToolLedger ledger = new ToolLedger(db.db, db.store);
        final AtomicInteger first = new AtomicInteger(),
                following = new AtomicInteger(),
                turns = new AtomicInteger();
        final AtomicLong remainingAtDispatch = new AtomicLong();
        final RunWorker worker;
        final String session, id;

        Fixture(
                int generationSeconds,
                long toolMs,
                long contextMs,
                boolean secondCall,
                boolean retry,
                long adapterMs)
                throws Exception {
            var json = new ObjectMapper();
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var settings =
                    new ToolSettings(
                            true,
                            false,
                            List.of("slow_read", "following_read"),
                            4,
                            3,
                            toolMs,
                            8000,
                            24000,
                            "");
            var registry = new ToolRegistry(settings, db.store, null, null, json);
            var input =
                    json.readTree(
                            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}");
            registry.register(
                    "slow_read",
                    "Deterministic read",
                    input,
                    false,
                    (invocation, args) -> {
                        first.incrementAndGet();
                        remainingAtDispatch.set(invocation.remainingMs());
                        if (adapterMs > 0) Thread.sleep(adapterMs);
                        if (retry) throw new ToolEngine.TransientFailure();
                        return Map.of("value", "read");
                    });
            registry.register(
                    "following_read",
                    "Following read",
                    input,
                    false,
                    (invocation, args) -> {
                        following.incrementAndGet();
                        return Map.of("value", "following");
                    });
            Models models =
                    new Models() {
                        public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                            if (turns.getAndIncrement() == 0) {
                                var calls = new ArrayList<ToolCall>();
                                calls.add(
                                        new ToolCall(
                                                "first",
                                                "function",
                                                new FunctionCall("slow_read", "{}")));
                                if (secondCall)
                                    calls.add(
                                            new ToolCall(
                                                    "second",
                                                    "function",
                                                    new FunctionCall("following_read", "{}")));
                                return Flux.just(new ChatChunk("", calls));
                            }
                            return Flux.just(new ChatChunk("{\"answer\":\"ok\"}", List.of()));
                        }

                        public Flux<String> chat(List<Message> messages) {
                            return Flux.error(new AssertionError("tools must remain enabled"));
                        }

                        public Mono<String> transcribe(byte[] bytes) {
                            return Mono.error(new AssertionError("no ASR"));
                        }

                        public Flux<byte[]> synthesize(String text) {
                            return Flux.empty();
                        }

                        public String mode() {
                            return "fixture";
                        }
                    };
            var engine =
                    new ToolEngine(
                            ledger,
                            db.store,
                            settings,
                            telemetry,
                            new ToolConcurrency(
                                    db.db, db.store, new ToolConcurrencySettings(), telemetry));
            var tools =
                    new AgentTools(
                            models, registry, engine, settings, db.store, telemetry, null, null);
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenAnswer(
                            call -> {
                                if (contextMs > 0) Thread.sleep(contextMs);
                                return List.of(new Models.Message("user", "read"));
                            });
            // Isolate model token accounting while retaining the same per-worker profile
            // scope that a published application capability establishes in production.
            var budgets = mock(ModelBudget.class);
            var scope = mock(ModelBudget.Scope.class);
            when(budgets.open(any()))
                    .thenAnswer(
                            call -> {
                                ExecutionSelection.enter(
                                        new ExecutionSelection(
                                                null,
                                                new ExecutionSelection.ExecutionProfile(
                                                        "fixture",
                                                        1,
                                                        "Fixture",
                                                        true,
                                                        10,
                                                        generationSeconds,
                                                        1,
                                                        1,
                                                        16000,
                                                        2048,
                                                        64000)));
                                return scope;
                            });
            doAnswer(
                            call -> {
                                ExecutionSelection.clear();
                                return null;
                            })
                    .when(scope)
                    .close();
            AudioStorage audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent event) {
                            return event;
                        }

                        public ServerEvent hydrate(ServerEvent event) {
                            return event;
                        }
                    };
            worker =
                    new RunWorker(
                            db.store,
                            models,
                            audio,
                            10000,
                            telemetry,
                            "deadline-fixture",
                            0,
                            1,
                            context,
                            new NativeAgentRuntime(tools, db.store),
                            budgets);
            var binding = DurableStoreTest.bind(db.store);
            session = binding.sessionId();
            id = db.store.accept(binding, DurableStoreTest.command(1, "read")).runId();
        }

        void execute() {
            worker.start();
            worker.poll();
            org.awaitility.Awaitility.await()
                    .atMost(Duration.ofSeconds(6))
                    .pollInterval(Duration.ofMillis(10))
                    .until(() -> !Set.of("CREATED", "RUNNING").contains(db.store.run(id).status()));
        }

        public void close() {
            worker.close();
            meters.close();
            db.close();
        }
    }
}
