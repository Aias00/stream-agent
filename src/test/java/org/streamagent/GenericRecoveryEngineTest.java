package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.*;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.engine.PiProcessEngine;
import org.streamagent.worker.execution.*;
import org.streamagent.worker.model.*;
import org.streamagent.worker.tools.AgentTools;

import reactor.core.publisher.Flux;

import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class GenericRecoveryEngineTest {
    @TempDir Path temp;

    static final class Worker implements AutoCloseable {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final Models models = mock(Models.class);
        final RunWorker worker;

        Worker(ApiPlatformTest.Fixture f, AgentRuntime runtime, ExecutionEngines engines) {
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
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
            worker =
                    new RunWorker(
                            f.base.store,
                            models,
                            audio,
                            10000,
                            telemetry,
                            "offline-recovery",
                            0,
                            1,
                            context,
                            runtime,
                            budget);
            ReflectionTestUtils.setField(worker, "publishedCapabilities", f.access);
            ReflectionTestUtils.setField(worker, "executionEngines", engines);
            ReflectionTestUtils.setField(
                    worker, "externalEngineExecutor", new ExternalEngineExecutor(8, 20));
            worker.start();
        }

        public void close() {
            worker.close();
            meters.close();
            verifyNoInteractions(models);
        }
    }

    static String external(
            ApiPlatformTest.Fixture f, ApiAccess.Principal p, ExecutionEngine engine) {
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
                        Set.of("generate.text@1", "external.text@1"),
                        c.scopes(),
                        16,
                        4,
                        1000,
                        1000000,
                        120),
                "fixture");
        var req =
                f.tasks.request(
                        ApiPlatformTest.JSON.valueToTree(
                                Map.of(
                                        "capability_id",
                                        "external.text",
                                        "capability_version",
                                        "1",
                                        "input",
                                        Map.of("text", "offline"))));
        return (String) f.tasks.submit(p, "external-once", req).get("id");
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void nativeAndExternalAdaptersPersistSameRootFailureThroughActualWorker(boolean external)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = GenericRecoveryTest.caller(f);
            var tools = mock(AgentTools.class);
            when(tools.open(any(), anyList(), anyString(), any(), anyLong()))
                    .thenThrow(
                            new IllegalStateException(
                                    "PRIVATE_PROMPT_TOKEN", ModelFailure.http(401)));
            var runtime = new NativeAgentRuntime(tools, f.base.store);
            var engine =
                    new ExternalEngineExecutorTest.Engine(
                            Flux.error(
                                    new IllegalStateException(
                                            "PRIVATE_PROMPT_TOKEN", ModelFailure.http(401))));
            var engines = new ExecutionEngines(List.of(engine), true, "fixture@1");
            String task = external ? external(f, p, engine) : GenericRecoveryTest.submit(f, p),
                    id = GenericRecoveryTest.run(f, task);
            try (var worker = new Worker(f, runtime, engines)) {
                worker.worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .until(() -> f.base.store.run(id).status().equals("FAILED"));
                var d = GenericRecoveryTest.boundary(f.base, id, "TERMINAL");
                assertEquals("MODEL_AUTH_REJECTED", d.get("original_code"));
                assertEquals("PERMISSION_REVOKED", d.get("category"));
                assertEquals("TERMINAL", d.get("action"));
                assertFalse(d.toString().contains("PRIVATE_PROMPT"));
                assertEquals(ModelFailure.class.getName(), d.get("cause_class"));
                assertEquals("MODEL_AUTH_REJECTED", f.tasks.view(p, task).get("error"));
                if (external) verifyNoInteractions(tools);
                else verify(tools).open(any(), anyList(), anyString(), any(), anyLong());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void actualPiRpcTransportAndAcpCodecFaultsUseSameFencedTerminalDecision(boolean acp)
            throws Exception {
        Path script = temp.resolve("offline-protocol.sh");
        Files.writeString(
                script,
                "#!/bin/sh\n"
                        + "read -r first\n"
                        + "echo 'PRIVATE_INVALID_FRAME'\n"
                        + "while read -r next; do :; done\n");
        var pi =
                new PiProcessEngine(
                        List.of("/bin/sh", script.toString()),
                        temp.resolve("runs"),
                        Map.of(),
                        ApiPlatformTest.JSON,
                        1024);
        final var transport = pi;
        ExecutionEngine wrapper =
                new ExecutionEngine() {
                    public AgentRuntime.Descriptor descriptor() {
                        return new AgentRuntime.Descriptor(
                                "fixture",
                                "1",
                                Set.of("streaming", "cancellation", "structured_result"));
                    }

                    public void validate(com.fasterxml.jackson.databind.JsonNode config) {}

                    public EngineRun start(StartSpec spec, ExecutionContext ctx) {
                        if (!acp)
                            return transport.start(
                                    new StartSpec(
                                            new ExecutionEngineSelection("pi", "1.5.2", null),
                                            null,
                                            spec.inputs(),
                                            Set.of()),
                                    ctx);
                        // Exercise the authoritative ACP codec source without replacing the pinned
                        // live RPC transport.
                        var codec =
                                new org.streamagent.worker.engine.PiAcpProtocol(
                                        Set.of(), ignored -> {}, ignored -> {});
                        return new EngineRun() {
                            public Flux<EngineEvent> events() {
                                return Flux.defer(
                                        () -> {
                                            codec.initialize();
                                            codec.accept(
                                                    ApiPlatformTest.JSON
                                                            .createObjectNode()
                                                            .put("PRIVATE_INVALID_FRAME", true),
                                                    ignored -> {});
                                            return Flux.empty();
                                        });
                            }

                            public reactor.core.publisher.Mono<Boolean> stop(
                                    CancelReason reason, CancelStage stage) {
                                return reactor.core.publisher.Mono.just(true);
                            }
                        };
                    }
                };
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = GenericRecoveryTest.caller(f);
            String task = external(f, p, wrapper), id = GenericRecoveryTest.run(f, task);
            try (var worker =
                    new Worker(
                            f,
                            mock(AgentRuntime.class),
                            new ExecutionEngines(List.of(wrapper), true, "fixture@1"))) {
                worker.worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(8))
                        .until(() -> f.base.store.run(id).status().equals("FAILED"));
                var d = GenericRecoveryTest.boundary(f.base, id, "TERMINAL");
                assertEquals("EXECUTION_ENGINE_PROTOCOL", d.get("original_code"));
                assertEquals("INVALID_INPUT_RESULT", d.get("category"));
                assertFalse(d.toString().contains("PRIVATE_INVALID_FRAME"));
                assertEquals(false, d.get("retry_eligible"));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run_attempt WHERE run_id=?",
                                Integer.class,
                                id));
            }
        }
    }

    @Test
    void nativeCapacityWaitReleasesWorkerAndUnblocksSameDurableRunWithoutFailureOrNewTask()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = GenericRecoveryTest.caller(f);
            String task = GenericRecoveryTest.submit(f, p), id = GenericRecoveryTest.run(f, task);
            var tools = mock(AgentTools.class);
            when(tools.replaySafeBeforeModelAdmission()).thenReturn(true);
            var conversation = mock(AgentTools.Conversation.class);
            when(conversation.next())
                    .thenReturn(
                            Flux.just(
                                    new Models.ChatChunk(
                                            "{\"answer\":\"offline unblocked\"}", List.of())));
            when(conversation.finalTextMode()).thenReturn(AgentRuntime.FinalTextMode.LAST_TURN);
            var calls = new AtomicInteger();
            when(tools.open(any(), anyList(), anyString(), any(), anyLong()))
                    .thenAnswer(
                            inv -> {
                                if (calls.getAndIncrement() == 0)
                                    throw new ModelCapacity.Limited(
                                            "model_capacity_exceeded", f.base.store.now() + 1000);
                                return conversation;
                            });
            try (var worker = new Worker(f, new NativeAgentRuntime(tools, f.base.store), null)) {
                worker.worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .until(() -> !RunRecoveryDecisions.read(f.base.db, id, 8).isEmpty());
                assertEquals(
                        "WAIT", GenericRecoveryTest.boundary(f.base, id, "CAPACITY").get("action"));
                assertEquals("QUEUED", f.tasks.view(p, task).get("status"));
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(6))
                        .until(
                                () -> {
                                    worker.worker.poll();
                                    return f.base.store.run(id).status().equals("COMPLETED");
                                });
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_task", Integer.class));
                assertEquals(
                        0,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_task_event WHERE task_id=? AND"
                                        + " event_type='task.failed'",
                                Integer.class,
                                task));
                assertEquals(2, calls.get());
                assertEquals("VALIDATED", f.tasks.view(p, task).get("result_status"));
            }
        }
    }
}
