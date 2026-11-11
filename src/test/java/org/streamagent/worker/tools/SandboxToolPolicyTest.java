package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.*;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.*;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

/** Test the actual policy/engine boundaries without starting Docker or executing host code. */
class SandboxToolPolicyTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static SandboxPolicy policy() {
        return new SandboxPolicy("python", "1", "python@sha256:" + "a".repeat(64), "", 3000, 8192);
    }

    static AgentTaskPolicy.ToolContract contract(SandboxPolicy value) {
        return new AgentTaskPolicy.ToolContract(
                "sandbox_execute",
                "1",
                SandboxPolicy.inputSchema(),
                SandboxPolicy.resultSchema(value.maxOutputBytes()),
                null,
                value);
    }

    static JsonNode object() {
        return JSON.createObjectNode()
                .put("type", "object")
                .put("additionalProperties", false)
                .set("properties", JSON.createObjectNode());
    }

    static ApiAccess.Definition publication(AgentTaskPolicy.ToolContract tool) {
        var definition = mock(ApiAccess.Definition.class);
        var agent = mock(AgentConfiguration.Configuration.class);
        when(agent.allowedTools()).thenReturn(List.of(tool.name()));
        when(definition.agent()).thenReturn(agent);
        when(definition.agentTaskPolicy()).thenReturn(new AgentTaskPolicy(List.of(tool)));
        return definition;
    }

    static final class Fixture implements AutoCloseable {
        final DurableStore store = mock(DurableStore.class);
        final ToolLedger ledger = mock(ToolLedger.class);
        final ToolConcurrency concurrency = mock(ToolConcurrency.class);
        final ToolConcurrency.Permit permit = mock(ToolConcurrency.Permit.class);
        final SessionSecurity security = mock(SessionSecurity.class);
        final ApiAccess access = mock(ApiAccess.class);
        final AtomicBoolean revoked = new AtomicBoolean(), revokeAfterInvoke = new AtomicBoolean();
        final AtomicInteger requests = new AtomicInteger();
        final AtomicReference<ApiAccess.Definition> published =
                new AtomicReference<>(publication(contract(policy())));
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ToolRegistry registry;
        final ToolEngine engine;
        final DurableStore.Run run =
                new DurableStore.Run(
                        UUID.randomUUID().toString(),
                        "session",
                        "command",
                        "RUNNING",
                        "question",
                        null,
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE);
        final Models.ToolCall call =
                new Models.ToolCall(
                        "provider_sandbox",
                        "function",
                        new Models.FunctionCall("sandbox_execute", "{\"code\":\"print(42)\"}"));

        Fixture(boolean isolatedRegistration, boolean allowWrites) {
            var settings =
                    new ToolSettings(
                            true,
                            allowWrites,
                            List.of("sandbox_execute", "external_write"),
                            4,
                            3,
                            20000,
                            16000,
                            24000,
                            "");
            registry = new ToolRegistry(settings, store, null, null, JSON);
            ToolRegistry.Invoker invoker =
                    (context, args) -> {
                        context.checkActive();
                        requests.incrementAndGet();
                        if (revokeAfterInvoke.get()) revoked.set(true);
                        return Map.of("exit_code", 0, "stdout", "42\n", "isolated", true);
                    };
            if (isolatedRegistration) registry.registerSandbox(policy(), invoker);
            else
                registry.register(
                        "sandbox_execute",
                        "Legacy native tool",
                        SandboxPolicy.inputSchema(),
                        true,
                        invoker,
                        SandboxPolicy.resultSchema(8192));
            when(access.published("session")).thenAnswer(ignored -> published.get());
            when(store.active(run)).thenReturn(true);
            when(store.json(any()))
                    .thenAnswer(call -> JSON.writeValueAsString(call.getArgument(0)));
            when(security.identity("session"))
                    .thenAnswer(
                            ignored -> {
                                if (revoked.get()) throw SessionSecurity.denied();
                                return new SessionSecurity.Identity(
                                        "api:client",
                                        "service",
                                        Set.of("tool:sandbox_execute"),
                                        Map.of(),
                                        Long.MAX_VALUE);
                            });
            doAnswer(
                            ignored -> {
                                if (revoked.get()) throw SessionSecurity.denied();
                                return null;
                            })
                    .when(security)
                    .requireTool(eq("session"), anyString(), anyBoolean());
            ReflectionTestUtils.setField(registry, "apiAccess", access);
            ReflectionTestUtils.setField(registry, "security", security);
            engine =
                    new ToolEngine(
                            ledger,
                            store,
                            settings,
                            new ExecutionTelemetry(Tracer.NOOP, meters),
                            concurrency);
            ReflectionTestUtils.setField(engine, "registry", registry);
            ReflectionTestUtils.setField(engine, "security", security);
            when(ledger.start(
                            eq(run),
                            anyInt(),
                            anyString(),
                            anyString(),
                            anyString(),
                            anyString(),
                            anyBoolean()))
                    .thenReturn(new ToolLedger.Started("call", false, ""));
            when(concurrency.acquire(eq(run), anyString(), anyString(), anyLong()))
                    .thenReturn(permit);
        }

        Map<String, ToolRegistry.Definition> selected() {
            return registry.snapshot("session");
        }

        String execute(Map<String, ToolRegistry.Definition> selected) {
            return engine.execute(
                    run, call, 1, selected, System.nanoTime() + TimeUnit.SECONDS.toNanos(20), "");
        }

        public void close() {
            meters.close();
        }
    }

    @Test
    void exactSandboxContractUsesWriteLedgerAndSharedAdmission() throws Exception {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            var definition = selected.get("sandbox_execute");
            assertEquals(Set.of("sandbox_execute"), selected.keySet());
            assertTrue(definition.serviceScoped());
            assertTrue(definition.writes());
            assertEquals(policy(), definition.sandboxPolicy());
            assertEquals(contract(policy()).contractHash(), definition.contractHash());
            var result = JSON.readTree(f.execute(selected));
            assertTrue(result.path("ok").asBoolean());
            assertEquals("42\n", result.path("value").path("stdout").asText());
            verify(f.ledger)
                    .start(
                            eq(f.run),
                            eq(1),
                            eq("provider_sandbox"),
                            eq("sandbox_execute"),
                            anyString(),
                            eq(contract(policy()).contractHash()),
                            eq(true));
            verify(f.security, atLeastOnce()).requireTool("session", "sandbox_execute", true);
            assertEquals(1, f.requests.get());
            verify(f.permit).close();
            verify(f.ledger).finish(eq(f.run), eq("call"), eq("COMPLETED"), anyString(), eq(""));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"native-only", "wrong-policy", "writes-disabled", "ordinary-write"})
    void incompatibleCatalogNeverReachesExecution(String reason) {
        try (var f =
                new Fixture(!reason.equals("native-only"), !reason.equals("writes-disabled"))) {
            if (reason.equals("wrong-policy"))
                f.published.set(
                        publication(
                                contract(
                                        new SandboxPolicy(
                                                "python", "2", policy().image(), "", 3000, 8192))));
            if (reason.equals("ordinary-write")) {
                f.registry.register(
                        "external_write",
                        "Still forbidden",
                        object(),
                        true,
                        (context, args) -> Map.of(),
                        object());
                f.published.set(
                        publication(
                                new AgentTaskPolicy.ToolContract(
                                        "external_write", "1", object(), object())));
            }
            assertThrows(ToolRegistry.PolicyViolation.class, f::selected);
            assertEquals(0, f.requests.get());
            verifyNoInteractions(f.ledger, f.concurrency);
        }
    }

    @Test
    void revokedSandboxDoesNotReadCachedToolData() {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            f.revoked.set(true);
            assertThrows(DurableStore.ProtocolException.class, () -> f.execute(selected));
            assertEquals(0, f.requests.get());
            verifyNoInteractions(f.ledger, f.concurrency);
        }
    }

    @Test
    void cachedSandboxResultCannotEscapeRevocationDuringLedgerRead() {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            when(f.ledger.start(
                            eq(f.run),
                            anyInt(),
                            anyString(),
                            anyString(),
                            anyString(),
                            anyString(),
                            anyBoolean()))
                    .thenAnswer(
                            ignored -> {
                                f.revoked.set(true);
                                return new ToolLedger.Started(
                                        "call", true, "cached_private_stdout");
                            });
            assertThrows(DurableStore.ProtocolException.class, () -> f.execute(selected));
            assertEquals(0, f.requests.get());
            verifyNoInteractions(f.concurrency);
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"admission", "attempt"})
    void revocationAfterAdmissionStillPreventsContainerInvocation(String boundary) {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            if (boundary.equals("admission"))
                when(f.concurrency.acquire(eq(f.run), anyString(), anyString(), anyLong()))
                        .thenAnswer(
                                ignored -> {
                                    f.revoked.set(true);
                                    return f.permit;
                                });
            else
                doAnswer(
                                ignored -> {
                                    f.revoked.set(true);
                                    return null;
                                })
                        .when(f.ledger)
                        .attempt(eq(f.run), anyString(), anyInt());
            String result = f.execute(selected);
            assertTrue(result.contains("tool_permission_denied"));
            assertFalse(result.contains("42"));
            assertEquals(0, f.requests.get());
            verify(f.permit).close();
            verify(f.ledger)
                    .finish(
                            eq(f.run),
                            eq("call"),
                            eq("FAILED"),
                            anyString(),
                            eq("tool_permission_denied"));
        }
    }

    @Test
    void policyChangeDuringAdmissionFailsInsteadOfUsingTheNewSandbox() {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            when(f.concurrency.acquire(eq(f.run), anyString(), anyString(), anyLong()))
                    .thenAnswer(
                            ignored -> {
                                f.published.set(
                                        publication(
                                                contract(
                                                        new SandboxPolicy(
                                                                "python",
                                                                "2",
                                                                policy().image(),
                                                                "",
                                                                3000,
                                                                8192))));
                                return f.permit;
                            });
            assertThrows(ToolRegistry.PolicyViolation.class, () -> f.execute(selected));
            assertEquals(0, f.requests.get());
            verify(f.permit).close();
            verify(f.ledger).finish(eq(f.run), eq("call"), eq("FAILED"), anyString(), anyString());
        }
    }

    @Test
    void revocationAfterExecutionDoesNotPublishStaleStdoutOrAutomaticallyRetry() {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            f.revokeAfterInvoke.set(true);
            assertThrows(ToolLedger.UncertainOutcome.class, () -> f.execute(selected));
            assertEquals(1, f.requests.get());
            verify(f.permit).close();
            var saved = org.mockito.ArgumentCaptor.forClass(String.class);
            verify(f.ledger)
                    .finish(
                            eq(f.run),
                            eq("call"),
                            eq("UNKNOWN"),
                            saved.capture(),
                            eq("tool_permission_denied"));
            assertFalse(saved.getValue().contains("42"));
            assertTrue(saved.getValue().contains("outcome_uncertain"));
            verify(f.concurrency, times(1)).acquire(eq(f.run), anyString(), anyString(), anyLong());
        }
    }
}
