package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.SessionSecurity;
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
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Native dialogue through the real Worker, ledger, result bound and fenced durable output. */
class NativeAgentRuntimeTest {
    static Stream<Arguments> scenarios() {
        return DurableStoreTest.databases()
                .flatMap(
                        db ->
                                Stream.of("native", "v2", "empty-final", "failed-final")
                                        .map(mode -> Arguments.of(db, mode)));
    }

    @Test
    void describesOnlyImplementedNativeFeatures() {
        var runtime = new NativeAgentRuntime(mock(AgentTools.class), mock(DurableStore.class));
        var descriptor = runtime.descriptor();
        assertEquals("native", descriptor.id());
        assertEquals("1", descriptor.version());
        assertSame(org.streamagent.domain.execution.AgentRuntime.NATIVE_DESCRIPTOR, descriptor);
        assertEquals(Set.of("structured_result", "tool_calling"), descriptor.features());
        assertEquals(
                new org.streamagent.domain.execution.AgentRuntime.Capabilities(
                        true, true, true, true, false, false, false),
                descriptor.capabilities());
        assertEquals(
                Set.of(org.streamagent.domain.execution.ProcessorPlan.Kind.values()),
                runtime.supportedProcessorKinds());
    }

    @Test
    void nativeAdapterRejectsMissingRunWrongSessionAndWrongEpochBeforeOpeningTools() {
        var store = mock(DurableStore.class);
        var tools = mock(AgentTools.class);
        var runtime = new NativeAgentRuntime(tools, store);
        var run =
                new DurableStore.Run(
                        "run",
                        "session",
                        "command",
                        "RUNNING",
                        "text",
                        null,
                        "",
                        7,
                        "worker",
                        Long.MAX_VALUE);
        when(store.run("run")).thenReturn(run);
        when(store.active(run)).thenReturn(true);
        for (var context :
                List.of(
                        execution("missing", "session", 7, () -> {}),
                        execution("run", "other-session", 7, () -> {}),
                        execution("run", "session", 6, () -> {})))
            assertThrows(
                    java.util.concurrent.CancellationException.class,
                    () -> runtime.open(context, List.of()));
        verifyNoInteractions(tools);
    }

    @Test
    void nativeAdapterPreservesTheAbsoluteDeadlineAndRechecksTheContextBetweenTurns() {
        var store = mock(DurableStore.class);
        var tools = mock(AgentTools.class);
        var delegate = mock(AgentTools.Conversation.class);
        var run =
                new DurableStore.Run(
                        "run",
                        "session",
                        "command",
                        "RUNNING",
                        "text",
                        null,
                        "",
                        7,
                        "worker",
                        Long.MAX_VALUE);
        when(store.run("run")).thenReturn(run);
        when(store.active(run)).thenReturn(true);
        var revoked = new java.util.concurrent.atomic.AtomicBoolean();
        var context =
                execution(
                        "run",
                        "session",
                        7,
                        () -> {
                            if (revoked.get())
                                throw new java.util.concurrent.CancellationException("fenced");
                        });
        var messages = List.of(new Models.Message("user", "question"));
        when(tools.open(
                        run,
                        messages,
                        context.traceParent(),
                        context.cancellation(),
                        context.deadlineNanos()))
                .thenReturn(delegate);
        var conversation = new NativeAgentRuntime(tools, store).open(context, messages);
        verify(tools)
                .open(
                        run,
                        messages,
                        context.traceParent(),
                        context.cancellation(),
                        context.deadlineNanos());
        revoked.set(true);
        assertThrows(java.util.concurrent.CancellationException.class, conversation::next);
        assertThrows(
                java.util.concurrent.CancellationException.class,
                () -> conversation.continueWith("preview", List.of()));
        verifyNoInteractions(delegate);
    }

    static org.streamagent.domain.execution.ExecutionContext execution(
            String run, String session, long epoch, Runnable guard) {
        return new org.streamagent.domain.execution.ExecutionContext(
                run,
                session,
                epoch,
                "parent",
                new org.streamagent.domain.execution.ExecutionCancellation(),
                System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(10),
                guard);
    }

    @ParameterizedTest
    @MethodSource("scenarios")
    void intermediatePlanningTextNeverPollutesTheV2FinalJson(String backend, String scenario)
            throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var json = new ObjectMapper();
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var turns = new AtomicInteger();
            Models models =
                    new Models() {
                        public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                            assertEquals(
                                    List.of("math_calculate"),
                                    tools.stream().map(t -> t.function().name()).toList());
                            if (turns.getAndIncrement() == 0)
                                return Flux.just(
                                        new ChatChunk("Checking the calculation. ", List.of()),
                                        new ChatChunk(
                                                "",
                                                List.of(
                                                        new ToolCall(
                                                                "calculation",
                                                                "function",
                                                                new FunctionCall(
                                                                        "math_calculate",
                                                                        "{\"expression\":\"6"
                                                                                + " * 7\"}")))));
                            assertTrue(
                                    messages.stream()
                                            .anyMatch(
                                                    m ->
                                                            m.role().equals("tool")
                                                                    && m.content().contains("42")),
                                    "validated result must feed the next model turn");
                            if (scenario.equals("empty-final")) return Flux.empty();
                            var answer =
                                    Flux.just(
                                            new ChatChunk("{\"answer\":", List.of()),
                                            new ChatChunk("42}", List.of()));
                            return scenario.equals("failed-final")
                                    ? answer.concatWith(
                                            Flux.error(
                                                    new IllegalStateException(
                                                            "upstream interrupted")))
                                    : answer;
                        }

                        public Flux<String> chat(List<Message> messages) {
                            return Flux.error(
                                    new AssertionError("must not silently fall back to no tools"));
                        }

                        public Mono<String> transcribe(byte[] input) {
                            return Mono.error(new AssertionError("no ASR"));
                        }

                        public Flux<byte[]> synthesize(String text) {
                            return Flux.empty();
                        }

                        public String mode() {
                            return "test";
                        }
                    };
            var settings =
                    new ToolSettings(
                            true, false, List.of("math_calculate"), 8, 3, 20000, 8000, 24000, "");
            var registry = new ToolRegistry(settings, f.store, null, null, json);
            var ledger = new ToolLedger(f.db, f.store);
            var engine =
                    new ToolEngine(
                            ledger,
                            f.store,
                            settings,
                            telemetry,
                            new ToolConcurrency(
                                    f.db, f.store, new ToolConcurrencySettings(), telemetry));
            ReflectionTestUtils.setField(engine, "registry", registry);
            if (!scenario.equals("native")) {
                var access = mock(ApiAccess.class);
                var security = mock(SessionSecurity.class);
                var contract =
                        AgentTaskToolPolicyTest.contract(registry.snapshot().get("math_calculate"));
                var published = AgentTaskToolPolicyTest.publication(contract);
                when(access.published(anyString())).thenReturn(published);
                when(security.identity(anyString()))
                        .thenReturn(
                                new SessionSecurity.Identity(
                                        "api:client",
                                        "client",
                                        Set.of("tool:math_calculate"),
                                        Map.of(),
                                        Long.MAX_VALUE));
                ReflectionTestUtils.setField(registry, "apiAccess", access);
                ReflectionTestUtils.setField(registry, "security", security);
                ReflectionTestUtils.setField(engine, "security", security);
            }
            var tools =
                    new AgentTools(
                            models, registry, engine, settings, f.store, telemetry, null, null);
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenReturn(
                            List.of(
                                    new Models.Message(
                                            "user", "Calculate 6 * 7 and return JSON.")));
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
                            f.store,
                            models,
                            audio,
                            10000,
                            telemetry,
                            "runtime-fixture",
                            0,
                            1,
                            context,
                            new NativeAgentRuntime(tools, f.store),
                            new ModelBudget(f.db, f.store, new ModelSettings()));
            try {
                var binding = DurableStoreTest.bind(f.store);
                String id =
                        f.store.accept(binding, DurableStoreTest.command(1, "calculate")).runId();
                worker.start();
                worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(8))
                        .until(
                                () ->
                                        !Set.of("CREATED", "RUNNING")
                                                .contains(f.store.run(id).status()));
                var run = f.store.run(id);
                assertEquals(2, turns.get());
                assertEquals(
                        "COMPLETED",
                        ledger.calls(binding.sessionId(), id).getFirst().get("status"));
                assertTrue(
                        f.store.events(binding.sessionId(), 0, 100).stream()
                                .anyMatch(
                                        e ->
                                                e.getType().equals("text.delta")
                                                        && e.getText()
                                                                .contains(
                                                                        "Checking the"
                                                                                + " calculation")),
                        "preview remains available even though it is not the final JSON");
                if (scenario.equals("empty-final") || scenario.equals("failed-final"))
                    assertEquals(
                            "FAILED",
                            run.status(),
                            "an unfinished final turn cannot reuse earlier preview text");
                else {
                    assertEquals("COMPLETED", run.status());
                    if (scenario.equals("native"))
                        assertEquals("Checking the calculation. {\"answer\":42}", run.output());
                    else assertEquals(42, json.readTree(run.output()).path("answer").intValue());
                }
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
