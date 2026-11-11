package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/**
 * Defends the execution boundary even when an embedding caller omitted the normal candidate gate.
 */
class WorkerRuntimeCompatibilityTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static ProcessorPlan.Binding binding(ProcessorPlan.Kind kind) {
        return switch (kind) {
            case CONTEXT ->
                    new ProcessorPlan.Binding(
                            kind,
                            "context.static",
                            "1",
                            JSON.valueToTree(Map.of("text", "host-owned reference")));
            case MODEL ->
                    new ProcessorPlan.Binding(
                            kind,
                            "model.output-limit",
                            "1",
                            JSON.valueToTree(Map.of("max_characters", 100)));
            case TOOL_POLICY ->
                    new ProcessorPlan.Binding(
                            kind,
                            "tool.deny",
                            "1",
                            JSON.valueToTree(Map.of("tools", List.of("math_calculate"))));
            case RESULT ->
                    new ProcessorPlan.Binding(
                            kind,
                            "result.required-fields",
                            "1",
                            JSON.valueToTree(Map.of("fields", List.of("answer"))));
        };
    }

    private static AgentRuntime runtime(
            String id,
            Supplier<Set<ProcessorPlan.Kind>> kinds,
            AtomicInteger opened,
            List<Models.Message> received) {
        return new AgentRuntime() {
            public Descriptor descriptor() {
                return new Descriptor(id, "1", Set.of(), NATIVE_DESCRIPTOR.capabilities());
            }

            public Set<ProcessorPlan.Kind> supportedProcessorKinds() {
                return kinds.get();
            }

            public Conversation open(ExecutionContext context, List<Models.Message> messages) {
                opened.incrementAndGet();
                received.addAll(messages);
                return new Conversation() {
                    public Flux<Models.ChatChunk> next() {
                        return Flux.just(new Models.ChatChunk("{\"answer\":42}", List.of()));
                    }

                    public boolean continueWith(String text, List<Models.ToolCall> calls) {
                        return false;
                    }

                    public FinalTextMode finalTextMode() {
                        return FinalTextMode.LAST_TURN;
                    }
                };
            }
        };
    }

    private static AudioStorage audio() {
        return new AudioStorage() {
            public ServerEvent externalize(ServerEvent event) {
                return event;
            }

            public ServerEvent hydrate(ServerEvent event) {
                return event;
            }
        };
    }

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture base = new DurableStoreTest.Fixture("h2");
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final Models models = mock(Models.class);
        final ExecutionProcessors processors =
                new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED);
        final AgentConfiguration agents;
        final ModelBudget budget;
        RunWorker worker;

        Fixture() {
            var settings = new ModelSettings();
            var tools =
                    new ToolSettings(
                            false, false, List.of("math_calculate"), 8, 3, 20000, 8000, 24000, "");
            agents = AgentRuntimeConfigurationTest.service(base, settings, tools);
            ReflectionTestUtils.setField(agents, "executionProcessors", processors);
            budget = new ModelBudget(base.db, base.store, settings);
            ReflectionTestUtils.setField(budget, "configuration", agents);
        }

        String start(
                ProcessorPlan plan,
                AgentRuntime runtime,
                ContextService context,
                boolean audioInput) {
            agents.update(ProcessorPublicationTest.withPlan(agents.get(), plan), "admin");
            var binding = DurableStoreTest.bind(base.store);
            String run = base.store.accept(binding, DurableStoreTest.command(1, "fixture")).runId();
            if (audioInput)
                base.db.update(
                        "UPDATE agent_run SET input_text='',input_audio=? WHERE run_id=?",
                        new byte[] {1},
                        run);
            worker =
                    new RunWorker(
                            base.store,
                            models,
                            audio(),
                            10000,
                            telemetry,
                            "runtime-compatibility",
                            0,
                            1,
                            context,
                            runtime,
                            budget);
            ReflectionTestUtils.setField(worker, "processors", processors);
            worker.start();
            worker.poll();
            return run;
        }

        void finished(String run, String status) {
            await().atMost(Duration.ofSeconds(5))
                    .until(
                            () ->
                                    !Set.of("CREATED", "RUNNING")
                                            .contains(base.store.run(run).status()));
            assertEquals(status, base.store.run(run).status());
        }

        public void close() {
            if (worker != null) worker.close();
            meters.close();
            base.close();
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = ProcessorPlan.Kind.class,
            names = {"MODEL", "TOOL_POLICY"})
    void unsupportedRuntimeHooksStopBeforeAsrContextOrModelRequests(ProcessorPlan.Kind kind) {
        try (var f = new Fixture()) {
            var opened = new AtomicInteger();
            var context = mock(ContextService.class);
            String run =
                    f.start(
                            new ProcessorPlan(List.of(binding(kind))),
                            runtime("native", Set::of, opened, new ArrayList<>()),
                            context,
                            true);
            f.finished(run, "FAILED");
            assertEquals(0, opened.get());
            verifyNoInteractions(f.models, context);
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=?",
                            Integer.class,
                            run));
            assertEquals(
                    0,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run));
        }
    }

    @Test
    void hostOwnedContextAndResultHooksWorkWithoutAnEngineHookDeclaration() {
        try (var f = new Fixture()) {
            when(f.models.synthesize(anyString())).thenReturn(Flux.empty());
            var opened = new AtomicInteger();
            var messages = new ArrayList<Models.Message>();
            var context =
                    new ContextService(
                            null,
                            null,
                            f.base.store,
                            f.base.db,
                            f.telemetry,
                            false,
                            false,
                            16000,
                            JSON);
            var plan =
                    new ProcessorPlan(
                            List.of(
                                    binding(ProcessorPlan.Kind.CONTEXT),
                                    binding(ProcessorPlan.Kind.RESULT)));
            String run =
                    f.start(
                            plan,
                            runtime("custom-native-session", Set::of, opened, messages),
                            context,
                            false);
            f.finished(run, "COMPLETED");
            assertEquals(1, opened.get());
            assertTrue(
                    messages.stream()
                            .anyMatch(
                                    message -> message.content().contains("host-owned reference")));
            assertEquals("{\"answer\":42}", f.base.store.run(run).output());
        }
    }

    @Test
    void supportIsRecheckedAfterContextConstructionBeforeOpeningTheRuntime() {
        try (var f = new Fixture()) {
            var allowed = new AtomicBoolean(true);
            var opened = new AtomicInteger();
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenAnswer(
                            call -> {
                                allowed.set(false);
                                return List.of(new Models.Message("user", "fixture"));
                            });
            var runtime =
                    runtime(
                            "native",
                            () -> allowed.get() ? Set.of(ProcessorPlan.Kind.MODEL) : Set.of(),
                            opened,
                            new ArrayList<>());
            String run =
                    f.start(
                            new ProcessorPlan(List.of(binding(ProcessorPlan.Kind.MODEL))),
                            runtime,
                            context,
                            false);
            f.finished(run, "FAILED");
            assertEquals(0, opened.get());
            verifyNoInteractions(f.models);
        }
    }

    @Test
    void aDifferentRuntimeCannotExecuteAnAlreadyClaimableNativeApiTask() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiAgentTaskAccessTest.Fixture("h2")) {
            var task = f.submit(f.caller(), "generate.text", "1", 1);
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id"));
            var models = mock(Models.class);
            var context = mock(ContextService.class);
            var opened = new AtomicInteger();
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var budget = new ModelBudget(f.base.db, f.base.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "configuration", f.agents);
            var worker =
                    new RunWorker(
                            f.base.store,
                            models,
                            audio(),
                            10000,
                            telemetry,
                            "runtime-api-contract",
                            0,
                            1,
                            context,
                            runtime("another-engine", Set::of, opened, new ArrayList<>()),
                            budget);
            ReflectionTestUtils.setField(worker, "publishedCapabilities", f.access);
            try {
                worker.start();
                worker.poll();
                await().atMost(Duration.ofSeconds(5))
                        .until(() -> "FAILED".equals(f.base.store.run(run).status()));
                assertEquals(0, opened.get());
                verifyNoInteractions(models, context);
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                run));
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
