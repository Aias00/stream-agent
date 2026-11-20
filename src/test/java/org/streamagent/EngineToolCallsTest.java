package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class EngineToolCallsTest {
    ExecutionContext context() {
        return new ExecutionContext(
                "run",
                "session",
                1,
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(5),
                () -> {});
    }

    Map<String, EngineToolCalls.Definition> definitions() {
        return Map.of(
                "resource_read",
                new EngineToolCalls.Definition(
                        "Read", new ObjectMapper().createObjectNode().put("type", "object")));
    }

    @Test
    void transportOnlyQueuesAndWorkerExecutesExactlyOnce() {
        var count = new AtomicInteger();
        try (var calls =
                new EngineToolCalls(
                        definitions(),
                        context(),
                        r -> {
                            count.incrementAndGet();
                            return "result";
                        })) {
            var events = new ArrayList<EngineEvent>();
            calls.events().subscribe(events::add);
            var reply = calls.request("external-id", "resource_read", "{}");
            assertEquals(0, count.get());
            assertFalse(reply.isDone());
            assertSame(reply, calls.request("external-id", "resource_read", "{}"));
            var event = (EngineEvent.ToolRequested) events.getFirst();
            assertEquals(1, event.ordinal());
            calls.execute(event);
            calls.execute(event);
            assertEquals("result", reply.join());
            assertEquals(1, count.get());
            assertFalse(event.toString().contains("{}"));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> calls.request("external-id", "resource_read", "{\"path\":\"other\"}"));
            assertThrows(
                    IllegalArgumentException.class, () -> calls.request("other", "bash", "{}"));
        }
    }

    @Test
    void closingCancelsPendingCallsAndForeignRequestsCannotExecute() {
        var calls = new EngineToolCalls(definitions(), context(), r -> "result");
        var reply = calls.request("id", "resource_read", "{}");
        assertThrows(
                CancellationException.class,
                () ->
                        calls.execute(
                                new EngineEvent.ToolRequested(
                                        "id",
                                        "resource_read",
                                        "{}",
                                        1,
                                        new CompletableFuture<>())));
        calls.close();
        assertTrue(reply.isCancelled());
        assertThrows(
                IllegalArgumentException.class, () -> calls.request("new", "resource_read", "{}"));
    }

    @Test
    void schemasAreCopiedAndQueueIsBounded() {
        try (var calls = new EngineToolCalls(definitions(), context(), r -> "result")) {
            ((com.fasterxml.jackson.databind.node.ObjectNode)
                            calls.definitions().get("resource_read").parameters())
                    .put("unsafe", true);
            assertFalse(calls.definitions().get("resource_read").parameters().has("unsafe"));
            for (int i = 0; i < 32; i++) calls.request("id" + i, "resource_read", "{}");
            assertTrue(calls.request("overflow", "resource_read", "{}").isCompletedExceptionally());
        }
    }
}
