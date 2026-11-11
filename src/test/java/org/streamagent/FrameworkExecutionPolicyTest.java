package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.*;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.ArgumentsValidator;
import org.streamagent.domain.tools.ResultValidator;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.tools.*;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;
import java.util.concurrent.locks.LockSupport;

@Tag("framework-policy")
class FrameworkExecutionPolicyTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static ToolSettings settings(boolean writes, List<String> allowed, int calls) {
        return new ToolSettings(true, writes, allowed, calls, 3, 20000, 8000, 24000, "");
    }

    static ToolRegistry.Definition definition(
            String name, boolean writes, ToolRegistry.Invoker invoker) throws Exception {
        var schema = JSON.readTree("{\"type\":\"object\",\"additionalProperties\":false}");
        return new ToolRegistry.Definition(
                name,
                "Policy fixture",
                schema,
                writes,
                invoker,
                new ArgumentsValidator(schema),
                new ResultValidator(JSON.readTree("{\"type\":\"object\"}")));
    }

    static Models.ToolCall call(String name, String arguments) {
        return new Models.ToolCall(
                "provider-call", "function", new Models.FunctionCall(name, arguments));
    }

    static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    }

    static ToolEngine engine(ToolConcurrencyTest.Nodes n, ToolSettings settings) {
        return new ToolEngine(n.ledger, n.f.store, settings, n.telemetry, n.first);
    }

    @ParameterizedTest
    @ValueSource(strings = {"deployment-list", "write-switch", "definition-name"})
    void engineDoesNotTrustCallerSuppliedCatalogToEnforceDeploymentPolicy(String bypass)
            throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var effects = new AtomicInteger();
            var run = n.run("tenant-a");
            var settings =
                    settings(
                            !bypass.equals("write-switch"),
                            List.of(bypass.equals("deployment-list") ? "another_tool" : "fixture"),
                            8);
            var definition =
                    definition(
                            bypass.equals("definition-name") ? "another_tool" : "fixture",
                            bypass.equals("write-switch"),
                            (ctx, args) -> {
                                effects.incrementAndGet();
                                return Map.of("executed", true);
                            });
            var result =
                    JSON.readTree(
                            engine(n, settings)
                                    .execute(
                                            run,
                                            call("fixture", "{}"),
                                            1,
                                            Map.of("fixture", definition),
                                            deadline(),
                                            ""));
            assertFalse(result.path("ok").asBoolean());
            assertEquals(0, effects.get());
            assertEquals(
                    "FAILED", n.ledger.calls(run.sessionId(), run.id()).getFirst().get("status"));
        }
    }

    @Test
    void cachedResultStillRequiresCurrentAuthorization() throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var run = n.run("tenant-a");
            var effect = new AtomicInteger();
            var definition =
                    definition(
                            "fixture",
                            false,
                            (ctx, args) -> {
                                effect.incrementAndGet();
                                return Map.of("private_result", true);
                            });
            var engine = engine(n, settings(false, List.of("fixture"), 8));
            assertTrue(
                    JSON.readTree(
                                    engine.execute(
                                            run,
                                            call("fixture", "{}"),
                                            1,
                                            Map.of("fixture", definition),
                                            deadline(),
                                            ""))
                            .path("ok")
                            .asBoolean());
            var security = mock(SessionSecurity.class);
            doThrow(
                            new org.streamagent.infrastructure.persistence.DurableStore
                                    .ProtocolException("unauthorized", 0))
                    .when(security)
                    .requireTool(anyString(), anyString(), anyBoolean());
            ReflectionTestUtils.setField(engine, "security", security);
            assertThrows(
                    org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class,
                    () ->
                            engine.execute(
                                    run,
                                    call("fixture", "{}"),
                                    1,
                                    Map.of("fixture", definition),
                                    deadline(),
                                    ""));
            assertEquals(1, effect.get());
            assertEquals(
                    "COMPLETED",
                    n.ledger.calls(run.sessionId(), run.id()).getFirst().get("status"));
        }
    }

    @Test
    void agentCannotExpandDeploymentCallLimitOrPartiallyExecuteAnOverBudgetBatch()
            throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var settings = settings(false, List.of("fixture"), 1);
            var config = AgentRuntimeConfigurationTest.service(n.f, new ModelSettings(), settings);
            config.update(
                    AgentRuntimeConfigurationTest.policy(
                            config.get(),
                            "",
                            true,
                            0,
                            1,
                            16000,
                            64,
                            64000,
                            List.of("fixture"),
                            4,
                            5),
                    "admin");
            var effects = new AtomicInteger();
            var definition =
                    definition(
                            "fixture",
                            false,
                            (ctx, args) -> {
                                effects.incrementAndGet();
                                return Map.of("ok", true);
                            });
            var run = n.run("tenant-a");
            var engine = engine(n, settings);
            var budgets = AgentRuntimeConfigurationTest.budgets(n.f, new ModelSettings(), config);
            try (var ignored = budgets.open(run)) {
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                engine.execute(
                                        run,
                                        call("fixture", "{}"),
                                        2,
                                        Map.of("fixture", definition),
                                        deadline(),
                                        ""));
                var registry = new ToolRegistry(settings, n.f.store, null, null, JSON);
                registry.register(
                        "fixture", "Fixture", definition.parameters(), false, definition.invoker());
                var tools =
                        new AgentTools(
                                mock(Models.class),
                                registry,
                                engine,
                                settings,
                                n.f.store,
                                n.telemetry,
                                null,
                                null);
                var conversation =
                        tools.open(
                                run,
                                List.of(new Models.Message("user", "fixture")),
                                "",
                                new ExecutionCancellation());
                var second =
                        new Models.ToolCall(
                                "second-call",
                                "function",
                                new Models.FunctionCall("fixture", "{}"));
                assertTrue(
                        conversation.continueWith("", List.of(call("fixture", "{}"), second)),
                        "Over-budget batch must request a tool-free final answer without executing"
                                + " any call");
                assertEquals(0, effects.get());
            }
        }
    }

    @Test
    void agentCannotExpandDeploymentRetryLimit() throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var settings = settings(false, List.of("fixture"), 8);
            var config = AgentRuntimeConfigurationTest.service(n.f, new ModelSettings(), settings);
            config.update(
                    AgentRuntimeConfigurationTest.policy(
                            config.get(),
                            "",
                            true,
                            0,
                            1,
                            16000,
                            64,
                            64000,
                            List.of("fixture"),
                            4,
                            5),
                    "admin");
            var attempts = new AtomicInteger();
            var definition =
                    definition(
                            "fixture",
                            false,
                            (ctx, args) -> {
                                attempts.incrementAndGet();
                                throw new java.io.IOException("transient fixture");
                            });
            var engine = engine(n, settings);
            ReflectionTestUtils.setField(engine, "maxRetries", 0);
            ReflectionTestUtils.setField(engine, "backoffMs", 1L);
            var run = n.run("tenant-a");
            try (var ignored =
                    AgentRuntimeConfigurationTest.budgets(n.f, new ModelSettings(), config)
                            .open(run)) {
                var result =
                        JSON.readTree(
                                engine.execute(
                                        run,
                                        call("fixture", "{}"),
                                        1,
                                        Map.of("fixture", definition),
                                        deadline(),
                                        ""));
                assertFalse(result.path("ok").asBoolean());
                assertEquals(1, attempts.get());
            }
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void lateResultIsNotAcceptedAndALateWriteRemainsUncertain(boolean writes) throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var run = n.run("tenant-a");
            var effects = new AtomicInteger();
            long expires = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
            var definition =
                    definition(
                            "fixture",
                            writes,
                            (ctx, args) -> {
                                effects.incrementAndGet();
                                while (System.nanoTime() <= expires)
                                    LockSupport.parkNanos(
                                            Math.max(1, expires - System.nanoTime() + 1_000_000));
                                return Map.of("returned", true);
                            });
            var engine = engine(n, settings(writes, List.of("fixture"), 8));
            if (writes)
                assertThrows(
                        ToolLedger.UncertainOutcome.class,
                        () ->
                                engine.execute(
                                        run,
                                        call("fixture", "{}"),
                                        1,
                                        Map.of("fixture", definition),
                                        expires,
                                        ""));
            else
                assertFalse(
                        JSON.readTree(
                                        engine.execute(
                                                run,
                                                call("fixture", "{}"),
                                                1,
                                                Map.of("fixture", definition),
                                                expires,
                                                ""))
                                .path("ok")
                                .asBoolean());
            assertEquals(1, effects.get());
            var outcome = n.ledger.calls(run.sessionId(), run.id()).getFirst();
            assertEquals(writes ? "UNKNOWN" : "FAILED", outcome.get("status"));
            assertEquals("tool_deadline_exceeded", outcome.get("error_code"));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void permissionIsCheckedAgainBeforeAcceptingTheResult(boolean writes) throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var allowed = new AtomicBoolean(true);
            var run = n.run("tenant-a");
            var security = mock(SessionSecurity.class);
            when(security.identity(anyString()))
                    .thenReturn(
                            new SessionSecurity.Identity(
                                    "tenant-a",
                                    "alice",
                                    Set.of(),
                                    Map.of(),
                                    System.currentTimeMillis() + 60000));
            doAnswer(
                            invocation -> {
                                if (!allowed.get())
                                    throw new org.streamagent.infrastructure.persistence
                                            .DurableStore.ProtocolException("unauthorized", 0);
                                return null;
                            })
                    .when(security)
                    .requireTool(anyString(), anyString(), anyBoolean());
            var definition =
                    definition(
                            "fixture",
                            writes,
                            (ctx, args) -> {
                                allowed.set(false);
                                return Map.of("private_result", true);
                            });
            var engine = engine(n, settings(writes, List.of("fixture"), 8));
            ReflectionTestUtils.setField(engine, "security", security);
            if (writes)
                assertThrows(
                        ToolLedger.UncertainOutcome.class,
                        () ->
                                engine.execute(
                                        run,
                                        call("fixture", "{}"),
                                        1,
                                        Map.of("fixture", definition),
                                        deadline(),
                                        ""));
            else
                assertFalse(
                        JSON.readTree(
                                        engine.execute(
                                                run,
                                                call("fixture", "{}"),
                                                1,
                                                Map.of("fixture", definition),
                                                deadline(),
                                                ""))
                                .path("ok")
                                .asBoolean());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"{} {}", "{} true", "{} trailing", "{} []"})
    void argumentsMustContainExactlyOneJsonValue(String arguments) throws Exception {
        var validator =
                new ArgumentsValidator(
                        JSON.readTree("{\"type\":\"object\",\"additionalProperties\":false}"));
        assertThrows(IllegalArgumentException.class, () -> validator.parse(arguments));
        assertTrue(validator.parse("{} \n").isObject());
    }

    @Test
    void malformedArgumentsCannotReuseACachedValidResult() throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var run = n.run("tenant-a");
            var definition = definition("fixture", false, (ctx, args) -> Map.of("value", true));
            var engine = engine(n, settings(false, List.of("fixture"), 8));
            var catalog = Map.of("fixture", definition);
            engine.execute(run, call("fixture", "{}"), 1, catalog, deadline(), "");
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            engine.execute(
                                    run, call("fixture", "{} {}"), 1, catalog, deadline(), ""));
        }
    }
}
