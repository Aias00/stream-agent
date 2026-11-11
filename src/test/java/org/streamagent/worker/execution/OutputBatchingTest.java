package org.streamagent.worker.execution;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.proto.ServerEvent;

import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;
import reactor.test.StepVerifier;
import reactor.test.publisher.TestPublisher;
import reactor.test.scheduler.VirtualTimeScheduler;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

class OutputBatchingTest {
    private static final Duration VERIFY_TIMEOUT = Duration.ofSeconds(3);

    static ServerEvent text(String text) {
        return ServerEvent.newBuilder().setType("text.delta").setText(text).build();
    }

    @Test
    void mergesBurstButNeverCrossesAudioOrCompletion() {
        var audio = ServerEvent.newBuilder().setType("audio.chunk").build();
        var done = ServerEvent.newBuilder().setType("generation.completed").build();
        assertEquals(
                List.of(text("ab"), audio, text("cd"), done),
                OutputBatching.merge(
                        List.of(text("a"), text("b"), audio, text("c"), text("d"), done)));
        assertEquals(
                List.of(text("a".repeat(3000)), text("b".repeat(3000))),
                OutputBatching.merge(List.of(text("a".repeat(3000)), text("b".repeat(3000)))));
    }

    @Test
    void flushesPartialBatchOnCompletionAndPreservesBoundariesUnderDemand() {
        var input = new AtomicInteger();
        var result =
                OutputBatching.apply(
                                Flux.range(0, 35).map(i -> text("x")), m -> input.incrementAndGet())
                        .limitRate(1)
                        .collectList()
                        .block(Duration.ofSeconds(3));
        assertNotNull(result);
        assertEquals(35, input.get());
        assertEquals(
                "x".repeat(35),
                result.stream().map(ServerEvent::getText).reduce("", String::concat));
        assertTrue(result.size() < 35);
    }

    @Test
    void firstEventIsImmediateAndFollowingFragmentsWaitOnlyForTheBatchTimer() {
        var source = TestPublisher.<ServerEvent>create();
        var input = new AtomicInteger();
        StepVerifier.withVirtualTime(
                        () -> OutputBatching.apply(source.flux(), m -> input.incrementAndGet()))
                .expectSubscription()
                .then(() -> source.next(text("first")))
                .expectNext(text("first"))
                .then(() -> source.next(text("a"), text("b")))
                .expectNoEvent(Duration.ofMillis(24))
                .thenAwait(Duration.ofMillis(1))
                .expectNext(text("ab"))
                .then(source::complete)
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        assertEquals(3, input.get());
    }

    @Test
    void initialControlEventIsAlsoImmediateAndFollowingTextKeepsItsPosition() {
        var source = TestPublisher.<ServerEvent>create();
        var control = ServerEvent.newBuilder().setType("generation.started").build();
        StepVerifier.withVirtualTime(() -> OutputBatching.apply(source.flux(), m -> {}))
                .expectSubscription()
                .then(() -> source.next(control))
                .expectNext(control)
                .then(() -> source.next(text("a"), text("b")))
                .expectNoEvent(Duration.ofMillis(24))
                .thenAwait(Duration.ofMillis(1))
                .expectNext(text("ab"))
                .then(source::complete)
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
    }

    @Test
    void eachSubscriptionGetsItsOwnImmediateFirstEventAndSubscribesUpstreamOnce() {
        var subscriptions = new AtomicInteger();
        var input = new AtomicInteger();
        var source =
                Flux.defer(
                        () -> {
                            subscriptions.incrementAndGet();
                            return Flux.just(text("first")).concatWith(Flux.never());
                        });
        var output = OutputBatching.apply(source, m -> input.incrementAndGet());
        for (int i = 0; i < 2; i++)
            StepVerifier.withVirtualTime(() -> output)
                    .expectSubscription()
                    .expectNext(text("first"))
                    .thenCancel()
                    .verify(VERIFY_TIMEOUT);
        assertEquals(2, subscriptions.get());
        assertEquals(2, input.get());
    }

    @Test
    void noDemandDoesNotDeliverTheFirstEventAndSlowConsumersKeepUpstreamBounded() {
        var requested = new AtomicLong();
        var produced = new AtomicInteger();
        var received = new ArrayList<ServerEvent>();
        var subscriber =
                new BaseSubscriber<ServerEvent>() {
                    @Override
                    protected void hookOnSubscribe(org.reactivestreams.Subscription subscription) {}

                    @Override
                    protected void hookOnNext(ServerEvent event) {
                        received.add(event);
                    }
                };
        var clock = VirtualTimeScheduler.create();
        VirtualTimeScheduler.set(clock);
        try {
            OutputBatching.apply(
                            Flux.range(0, 1000000)
                                    .map(i -> text("x"))
                                    .doOnRequest(requested::addAndGet)
                                    .doOnNext(event -> produced.incrementAndGet()),
                            m -> {})
                    .subscribe(subscriber);
            assertTrue(received.isEmpty());
            assertTrue(produced.get() <= 1);
            subscriber.request(1);
            assertEquals(List.of(text("x")), received);
            clock.advanceTimeBy(Duration.ofSeconds(1));
            assertEquals(1, received.size());
            assertTrue(
                    requested.get() <= 66, "Tail prefetch must stay bounded while demand is zero");
            int paused = produced.get();
            clock.advanceTimeBy(Duration.ofSeconds(1));
            assertEquals(paused, produced.get());
            subscriber.request(1);
            assertEquals(2, received.size());
            assertTrue(received.getLast().getText().length() <= 16);
            subscriber.cancel();
            int stopped = produced.get();
            clock.advanceTimeBy(Duration.ofSeconds(1));
            assertEquals(stopped, produced.get());
        } finally {
            subscriber.cancel();
            VirtualTimeScheduler.reset();
            clock.dispose();
        }
    }

    @Test
    void firstEventDoesNotWeakenAudioControlAndCharacterBoundaries() {
        var audio = ServerEvent.newBuilder().setType("audio.chunk").build();
        var done = ServerEvent.newBuilder().setType("generation.completed").build();
        var large = text("a".repeat(3000));
        var other = text("b".repeat(3000));
        StepVerifier.create(
                        OutputBatching.apply(
                                Flux.just(
                                        text("first"),
                                        large,
                                        other,
                                        audio,
                                        text("c"),
                                        text("d"),
                                        done),
                                m -> {}),
                        1)
                .expectNext(text("first"))
                .thenRequest(1)
                .expectNext(large)
                .thenRequest(1)
                .expectNext(other)
                .thenRequest(1)
                .expectNext(audio)
                .thenRequest(1)
                .expectNext(text("cd"))
                .thenRequest(1)
                .expectNext(done)
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
    }

    @Test
    void cancellationKeepsTheDeliveredFirstEventAndStopsThePendingTail() {
        var source = TestPublisher.<ServerEvent>create();
        var cancellations = new AtomicInteger();
        var delivered = new ArrayList<ServerEvent>();
        StepVerifier.withVirtualTime(
                        () ->
                                OutputBatching.apply(
                                                source.flux()
                                                        .doOnCancel(cancellations::incrementAndGet),
                                                m -> {})
                                        .doOnNext(delivered::add))
                .expectSubscription()
                .then(() -> source.next(text("first")))
                .expectNext(text("first"))
                .then(() -> source.next(text("pending")))
                .thenCancel()
                .verify(VERIFY_TIMEOUT);
        assertEquals(List.of(text("first")), delivered);
        assertEquals(1, cancellations.get());
        source.assertCancelled();
    }

    @Test
    void errorFlushesAlreadyReceivedTailThenPropagatesTheOriginalFailure() {
        var source = TestPublisher.<ServerEvent>create();
        var failure = new IllegalStateException("upstream failed");
        StepVerifier.withVirtualTime(() -> OutputBatching.apply(source.flux(), m -> {}))
                .expectSubscription()
                .then(() -> source.next(text("first")))
                .expectNext(text("first"))
                // Fair bufferTimeout drains already received data on error, without
                // waiting for the timer. Preserve that existing preview-before-failure order.
                .then(() -> source.next(text("pending")))
                .then(() -> source.error(failure))
                .expectNext(text("pending"))
                .expectErrorSatisfies(error -> assertSame(failure, error))
                .verify(VERIFY_TIMEOUT);
    }

    @Test
    void emptyAndInitiallyFailedSourcesRetainTheirTerminalSignals() {
        StepVerifier.create(OutputBatching.apply(Flux.empty(), m -> fail("No text was emitted")))
                .expectComplete()
                .verify(VERIFY_TIMEOUT);
        var failure = new IllegalStateException("failed before first output");
        StepVerifier.create(
                        OutputBatching.apply(Flux.error(failure), m -> fail("No text was emitted")))
                .expectErrorSatisfies(error -> assertSame(failure, error))
                .verify(VERIFY_TIMEOUT);
    }
}
