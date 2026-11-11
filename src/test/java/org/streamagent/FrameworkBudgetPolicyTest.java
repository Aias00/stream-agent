package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.domain.context.*;
import org.streamagent.domain.model.*;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.worker.model.*;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

@Tag("framework-policy")
class FrameworkBudgetPolicyTest {
    @ParameterizedTest
    @CsvSource({"-1,2", "2,-1", "-10,-10", "2147483647,1"})
    void invalidReservationCountsCannotReduceBudget(int input, int output) {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var settings = new ModelSettings();
            var config =
                    AgentRuntimeConfigurationTest.service(
                            f, settings, AgentRuntimeConfigurationTest.tools());
            var run =
                    ContextBudgetIntegrationTest.run(
                            f, DurableStoreTest.bind(f.store), 1, "fixture");
            try (var ignored =
                    AgentRuntimeConfigurationTest.budgets(f, settings, config).open(run)) {
                assertThrows(
                        IllegalArgumentException.class,
                        () -> ModelBudget.reserve(input, output, "chat"));
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                run.id()));
            }
        }
    }

    @Test
    void agentCannotIncreaseProviderInputCeiling() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var upstream = new ContextBudgetIntegrationTest.Upstream()) {
            var settings = upstream.settings();
            settings.setMaxInputTokens(64);
            var config =
                    AgentRuntimeConfigurationTest.service(
                            f, settings, AgentRuntimeConfigurationTest.tools());
            config.update(
                    AgentRuntimeConfigurationTest.policy(
                            config.get(), "", true, 0, 1, 16000, 64, 64000, List.of(), 1, 0),
                    "admin");
            var run =
                    ContextBudgetIntegrationTest.run(
                            f, DurableStoreTest.bind(f.store), 1, "fixture");
            try (var ignored =
                    AgentRuntimeConfigurationTest.budgets(f, settings, config).open(run)) {
                assertThrows(
                        ModelBudget.Exceeded.class,
                        () ->
                                new CompatibleModels(settings, new ObjectMapper())
                                        .chat(List.of(new Models.Message("user", "fixture")))
                                        .collectList()
                                        .block(Duration.ofSeconds(3)));
                assertTrue(upstream.requests.isEmpty());
            }
        }
    }

    @Test
    void agentCannotIncreaseProviderOutputCeiling() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var upstream = new ContextBudgetIntegrationTest.Upstream()) {
            var settings = upstream.settings();
            settings.setMaxOutputTokens(8);
            var config =
                    AgentRuntimeConfigurationTest.service(
                            f, settings, AgentRuntimeConfigurationTest.tools());
            config.update(
                    AgentRuntimeConfigurationTest.policy(
                            config.get(), "", true, 0, 1, 16000, 128, 64000, List.of(), 1, 0),
                    "admin");
            var run =
                    ContextBudgetIntegrationTest.run(
                            f, DurableStoreTest.bind(f.store), 1, "fixture");
            try (var ignored =
                    AgentRuntimeConfigurationTest.budgets(f, settings, config).open(run)) {
                new CompatibleModels(settings, new ObjectMapper())
                        .chat(List.of(new Models.Message("user", "fixture")))
                        .collectList()
                        .block(Duration.ofSeconds(3));
                assertEquals(8, upstream.requests.getFirst().path("max_completion_tokens").asInt());
            }
        }
    }

    @Test
    void agentCannotIncreaseTotalRunReservationCeiling() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var settings = new ModelSettings();
            settings.setMaxOutputTokens(64);
            settings.setMaxRunTokens(128);
            var config =
                    AgentRuntimeConfigurationTest.service(
                            f, settings, AgentRuntimeConfigurationTest.tools());
            config.update(
                    AgentRuntimeConfigurationTest.policy(
                            config.get(), "", true, 0, 1, 16000, 64, 64000, List.of(), 1, 0),
                    "admin");
            var run =
                    ContextBudgetIntegrationTest.run(
                            f, DurableStoreTest.bind(f.store), 1, "fixture");
            try (var ignored =
                    AgentRuntimeConfigurationTest.budgets(f, settings, config).open(run)) {
                ModelBudget.reserve(100, 20, "chat");
                assertThrows(ModelBudget.Exceeded.class, () -> ModelBudget.reserve(20, 0, "chat"));
                assertEquals(
                        120,
                        f.db.queryForObject(
                                "SELECT SUM(reserved_tokens) FROM agent_model_usage WHERE run_id=?",
                                Integer.class,
                                run.id()));
            }
        }
    }

    @Test
    void agentCannotIncreaseContextCharacterCeiling() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var meters = new AgentRuntimeConfigurationTest.ClosingMeters()) {
            var models = new ModelSettings();
            var config =
                    AgentRuntimeConfigurationTest.service(
                            f, models, AgentRuntimeConfigurationTest.tools());
            config.update(
                    AgentRuntimeConfigurationTest.policy(
                            config.get(), "", true, 0, 8, 16000, 64, 64000, List.of(), 1, 0),
                    "admin");
            var run =
                    ContextBudgetIntegrationTest.run(
                            f, DurableStoreTest.bind(f.store), 1, "fixture");
            var context =
                    new ContextService(
                            (session, query, k, limit) -> List.of(),
                            new MemoryService(f.db, f.store, new DeploymentSettings("all")),
                            f.store,
                            f.db,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            false,
                            false,
                            4000,
                            new ObjectMapper());
            try (var ignored = AgentRuntimeConfigurationTest.budgets(f, models, config).open(run)) {
                assertThrows(
                        ContextBudget.Exceeded.class,
                        () -> context.prepare(run, "x".repeat(4001), ""));
            }
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_run_context WHERE run_id=?",
                            Integer.class,
                            run.id()));
        }
    }

    @Test
    void agentCannotIncreaseRetrieverTopKCeiling() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var meters = new AgentRuntimeConfigurationTest.ClosingMeters()) {
            var models = new ModelSettings();
            var config =
                    AgentRuntimeConfigurationTest.service(
                            f, models, AgentRuntimeConfigurationTest.tools());
            config.update(
                    AgentRuntimeConfigurationTest.policy(
                            config.get(), "", true, 0, 8, 16000, 64, 64000, List.of(), 1, 0),
                    "admin");
            var count = new AtomicInteger();
            var context =
                    new ContextService(
                            (session, query, k, limit) -> {
                                count.set(k);
                                return List.of();
                            },
                            new MemoryService(f.db, f.store, new DeploymentSettings("all")),
                            f.store,
                            f.db,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            true,
                            false,
                            4000,
                            new ObjectMapper());
            ReflectionTestUtils.setField(context, "ragTopK", 2);
            var run =
                    ContextBudgetIntegrationTest.run(
                            f, DurableStoreTest.bind(f.store), 1, "fixture");
            try (var ignored = AgentRuntimeConfigurationTest.budgets(f, models, config).open(run)) {
                context.prepare(run, "fixture", "");
                assertEquals(2, count.get());
            }
        }
    }
}
