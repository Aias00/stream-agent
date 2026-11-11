package org.streamagent;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.ModelBudget;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;

class ApiTaskModelFailureTest {
    static java.util.stream.Stream<org.junit.jupiter.params.provider.Arguments> failures() {
        return java.util.stream.Stream.of(
                org.junit.jupiter.params.provider.Arguments.of(
                        new ModelFailure(ModelFailure.Kind.MODEL_OUTPUT_LIMIT),
                        "MODEL_OUTPUT_LIMIT"),
                org.junit.jupiter.params.provider.Arguments.of(
                        new ModelStreamTimeout(true), "MODEL_FIRST_RESPONSE_TIMEOUT"),
                org.junit.jupiter.params.provider.Arguments.of(
                        new ModelStreamTimeout(false), "MODEL_IDLE_TIMEOUT"),
                org.junit.jupiter.params.provider.Arguments.of(
                        new ModelFailure(ModelFailure.Kind.MODEL_GENERATION_TIMEOUT),
                        "MODEL_GENERATION_TIMEOUT"));
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.MethodSource("failures")
    void workerPersistsSafeClassificationAndPublishesTheSameTerminalError(
            Throwable failure, String expected) throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var task = f.tasks.submit(caller, "classified", f.request());
            String id = (String) task.get("id");
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, id);
            AgentRuntime runtime =
                    new AgentRuntime() {
                        public Descriptor descriptor() {
                            return NATIVE_DESCRIPTOR;
                        }

                        public Conversation open(
                                ExecutionContext context, List<Models.Message> messages) {
                            return new Conversation() {
                                public Flux<Models.ChatChunk> next() {
                                    return Flux.error(
                                            new IllegalStateException(
                                                    "secret upstream response", failure));
                                }

                                public boolean continueWith(
                                        String text, List<Models.ToolCall> calls) {
                                    return false;
                                }

                                public FinalTextMode finalTextMode() {
                                    return FinalTextMode.LAST_TURN;
                                }
                            };
                        }
                    };
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var models = mock(Models.class);
            var budget = new ModelBudget(f.base.db, f.base.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "configuration", f.agents);
            var context =
                    new ContextService(
                            null,
                            null,
                            f.base.store,
                            f.base.db,
                            telemetry,
                            false,
                            false,
                            16000,
                            ApiPlatformTest.JSON);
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
                            telemetry,
                            "classified-worker",
                            0,
                            1,
                            context,
                            runtime,
                            budget);
            try {
                ReflectionTestUtils.setField(worker, "publishedCapabilities", f.access);
                worker.start();
                worker.poll();
                await().atMost(Duration.ofSeconds(5))
                        .until(() -> "FAILED".equals(f.base.store.run(run).status()));
                var view = f.tasks.view(caller, id);
                assertEquals("FAILED", view.get("status"));
                assertEquals(expected, view.get("error"));
                assertEquals(
                        expected,
                        f.base.db.queryForObject(
                                "SELECT error_code FROM agent_api_task WHERE task_id=?",
                                String.class,
                                id));
                var terminal =
                        f.base.db.queryForObject(
                                "SELECT data_json FROM agent_api_task_event WHERE task_id=? AND"
                                        + " event_type='task.failed'",
                                String.class,
                                id);
                assertEquals(
                        expected, ApiPlatformTest.JSON.readTree(terminal).path("error").asText());
                assertFalse(terminal.contains("secret"));
                assertFalse(view.toString().contains("secret"));
            } finally {
                worker.close();
            }
        } finally {
            meters.close();
        }
    }
}
