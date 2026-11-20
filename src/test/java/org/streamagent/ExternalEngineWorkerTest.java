package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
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
import java.util.stream.Stream;

class ExternalEngineWorkerTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void acceptedExternalTaskUsesTheHostResultAndFencedOutputPath(String backend) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var e =
                    new ExternalEngineExecutorTest.Engine(
                            Flux.just(
                                    new EngineEvent.ModelStarted(1, "chat"),
                                    new EngineEvent.ModelCompleted(1, "chat", 10L, 5L, 3L, 2L),
                                    new EngineEvent.ModelStarted(2, "chat"),
                                    new EngineEvent.ModelCompleted(
                                            2, "chat", null, null, null, null),
                                    new EngineEvent.TextDelta("unvalidated preview"),
                                    new EngineEvent.AssistantCompleted(
                                            "{\"answer\":\"external result\"}"),
                                    new EngineEvent.Settled(false)));
            var engines = new ExecutionEngines(List.of(e), true, "fixture@1");
            ReflectionTestUtils.setField(f.access, "executionEngines", engines);
            f.access.register(
                    ExecutionEnginePublicationTest.capability(
                            f.access.definition("generate.text", "1", true).capability()),
                    "admin");
            f.access.save(
                    new ApiAccess.Client(
                            "external",
                            "External",
                            "test",
                            true,
                            0,
                            Set.of("external.text@1"),
                            ApiAccess.SCOPES,
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "admin");
            var caller = f.access.authenticate(f.key("external").apiKey(), "tasks:create");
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
            String task = (String) f.tasks.submit(caller, "external-once", request).get("id");
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            var nativeRuntime = mock(AgentRuntime.class);
            var models = mock(Models.class);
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
                            "external-fixture",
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
                await().atMost(Duration.ofSeconds(5))
                        .until(
                                () ->
                                        Set.of("COMPLETED", "FAILED")
                                                .contains(f.base.store.run(run).status()));
                assertEquals("COMPLETED", f.base.store.run(run).status());
                assertEquals("COMPLETED", f.tasks.view(caller, task).get("status"));
                assertEquals(
                        "external result",
                        ((com.fasterxml.jackson.databind.JsonNode)
                                        f.tasks.result(caller, task).get("data"))
                                .path("answer")
                                .asText());
                verifyNoInteractions(nativeRuntime, models);
                var calls =
                        f.base.db.queryForList(
                                "SELECT actual_input_tokens,actual_output_tokens FROM"
                                    + " agent_model_usage WHERE run_id=? AND kind='ENGINE_REPORTED'"
                                    + " ORDER BY actual_input_tokens IS NULL, actual_input_tokens"
                                    + " DESC",
                                run);
                assertEquals(2, calls.size());
                assertEquals(
                        15L, ((Number) calls.getFirst().get("actual_input_tokens")).longValue());
                assertEquals(
                        5L, ((Number) calls.getFirst().get("actual_output_tokens")).longValue());
                assertNull(calls.getLast().get("actual_input_tokens"));
                assertNull(calls.getLast().get("actual_output_tokens"));
                assertEquals(List.of(ExecutionEngine.CancelStage.CLOSE_INPUT), e.stops);
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
