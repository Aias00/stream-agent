package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.*;
import org.streamagent.domain.tools.*;
import org.streamagent.infrastructure.observability.*;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.RunWorker;
import org.streamagent.worker.model.*;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.*;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Real HTTP, SSE decoding, Worker pipeline and fenced output persistence. */
class WorkerProfileTimeoutIntegrationTest {
    enum Scenario {
        DELAYED_FIRST_FRAME,
        HEARTBEATS_BEFORE_TEXT,
        NO_FIRST_FRAME,
        IDLE_AFTER_FIRST_FRAME,
        HEARTBEATS_UNTIL_GENERATION_DEADLINE
    }

    static final String ANSWER =
            "data:"
                + " {\"choices\":[{\"delta\":{\"content\":\"{\\\"answer\\\":\\\"ok\\\"}\"},\"finish_reason\":\"stop\"}]}\n\n"
                + "data: [DONE]\n\n";

    @ParameterizedTest
    @EnumSource(Scenario.class)
    void transportTimeoutsSurviveTheWorkerPipelineAndGenerationStillBoundsHeartbeats(
            Scenario scenario) throws Exception {
        var requested = new CountDownLatch(1);
        var cancelled = new CountDownLatch(1);
        var frames = new AtomicInteger();
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .route(
                                routes ->
                                        routes.post(
                                                "/v1/chat/completions",
                                                (request, response) ->
                                                        request.receive()
                                                                .aggregate()
                                                                .asString()
                                                                .flatMapMany(
                                                                        ignored -> {
                                                                            requested.countDown();
                                                                            Flux<String> body =
                                                                                    switch (scenario) {
                                                                                        case DELAYED_FIRST_FRAME ->
                                                                                                Flux
                                                                                                        .just(
                                                                                                                ANSWER)
                                                                                                        .delaySubscription(
                                                                                                                Duration
                                                                                                                        .ofSeconds(
                                                                                                                                2));
                                                                                        case HEARTBEATS_BEFORE_TEXT ->
                                                                                                Flux
                                                                                                        .interval(
                                                                                                                Duration
                                                                                                                        .ofMillis(
                                                                                                                                200))
                                                                                                        .take(
                                                                                                                10)
                                                                                                        .map(
                                                                                                                i ->
                                                                                                                        ": heartbeat\n\n")
                                                                                                        .concatWithValues(
                                                                                                                ANSWER);
                                                                                        case NO_FIRST_FRAME ->
                                                                                                Flux
                                                                                                        .never();
                                                                                        case IDLE_AFTER_FIRST_FRAME ->
                                                                                                Flux
                                                                                                        .concat(
                                                                                                                Flux
                                                                                                                        .just(
                                                                                                                                ": heartbeat\n\n"),
                                                                                                                Flux
                                                                                                                        .never());
                                                                                        case HEARTBEATS_UNTIL_GENERATION_DEADLINE ->
                                                                                                Flux
                                                                                                        .interval(
                                                                                                                Duration
                                                                                                                        .ofMillis(
                                                                                                                                200))
                                                                                                        .map(
                                                                                                                i ->
                                                                                                                        ": heartbeat\n\n");
                                                                                    };
                                                                            return response.header(
                                                                                            "Content-Type",
                                                                                            "text/event-stream")
                                                                                    .sendString(
                                                                                            body.doOnNext(
                                                                                                            frame ->
                                                                                                                    frames
                                                                                                                            .incrementAndGet())
                                                                                                    .doOnCancel(
                                                                                                            cancelled
                                                                                                                    ::countDown));
                                                                        })))
                        .bindNow();
        var meters = new SimpleMeterRegistry();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var json = new ObjectMapper();
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var settings = new ModelSettings();
            settings.setChatModel("timeout-fixture");
            settings.setBaseUrl("http://127.0.0.1:" + upstream.port() + "/v1");
            var observations =
                    new ModelObservations(
                            telemetry,
                            json,
                            "off",
                            2000,
                            new StaticListableBeanFactory()
                                    .getBeanProvider(AiContentSanitizer.class));
            var models = new CompatibleModels(settings, json, observations);
            var budgets = new ModelBudget(f.base.db, f.base.store, settings);
            ReflectionTestUtils.setField(budgets, "configuration", f.agents);
            ReflectionTestUtils.setField(
                    budgets,
                    "governance",
                    ReflectionTestUtils.getField(f.base.store, "governance"));
            ReflectionTestUtils.setField(
                    budgets, "security", ReflectionTestUtils.getField(f.base.store, "security"));
            var memory = new MemoryService(f.base.db, f.base.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.base.db, f.base.store, json);
            var context =
                    new ContextService(
                            knowledge,
                            memory,
                            f.base.store,
                            f.base.db,
                            telemetry,
                            false,
                            false,
                            16000,
                            json);
            var toolsSettings =
                    new ToolSettings(false, false, List.of(), 1, 1, 20000, 8000, 24000, "");
            var registry = new ToolRegistry(toolsSettings, f.base.store, knowledge, memory, json);
            var engine =
                    new ToolEngine(
                            new ToolLedger(f.base.db, f.base.store),
                            f.base.store,
                            toolsSettings,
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
                            toolsSettings,
                            f.base.store,
                            telemetry,
                            null,
                            null);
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
                            10000,
                            telemetry,
                            "profile-timeout",
                            0,
                            1,
                            context,
                            tools,
                            budgets);
            // Exercise a single transport attempt independently of the configured recovery backoff.
            ReflectionTestUtils.setField(worker, "modelTurnRetries", 0);
            ReflectionTestUtils.setField(
                    worker, "firstOutputTelemetry", new FirstOutputTelemetry(meters));
            try {
                int first = scenario == Scenario.NO_FIRST_FRAME ? 1 : 4;
                int idle = scenario == Scenario.NO_FIRST_FRAME ? 4 : 1;
                int generation = scenario == Scenario.HEARTBEATS_UNTIL_GENERATION_DEADLINE ? 5 : 6;
                var profile =
                        f.catalog.save(
                                new ExecutionSelection.ExecutionProfile(
                                        "worker-timeout",
                                        0,
                                        "Worker timeout",
                                        true,
                                        10,
                                        generation,
                                        first,
                                        idle,
                                        16000,
                                        2048,
                                        64000),
                                "admin");
                var source = f.access.definition("generate.text", "1", true).capability();
                f.access.register(
                        new ApiAccess.Capability(
                                "timeout.text",
                                "1",
                                "generate",
                                source.inputSchema(),
                                source.resultSchema(),
                                120,
                                null,
                                profile.id()),
                        "admin");
                var client = f.client("alpha");
                f.access.save(
                        new ApiAccess.Client(
                                client.id(),
                                client.name(),
                                client.environment(),
                                true,
                                client.revision(),
                                Set.of("timeout.text@1"),
                                client.scopes(),
                                16,
                                4,
                                1000,
                                1000000,
                                120),
                        "admin");
                var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
                var task =
                        f.tasks.submit(
                                caller,
                                "timeout-fixture",
                                new ApiTasks.Request(
                                        "timeout.text",
                                        "1",
                                        json.readTree("{\"text\":\"hello\"}"),
                                        json.createObjectNode()));
                String taskId = (String) task.get("id"),
                        runId =
                                f.base.db.queryForObject(
                                        "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                        String.class,
                                        taskId);
                worker.start();
                long started = System.nanoTime();
                worker.poll();
                assertTrue(requested.await(4, TimeUnit.SECONDS));
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(9))
                        .pollInterval(Duration.ofMillis(30))
                        .until(
                                () ->
                                        !Set.of("CREATED", "RUNNING")
                                                .contains(f.base.store.run(runId).status()));
                long elapsed = System.nanoTime() - started;
                boolean success =
                        scenario == Scenario.DELAYED_FIRST_FRAME
                                || scenario == Scenario.HEARTBEATS_BEFORE_TEXT;
                assertEquals(
                        success ? "COMPLETED" : "FAILED",
                        f.tasks.view(caller, taskId).get("status"));
                var modelFirst =
                        meters.get("agent.first.output.latency")
                                .tag("stage", "model_first_text")
                                .timer();
                var commit =
                        meters.get("agent.first.output.latency")
                                .tag("stage", "first_text_to_commit")
                                .timer();
                assertEquals(success ? 1 : 0, modelFirst.count());
                assertEquals(success ? 1 : 0, commit.count());
                if (success) {
                    assertEquals(
                            "ok",
                            ((com.fasterxml.jackson.databind.JsonNode)
                                            f.tasks.result(caller, taskId).get("data"))
                                    .path("answer")
                                    .asText());
                    assertTrue(
                            modelFirst.totalTime(TimeUnit.MILLISECONDS) >= 1500,
                            "TTFT observes text, not the earlier heartbeat");
                } else {
                    assertTrue(
                            cancelled.await(2, TimeUnit.SECONDS),
                            "Timeout must cancel the actual upstream HTTP subscription");
                    if (scenario == Scenario.HEARTBEATS_UNTIL_GENERATION_DEADLINE) {
                        assertTrue(frames.get() >= 5);
                        assertTrue(
                                elapsed >= Duration.ofSeconds(4).toNanos(),
                                "Regular frames must survive idle but remain bounded by"
                                        + " generation");
                    } else
                        assertTrue(
                                elapsed < Duration.ofSeconds(5).toNanos(),
                                "First/idle timeout must fire before the longer generation limit");
                }
            } finally {
                worker.close();
            }
        } finally {
            upstream.disposeNow();
            meters.close();
        }
    }
}
