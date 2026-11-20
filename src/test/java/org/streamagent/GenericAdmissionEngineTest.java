package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.*;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;

class GenericAdmissionEngineTest {
    @Test
    void
            admittedGenericTaskExecutesThroughExistingEngineContextAccountingAndFencedResultWithoutReviewSchema()
                    throws Exception {
        executeScenario(false);
    }

    @Test
    void brokenReviewFirstInSameTenantCannotStarveGenericEngineDispatch() throws Exception {
        executeScenario(true);
    }

    private void executeScenario(boolean brokenReview) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new GenericAdmissionTest.Fixture()) {
            String heldReview = null;
            if (brokenReview) {
                heldReview = f.run(f.dispatchReview(f.event(1)));
                f.damage("PYTHON");
                assertTrue(f.tasks.supports(f.access.definition("fixture.review", "1", true)));
            } else f.dropReviewSchema();
            var engine =
                    new ExternalEngineExecutorTest.Engine(
                            Flux.just(
                                    new EngineEvent.ModelStarted(1, "chat"),
                                    new EngineEvent.ModelCompleted(1, "chat", 10L, 5L, 3L, 2L),
                                    new EngineEvent.TextDelta("unvalidated preview"),
                                    new EngineEvent.AssistantCompleted(
                                            "{\"answer\":\"offline result\"}"),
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
            var request =
                    f.tasks.request(
                            ApiPlatformTest.JSON.valueToTree(
                                    Map.of(
                                            "capability_id",
                                            "external.text",
                                            "capability_version",
                                            "1",
                                            "input",
                                            Map.of("text", "hello"))));
            String task = (String) f.tasks.submit(f.caller, "offline-engine", request).get("id"),
                    run = f.run(task);
            if (brokenReview) {
                assertTrue(
                        f.base.store.run(heldReview).createdAt()
                                < f.base.store.run(run).createdAt());
                var legacySelection = f.reopened();
                ReflectionTestUtils.setField(legacySelection, "businessAdmissions", null);
                assertEquals(List.of(heldReview), legacySelection.candidates());
                assertEquals(List.of(run), f.base.store.candidates());
            }
            var models = mock(Models.class);
            var nativeRuntime = mock(AgentRuntime.class);
            var context = mock(ContextService.class);
            when(context.prepare(any(), anyString(), anyString()))
                    .thenReturn(List.of(new Models.Message("user", "hello")));
            var budget = new ModelBudget(f.base.db, f.base.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "configuration", f.agents);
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
                            f.base.store,
                            models,
                            audio,
                            10000,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            "offline-fixture",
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
                        "offline result",
                        ((com.fasterxml.jackson.databind.JsonNode)
                                        f.tasks.result(f.caller, task).get("data"))
                                .path("answer")
                                .asText());
                assertEquals(brokenReview ? 2 : 1, f.count("agent_api_task"));
                assertEquals(brokenReview ? 2 : 1, f.count("agent_run"));
                assertEquals(brokenReview ? 1 : 0, f.count("agent_run_admission"));
                if (brokenReview) {
                    assertEquals("CREATED", f.base.store.run(heldReview).status());
                    assertEquals(0, f.base.store.run(heldReview).epoch());
                }
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=? AND"
                                        + " kind='ENGINE_REPORTED' AND actual_input_tokens=15 AND"
                                        + " actual_output_tokens=5",
                                Integer.class,
                                run));
                verifyNoInteractions(models, nativeRuntime);
                assertEquals(
                        org.springframework.boot.actuate.health.Status.UP,
                        f.guard.health().getStatus());
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
