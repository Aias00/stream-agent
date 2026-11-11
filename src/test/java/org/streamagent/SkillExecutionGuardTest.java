package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.context.Skills;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ArgumentsValidator;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.*;

import java.util.*;
import java.util.concurrent.CancellationException;

@Tag("skill-policy")
class SkillExecutionGuardTest {
    @Test
    void revokedSkillStopsSubsequentModelAndToolRequests() throws Exception {
        var skills = mock(Skills.class);
        doThrow(new CancellationException("skill revoked")).when(skills).checkActive(anyString());
        var models = mock(Models.class);
        var engine = mock(ToolEngine.class);
        var store = mock(DurableStore.class);
        when(store.active(any())).thenReturn(true);
        var registry = mock(ToolRegistry.class);
        var schema = new ObjectMapper().createObjectNode().put("type", "object");
        var definition =
                new ToolRegistry.Definition(
                        "fixture",
                        "Fixture",
                        schema,
                        false,
                        (context, args) -> Map.of(),
                        new ArgumentsValidator(schema),
                        null);
        when(registry.snapshot(anyString())).thenReturn(Map.of("fixture", definition));
        var settings =
                new ToolSettings(true, false, List.of("fixture"), 8, 3, 20000, 8000, 24000, "");
        var tools = new AgentTools(models, registry, engine, settings, store, null, null, null);
        ReflectionTestUtils.setField(tools, "skills", skills);
        var run =
                new DurableStore.Run(
                        UUID.randomUUID().toString(),
                        "session",
                        "command",
                        "RUNNING",
                        "fixture",
                        null,
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE);
        var conversation =
                tools.open(
                        run,
                        List.of(new Models.Message("user", "fixture")),
                        "",
                        new ExecutionCancellation());
        assertThrows(CancellationException.class, conversation::next);
        assertThrows(
                CancellationException.class,
                () ->
                        conversation.continueWith(
                                "",
                                List.of(
                                        new Models.ToolCall(
                                                "call",
                                                "function",
                                                new Models.FunctionCall("fixture", "{}")))));
        verifyNoInteractions(models, engine);
    }

    @Test
    void toolEngineRechecksSkillAuthorizationBeforeInvokingAnAdapter() throws Exception {
        try (var n = new ToolConcurrencyTest.Nodes("h2", 32, 32, 32)) {
            var effects = new java.util.concurrent.atomic.AtomicInteger();
            var run = n.run("tenant-a");
            var definition =
                    FrameworkExecutionPolicyTest.definition(
                            "fixture",
                            false,
                            (context, args) -> {
                                effects.incrementAndGet();
                                return Map.of("value", true);
                            });
            var engine =
                    new ToolEngine(
                            n.ledger,
                            n.f.store,
                            FrameworkExecutionPolicyTest.settings(false, List.of("fixture"), 8),
                            n.telemetry,
                            n.first);
            var skills = mock(Skills.class);
            doThrow(new CancellationException("skill revoked"))
                    .when(skills)
                    .checkActive(anyString());
            ReflectionTestUtils.setField(engine, "skills", skills);
            assertThrows(
                    CancellationException.class,
                    () ->
                            engine.execute(
                                    run,
                                    FrameworkExecutionPolicyTest.call("fixture", "{}"),
                                    1,
                                    Map.of("fixture", definition),
                                    FrameworkExecutionPolicyTest.deadline(),
                                    ""));
            assertEquals(0, effects.get());
        }
    }
}
