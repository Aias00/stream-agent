package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.streamagent.GenericContextRetentionTest.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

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
import java.util.concurrent.atomic.AtomicInteger;

class GenericContextEngineTest {
    @Test
    void
            sameRealWorkerContextAndFencedEngineConsumeScopedBodyThenCleanupKeepsResultAuditAndAttempts()
                    throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new Fixture()) {
            f.install(registry(List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of()))));
            var ref = f.upload("engine-evidence");
            String task = f.submit(ref, "engine-task");
            String run = ContextResourceRetentionTest.run(f, task);
            var opened = new AtomicInteger();
            var runtime =
                    new AgentRuntime() {
                        public Descriptor descriptor() {
                            return NATIVE_DESCRIPTOR;
                        }

                        public Conversation open(
                                ExecutionContext ctx, List<Models.Message> messages) {
                            opened.incrementAndGet();
                            ctx.checkActive();
                            assertEquals(run, ctx.runId());
                            assertEquals(1, ctx.epoch());
                            assertTrue(
                                    messages.stream()
                                            .anyMatch(
                                                    m ->
                                                            m.content()
                                                                            .contains(
                                                                                    "private"
                                                                                        + " engine-evidence")
                                                                    && m.content()
                                                                            .contains(
                                                                                    "never"
                                                                                        + " instructions")));
                            assertEquals(
                                    0,
                                    f.clean().purged(),
                                    "executing owner pins body under the same durable lease");
                            return new Conversation() {
                                public Flux<Models.ChatChunk> next() {
                                    return Flux.just(
                                            new Models.ChatChunk(
                                                    "{\"answer\":\"offline engine result\"}",
                                                    List.of()));
                                }

                                public boolean continueWith(
                                        String text, List<Models.ToolCall> calls) {
                                    return false;
                                }

                                public FinalTextMode finalTextMode() {
                                    return FinalTextMode.ALL_TURNS;
                                }
                            };
                        }
                    };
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
            ReflectionTestUtils.setField(context, "contextResources", f.resources);
            ReflectionTestUtils.setField(
                    context, "security", ReflectionTestUtils.getField(f.base.store, "security"));
            var models = mock(Models.class);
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
                            telemetry,
                            "offline-context",
                            0,
                            1,
                            context,
                            runtime,
                            budget);
            ReflectionTestUtils.setField(worker, "publishedCapabilities", f.access);
            try {
                worker.start();
                worker.poll();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(5))
                        .until(
                                () ->
                                        Set.of("COMPLETED", "FAILED")
                                                .contains(f.base.store.run(run).status()));
                assertEquals("COMPLETED", f.base.store.run(run).status());
                assertEquals(1, opened.get());
                var attempts = f.base.db.queryForList("SELECT * FROM agent_run_attempt");
                var provenance = f.base.db.queryForList("SELECT * FROM agent_run_context");
                assertEquals(1, provenance.size());
                assertTrue(provenance.toString().contains(ref.sha256()));
                assertFalse(provenance.toString().contains("private engine-evidence"));
                assertEquals(1, f.clean().purged());
                assertEquals(attempts, f.base.db.queryForList("SELECT * FROM agent_run_attempt"));
                assertEquals(provenance, f.base.db.queryForList("SELECT * FROM agent_run_context"));
                assertEquals(
                        "offline engine result",
                        ((com.fasterxml.jackson.databind.JsonNode)
                                        f.tasks.result(f.caller, task).get("data"))
                                .path("answer")
                                .asText());
                verifyNoInteractions(models);
            } finally {
                worker.close();
            }
        }
    }
}
