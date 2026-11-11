package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.admin.AgentConfiguration.Configuration;
import org.streamagent.domain.context.ContextBudget;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.context.KnowledgeService;
import org.streamagent.domain.context.MemoryService;
import org.streamagent.domain.context.Retriever;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.model.Models;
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

import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

class AgentRuntimeConfigurationTest {
    @Test
    void omittedAndBlankNamesUseTheAgentIdWhileExplicitNamesRemainReadable() throws Exception {
        for (String name : Arrays.asList(null, "", "   ")) {
            var configuration =
                    new Configuration(
                            "helper", 0, name, "", true, 16000, 10, 4, 16000, 2048, 64000,
                            List.of(), 8, 2, 0);
            assertEquals("helper", configuration.name());
        }
        var json =
                JSON.createObjectNode()
                        .put("id", "helper")
                        .put("revision", 0)
                        .put("systemPrompt", "")
                        .put("enabled", true)
                        .put("contextMaxCharacters", 16000)
                        .put("historyTurns", 10)
                        .put("ragTopK", 4)
                        .put("maxInputTokens", 16000)
                        .put("maxOutputTokens", 2048)
                        .put("maxRunTokens", 64000)
                        .put("maxToolCalls", 8)
                        .put("maxToolRetries", 2)
                        .put("updatedAt", 0);
        json.putArray("allowedTools");
        assertEquals("helper", JSON.treeToValue(json, Configuration.class).name());
        json.put("name", "  Friendly name  ");
        assertEquals("Friendly name", JSON.treeToValue(json, Configuration.class).name());
        json.put("name", "x".repeat(101));
        assertThrows(Exception.class, () -> JSON.treeToValue(json, Configuration.class));
    }

    static final class ClosingMeters extends SimpleMeterRegistry implements AutoCloseable {}

    private static final ObjectMapper JSON = new ObjectMapper();

    static final class ToolUpstream implements AutoCloseable {
        final List<com.fasterxml.jackson.databind.JsonNode> requests =
                new java.util.concurrent.CopyOnWriteArrayList<>();
        final reactor.netty.DisposableServer server =
                reactor.netty.http.server.HttpServer.create()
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
                                                                                boolean called =
                                                                                        false;
                                                                                for (var message :
                                                                                        value.path(
                                                                                                "messages"))
                                                                                    if (message.path(
                                                                                                    "role")
                                                                                            .asText()
                                                                                            .equals(
                                                                                                    "tool"))
                                                                                        called =
                                                                                                true;
                                                                                var delta =
                                                                                        called
                                                                                                ? Map
                                                                                                        .of(
                                                                                                                "content",
                                                                                                                "answer")
                                                                                                : Map
                                                                                                        .of(
                                                                                                                "tool_calls",
                                                                                                                List
                                                                                                                        .of(
                                                                                                                                Map
                                                                                                                                        .of(
                                                                                                                                                "index",
                                                                                                                                                0,
                                                                                                                                                "id",
                                                                                                                                                "runtime_clock",
                                                                                                                                                "type",
                                                                                                                                                "function",
                                                                                                                                                "function",
                                                                                                                                                Map
                                                                                                                                                        .of(
                                                                                                                                                                "name",
                                                                                                                                                                "clock_now",
                                                                                                                                                                "arguments",
                                                                                                                                                                "{}"))));
                                                                                String result =
                                                                                        "data: "
                                                                                                + JSON
                                                                                                        .writeValueAsString(
                                                                                                                Map
                                                                                                                        .of(
                                                                                                                                "choices",
                                                                                                                                List
                                                                                                                                        .of(
                                                                                                                                                Map
                                                                                                                                                        .of(
                                                                                                                                                                "index",
                                                                                                                                                                0,
                                                                                                                                                                "delta",
                                                                                                                                                                delta,
                                                                                                                                                                "finish_reason",
                                                                                                                                                                called
                                                                                                                                                                        ? "stop"
                                                                                                                                                                        : "tool_calls"))))
                                                                                                + "\n\n"
                                                                                                + "data:"
                                                                                                + " [DONE]\n\n";
                                                                                return response.header(
                                                                                                "Content-Type",
                                                                                                "text/event-stream")
                                                                                        .sendString(
                                                                                                reactor
                                                                                                        .core
                                                                                                        .publisher
                                                                                                        .Mono
                                                                                                        .just(
                                                                                                                result));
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

    static void consume(AgentTools.Conversation conversation) {
        boolean more;
        do {
            var chunks = conversation.next().collectList().block(Duration.ofSeconds(3));
            String text =
                    chunks.stream()
                            .map(Models.ChatChunk::content)
                            .collect(java.util.stream.Collectors.joining());
            var calls = chunks.stream().flatMap(chunk -> chunk.calls().stream()).toList();
            more = conversation.continueWith(text, calls);
        } while (more);
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static ToolSettings tools() {
        return new ToolSettings(
                true,
                false,
                List.of("clock_now", "math_calculate", "retry_fixture"),
                8,
                3,
                20000,
                8000,
                24000,
                "");
    }

    static AgentConfiguration service(
            DurableStoreTest.Fixture f, ModelSettings models, ToolSettings tools) {
        return new AgentConfiguration(
                f.db,
                new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource())),
                JSON,
                models,
                tools,
                16000,
                4,
                2);
    }

    static Configuration policy(
            Configuration base,
            String prompt,
            boolean enabled,
            int history,
            int topK,
            int input,
            int output,
            int run,
            List<String> allowed,
            int calls,
            int retries) {
        return new Configuration(
                base.id(),
                base.revision(),
                "Configured Agent",
                prompt,
                enabled,
                base.contextMaxCharacters(),
                history,
                topK,
                input,
                output,
                run,
                allowed,
                calls,
                retries,
                base.updatedAt());
    }

    static DurableStore.Run run(
            DurableStoreTest.Fixture f, DurableStore.Binding binding, long sequence, String text) {
        return f.store.claim(
                f.store.accept(binding, DurableStoreTest.command(sequence, text)).runId(),
                "runtime-config",
                10000);
    }

    static ModelBudget budgets(
            DurableStoreTest.Fixture f, ModelSettings models, AgentConfiguration config) {
        var budgets = new ModelBudget(f.db, f.store, models);
        ReflectionTestUtils.setField(budgets, "configuration", config);
        return budgets;
    }

    @ParameterizedTest
    @MethodSource("databases")
    void defaultPolicyPersistsWithOptimisticRevisionAndNoSecrets(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var models = new ModelSettings();
            models.setApiKey("SECRET_API_KEY");
            models.setBaseUrl("https://admin:SECRET_PASSWORD@internal.example/v1?key=SECRET_QUERY");
            var config = service(f, models, tools());
            var original = config.get();
            assertEquals(0, original.revision());
            assertEquals("", original.systemPrompt());
            assertTrue(original.enabled());
            assertEquals(10, original.historyTurns());
            assertEquals(models.getMaxInputTokens(), original.maxInputTokens());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_runtime_config", Integer.class));
            var saved =
                    config.update(
                            policy(
                                    original,
                                    "Respond in Chinese.",
                                    true,
                                    2,
                                    3,
                                    8000,
                                    256,
                                    16000,
                                    List.of("math_calculate"),
                                    3,
                                    1),
                            "fixture-admin");
            assertEquals(1, saved.revision());
            assertTrue(saved.updatedAt() > 0);
            assertEquals(saved, service(f, models, tools()).get());
            assertThrows(
                    AgentConfiguration.Conflict.class,
                    () -> config.update(original, "stale-admin"));
            assertEquals(saved, config.get());
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            config.update(
                                    policy(
                                            saved,
                                            "",
                                            true,
                                            2,
                                            3,
                                            8000,
                                            256,
                                            16000,
                                            List.of("memory_put"),
                                            3,
                                            1),
                                    "fixture-admin"));
            String overview = JSON.valueToTree(config.providerOverview()).toString();
            assertTrue(config.providerOverview().get("apiKeyConfigured").equals(true));
            assertFalse(overview.contains("SECRET"));
            assertFalse(overview.contains("internal.example"));
            assertFalse(overview.contains("baseUrl"));
        }
    }

    @Test
    void executionKeepsOneRevisionWhileNextExecutionUsesNewProviderBudgets() {
        try (var f = new DurableStoreTest.Fixture("h2");
                var upstream = new ContextBudgetIntegrationTest.Upstream()) {
            var models = upstream.settings();
            var config = service(f, models, tools());
            var old =
                    config.update(
                            policy(
                                    config.get(),
                                    "Old system prompt",
                                    true,
                                    1,
                                    2,
                                    16000,
                                    32,
                                    64000,
                                    List.of("clock_now"),
                                    2,
                                    2),
                            "admin");
            var binding = DurableStoreTest.bind(f.store);
            var run = run(f, binding, 1, "hello");
            var budget = budgets(f, models, config);
            var provider = new CompatibleModels(models, JSON);
            try (var ignored = budget.open(run)) {
                config.update(
                        policy(
                                old,
                                "New system prompt",
                                false,
                                0,
                                1,
                                64,
                                7,
                                100,
                                List.of("math_calculate"),
                                1,
                                0),
                        "admin");
                assertEquals(old, AgentConfiguration.current());
                assertEquals(
                        List.of("answer"),
                        provider.chat(List.of(new Models.Message("user", "hello")))
                                .collectList()
                                .block(Duration.ofSeconds(3)));
                assertEquals(
                        32, upstream.requests.getFirst().path("max_completion_tokens").asInt());
            }
            assertNull(AgentConfiguration.current());
            assertEquals(2048, models.getMaxOutputTokens());
            assertEquals(
                    "agent_disabled",
                    assertThrows(DurableStore.ProtocolException.class, config::requireEnabled)
                            .code);
            try (var ignored = budget.open(run)) {
                assertEquals(2, AgentConfiguration.current().revision());
                assertEquals("New system prompt", AgentConfiguration.current().systemPrompt());
                assertThrows(
                        ModelBudget.Exceeded.class,
                        () -> provider.chat(List.of(new Models.Message("user", "hello"))));
                assertThrows(ModelBudget.Exceeded.class, () -> ModelBudget.reserve(1, 1, "plan"));
            }
            assertEquals(
                    1,
                    upstream.requests.size(),
                    "new smaller limits reject before another provider call");
        }
    }

    @Test
    void contextActuallyUsesPromptHistoryRagAndWholeContextBudget() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var meters = new ClosingMeters()) {
            var models = new ModelSettings();
            var config = service(f, models, tools());
            var binding = DurableStoreTest.bind(f.store);
            var first = run(f, binding, 1, "old first question");
            f.store.complete(first, "old first answer");
            var second = run(f, binding, 2, "recent question");
            f.store.complete(second, "recent answer");
            var saved =
                    config.update(
                            policy(
                                    config.get(),
                                    "Use the configured instructions.",
                                    true,
                                    1,
                                    2,
                                    16000,
                                    64,
                                    64000,
                                    List.of("clock_now"),
                                    2,
                                    1),
                            "admin");
            var topK = new AtomicInteger();
            Retriever retriever =
                    (session, query, count, chars) -> {
                        topK.set(count);
                        return List.of();
                    };
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            var context =
                    new ContextService(
                            retriever,
                            memory,
                            f.store,
                            f.db,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            true,
                            false,
                            16000,
                            JSON);
            var current = run(f, binding, 3, "current question");
            try (var ignored = budgets(f, models, config).open(current)) {
                var messages = context.prepare(current, current.text(), "");
                assertEquals(saved.systemPrompt(), messages.getFirst().content());
                assertEquals(2, topK.get());
                assertEquals(
                        List.of(
                                "Use the configured instructions.",
                                "recent question",
                                "recent answer",
                                "current question"),
                        messages.stream().map(Models.Message::content).toList());
            }
            var provenance =
                    JSON.readTree(
                            f.db.queryForObject(
                                    "SELECT provenance FROM agent_run_context WHERE run_id=?",
                                    String.class,
                                    current.id()));
            assertEquals(saved.revision(), provenance.path("agent_revision").asLong());
            assertEquals(2, provenance.path("history_messages").asInt());
            f.store.complete(current, "current answer");
            var small =
                    new Configuration(
                            saved.id(),
                            saved.revision(),
                            saved.name(),
                            "x".repeat(1000),
                            true,
                            4000,
                            0,
                            1,
                            16000,
                            64,
                            64000,
                            List.of(),
                            1,
                            0,
                            0);
            config.update(small, "admin");
            var oversized = run(f, binding, 4, "q".repeat(3500));
            try (var ignored = budgets(f, models, config).open(oversized)) {
                assertThrows(
                        ContextBudget.Exceeded.class,
                        () -> context.prepare(oversized, oversized.text(), ""));
            }
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            oversized.id()));
        }
    }

    @Test
    void toolCatalogCallAndRetryLimitsActuallyChangeWithoutMutatingDeployment() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var meters = new ClosingMeters()) {
            var models = new ModelSettings();
            var tools = tools();
            var config = service(f, models, tools);
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, f.store, JSON);
            var registry = new ToolRegistry(tools, f.store, knowledge, memory, JSON);
            var attempts = new AtomicInteger();
            registry.register(
                    "retry_fixture",
                    "A transient read",
                    JSON.readTree(
                            "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}"),
                    false,
                    (invocation, args) -> {
                        attempts.incrementAndGet();
                        throw new java.io.IOException("temporary");
                    });
            var ledger = new ToolLedger(f.db, f.store);
            var engine =
                    new ToolEngine(
                            ledger,
                            f.store,
                            tools,
                            telemetry,
                            new ToolConcurrency(
                                    f.db, f.store, new ToolConcurrencySettings(), telemetry));
            var binding = DurableStoreTest.bind(f.store);
            var saved =
                    config.update(
                            policy(
                                    config.get(),
                                    "",
                                    true,
                                    0,
                                    1,
                                    16000,
                                    64,
                                    64000,
                                    List.of("retry_fixture"),
                                    1,
                                    0),
                            "admin");
            var first = run(f, binding, 1, "tools");
            var call =
                    new Models.ToolCall(
                            "retry_1", "function", new Models.FunctionCall("retry_fixture", "{}"));
            try (var ignored = budgets(f, models, config).open(first)) {
                var available = registry.snapshot(binding.sessionId());
                assertEquals(Set.of("retry_fixture"), available.keySet());
                String result =
                        engine.execute(
                                first,
                                call,
                                1,
                                available,
                                System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                                "");
                assertTrue(result.contains("\"ok\":false"));
                assertEquals(1, attempts.get());
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                engine.execute(
                                        first,
                                        call,
                                        2,
                                        available,
                                        System.nanoTime() + TimeUnit.SECONDS.toNanos(3),
                                        ""));
                config.update(
                        policy(
                                saved,
                                "",
                                true,
                                0,
                                1,
                                16000,
                                64,
                                64000,
                                List.of("math_calculate"),
                                1,
                                2),
                        "admin");
                assertEquals(
                        Set.of("retry_fixture"), registry.snapshot(binding.sessionId()).keySet());
            }
            f.store.complete(first, "done");
            var next = run(f, binding, 2, "next");
            try (var ignored = budgets(f, models, config).open(next)) {
                assertEquals(
                        Set.of("math_calculate"), registry.snapshot(binding.sessionId()).keySet());
            }
            assertEquals(
                    Set.of("clock_now", "math_calculate", "retry_fixture"),
                    registry.snapshot().keySet(),
                    "deployment settings remain immutable outside a task scope");
            assertEquals(
                    1, ledger.calls(binding.sessionId(), first.id()).getFirst().get("attempts"));
        }
    }

    @Test
    void configuredPromptAndToolPlanningOverheadFitTheActualProviderConversation()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var meters = new ClosingMeters();
                var upstream = new ToolUpstream()) {
            var modelSettings = upstream.settings();
            var toolSettings = tools();
            var config = service(f, modelSettings, toolSettings);
            var initial = config.get();
            String prompt = "Use this configured system prompt.";
            config.update(
                    new Configuration(
                            initial.id(),
                            initial.revision(),
                            initial.name(),
                            prompt,
                            true,
                            4000,
                            0,
                            1,
                            16000,
                            64,
                            64000,
                            List.of("clock_now"),
                            1,
                            0,
                            0),
                    "admin");
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, f.store, JSON);
            var provider = new CompatibleModels(modelSettings, JSON);
            var budget = budgets(f, modelSettings, config);
            // Freeze only the clock tool's DB instant: ISO fractions can otherwise change
            // serialized length at a whole-second boundary between the measured requests.
            var clockStore = org.mockito.Mockito.spy(f.store);
            org.mockito.Mockito.doReturn(f.store.now()).when(clockStore).now();
            var registry = new ToolRegistry(toolSettings, clockStore, knowledge, memory, JSON);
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
                            provider,
                            registry,
                            engine,
                            toolSettings,
                            f.store,
                            telemetry,
                            null,
                            null);
            var context =
                    new ContextService(
                            knowledge, memory, f.store, f.db, telemetry, false, false, 16000, JSON);
            var binding = DurableStoreTest.bind(f.store);
            var baseline = run(f, binding, 1, "x");
            try (var ignored = budget.open(baseline)) {
                consume(
                        tools.open(
                                baseline,
                                context.prepare(baseline, "x", ""),
                                "",
                                new org.streamagent.domain.execution.ExecutionCancellation()));
            }
            assertEquals(2, upstream.requests.size());
            int overhead = 0;
            for (var request : upstream.requests)
                overhead =
                        Math.max(
                                overhead,
                                TextTerms.characters(
                                                JSON.writeValueAsString(request.path("messages")))
                                        - TextTerms.characters(prompt)
                                        - 1);
            String exact = "x".repeat(4000 - overhead - TextTerms.characters(prompt));
            var current = run(f, binding, 2, exact);
            try (var ignored = budget.open(current)) {
                consume(
                        tools.open(
                                current,
                                context.prepare(current, exact, ""),
                                "",
                                new org.streamagent.domain.execution.ExecutionCancellation()));
            }
            assertEquals(4, upstream.requests.size());
            int largest = 0;
            for (var request : upstream.requests.subList(2, 4)) {
                int characters =
                        TextTerms.characters(JSON.writeValueAsString(request.path("messages")));
                largest = Math.max(largest, characters);
                assertTrue(characters <= 4000);
                assertTrue(request.path("messages").toString().contains(prompt));
            }
            assertEquals(4000, largest);
            var finalAnswer = upstream.requests.get(3).path("messages");
            assertTrue(
                    java.util.stream.StreamSupport.stream(finalAnswer.spliterator(), false)
                            .anyMatch(message -> message.path("role").asText().equals("tool")),
                    "final provider conversation includes a real validated clock result");
            var oversized = run(f, binding, 3, exact + "x");
            try (var ignored = budget.open(oversized)) {
                var messages = context.prepare(oversized, oversized.text(), "");
                assertThrows(
                        ContextBudget.Exceeded.class,
                        () ->
                                consume(
                                        tools.open(
                                                oversized,
                                                messages,
                                                "",
                                                new org.streamagent.domain.execution
                                                        .ExecutionCancellation())));
            }
            assertTrue(upstream.requests.size() <= 5);
            for (var request : upstream.requests)
                assertTrue(
                        TextTerms.characters(JSON.writeValueAsString(request.path("messages")))
                                <= 4000,
                        "an oversized serialized conversation must not reach the provider");
        }
    }

    @Test
    void sessionsBindIndependentAgentsForRealPromptsProviderBudgetsAndTools() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var meters = new ClosingMeters();
                var upstream = new ContextBudgetIntegrationTest.Upstream()) {
            var settings = upstream.settings();
            var toolSettings = tools();
            var config = service(f, settings, toolSettings);
            var alpha =
                    config.create(
                            new Configuration(
                                    "alpha",
                                    0,
                                    "Alpha Agent",
                                    "Alpha system prompt",
                                    true,
                                    6000,
                                    0,
                                    1,
                                    10000,
                                    16,
                                    10000,
                                    List.of("clock_now"),
                                    1,
                                    0,
                                    0),
                            "admin");
            var beta =
                    config.create(
                            new Configuration(
                                    "beta",
                                    0,
                                    "Beta Agent",
                                    "Beta system prompt",
                                    true,
                                    8000,
                                    0,
                                    2,
                                    12000,
                                    48,
                                    12000,
                                    List.of("math_calculate"),
                                    2,
                                    1,
                                    0),
                            "admin");
            assertEquals(
                    List.of("default", "alpha", "beta"),
                    config.list().stream().map(Configuration::id).toList());
            assertEquals(alpha, config.get("alpha"));
            assertEquals(beta, config.get("beta"));
            assertThrows(AgentConfiguration.Missing.class, () -> config.get("missing"));
            assertThrows(
                    AgentConfiguration.Conflict.class,
                    () ->
                            config.create(
                                    new Configuration(
                                            "alpha",
                                            0,
                                            "Duplicate",
                                            "",
                                            true,
                                            6000,
                                            0,
                                            1,
                                            10000,
                                            16,
                                            10000,
                                            List.of(),
                                            1,
                                            0,
                                            0),
                                    "admin"));
            var alphaSession = DurableStoreTest.bind(f.store);
            var betaSession = DurableStoreTest.bind(f.store);
            f.db.update(
                    "UPDATE agent_session SET agent_id=? WHERE session_id=?",
                    "alpha",
                    alphaSession.sessionId());
            f.db.update(
                    "UPDATE agent_session SET agent_id=? WHERE session_id=?",
                    "beta",
                    betaSession.sessionId());
            var alphaRun = run(f, alphaSession, 1, "alpha question");
            var betaRun = run(f, betaSession, 1, "beta question");
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            var memory = new MemoryService(f.db, f.store, new DeploymentSettings("all"));
            var knowledge = new KnowledgeService(f.db, f.store, JSON);
            var context =
                    new ContextService(
                            knowledge, memory, f.store, f.db, telemetry, false, false, 16000, JSON);
            var registry = new ToolRegistry(toolSettings, f.store, knowledge, memory, JSON);
            var budgets = budgets(f, settings, config);
            var provider = new CompatibleModels(settings, JSON);
            try (var ignored = budgets.open(alphaRun)) {
                assertEquals("alpha", AgentConfiguration.current().id());
                assertEquals(
                        Set.of("clock_now"), registry.snapshot(alphaSession.sessionId()).keySet());
                var messages = context.prepare(alphaRun, alphaRun.text(), "");
                assertEquals("Alpha system prompt", messages.getFirst().content());
                config.update(
                        policy(
                                alpha,
                                "Changed alpha prompt",
                                false,
                                0,
                                1,
                                10000,
                                8,
                                10000,
                                List.of(),
                                1,
                                0),
                        "admin");
                assertEquals("Alpha system prompt", AgentConfiguration.current().systemPrompt());
                provider.chat(messages).collectList().block(Duration.ofSeconds(3));
            }
            try (var ignored = budgets.open(betaRun)) {
                assertEquals("beta", AgentConfiguration.current().id());
                assertEquals(
                        Set.of("math_calculate"),
                        registry.snapshot(betaSession.sessionId()).keySet());
                var messages = context.prepare(betaRun, betaRun.text(), "");
                assertEquals("Beta system prompt", messages.getFirst().content());
                provider.chat(messages).collectList().block(Duration.ofSeconds(3));
            }
            assertEquals(16, upstream.requests.get(0).path("max_completion_tokens").asInt());
            assertEquals(48, upstream.requests.get(1).path("max_completion_tokens").asInt());
            assertFalse(
                    upstream.requests
                            .get(0)
                            .path("messages")
                            .toString()
                            .contains("Beta system prompt"));
            assertFalse(
                    upstream.requests
                            .get(1)
                            .path("messages")
                            .toString()
                            .contains("Alpha system prompt"));
            assertEquals(beta, config.get("beta"));
            config.requireEnabled("beta");
            assertThrows(
                    DurableStore.ProtocolException.class, () -> config.requireEnabled("alpha"));
            var audit =
                    JSON.readTree(
                            f.db.queryForObject(
                                    "SELECT provenance FROM agent_run_context WHERE run_id=?",
                                    String.class,
                                    betaRun.id()));
            assertEquals("beta", audit.path("agent_id").asText());
            f.db.update(
                    "UPDATE agent_session SET agent_id='missing' WHERE session_id=?",
                    alphaSession.sessionId());
            assertThrows(AgentConfiguration.Missing.class, () -> budgets.open(alphaRun));
            assertNull(AgentConfiguration.current());
            f.db.update(
                    "UPDATE agent_session SET agent_id='default' WHERE session_id=?",
                    alphaSession.sessionId());
            try (var ignored = budgets.open(alphaRun)) {
                assertEquals("default", AgentConfiguration.current().id());
                assertThrows(IllegalStateException.class, () -> budgets.open(betaRun));
                assertEquals("default", AgentConfiguration.current().id());
            }
            assertNull(AgentConfiguration.current());
        }
    }
}
