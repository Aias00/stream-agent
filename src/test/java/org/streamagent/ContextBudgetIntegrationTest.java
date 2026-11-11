package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.context.ContextBudget;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.model.CompatibleModels;
import org.streamagent.worker.model.ModelBudget;
import org.streamagent.worker.tools.AgentTools;
import org.streamagent.worker.tools.ToolConcurrency;
import org.streamagent.worker.tools.ToolConcurrencySettings;
import org.streamagent.worker.tools.ToolEngine;
import org.streamagent.worker.tools.ToolRegistry;

import reactor.core.publisher.Mono;
import reactor.netty.DisposableServer;
import reactor.netty.http.server.HttpServer;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.CopyOnWriteArrayList;

class ContextBudgetIntegrationTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static final class Upstream implements AutoCloseable {
        final List<JsonNode> requests = new CopyOnWriteArrayList<>();
        final DisposableServer server =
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
                                                                        body -> {
                                                                            try {
                                                                                var value =
                                                                                        JSON
                                                                                                .readTree(
                                                                                                        body);
                                                                                requests.add(value);
                                                                                if (value.path(
                                                                                                "stream")
                                                                                        .asBoolean())
                                                                                    return response.header(
                                                                                                    "Content-Type",
                                                                                                    "text/event-stream")
                                                                                            .sendString(
                                                                                                    Mono
                                                                                                            .just(
                                                                                                                    "data:"
                                                                                                                        + " {\"choices\":[{\"delta\":{\"content\":\"answer\"},\"finish_reason\":\"stop\"}]}\n\n"
                                                                                                                        + "data:"
                                                                                                                        + " [DONE]\n\n"));
                                                                                return response.header(
                                                                                                "Content-Type",
                                                                                                "application/json")
                                                                                        .sendString(
                                                                                                Mono
                                                                                                        .just(
                                                                                                                "{\"choices\":[{\"message\":{\"content\":\"\"},\"finish_reason\":\"stop\"}]}"));
                                                                            } catch (Exception ex) {
                                                                                return response.status(
                                                                                                500)
                                                                                        .send();
                                                                            }
                                                                        })))
                        .bindNow();

        ModelSettings settings() {
            var settings = new ModelSettings();
            settings.setChatModel("fixture");
            settings.setBaseUrl("http://127.0.0.1:" + server.port() + "/v1");
            return settings;
        }

        @Override
        public void close() {
            server.disposeNow();
        }
    }

    static DurableStore.Run run(
            DurableStoreTest.Fixture f, DurableStore.Binding binding, long sequence, String text) {
        return f.store.claim(
                f.store.accept(binding, DurableStoreTest.command(sequence, text)).runId(),
                "budget-fixture",
                10000);
    }

    static String lastUser(JsonNode messages) {
        String text = "";
        for (var message : messages)
            if (message.path("role").asText().equals("user"))
                text = message.path("content").asText();
        return text;
    }

    @Test
    void liveRuntimeInstructionsCountTowardsContextBudget() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var binding = DurableStoreTest.bind(f.store);
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, f.store, JSON);
            var context =
                    new ContextService(
                            knowledge,
                            memory,
                            f.store,
                            f.db,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            false,
                            false,
                            4000,
                            JSON);
            ReflectionTestUtils.setField(context, "modelMode", "compatible");
            var baseline = run(f, binding, 1, "x");
            var first = context.prepare(baseline, "x", "");
            assertEquals("system", first.getFirst().role());
            int overhead = TextTerms.characters(first.getFirst().content());
            String query = "x".repeat(4000 - overhead);
            var exact = run(f, binding, 2, query);
            var messages = context.prepare(exact, query, "");
            assertEquals(4000, ContextBudget.requireContents(messages, 4000));
            assertEquals(
                    4000,
                    f.db.queryForObject(
                            "SELECT context_characters FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            exact.id()));
            var tooLarge = run(f, binding, 3, query + "x");
            assertThrows(
                    ContextBudget.Exceeded.class,
                    () -> context.prepare(tooLarge, tooLarge.text(), ""));
        } finally {
            meters.close();
        }
    }

    @Test
    void identityAndInputMustFitTogetherBeforeSendingActualModelPayload() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var upstream = new Upstream();
                var f = new DurableStoreTest.Fixture("h2")) {
            var security =
                    new SessionSecurity(f.db, JSON, true, "s".repeat(32), "fixture", "fixture");
            ReflectionTestUtils.setField(f.store, "security", security);
            var identity =
                    new SessionSecurity.Identity(
                            "tenant",
                            "user",
                            Set.of("runs:read", "runs:execute"),
                            Map.of("display_name", "Alice🙂"),
                            System.currentTimeMillis() + 60000);
            var credentials = f.store.create("budget-browser", identity);
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, f.store, JSON);
            var context =
                    new ContextService(
                            knowledge,
                            memory,
                            f.store,
                            f.db,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            false,
                            false,
                            4000,
                            JSON);
            ReflectionTestUtils.setField(context, "security", security);
            var settings = upstream.settings();
            var models = new CompatibleModels(settings, JSON);
            var budgets = new ModelBudget(f.db, f.store, settings);
            String query =
                    "x".repeat(4000 - TextTerms.characters(security.context(binding.sessionId())));
            var exact = run(f, binding, 1, query);
            var messages = context.prepare(exact, query, "");
            try (var ignored = budgets.open(exact)) {
                assertEquals(
                        List.of("answer"),
                        models.chat(messages).collectList().block(Duration.ofSeconds(3)));
            }
            assertEquals(1, upstream.requests.size());
            var sent = upstream.requests.getFirst().path("messages");
            int characters = 0;
            for (var message : sent)
                characters += TextTerms.characters(message.path("content").asText());
            assertEquals(4000, characters);
            assertEquals(query, lastUser(sent));
            assertEquals(
                    4000,
                    f.db.queryForObject(
                            "SELECT context_characters FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            exact.id()));
            var tooLarge = run(f, binding, 2, query + "x");
            assertThrows(
                    ContextBudget.Exceeded.class,
                    () -> context.prepare(tooLarge, tooLarge.text(), ""));
            assertEquals(
                    1,
                    upstream.requests.size(),
                    "over-budget input must be rejected before any additional model request");
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            tooLarge.id()));
        } finally {
            meters.close();
        }
    }

    @Test
    void toolInstructionsCountTowardsTheSingleStreamingRequestBudget() throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var upstream = new Upstream();
                var f = new DurableStoreTest.Fixture("h2")) {
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var binding = DurableStoreTest.bind(f.store);
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, f.store, JSON);
            var settings = upstream.settings();
            var models = new CompatibleModels(settings, JSON);
            var budgets = new ModelBudget(f.db, f.store, settings);
            var toolSettings =
                    new ToolSettings(
                            true, false, List.of("clock_now"), 8, 3, 20000, 8000, 4000, "");
            var registry = new ToolRegistry(toolSettings, f.store, knowledge, memory, JSON);
            var engine =
                    new ToolEngine(
                            new ToolLedger(f.db, f.store),
                            f.store,
                            toolSettings,
                            telemetry,
                            new ToolConcurrency(
                                    f.db, f.store, new ToolConcurrencySettings(), telemetry));
            var tools =
                    new AgentTools(
                            models, registry, engine, toolSettings, f.store, telemetry, null, null);
            var baseline = run(f, binding, 1, "x");
            try (var ignored = budgets.open(baseline)) {
                tools.open(
                                baseline,
                                List.of(new Models.Message("user", "x")),
                                "",
                                new ExecutionCancellation())
                        .next()
                        .collectList()
                        .block(Duration.ofSeconds(3));
            }
            int overhead =
                    TextTerms.characters(
                                    JSON.writeValueAsString(
                                            upstream.requests.getFirst().path("messages")))
                            - 1;
            String query = "x".repeat(4000 - overhead);
            var exact = run(f, binding, 2, query);
            try (var ignored = budgets.open(exact)) {
                tools.open(
                                exact,
                                List.of(new Models.Message("user", query)),
                                "",
                                new ExecutionCancellation())
                        .next()
                        .collectList()
                        .block(Duration.ofSeconds(3));
            }
            assertEquals(2, upstream.requests.size());
            var sent = upstream.requests.getLast().path("messages");
            assertEquals(4000, TextTerms.characters(JSON.writeValueAsString(sent)));
            assertEquals(query, lastUser(sent));
            assertEquals("system", sent.get(0).path("role").asText());
            var tooLarge = run(f, binding, 3, query + "x");
            try (var ignored = budgets.open(tooLarge)) {
                assertThrows(
                        ContextBudget.Exceeded.class,
                        () ->
                                tools.open(
                                                tooLarge,
                                                List.of(
                                                        new Models.Message(
                                                                "user", tooLarge.text())),
                                                "",
                                                new ExecutionCancellation())
                                        .next());
            }
            assertEquals(
                    2,
                    upstream.requests.size(),
                    "the 4001-character payload must never reach the provider");
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            tooLarge.id()));
        } finally {
            meters.close();
        }
    }
}
