package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.context.HistorySummarySettings;
import org.streamagent.worker.context.RollingConversationHistory;
import org.streamagent.worker.model.CompatibleModels;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.model.ModelCapacity;
import org.streamagent.worker.model.ModelCapacitySettings;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

class SummaryBudgetTest {
    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f = new DurableStoreTest.Fixture("h2");
        final ObjectMapper json = new ObjectMapper();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final ModelSettings settings = new ModelSettings();
        final HistorySummarySettings summary = new HistorySummarySettings();
        final AtomicInteger requests = new AtomicInteger();
        final DisposableServer server;
        final ModelBudget budget;
        final CompatibleModels model;

        Fixture() {
            server =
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
                                                                    .then(
                                                                            Mono.defer(
                                                                                    () -> {
                                                                                        requests
                                                                                                .incrementAndGet();
                                                                                        return response.header(
                                                                                                        "Content-Type",
                                                                                                        "text/event-stream")
                                                                                                .sendString(
                                                                                                        Mono
                                                                                                                .just(
                                                                                                                        "data:"
                                                                                                                            + " {\"choices\":[{\"delta\":{\"content\":\"answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                                                                                                                            + "data:"
                                                                                                                            + " [DONE]\n\n"))
                                                                                                .then();
                                                                                    }))))
                            .bindNow();
            settings.setMode("compatible");
            settings.setChatModel("budget-fixture");
            settings.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
            settings.setMaxInputTokens(8192);
            settings.setMaxOutputTokens(256);
            settings.setMaxRunTokens(20000);
            var named = new ModelSettings.Route();
            named.setBaseUrl(settings.getBaseUrl());
            settings.getRoutes().put("named", named);
            summary.setEnabled(true);
            summary.setTimeoutSeconds(1);
            var limits = new ModelCapacitySettings();
            limits.setEnabled(true);
            limits.getBuckets().get("default").setMaxConcurrent(1);
            var capacity = new ModelCapacity(f.db, f.store, limits, settings, telemetry);
            budget = new ModelBudget(f.db, f.store, settings);
            ReflectionTestUtils.setField(budget, "capacity", capacity);
            model = new CompatibleModels(settings, json, null, capacity);
        }

        DurableStore.Run run(boolean seed) {
            var binding = DurableStoreTest.bind(f.store);
            if (seed)
                for (int seq = 1; seq <= 6; seq++) {
                    var old =
                            f.store.claim(
                                    f.store
                                            .accept(
                                                    binding,
                                                    DurableStoreTest.command(
                                                            seq, "question " + seq))
                                            .runId(),
                                    "fixture",
                                    30000);
                    f.store.complete(old, "answer " + seq);
                    f.db.update(
                            "INSERT INTO"
                                + " agent_run_context(run_id,session_id,provenance,context_characters,created_at)"
                                + " VALUES(?,?,?,?,?)",
                            old.id(),
                            binding.sessionId(),
                            "{\"model_mode\":\"compatible\"}",
                            16,
                            f.store.now());
                }
            return f.store.claim(
                    f.store
                            .accept(
                                    binding,
                                    DurableStoreTest.command(seed ? 7 : 1, "current question"))
                            .runId(),
                    "fixture",
                    30000);
        }

        ExecutionContext context(DurableStore.Run run, Duration remaining) {
            return new ExecutionContext(
                    run.id(),
                    run.sessionId(),
                    run.epoch(),
                    "",
                    new ExecutionCancellation(),
                    System.nanoTime() + remaining.toNanos(),
                    () -> {
                        if (!f.store.active(run)) throw new CancellationException("fenced");
                    });
        }

        RollingConversationHistory history() {
            return new RollingConversationHistory(
                    f.db, f.store, model, settings, budget, summary, telemetry, json);
        }

        int usage(DurableStore.Run run) {
            return f.db.queryForObject(
                    "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                    Integer.class,
                    run.id());
        }

        int permits() {
            return f.db.queryForObject("SELECT COUNT(*) FROM agent_model_permit", Integer.class);
        }

        @Override
        public void close() {
            server.disposeNow();
            meters.close();
            f.close();
        }
    }

    @Test
    void lowRunBudgetSkipsSummaryWithoutAdmissionAndStillAllowsTheMainAnswer() {
        try (var f = new Fixture()) {
            f.settings.setMaxRunTokens(4096);
            var run = f.run(true);
            try (var scope = f.budget.open(run)) {
                var view =
                        f.history()
                                .load(
                                        run,
                                        "compatible",
                                        2,
                                        8000,
                                        f.context(run, Duration.ofSeconds(10)));
                assertEquals("primary_budget_reserved", view.provenance().get("outcome"));
                assertEquals(4, view.messages().size());
                assertFalse((Boolean) view.provenance().get("summary_included"));
                assertEquals(0, f.requests.get());
                assertEquals(0, f.usage(run));
                assertEquals(0, f.permits());
                assertEquals(
                        0,
                        f.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_capacity_window", Integer.class));
                try (var turn = scope.turn()) {
                    assertEquals(
                            List.of("answer"),
                            f.model
                                    .chat(List.of(new Models.Message("user", "main answer please")))
                                    .collectList()
                                    .block(Duration.ofSeconds(3)));
                }
                assertEquals(1, f.requests.get());
                assertEquals(1, f.usage(run));
                assertEquals(0, f.permits());
            }
        }
    }

    @Test
    void shortDeadlineSkipsSummaryBeforeReservingOrSendingAndLeavesMainRequestUsable() {
        try (var f = new Fixture()) {
            var run = f.run(true);
            var context = f.context(run, Duration.ofMillis(1900));
            try (var scope = f.budget.open(run)) {
                var view = f.history().load(run, "compatible", 2, 8000, context);
                assertEquals("primary_budget_reserved", view.provenance().get("outcome"));
                assertEquals(4, view.messages().size());
                assertEquals(0, f.requests.get());
                assertEquals(0, f.usage(run));
                assertEquals(0, f.permits());
                try (var turn = scope.turn()) {
                    assertEquals(
                            List.of("answer"),
                            context.cancellation()
                                    .await(
                                            () ->
                                                    f.model
                                                            .chat(
                                                                    List.of(
                                                                            new Models.Message(
                                                                                    "user",
                                                                                    "main answer"
                                                                                        + " please")))
                                                            .collectList(),
                                            Duration.ofNanos(context.remainingNanos())));
                }
                context.checkActive();
                assertEquals(1, f.requests.get());
                assertEquals(1, f.usage(run));
                assertEquals(0, f.permits());
            }
        }
    }

    @Test
    void auxiliaryReservationChecksExistingUsageAtomicallyAndRestoresTheFullMainAllowance() {
        try (var f = new Fixture()) {
            f.settings.setMaxInputTokens(1000);
            f.settings.setMaxOutputTokens(256);
            f.settings.setMaxRunTokens(2500);
            var run = f.run(false);
            try (var scope = f.budget.open(run)) {
                try (var initial = scope.turn()) {
                    ModelBudget.reserve(400, 100, "chat");
                }
                try (var auxiliary = f.budget.auxiliaryTurn(run)) {
                    // Existing 500 + auxiliary 744 + complete primary 1256 reaches the budget
                    // exactly.
                    assertDoesNotThrow(() -> ModelBudget.reserve(488, 256, "chat"));
                    assertThrows(
                            ModelBudget.AuxiliarySkipped.class,
                            () -> ModelBudget.reserve(1, 0, "chat"));
                    assertEquals(2, f.usage(run));
                }
                assertEquals(0, f.permits());
                try (var main = scope.turn()) {
                    assertDoesNotThrow(() -> ModelBudget.reserve(1000, 256, "chat"));
                }
                assertEquals(3, f.usage(run));
                assertEquals(
                        2500,
                        f.f.db.queryForObject(
                                "SELECT SUM(reserved_tokens) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                run.id()));
                assertEquals(0, f.permits());
            }
        }
    }

    @Test
    void mainHeadroomUsesEffectivePublishedPolicyAndNamedRoutesInheritDeploymentCeilings() {
        try (var f = new Fixture()) {
            var run = f.run(false);
            var policy =
                    new AgentConfiguration.Configuration(
                            "default",
                            1,
                            "Limited agent",
                            "",
                            true,
                            4000,
                            2,
                            1,
                            2048,
                            128,
                            4000,
                            List.of(),
                            1,
                            0,
                            1);
            f.f.db.update(
                    "INSERT INTO agent_runtime_config(config_id,revision,config_json,updated_at)"
                            + " VALUES(?,?,?,?)",
                    "default",
                    1,
                    f.f.store.json(policy),
                    1);
            var tools = new ToolSettings(false, false, List.of(), 1, 1, 20000, 8000, 24000, "");
            var configuration =
                    new AgentConfiguration(
                            f.f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.f.db.getDataSource())),
                            f.json,
                            f.settings,
                            tools,
                            4000,
                            1,
                            0);
            ReflectionTestUtils.setField(f.budget, "configuration", configuration);
            var binding =
                    new ExecutionSelection.ModelBinding(
                            "named-model", 1, "Named model", true, "named", "test-model");
            var route = f.settings.forBinding(binding);
            assertEquals(f.settings.getMaxInputTokens(), route.getMaxInputTokens());
            assertEquals(f.settings.getMaxOutputTokens(), route.getMaxOutputTokens());
            try (var scope = f.budget.open(run)) {
                try (var auxiliary = f.budget.auxiliaryTurn(run)) {
                    // Published policy headroom is 2176, so 1128 auxiliary tokens fit in 4000.
                    assertDoesNotThrow(
                            () -> ModelBudget.reserve(1000, 128, "chat", "named", "default"));
                }
                try (var main = scope.turn()) {
                    assertDoesNotThrow(
                            () -> ModelBudget.reserve(2048, 128, "chat", "named", "default"));
                }
                assertEquals(2, f.usage(run));
                assertEquals(0, f.permits());
            }
        }
    }
}
