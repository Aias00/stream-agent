package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.Models;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Shared processors must preserve per-run config, stream counters and cancellation when calls
 * overlap.
 */
class ProcessorConcurrencyTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private final ExecutionProcessors registry =
            new ExecutionProcessors(List.of(), ExecutionProcessors.DEFAULT_ALLOWED);

    private static ExecutionContext context(String id) {
        return new ExecutionContext(
                id,
                "session-" + id,
                1,
                "",
                new ExecutionCancellation(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(15),
                () -> {});
    }

    private static ProcessorPlan plan(String marker, int limit) {
        return new ProcessorPlan(
                List.of(
                        new ProcessorPlan.Binding(
                                ProcessorPlan.Kind.CONTEXT,
                                "context.static",
                                "1",
                                JSON.valueToTree(Map.of("text", marker))),
                        new ProcessorPlan.Binding(
                                ProcessorPlan.Kind.MODEL,
                                "model.output-limit",
                                "1",
                                JSON.valueToTree(Map.of("max_characters", limit)))));
    }

    private static void await(CountDownLatch latch) throws InterruptedException {
        assertTrue(
                latch.await(10, TimeUnit.SECONDS),
                "overlapping processor work did not reach its gate");
    }

    @Test
    void overlappingRunsKeepContributionsOutputCountersAndCancellationIndependent()
            throws Exception {
        int total = 16;
        var ready = new CountDownLatch(total);
        var release = new CountDownLatch(1);
        var subscribed = new CountDownLatch(total);
        var streamRelease = reactor.core.publisher.Sinks.<Void>empty();
        var active = new AtomicInteger();
        var peak = new AtomicInteger();
        var cancelled = new ConcurrentHashMap<String, AtomicInteger>();
        try (var workers = Executors.newFixedThreadPool(total)) {
            var futures = new ArrayList<Future<?>>();
            try {
                for (int i = 0; i < total; i++) {
                    final int index = i;
                    String marker = "isolated-" + i + "|";
                    futures.add(
                            workers.submit(
                                    () -> {
                                        assertNull(ExecutionProcessors.current());
                                        var context = context(marker);
                                        try (var scope =
                                                registry.open(
                                                        context,
                                                        plan(marker, marker.length() * 2))) {
                                            assertSame(scope, ExecutionProcessors.current());
                                            ready.countDown();
                                            await(release);
                                            assertEquals(
                                                    List.of(marker),
                                                    scope.contribute().stream()
                                                            .map(
                                                                    ExecutionProcessors.Contribution
                                                                            ::content)
                                                            .toList());
                                            var cancellation = new AtomicInteger();
                                            cancelled.put(marker, cancellation);
                                            var source =
                                                    Flux.defer(
                                                            () -> {
                                                                peak.accumulateAndGet(
                                                                        active.incrementAndGet(),
                                                                        Math::max);
                                                                subscribed.countDown();
                                                                int chunks = index % 4 == 0 ? 3 : 2;
                                                                return streamRelease
                                                                        .asMono()
                                                                        .thenMany(
                                                                                Flux.range(
                                                                                                0,
                                                                                                chunks)
                                                                                        .map(
                                                                                                n ->
                                                                                                        new Models
                                                                                                                .ChatChunk(
                                                                                                                marker,
                                                                                                                List
                                                                                                                        .of())))
                                                                        .doOnCancel(
                                                                                cancellation
                                                                                        ::incrementAndGet)
                                                                        .doFinally(
                                                                                signal ->
                                                                                        active
                                                                                                .decrementAndGet());
                                                            });
                                            var stream = scope.model(source);
                                            if (index % 4 == 0) {
                                                var seen = new CopyOnWriteArrayList<String>();
                                                var rejected =
                                                        assertThrows(
                                                                ExecutionProcessors.Rejected.class,
                                                                () ->
                                                                        stream.doOnNext(
                                                                                        chunk ->
                                                                                                seen
                                                                                                        .add(
                                                                                                                chunk
                                                                                                                        .content()))
                                                                                .collectList()
                                                                                .block(
                                                                                        Duration
                                                                                                .ofSeconds(
                                                                                                        10)));
                                                assertEquals(
                                                        "processor_model_output_limit",
                                                        rejected.getMessage());
                                                assertEquals(List.of(marker, marker), seen);
                                            } else {
                                                var result =
                                                        (index % 4 == 1 ? stream.take(1) : stream)
                                                                .map(Models.ChatChunk::content)
                                                                .collectList()
                                                                .block(Duration.ofSeconds(10));
                                                assertEquals(
                                                        Collections.nCopies(
                                                                index % 4 == 1 ? 1 : 2, marker),
                                                        result);
                                            }
                                        } finally {
                                            assertNull(ExecutionProcessors.current());
                                        }
                                        return null;
                                    }));
                }
                await(ready);
                release.countDown();
                await(subscribed);
                assertEquals(total, peak.get());
                streamRelease.tryEmitEmpty();
                for (var future : futures) future.get(15, TimeUnit.SECONDS);
                for (int i = 0; i < total; i++)
                    if (i % 4 == 1) assertEquals(1, cancelled.get("isolated-" + i + "|").get());
            } finally {
                release.countDown();
                streamRelease.tryEmitEmpty();
            }
        }
    }

    @Test
    void foreignThreadCannotReuseScopeAndFailureDoesNotLeakIntoNextRunOnSameWorker()
            throws Exception {
        try (var worker = Executors.newSingleThreadExecutor();
                var foreign = Executors.newSingleThreadExecutor()) {
            worker.submit(
                            () -> {
                                assertNull(ExecutionProcessors.current());
                                try (var scope =
                                        registry.open(context("failed"), plan("first", 1))) {
                                    foreign.submit(
                                                    () -> {
                                                        assertNull(ExecutionProcessors.current());
                                                        assertThrows(
                                                                IllegalStateException.class,
                                                                scope::contribute);
                                                        assertThrows(
                                                                IllegalStateException.class,
                                                                scope::close);
                                                    })
                                            .get(5, TimeUnit.SECONDS);
                                    assertSame(scope, ExecutionProcessors.current());
                                    assertThrows(
                                            ExecutionProcessors.Rejected.class,
                                            () ->
                                                    scope.model(
                                                                    Flux.just(
                                                                            new Models.ChatChunk(
                                                                                    "too long",
                                                                                    List.of())))
                                                            .blockLast(Duration.ofSeconds(5)));
                                } finally {
                                    assertNull(ExecutionProcessors.current());
                                }
                                return null;
                            })
                    .get(10, TimeUnit.SECONDS);
            worker.submit(
                            () -> {
                                assertNull(ExecutionProcessors.current());
                                try (var scope =
                                        registry.open(context("next"), plan("second", 20))) {
                                    assertEquals("next", scope.context().runId());
                                    assertEquals("second", scope.contribute().getFirst().content());
                                    assertEquals(
                                            "second",
                                            Objects.requireNonNull(
                                                            scope.model(
                                                                            Flux.just(
                                                                                    new Models
                                                                                            .ChatChunk(
                                                                                            "second",
                                                                                            List
                                                                                                    .of())))
                                                                    .blockLast(
                                                                            Duration.ofSeconds(5)))
                                                    .content());
                                }
                                assertNull(ExecutionProcessors.current());
                            })
                    .get(10, TimeUnit.SECONDS);
        }
    }
}
