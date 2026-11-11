package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.execution.ExecutionCancellation;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Flux;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class FinalAnswerRecoveryTest {
    static Models.ChatChunk chunk(String s) {
        return new Models.ChatChunk(s, List.of());
    }

    @Test
    void correctionIsPreparedOnlyOnOwningWorkerAndOnlyOnce() {
        Thread owner = Thread.currentThread();
        var requests = new AtomicInteger();
        var engine = mock(ToolEngine.class);
        var models = mock(Models.class);
        when(models.inputFits(anyList(), anyList())).thenReturn(true);
        when(models.finalAnswer(anyList(), anyList()))
                .thenAnswer(
                        i -> {
                            assertSame(
                                    owner,
                                    Thread.currentThread(),
                                    "route and budget must resolve on Worker");
                            int call = requests.incrementAndGet();
                            if (call == 1) assertFalse(((List<?>) i.getArgument(1)).isEmpty());
                            if (call == 2)
                                assertTrue(
                                        ((List<?>) i.getArgument(1)).isEmpty(),
                                        "correction must remove tool definitions");
                            return Flux.just(
                                            chunk(
                                                    call == 1
                                                            ? "<tool_calls:x>"
                                                            : "{\"answer\":\"incomplete\"}"))
                                    .subscribeOn(reactor.core.scheduler.Schedulers.parallel());
                        });
        var store = mock(DurableStore.class);
        var run =
                new DurableStore.Run(
                        "run",
                        "session",
                        "command",
                        "RUNNING",
                        "text",
                        null,
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE);
        when(store.active(run)).thenReturn(true);
        when(store.json(any())).thenReturn("[]");
        var registry = mock(ToolRegistry.class);
        var definition = mock(ToolRegistry.Definition.class);
        when(definition.spec())
                .thenReturn(
                        new Models.ToolSpec(
                                "function",
                                new Models.FunctionSpec(
                                        "clock_now",
                                        "clock",
                                        new com.fasterxml.jackson.databind.ObjectMapper()
                                                .createObjectNode()
                                                .put("type", "object"))));
        when(registry.snapshot("session")).thenReturn(Map.of("clock_now", definition));
        var telemetry = mock(ExecutionTelemetry.class);
        when(telemetry.detached(anyString(), anyString(), anyMap()))
                .thenReturn(mock(ExecutionTelemetry.Scope.class));
        var settings = new ToolSettings(true, false, List.of(), 8, 3, 20000, 8000, 24000, "");
        var conversation =
                new AgentTools(models, registry, engine, settings, store, telemetry, null, null)
                        .open(
                                run,
                                List.of(new Models.Message("user", "review")),
                                "",
                                new ExecutionCancellation());
        ReflectionTestUtils.setField(conversation, "finalizing", true);
        RuntimeException failure =
                assertThrows(RuntimeException.class, () -> conversation.next().blockLast());
        assertEquals(1, requests.get(), "response callback must not issue correction");
        assertTrue(conversation.recoverFinalAnswer(failure));
        assertFalse(conversation.recoverFinalAnswer(failure));
        assertEquals("{\"answer\":\"incomplete\"}", conversation.retryNext().blockLast().content());
        assertEquals(2, requests.get());
        verifyNoInteractions(engine);
    }

    @Test
    void markupIsRejectedBeforeAnyTextIsDelivered() {
        var received = new AtomicInteger();
        assertThrows(
                IllegalStateException.class,
                () ->
                        FinalAnswerRecovery.checked(
                                        () -> Flux.just(chunk("partial"), chunk("<tool_call:x>")))
                                .doOnNext(c -> received.incrementAndGet())
                                .blockLast());
        assertEquals(0, received.get());
    }

    @Test
    void unrelatedFailureIsNotEligible() {
        assertFalse(FinalAnswerRecovery.isMarkupFailure(new IllegalArgumentException("upstream")));
    }

    @Test
    void validAnswerPasses() {
        assertEquals(
                "done",
                FinalAnswerRecovery.checked(() -> Flux.just(chunk("done"))).blockLast().content());
    }
}
