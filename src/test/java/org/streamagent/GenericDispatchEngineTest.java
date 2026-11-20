package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.*;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;

class GenericDispatchEngineTest {
    @Test
    void nativeMaintenanceActuallyDispatchesScheduledTaskThroughExistingWorkerEngineAndAccounting()
            throws Exception {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var f = new GenericDispatchTest.Fixture()) {
            f.dropReviewSchema();
            var engine =
                    new ExternalEngineExecutorTest.Engine(
                            Flux.just(
                                    new EngineEvent.ModelStarted(1, "chat"),
                                    new EngineEvent.ModelCompleted(1, "chat", 10L, 5L, 3L, 2L),
                                    new EngineEvent.AssistantCompleted(
                                            "{\"answer\":\"scheduled offline result\"}"),
                                    new EngineEvent.Settled(false)));
            var engines = new ExecutionEngines(List.of(engine), true, "fixture@1");
            ReflectionTestUtils.setField(f.access, "executionEngines", engines);
            f.access.register(
                    ExecutionEnginePublicationTest.capability(
                            f.access.definition("generate.text", "1", true).capability()),
                    "fixture");
            var c = f.access.client("alpha");
            f.access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            Set.of("generate.text@1", "fixture.review@1", "external.text@1"),
                            c.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
            f.add(
                    "capability:engine",
                    "external.text",
                    "1",
                    "",
                    "",
                    () ->
                            f.access.authenticateControlPlane(
                                    f.credential.apiKey(), "schedules:execute", "", ""));
            f.wire();
            f.enabled("engine", "capability:engine");
            try (var maintenance = new ApplicationScheduleMaintenance(f.schedules)) {
                f.beans.addBean("executor", f.executor);
                ReflectionTestUtils.setField(
                        maintenance,
                        "executors",
                        f.beans.getBeanProvider(ApplicationScheduleExecutor.class));
                maintenance.sweep();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .until(() -> f.count("agent_schedule_task") == 1);
            }
            String task = f.task(), run = f.scheduledRun();
            assertEquals("CREATED", f.base.store.run(run).status());
            var models = mock(Models.class);
            var nativeRuntime = mock(AgentRuntime.class);
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenReturn(List.of(new Models.Message("user", "offline fixture")));
            var budget = new ModelBudget(f.base.db, f.base.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "configuration", f.agents);
            var audio =
                    new AudioStorage() {
                        public ServerEvent externalize(ServerEvent e) {
                            return e;
                        }

                        public ServerEvent hydrate(ServerEvent e) {
                            return e;
                        }
                    };
            var worker =
                    new RunWorker(
                            f.base.store,
                            models,
                            audio,
                            10000,
                            new ExecutionTelemetry(io.micrometer.tracing.Tracer.NOOP, meters),
                            "offline-schedule-fixture",
                            0,
                            1,
                            context,
                            nativeRuntime,
                            budget);
            try {
                ReflectionTestUtils.setField(worker, "publishedCapabilities", f.access);
                ReflectionTestUtils.setField(worker, "executionEngines", engines);
                ReflectionTestUtils.setField(
                        worker, "externalEngineExecutor", new ExternalEngineExecutor(8, 10));
                worker.start();
                worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .until(
                                () ->
                                        Set.of("COMPLETED", "FAILED")
                                                .contains(f.base.store.run(run).status()));
                assertEquals("COMPLETED", f.base.store.run(run).status());
                assertEquals(
                        "scheduled offline result",
                        ((com.fasterxml.jackson.databind.JsonNode)
                                        f.tasks.result(f.caller, task).get("data"))
                                .path("answer")
                                .asText());
                assertEquals(1, f.count("agent_api_task"));
                assertEquals(1, f.count("agent_run"));
                assertEquals(1, f.count("agent_run_admission"));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=? AND"
                                        + " kind='ENGINE_REPORTED' AND actual_input_tokens=15 AND"
                                        + " actual_output_tokens=5",
                                Integer.class,
                                run));
                verifyNoInteractions(models, nativeRuntime, f.collector);
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
