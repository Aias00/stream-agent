package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.context.ContextBudget;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.execution.ExecutionContext;
import org.streamagent.domain.execution.ExecutionProcessors;
import org.streamagent.domain.model.ModelSettings;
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

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;

class RollingConversationHistoryTest {
    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture f = new DurableStoreTest.Fixture("h2");
        final ObjectMapper json = new ObjectMapper();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final ModelSettings settings = new ModelSettings();
        final HistorySummarySettings options = new HistorySummarySettings();
        final List<JsonNode> requests = new CopyOnWriteArrayList<>();
        final DisposableServer server;
        final ModelBudget budget;
        final CompatibleModels model;
        String answer = "The user prefers vegetables; the decision remains pending.";
        boolean fail, hang;
        Runnable onRequest = () -> {};

        Fixture() {
            options.setEnabled(true);
            options.setTimeoutSeconds(1);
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
                                                                    .asString()
                                                                    .flatMap(
                                                                            body -> {
                                                                                try {
                                                                                    requests.add(
                                                                                            json
                                                                                                    .readTree(
                                                                                                            body));
                                                                                    onRequest.run();
                                                                                    if (hang)
                                                                                        return Mono
                                                                                                .never();
                                                                                    if (fail)
                                                                                        return response.status(
                                                                                                        503)
                                                                                                .send()
                                                                                                .then();
                                                                                    String event =
                                                                                            json
                                                                                                    .writeValueAsString(
                                                                                                            java
                                                                                                                    .util
                                                                                                                    .Map
                                                                                                                    .of(
                                                                                                                            "choices",
                                                                                                                            List
                                                                                                                                    .of(
                                                                                                                                            java
                                                                                                                                                    .util
                                                                                                                                                    .Map
                                                                                                                                                    .of(
                                                                                                                                                            "delta",
                                                                                                                                                            java
                                                                                                                                                                    .util
                                                                                                                                                                    .Map
                                                                                                                                                                    .of(
                                                                                                                                                                            "content",
                                                                                                                                                                            answer),
                                                                                                                                                            "finish_reason",
                                                                                                                                                            "stop"))));
                                                                                    return response.header(
                                                                                                    "Content-Type",
                                                                                                    "text/event-stream")
                                                                                            .sendString(
                                                                                                    Mono
                                                                                                            .just(
                                                                                                                    "data:"
                                                                                                                        + " "
                                                                                                                            + event
                                                                                                                            + "\n\n"
                                                                                                                            + "data:"
                                                                                                                            + " [DONE]\n\n"))
                                                                                            .then();
                                                                                } catch (
                                                                                        Exception
                                                                                                invalid) {
                                                                                    return Mono
                                                                                            .error(
                                                                                                    invalid);
                                                                                }
                                                                            })))
                            .bindNow();
            settings.setMode("compatible");
            settings.setChatModel("summary-fixture");
            settings.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
            settings.setMaxInputTokens(64000);
            settings.setMaxOutputTokens(256);
            settings.setMaxRunTokens(100000);
            var limits = new ModelCapacitySettings();
            limits.setEnabled(true);
            limits.getBuckets().get("default").setMaxConcurrent(1);
            var capacity = new ModelCapacity(f.db, f.store, limits, settings, telemetry);
            budget = new ModelBudget(f.db, f.store, settings);
            ReflectionTestUtils.setField(budget, "capacity", capacity);
            model = new CompatibleModels(settings, json, null, capacity);
        }

        RollingConversationHistory history() {
            return new RollingConversationHistory(
                    f.db, f.store, model, settings, budget, options, telemetry, json);
        }

        DurableStore.Binding seed(int turns, String prefix) {
            var binding = DurableStoreTest.bind(f.store);
            for (int seq = 1; seq <= turns; seq++) {
                var run = run(binding, seq, prefix + " question " + seq);
                f.store.complete(run, prefix + " answer " + seq);
                f.db.update(
                        "INSERT INTO"
                            + " agent_run_context(run_id,session_id,provenance,context_characters,created_at)"
                            + " VALUES(?,?,?,?,?)",
                        run.id(),
                        binding.sessionId(),
                        "{\"model_mode\":\"compatible\"}",
                        10,
                        f.store.now());
            }
            return binding;
        }

        DurableStore.Run run(DurableStore.Binding binding, long seq, String text) {
            return f.store.claim(
                    f.store.accept(binding, DurableStoreTest.command(seq, text)).runId(),
                    "summary-fixture",
                    10000);
        }

        ExecutionContext context(DurableStore.Run run) {
            return new ExecutionContext(
                    run.id(),
                    run.sessionId(),
                    run.epoch(),
                    "",
                    new ExecutionCancellation(),
                    System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                    () -> {
                        if (!f.store.active(run)) throw new CancellationException("fenced");
                    });
        }

        long summaries() {
            return f.db.queryForObject(
                    "SELECT COUNT(*) FROM agent_conversation_summary", Long.class);
        }

        @Override
        public void close() {
            server.disposeNow();
            meters.close();
            f.close();
        }
    }

    @Test
    void summaryUsesRealModelAdmissionPersistsBoundaryAndReusesAcrossServiceInstances() {
        try (var f = new Fixture()) {
            var binding = f.seed(6, "first");
            var run = f.run(binding, 7, "current");
            var context = f.context(run);
            try (var ignored = f.budget.open(run)) {
                var first = f.history().load(run, "compatible", 2, 8000, context);
                assertEquals(4L, first.provenance().get("covered_client_seq"));
                assertEquals(true, first.provenance().get("summary_included"));
                assertTrue(first.messages().getFirst().content().contains(f.answer));
                assertEquals(
                        List.of(
                                "first question 5",
                                "first answer 5",
                                "first question 6",
                                "first answer 6"),
                        first.messages().subList(1, 5).stream().map(m -> m.content()).toList());
                var reused = f.history().load(run, "compatible", 2, 8000, context);
                assertEquals(first.messages(), reused.messages());
                assertEquals(1, f.requests.size());
                assertEquals(1, f.summaries());
                assertEquals(
                        1,
                        f.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                run.id()));
                assertEquals(
                        0,
                        f.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_permit", Integer.class));
                String request = f.requests.getFirst().toString();
                assertTrue(request.contains("first question 1"));
                assertFalse(request.contains("first question 5"));
                assertFalse(request.contains("current"));
            }
        }
    }

    @Test
    void smallBacklogWaitsForABatchAndZeroHistoryDoesNotGenerateOrExposeSummary() {
        try (var f = new Fixture()) {
            var binding = f.seed(5, "first");
            var run = f.run(binding, 6, "current");
            try (var ignored = f.budget.open(run)) {
                var view = f.history().load(run, "compatible", 2, 8000, f.context(run));
                assertEquals("awaiting_batch", view.provenance().get("outcome"));
                assertEquals(4, view.messages().size());
                assertEquals(0, f.requests.size());
                assertEquals(0, f.summaries());
                assertTrue(
                        f.history()
                                .load(run, "compatible", 0, 8000, f.context(run))
                                .messages()
                                .isEmpty());
            }
        }
    }

    @Test
    void summaryDoesNotCrossSessionsOrIncludeIncompatibleFakeHistory() {
        try (var f = new Fixture()) {
            var first = f.seed(6, "private-first");
            var second = f.seed(6, "private-second");
            f.f.db.update(
                    "UPDATE agent_run_context SET provenance=? WHERE session_id=?",
                    "{\"model_mode\":\"fake\"}",
                    second.sessionId());
            var run = f.run(first, 7, "current-first");
            try (var ignored = f.budget.open(run)) {
                f.history().load(run, "compatible", 2, 8000, f.context(run));
            }
            var other = f.run(second, 7, "current-second");
            try (var ignored = f.budget.open(other)) {
                var view = f.history().load(other, "compatible", 2, 8000, f.context(other));
                assertTrue(view.messages().isEmpty());
            }
            assertEquals(1, f.requests.size());
            assertFalse(f.requests.getFirst().toString().contains("private-second"));
        }
    }

    @Test
    void failedOrOversizedSummaryFallsBackWithoutAdvancingCoverage() {
        try (var f = new Fixture()) {
            var binding = f.seed(6, "first");
            var run = f.run(binding, 7, "current");
            f.fail = true;
            try (var ignored = f.budget.open(run)) {
                var view = f.history().load(run, "compatible", 2, 8000, f.context(run));
                assertEquals("generation_failed", view.provenance().get("outcome"));
                assertEquals(4, view.messages().size());
                assertEquals(0, f.summaries());
                f.fail = false;
                f.answer = "x".repeat(1201);
                assertEquals(
                        "generation_failed",
                        f.history()
                                .load(run, "compatible", 2, 8000, f.context(run))
                                .provenance()
                                .get("outcome"));
                assertEquals(0, f.summaries());
                assertEquals(
                        0,
                        f.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_permit", Integer.class));
            }
        }
    }

    @Test
    void timeoutCancelsUpstreamAndReleasesSharedPermit() {
        try (var f = new Fixture()) {
            var binding = f.seed(6, "first");
            var run = f.run(binding, 7, "current");
            f.hang = true;
            try (var ignored = f.budget.open(run)) {
                long start = System.nanoTime();
                var view = f.history().load(run, "compatible", 2, 8000, f.context(run));
                assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(4));
                assertEquals("generation_failed", view.provenance().get("outcome"));
                assertEquals(0, f.summaries());
                assertEquals(
                        0,
                        f.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_permit", Integer.class));
            }
        }
    }

    @Test
    void lostExecutionDuringGenerationCannotPersistSummary() {
        try (var f = new Fixture()) {
            var binding = f.seed(6, "first");
            var run = f.run(binding, 7, "current");
            f.onRequest =
                    () ->
                            f.f.db.update(
                                    "UPDATE agent_run SET execution_epoch=execution_epoch+1 WHERE"
                                            + " run_id=?",
                                    run.id());
            try (var ignored = f.budget.open(run)) {
                assertThrows(
                        CancellationException.class,
                        () -> f.history().load(run, "compatible", 2, 8000, f.context(run)));
                assertEquals(0, f.summaries());
                assertEquals(
                        0,
                        f.f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_permit", Integer.class));
            }
        }
    }

    @Test
    void contextAssemblyAuditsSummaryAndKeepsWholeContextWithinBudget() {
        try (var f = new Fixture()) {
            var binding = f.seed(14, "first");
            var run = f.run(binding, 15, "current");
            var memory = new MemoryService(f.f.db, f.f.store, new DeploymentSettings("all"));
            var context =
                    new ContextService(
                            new KnowledgeService(f.f.db, f.f.store, f.json),
                            memory,
                            f.f.store,
                            f.f.db,
                            f.telemetry,
                            false,
                            false,
                            4000,
                            f.json);
            ReflectionTestUtils.setField(context, "conversationHistory", f.history());
            ReflectionTestUtils.setField(context, "modelMode", "compatible");
            var processors =
                    new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED);
            try (var ignored = f.budget.open(run);
                    var scope = processors.open(f.context(run), null)) {
                var messages = context.prepare(run, "current", "");
                assertTrue(messages.stream().anyMatch(m -> m.content().contains(f.answer)));
                assertTrue(ContextBudget.requireContents(messages, 4000) <= 4000);
                var audit = f.json.valueToTree(context.audit(run.sessionId(), run.id()));
                assertEquals(
                        4,
                        audit.path("provenance")
                                .path("history")
                                .path("covered_client_seq")
                                .asInt());
                assertFalse(audit.toString().contains(f.answer));
            }
        }
    }

    @Test
    void summarySettingsRejectUnboundedOrContradictoryValues() {
        var settings = new HistorySummarySettings();
        settings.validate();
        assertFalse(settings.isEnabled());
        settings.setBatchTurns(0);
        assertThrows(IllegalArgumentException.class, settings::validate);
        settings.setBatchTurns(4);
        settings.setMaxInputCharacters(1000);
        assertThrows(IllegalArgumentException.class, settings::validate);
        settings.setMaxInputCharacters(6000);
        settings.setTimeoutSeconds(31);
        assertThrows(IllegalArgumentException.class, settings::validate);
    }

    @Test
    void oversizedOldestTurnIsExplicitlyClippedAndDoesNotBlockLaterHistory() throws Exception {
        try (var f = new Fixture()) {
            var binding = f.seed(10, "first");
            var run = f.run(binding, 11, "current");
            String original = "食🥕\\\"".repeat(4000);
            f.f.db.update(
                    "UPDATE agent_run SET output_text=? WHERE session_id=? AND input_text=?",
                    original,
                    binding.sessionId(),
                    "first question 1");
            try (var ignored = f.budget.open(run)) {
                var first = f.history().load(run, "compatible", 2, 8000, f.context(run));
                assertEquals("updated_truncated", first.provenance().get("outcome"));
                assertEquals(1L, first.provenance().get("covered_client_seq"));
                assertEquals(true, first.provenance().get("source_truncated"));
                var messages = f.requests.getFirst().path("messages");
                int size = 0;
                for (var message : messages)
                    size +=
                            message.path("content")
                                    .asText()
                                    .codePointCount(0, message.path("content").asText().length());
                assertTrue(size <= f.options.getMaxInputCharacters());
                var payload = f.json.readTree(messages.get(1).path("content").asText());
                assertTrue(payload.path("source_truncated").asBoolean());
                assertTrue(
                        payload.path("turns")
                                .get(0)
                                .path("assistant")
                                .asText()
                                .endsWith("[truncated]"));
                var next = f.history().load(run, "compatible", 2, 8000, f.context(run));
                assertEquals(5L, next.provenance().get("covered_client_seq"));
                assertEquals(true, next.provenance().get("source_truncated"));
                assertEquals(2, f.requests.size());
                assertTrue(
                        f.json.readTree(
                                        f.requests
                                                .get(1)
                                                .path("messages")
                                                .get(1)
                                                .path("content")
                                                .asText())
                                .path("source_truncated")
                                .asBoolean());
                assertEquals(
                        original,
                        f.f.db.queryForObject(
                                "SELECT output_text FROM agent_run WHERE session_id=? AND"
                                        + " input_text=?",
                                String.class,
                                binding.sessionId(),
                                "first question 1"));
            }
        }
    }

    @Test
    void oversizedBatchShrinksBeforeTruncatingIndividualTurns() {
        try (var f = new Fixture()) {
            f.options.setMaxInputCharacters(2000);
            var binding = f.seed(8, "q".repeat(300));
            var run = f.run(binding, 9, "current");
            try (var ignored = f.budget.open(run)) {
                var view = f.history().load(run, "compatible", 2, 8000, f.context(run));
                long covered = (Long) view.provenance().get("covered_client_seq");
                assertTrue(covered >= 1 && covered < 4);
                assertEquals(false, view.provenance().get("source_truncated"));
                assertEquals("updated", view.provenance().get("outcome"));
            }
        }
    }

    @Test
    void unicodeHistoryAlsoFitsSerializedModelInputBudget() throws Exception {
        try (var f = new Fixture()) {
            f.settings.setMaxInputTokens(1600);
            var binding = f.seed(8, "first");
            var run = f.run(binding, 9, "current");
            f.f.db.update(
                    "UPDATE agent_run SET output_text=? WHERE session_id=? AND input_text=?",
                    "🥕食".repeat(3000),
                    binding.sessionId(),
                    "first question 1");
            try (var ignored = f.budget.open(run)) {
                var view = f.history().load(run, "compatible", 2, 8000, f.context(run));
                assertEquals("updated_truncated", view.provenance().get("outcome"));
                assertEquals(1L, view.provenance().get("covered_client_seq"));
                assertEquals(1, f.requests.size());
                assertTrue(f.json.writeValueAsBytes(f.requests.getFirst()).length + 64 <= 1600);
            }
        }
    }
}
