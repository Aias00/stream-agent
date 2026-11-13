package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.observation.ObservationRegistry;
import io.micrometer.tracing.Tracer;
import io.micrometer.tracing.handler.DefaultTracingObservationHandler;
import io.micrometer.tracing.otel.bridge.OtelCurrentTraceContext;
import io.micrometer.tracing.otel.bridge.OtelTracer;
import io.opentelemetry.sdk.trace.SdkTracerProvider;
import io.opentelemetry.sdk.trace.data.SpanData;

import org.junit.jupiter.api.Test;
import org.springframework.boot.actuate.autoconfigure.observation.ObservationAutoConfiguration;
import org.springframework.boot.autoconfigure.AutoConfigurations;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.core.io.support.ResourcePropertySource;
import org.springframework.scheduling.support.ScheduledMethodRunnable;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.*;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.NativeAgentRuntime;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.AgentTools;
import org.streamagent.worker.tools.ToolEngine;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.stream.Collectors;

class ScheduledTaskObservabilityTest {
    @Test
    void scheduledObservationTogglePreservesDurableParentAndEveryAgentSpan() throws Exception {
        var enabled = execute(true);
        var disabled = execute(false);
        assertEquals(enabled, disabled, "agent span names, counts and parent relationships");
        assertTrue(disabled.containsKey("agent.run"));
        assertTrue(disabled.containsKey("agent.model.turn"));
        assertTrue(disabled.containsKey("agent.stage.llm"));
        assertTrue(disabled.containsKey("agent.task.queue"));
        assertTrue(disabled.containsKey("agent.task.output"));
        assertTrue(disabled.containsKey("agent.task.complete"));
    }

    private Map<String, List<String>> execute(boolean enabled) throws Exception {
        var result = new TreeMap<String, List<String>>();
        var collected = new ObservabilityIntegrationTest.Collector();
        var meters = new SimpleMeterRegistry();
        try (var provider = SdkTracerProvider.builder().addSpanProcessor(collected).build();
                var database = new DurableStoreTest.Fixture("h2")) {
            var tracer =
                    new OtelTracer(
                            provider.get("scheduled-test"),
                            new OtelCurrentTraceContext(),
                            event -> {});
            var properties = new ResourcePropertySource("classpath:application.properties");
            var runner =
                    new ApplicationContextRunner()
                            .withConfiguration(
                                    AutoConfigurations.of(ObservationAutoConfiguration.class))
                            .withBean(MeterRegistry.class, () -> meters)
                            .withBean(Tracer.class, () -> tracer)
                            .withBean(
                                    DefaultTracingObservationHandler.class,
                                    () -> new DefaultTracingObservationHandler(tracer))
                            .withInitializer(
                                    context ->
                                            context.getEnvironment()
                                                    .getPropertySources()
                                                    .addLast(properties));
            // The disabled case reads the production default; the enabled case exercises the env
            // override.
            if (enabled) runner = runner.withPropertyValues("AGENT_TRACING_SCHEDULED_TASKS=true");
            runner.run(
                    context -> {
                        assertNull(context.getStartupFailure());
                        var registry = context.getBean(ObservationRegistry.class);
                        var telemetry = new ExecutionTelemetry(tracer, meters);
                        var binding = DurableStoreTest.bind(database.store);
                        String parent;
                        String run;
                        try (var admission = telemetry.open("agent.api.submit", "", Map.of())) {
                            parent = admission.parent();
                            run =
                                    database.store
                                            .accept(
                                                    binding,
                                                    new DurableStore.Command(
                                                            UUID.randomUUID().toString(),
                                                            1,
                                                            "text.submit",
                                                            "synthetic",
                                                            "",
                                                            null,
                                                            parent))
                                            .runId();
                        }
                        assertEquals(parent, database.store.traceParent(run));
                        var preparation = mock(ContextService.class);
                        when(preparation.prepare(any(), anyString(), anyString()))
                                .thenReturn(List.of(new Models.Message("user", "synthetic")));
                        var models = mock(Models.class);
                        when(models.synthesize(anyString())).thenReturn(Flux.empty());
                        var budget = mock(ModelBudget.class);
                        when(budget.open(any())).thenReturn(mock(ModelBudget.Scope.class));
                        when(models.chat(anyList())).thenReturn(Flux.just("synthetic answer"));
                        var tools =
                                new AgentTools(
                                        models,
                                        mock(ToolRegistry.class),
                                        mock(ToolEngine.class),
                                        new ToolSettings(
                                                false, false, List.of(), 8, 3, 20000, 8000, 24000,
                                                ""),
                                        database.store,
                                        telemetry,
                                        null,
                                        null);
                        var runtime = new NativeAgentRuntime(tools, database.store);
                        var audio =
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
                                        database.store,
                                        models,
                                        audio,
                                        10000,
                                        telemetry,
                                        "scheduled-test",
                                        0,
                                        1,
                                        preparation,
                                        runtime,
                                        budget);
                        try {
                            ReflectionTestUtils.setField(
                                    worker,
                                    "taskTelemetry",
                                    new TaskTelemetry(database.db, telemetry));
                            ReflectionTestUtils.setField(worker, "started", true);
                            new ScheduledMethodRunnable(
                                            worker,
                                            RunWorker.class.getMethod("poll"),
                                            null,
                                            () -> registry)
                                    .run();
                            await().atMost(Duration.ofSeconds(5))
                                    .until(
                                            () ->
                                                    collected.spans.stream()
                                                            .anyMatch(
                                                                    s ->
                                                                            s.getName()
                                                                                    .equals(
                                                                                            "agent.run")));
                            assertEquals("COMPLETED", database.store.run(run).status());
                            new ScheduledMethodRunnable(
                                            worker,
                                            RunWorker.class.getMethod("recover"),
                                            null,
                                            () -> registry)
                                    .run();
                        } finally {
                            worker.close();
                        }
                        var spans = List.copyOf(collected.spans);
                        assertEquals(
                                enabled ? 2 : 0,
                                spans.stream()
                                        .filter(s -> s.getName().startsWith("task "))
                                        .count());
                        assertEquals(
                                1,
                                spans.stream()
                                        .filter(s -> s.getName().equals("worker.recovery.scan"))
                                        .count());
                        var agents =
                                spans.stream()
                                        .filter(s -> s.getName().startsWith("agent."))
                                        .toList();
                        var names =
                                spans.stream()
                                        .collect(
                                                Collectors.toMap(
                                                        SpanData::getSpanId, SpanData::getName));
                        for (var span : agents) {
                            assertEquals(
                                    parent.substring(3, 35), span.getTraceId(), span.getName());
                            if (Set.of("agent.run", "agent.task.queue").contains(span.getName())) {
                                assertEquals(
                                        parent.substring(36, 52),
                                        span.getParentSpanId(),
                                        span.getName());
                            }
                            result.computeIfAbsent(span.getName(), ignored -> new ArrayList<>())
                                    .add(names.getOrDefault(span.getParentSpanId(), "ROOT"));
                        }
                        result.values().forEach(Collections::sort);
                        assertEquals(
                                1,
                                meters.get("agent.operation.duration")
                                        .tags("operation", "agent.stage.llm", "outcome", "success")
                                        .timer()
                                        .count());
                        assertEquals(
                                1,
                                meters.get("agent.operation.duration")
                                        .tags(
                                                "operation",
                                                "agent.task.complete",
                                                "outcome",
                                                "success")
                                        .timer()
                                        .count());
                    });
        } finally {
            meters.close();
        }
        return result;
    }
}
