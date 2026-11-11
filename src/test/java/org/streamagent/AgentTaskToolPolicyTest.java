package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.*;
import org.streamagent.worker.tools.*;

import java.util.*;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

/** No HTTP mocks hide the registration/grant/cache/admission boundaries under test. */
class AgentTaskToolPolicyTest {
    static final ObjectMapper JSON = new ObjectMapper();

    static JsonNode object() {
        return JSON.createObjectNode()
                .put("type", "object")
                .put("additionalProperties", false)
                .set("properties", JSON.createObjectNode());
    }

    static ApiAccess.Definition publication(AgentTaskPolicy.ToolContract contract) {
        var definition = mock(ApiAccess.Definition.class);
        var agent = mock(AgentConfiguration.Configuration.class);
        when(agent.allowedTools()).thenReturn(List.of(contract.name()));
        when(definition.agent()).thenReturn(agent);
        when(definition.agentTaskPolicy()).thenReturn(new AgentTaskPolicy(List.of(contract)));
        return definition;
    }

    static AgentTaskPolicy.ToolContract contract(ToolRegistry.Definition definition) {
        return new AgentTaskPolicy.ToolContract(
                definition.name(),
                definition.version(),
                definition.parameters(),
                definition.resultValidator().definition());
    }

    static final class Fixture implements AutoCloseable {
        final DurableStore store = mock(DurableStore.class);
        final ToolLedger ledger = mock(ToolLedger.class);
        final ToolConcurrency concurrency = mock(ToolConcurrency.class);
        final ToolConcurrency.Permit permit = mock(ToolConcurrency.Permit.class);
        final SessionSecurity security = mock(SessionSecurity.class);
        final ApiAccess access = mock(ApiAccess.class);
        final Models models = mock(Models.class);
        final AtomicBoolean revoked = new AtomicBoolean();
        final AtomicInteger requests = new AtomicInteger();
        final AtomicReference<ApiAccess.Definition> published = new AtomicReference<>();
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final ToolSettings settings;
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
                        "provider_call", "function", new Models.FunctionCall("service_read", "{}"));

        Fixture(boolean enabled, boolean serviceScoped) {
            settings =
                    new ToolSettings(
                            enabled,
                            false,
                            List.of("service_read", "clock_now", "math_calculate"),
                            8,
                            3,
                            20000,
                            8000,
                            24000,
                            "");
            registry = new ToolRegistry(settings, store, null, null, JSON);
            if (serviceScoped)
                registry.registerServiceReadOnly(
                        "service_read",
                        "1",
                        "Read service-owned fixture",
                        object(),
                        object(),
                        (ctx, args) -> {
                            requests.incrementAndGet();
                            return Map.of();
                        });
            else
                registry.register(
                        "service_read",
                        "Native adapter",
                        object(),
                        false,
                        (ctx, args) -> {
                            requests.incrementAndGet();
                            return Map.of();
                        },
                        object());
            published.set(
                    publication(
                            new AgentTaskPolicy.ToolContract(
                                    "service_read", "1", object(), object())));
            when(access.published("session")).thenAnswer(ignored -> published.get());
            when(store.active(run)).thenReturn(true);
            when(store.json(any()))
                    .thenAnswer(
                            call -> {
                                try {
                                    return JSON.writeValueAsString(call.getArgument(0));
                                } catch (Exception ex) {
                                    throw new IllegalStateException(ex);
                                }
                            });
            when(security.identity("session"))
                    .thenAnswer(
                            ignored -> {
                                if (revoked.get()) throw SessionSecurity.denied();
                                return new SessionSecurity.Identity(
                                        "api:client",
                                        "client",
                                        Set.of("tool:service_read"),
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
            engine = new ToolEngine(ledger, store, settings, telemetry, concurrency);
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

        AgentTools tools() {
            return new AgentTools(models, registry, engine, settings, store, telemetry, null, null);
        }

        public void close() {
            meters.close();
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"disabled", "missing", "version", "input", "output", "native-only"})
    void incompatibleWorkerRejectsBeforeAnyModelOrToolRequest(String reason) {
        try (var f = new Fixture(!reason.equals("disabled"), !reason.equals("native-only"))) {
            if (!Set.of("disabled", "native-only").contains(reason)) {
                var input = object();
                var output = object();
                if (reason.equals("input"))
                    ((com.fasterxml.jackson.databind.node.ObjectNode) input)
                            .put("maxProperties", 1);
                if (reason.equals("output"))
                    ((com.fasterxml.jackson.databind.node.ObjectNode) output)
                            .put("maxProperties", 1);
                f.published.set(
                        publication(
                                new AgentTaskPolicy.ToolContract(
                                        reason.equals("missing") ? "missing_read" : "service_read",
                                        reason.equals("version") ? "2" : "1",
                                        input,
                                        output)));
            }
            assertThrows(
                    ToolRegistry.PolicyViolation.class,
                    () -> f.tools().open(f.run, List.of(), "", new ExecutionCancellation()));
            verifyNoInteractions(f.models, f.ledger, f.concurrency);
            assertEquals(0, f.requests.get());
        }
    }

    @Test
    void frozenCatalogCannotSilentlyShrinkBeforeTheNextModelTurn() {
        try (var f = new Fixture(true, true)) {
            var conversation = f.tools().open(f.run, List.of(), "", new ExecutionCancellation());
            f.revoked.set(true);
            assertThrows(DurableStore.ProtocolException.class, conversation::next);
            verifyNoInteractions(f.models);
        }
    }

    @Test
    void revokedCacheIsRejectedBeforeReadingPersistedToolData() {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            f.revoked.set(true);
            assertThrows(DurableStore.ProtocolException.class, () -> f.execute(selected));
            verifyNoInteractions(f.ledger, f.concurrency);
            assertEquals(0, f.requests.get());
        }
    }

    @Test
    void cachedResultIsRecheckedAfterTheLedgerRead() {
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
                                        "call", true, "sensitive_cached_result");
                            });
            assertThrows(DurableStore.ProtocolException.class, () -> f.execute(selected));
            verifyNoInteractions(f.concurrency);
            assertEquals(0, f.requests.get());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"admission", "attempt"})
    void revocationDuringAdmissionOrLedgerAttemptCannotDispatchAnUpstreamRequest(String boundary) {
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
            assertTrue(f.execute(selected).contains("tool_permission_denied"));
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
    void contractDriftAfterAdmissionFailsTheTaskAndReleasesItsPermit() {
        try (var f = new Fixture(true, true)) {
            var selected = f.selected();
            when(f.concurrency.acquire(eq(f.run), anyString(), anyString(), anyLong()))
                    .thenAnswer(
                            ignored -> {
                                f.published.set(
                                        publication(
                                                new AgentTaskPolicy.ToolContract(
                                                        "service_read", "2", object(), object())));
                                return f.permit;
                            });
            assertThrows(ToolRegistry.PolicyViolation.class, () -> f.execute(selected));
            assertEquals(0, f.requests.get());
            verify(f.permit).close();
            verify(f.ledger).finish(eq(f.run), eq("call"), eq("FAILED"), anyString(), anyString());
        }
    }

    @Test
    void deploymentContractsAreImmutableAndContextToolsCannotBeOptedIn() {
        try (var f = new Fixture(true, true)) {
            var definition = f.selected().get("service_read");
            String hash = definition.contractHash();
            ((com.fasterxml.jackson.databind.node.ObjectNode) definition.parameters())
                    .put("additionalProperties", true);
            ((com.fasterxml.jackson.databind.node.ObjectNode)
                            definition.resultValidator().definition())
                    .put("additionalProperties", true);
            assertEquals(hash, definition.contractHash());
            assertEquals(hash, contract(definition).contractHash());
            for (String name :
                    List.of("knowledge_custom", "memory_custom", "sandbox_custom", "mcp_custom"))
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                f.registry.registerServiceReadOnly(
                                        name,
                                        "1",
                                        "forbidden scope",
                                        object(),
                                        object(),
                                        (ctx, args) -> Map.of()));
        }
    }

    @Test
    void adapterCannotMutateTheRegisteredValidatorAfterPublication() throws Exception {
        var settings =
                new ToolSettings(true, false, List.of("copied_read"), 8, 3, 20000, 8000, 24000, "");
        var registry = new ToolRegistry(settings, mock(DurableStore.class), null, null, JSON);
        var input =
                JSON.readTree(
                        "{\"type\":\"object\",\"required\":[\"value\"],\"properties\":{\"value\":{\"type\":\"string\",\"enum\":[\"safe\"]}},\"additionalProperties\":false}");
        var output = object();
        registry.registerServiceReadOnly(
                "copied_read", "1", "Copied contract", input, output, (ctx, args) -> Map.of());
        var definition = registry.snapshot().get("copied_read");
        String hash = definition.contractHash();
        ((com.fasterxml.jackson.databind.node.ArrayNode)
                        input.path("properties").path("value").path("enum"))
                .removeAll()
                .add("unsafe");
        ((com.fasterxml.jackson.databind.node.ObjectNode) output).put("type", "string");
        assertEquals(hash, definition.contractHash());
        assertEquals(
                "safe",
                definition.validator().parse("{\"value\":\"safe\"}").path("value").asText());
        assertThrows(
                IllegalArgumentException.class,
                () -> definition.validator().parse("{\"value\":\"unsafe\"}"));
        assertEquals(object().path("type"), definition.resultValidator().definition().path("type"));
        assertTrue(definition.resultValidator().validate(Map.of(), JSON, 8000).isObject());
    }
}
