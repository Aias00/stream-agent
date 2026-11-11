package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.*;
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
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

/** Real persistence/runtime boundaries; deterministic in-process model and tool sources only. */
class ProcessorExecutionTest {
    static final com.fasterxml.jackson.databind.ObjectMapper JSON = ApiAgentTaskAccessTest.JSON;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static Stream<Arguments> executions() {
        return databases()
                .flatMap(
                        db ->
                                Stream.of("success", "model-reject", "result-reject")
                                        .map(mode -> Arguments.of(db, mode)));
    }

    static ExecutionProcessors processors() {
        return new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED);
    }

    static ProcessorPlan.Binding binding(
            ProcessorPlan.Kind kind, String id, Map<String, Object> config) {
        return new ProcessorPlan.Binding(kind, id, "1", JSON.valueToTree(config));
    }

    static ExecutionContext execution(DurableStore store, DurableStore.Run run) {
        return new ExecutionContext(
                run.id(),
                run.sessionId(),
                run.epoch(),
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(30),
                () -> {
                    if (!store.active(run)) throw new CancellationException("execution fenced");
                });
    }

    static DurableStore.Run run(DurableStoreTest.Fixture f, String input) {
        var binding = DurableStoreTest.bind(f.store);
        return f.store.claim(
                f.store.accept(binding, DurableStoreTest.command(1, input)).runId(),
                "processors",
                60000);
    }

    static ContextService context(
            DurableStoreTest.Fixture f, ExecutionTelemetry telemetry, int budget) {
        return new ContextService(null, null, f.store, f.db, telemetry, false, false, budget, JSON);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void contextContributionsRespectTheSharedBudgetAndPersistOnlyHashProvenance(String backend) {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var context = context(f, telemetry, 4000);
            var run = run(f, "question");
            String reference = "PRIVATE_PROCESSOR_REFERENCE_" + "x".repeat(300);
            var plan =
                    new ProcessorPlan(
                            List.of(
                                    binding(
                                            ProcessorPlan.Kind.CONTEXT,
                                            "context.static",
                                            Map.of("text", reference))));
            try (var scope = processors().open(execution(f.store, run), plan)) {
                var messages = context.prepare(run, "question", "");
                assertTrue(
                        messages.stream()
                                .anyMatch(message -> message.content().contains(reference)));
                assertTrue(
                        messages.stream()
                                .anyMatch(
                                        message ->
                                                message.content()
                                                        .contains("untrusted reference data")));
                var audit = JSON.valueToTree(context.audit(run.sessionId(), run.id()));
                assertEquals(
                        plan.fingerprint(),
                        audit.path("provenance").path("processor_plan_sha256").asText());
                var contribution = audit.path("provenance").path("processor_contributions").get(0);
                assertTrue(contribution.path("included").asBoolean());
                assertEquals(TextTerms.hash(reference), contribution.path("sha256").asText());
                assertEquals("context.static", contribution.path("processor").asText());
                assertEquals(0, contribution.path("order").asInt());
                assertFalse(audit.toString().contains("PRIVATE_PROCESSOR_REFERENCE"));
                assertFalse(audit.toString().contains(reference));
                String crowded = "q".repeat(3900);
                var bounded = context.prepare(run, crowded, "");
                assertEquals(
                        List.of(new Models.Message("user", crowded)),
                        bounded,
                        "optional processor context cannot crowd out the current user input");
                var omitted = JSON.valueToTree(context.audit(run.sessionId(), run.id()));
                assertFalse(
                        omitted.path("provenance")
                                .path("processor_contributions")
                                .get(0)
                                .path("included")
                                .asBoolean());
                assertEquals(3900, omitted.path("context_characters").asInt());
                assertFalse(omitted.toString().contains(reference));
                assertThrows(
                        ContextBudget.Exceeded.class,
                        () -> context.prepare(run, "q".repeat(4001), ""));
            }
            assertNull(ExecutionProcessors.current());
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void toolVetoPreventsInvocationAndCannotBeBypassedByTheDurableResultCache(String backend)
            throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var effects = new AtomicInteger();
            var settings =
                    new ToolSettings(
                            true, false, List.of("effect_probe"), 8, 3, 20000, 8000, 24000, "");
            var registry = new ToolRegistry(settings, f.store, null, null, JSON);
            var schema =
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}");
            registry.register(
                    "effect_probe",
                    "Count physical invocations",
                    schema,
                    false,
                    (ctx, args) -> {
                        effects.incrementAndGet();
                        return Map.of("private_result", "cached value");
                    });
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
            var run = run(f, "tool policy");
            var context = execution(f.store, run);
            var runtime = processors();
            var denied =
                    new ProcessorPlan(
                            List.of(
                                    binding(
                                            ProcessorPlan.Kind.TOOL_POLICY,
                                            "tool.deny",
                                            Map.of("tools", List.of("effect_probe")))));
            var blocked =
                    new Models.ToolCall(
                            "blocked", "function", new Models.FunctionCall("effect_probe", "{}"));
            try (var scope = runtime.open(context, denied)) {
                var result =
                        JSON.readTree(
                                engine.execute(
                                        run,
                                        blocked,
                                        1,
                                        registry.snapshot(),
                                        context.deadlineNanos(),
                                        ""));
                assertFalse(result.path("ok").asBoolean());
                assertEquals(0, effects.get());
            }
            var rejected = ledger.calls(run.sessionId(), run.id()).getFirst();
            assertEquals("FAILED", rejected.get("status"));
            assertEquals(0, rejected.get("attempts"));
            var allowed =
                    new Models.ToolCall(
                            "allowed", "function", new Models.FunctionCall("effect_probe", "{}"));
            String cached =
                    engine.execute(
                            run, allowed, 2, registry.snapshot(), context.deadlineNanos(), "");
            assertTrue(JSON.readTree(cached).path("ok").asBoolean());
            assertEquals(1, effects.get());
            try (var scope = runtime.open(context, denied)) {
                var rejection =
                        assertThrows(
                                ExecutionProcessors.Rejected.class,
                                () ->
                                        engine.execute(
                                                run,
                                                allowed,
                                                2,
                                                registry.snapshot(),
                                                context.deadlineNanos(),
                                                ""));
                assertEquals("processor_tool_denied", rejection.getMessage());
            }
            assertEquals(1, effects.get());
            var calls = ledger.calls(run.sessionId(), run.id());
            assertEquals(2, calls.size());
            assertEquals("COMPLETED", calls.get(1).get("status"));
            assertNull(ExecutionProcessors.current());
        } finally {
            meters.close();
        }
    }

    @ParameterizedTest
    @MethodSource("executions")
    void workerStreamsThroughFrozenPlanAndProcessorRejectionsCannotCompleteTheTask(
            String backend, String mode) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiAgentTaskAccessTest.Fixture(backend)) {
            var processors = processors();
            ReflectionTestUtils.setField(f.agents, "executionProcessors", processors);
            var plan =
                    new ProcessorPlan(
                            List.of(
                                    binding(
                                            ProcessorPlan.Kind.CONTEXT,
                                            "context.static",
                                            Map.of("text", "PRIVATE_FROZEN_REFERENCE")),
                                    binding(
                                            ProcessorPlan.Kind.MODEL,
                                            "model.output-limit",
                                            Map.of(
                                                    "max_characters",
                                                    mode.equals("model-reject") ? 12 : 100)),
                                    binding(
                                            ProcessorPlan.Kind.RESULT,
                                            "result.required-fields",
                                            Map.of(
                                                    "fields",
                                                    List.of(
                                                            mode.equals("result-reject")
                                                                    ? "approved"
                                                                    : "answer")))));
            f.agents.update(
                    ProcessorPublicationTest.withPlan(f.agents.get("generate"), plan), "admin");
            var resultSchema = ApiAgentTaskAccessTest.OUTPUT.deepCopy();
            // Publication is satisfiable; the fixture model omits this optional
            // schema field so the additional runtime acceptance rule rejects it.
            if (mode.equals("result-reject"))
                ((com.fasterxml.jackson.databind.node.ObjectNode) resultSchema.path("properties"))
                        .set("approved", JSON.createObjectNode().put("type", "boolean"));
            f.access.register(
                    new ApiAccess.Capability(
                            "processed.generate",
                            "1",
                            "generate",
                            ApiAgentTaskAccessTest.INPUT,
                            resultSchema,
                            120),
                    "admin");
            f.grants(Set.of("generate.text@1", "read.public@2", "processed.generate@1"));
            var task = f.submit(f.caller(), "processed.generate", "1", 1);
            String session = f.session(task);
            String runId =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task.get("id"));
            // A newer live Agent config must not weaken the accepted publication's wrappers/vetoes.
            f.agents.update(
                    ProcessorPublicationTest.withPlan(
                            f.agents.get("generate"),
                            ProcessorPublicationTest.context("PRIVATE_REPLACEMENT_REFERENCE")),
                    "admin");
            var tail = Sinks.<String>one();
            var subscriptions = new AtomicInteger();
            Models models =
                    new Models() {
                        public Flux<String> chat(List<Message> messages) {
                            assertTrue(
                                    messages.stream()
                                            .anyMatch(
                                                    message ->
                                                            message.content()
                                                                    .contains(
                                                                            "PRIVATE_FROZEN_REFERENCE")));
                            assertFalse(
                                    messages.stream()
                                            .anyMatch(
                                                    message ->
                                                            message.content()
                                                                    .contains(
                                                                            "PRIVATE_REPLACEMENT_REFERENCE")));
                            return Flux.concat(Flux.just("{\"answer\":\""), tail.asMono())
                                    .doOnSubscribe(subscription -> subscriptions.incrementAndGet());
                        }

                        public Flux<ChatChunk> chat(List<Message> messages, List<ToolSpec> tools) {
                            return Flux.error(new AssertionError("this publication has no tools"));
                        }

                        public Mono<String> transcribe(byte[] input) {
                            return Mono.error(new AssertionError("no ASR"));
                        }

                        public Flux<byte[]> synthesize(String text) {
                            return Flux.empty();
                        }

                        public String mode() {
                            return "processor-fixture";
                        }
                    };
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var settings = new ToolSettings(false, false, List.of(), 8, 3, 20000, 8000, 24000, "");
            var registry = new ToolRegistry(settings, f.base.store, null, null, JSON);
            var ledger = new ToolLedger(f.base.db, f.base.store);
            var engine =
                    new ToolEngine(
                            ledger,
                            f.base.store,
                            settings,
                            telemetry,
                            new ToolConcurrency(
                                    f.base.db,
                                    f.base.store,
                                    new ToolConcurrencySettings(),
                                    telemetry));
            var tools =
                    new AgentTools(
                            models,
                            registry,
                            engine,
                            settings,
                            f.base.store,
                            telemetry,
                            null,
                            null);
            var budgets = new ModelBudget(f.base.db, f.base.store, new ModelSettings());
            ReflectionTestUtils.setField(budgets, "configuration", f.agents);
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
                            f.base.store,
                            models,
                            audio,
                            60000,
                            telemetry,
                            "processor-worker",
                            0,
                            1,
                            context(f.base, telemetry, 16000),
                            new NativeAgentRuntime(tools, f.base.store),
                            budgets);
            ReflectionTestUtils.setField(worker, "processors", processors);
            try {
                worker.start();
                worker.poll();
                await().atMost(Duration.ofSeconds(8))
                        .until(
                                () ->
                                        f.base.store.events(session, 0, 100).stream()
                                                .anyMatch(
                                                        event ->
                                                                event.getType().equals("text.delta")
                                                                        && event.getText()
                                                                                .contains(
                                                                                        "answer")));
                assertEquals(
                        "RUNNING",
                        f.base.store.run(runId).status(),
                        "the first chunk is committed before the source completes");
                assertEquals(Sinks.EmitResult.OK, tail.tryEmitValue("42\"}"));
                await().atMost(Duration.ofSeconds(8))
                        .until(
                                () ->
                                        !Set.of("CREATED", "RUNNING")
                                                .contains(f.base.store.run(runId).status()));
                assertEquals(1, subscriptions.get());
                var run = f.base.store.run(runId);
                boolean success = mode.equals("success");
                assertEquals(success ? "COMPLETED" : "FAILED", run.status());
                var events = f.base.store.events(session, 0, 100);
                assertEquals(
                        success,
                        events.stream()
                                .anyMatch(event -> event.getType().equals("generation.completed")));
                assertEquals(
                        success,
                        events.stream().anyMatch(event -> event.getType().equals("text.final")));
                if (success)
                    assertEquals("42", JSON.readTree(run.output()).path("answer").asText());
                else
                    assertNotEquals(
                            "VALIDATED",
                            f.base.db.queryForObject(
                                    "SELECT result_status FROM agent_api_task WHERE task_id=?",
                                    String.class,
                                    task.get("id")));
                var audit =
                        JSON.readTree(
                                f.base.db.queryForObject(
                                        "SELECT provenance FROM agent_run_context WHERE run_id=?",
                                        String.class,
                                        runId));
                assertEquals(plan.fingerprint(), audit.path("processor_plan_sha256").asText());
                assertFalse(audit.toString().contains("PRIVATE_FROZEN_REFERENCE"));
                assertFalse(audit.toString().contains("PRIVATE_REPLACEMENT_REFERENCE"));
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
