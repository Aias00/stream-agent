package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.engine.WorkerEngineTools;
import org.streamagent.worker.tools.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;

class WorkerEngineToolsTest {
    @Test
    void frozenReadCallsUseExistingToolEngineAndOpaqueIdsAreNormalized() {
        var registry = mock(ToolRegistry.class);
        var engine = mock(ToolEngine.class);
        var definition = mock(ToolRegistry.Definition.class);
        when(definition.description()).thenReturn("Read");
        when(definition.parameters())
                .thenReturn(new ObjectMapper().createObjectNode().put("type", "object"));
        when(registry.snapshot("session")).thenReturn(Map.of("resource_read", definition));
        var run =
                new DurableStore.Run(
                        "run",
                        "session",
                        "command",
                        "RUNNING",
                        "",
                        null,
                        "",
                        1,
                        "owner",
                        System.currentTimeMillis() + 60000);
        var context =
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "trace",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                        () -> {});
        when(engine.execute(eq(run), any(), eq(1), anyMap(), anyLong(), eq("trace")))
                .thenReturn("EVIDENCE");
        try (var calls =
                new WorkerEngineTools(registry, engine)
                        .open(run, Set.of("resource_read"), context)) {
            var event = new AtomicReference<EngineEvent.ToolRequested>();
            calls.events().subscribe(e -> event.set((EngineEvent.ToolRequested) e));
            var result = calls.request("call:opaque|from-provider", "resource_read", "{}");
            verifyNoInteractions(engine);
            calls.execute(event.get());
            assertEquals("EVIDENCE", result.join());
            var capture = org.mockito.ArgumentCaptor.forClass(Models.ToolCall.class);
            verify(engine)
                    .execute(
                            eq(run),
                            capture.capture(),
                            eq(1),
                            anyMap(),
                            eq(context.deadlineNanos()),
                            eq("trace"));
            assertTrue(capture.getValue().id().matches("[0-9a-f-]{36}"));
            assertEquals("resource_read", capture.getValue().function().name());
        }
        when(definition.writes()).thenReturn(true);
        var foreign =
                new ExecutionContext(
                        "other-run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        context.deadlineNanos(),
                        () -> {});
        assertThrows(
                CancellationException.class,
                () ->
                        new WorkerEngineTools(registry, engine)
                                .open(run, Set.of("resource_read"), foreign));
        assertThrows(
                ExecutionCapabilities.Unavailable.class,
                () ->
                        new WorkerEngineTools(registry, engine)
                                .open(run, Set.of("resource_read"), context));
        assertThrows(
                ExecutionCapabilities.Unavailable.class,
                () -> new WorkerEngineTools(registry, engine).open(run, Set.of("bash"), context));
    }
}
