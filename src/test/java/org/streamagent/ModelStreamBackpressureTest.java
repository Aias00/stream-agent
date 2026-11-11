package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.*;
import org.streamagent.proto.ServerEvent;
import org.streamagent.worker.execution.OutputBatching;
import org.streamagent.worker.model.*;

import reactor.core.publisher.*;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class ModelStreamBackpressureTest {
    @Test
    void firstTextCrossesThePipelineBeforeTheBatchWindowElapses() {
        StepVerifier.withVirtualTime(
                        () ->
                                OutputBatching.apply(
                                        new ModelPipeline(mock(Models.class))
                                                .output(
                                                        Flux.concat(
                                                                Flux.just("first"), Flux.never()),
                                                        (step, state) -> {}),
                                        ignored -> {}),
                        1)
                .expectSubscription()
                .thenAwait(Duration.ofNanos(1))
                .expectNextMatches(
                        event ->
                                event.getType().equals("text.delta")
                                        && event.getText().equals("first"))
                .thenCancel()
                .verify(Duration.ofSeconds(3));
    }

    @Test
    void slowConsumerBoundsDecodedHttpEventsAndCancellationClosesTheUpstreamResponse()
            throws Exception {
        byte[] frame =
                "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n"
                        .getBytes(StandardCharsets.UTF_8);
        var cancelled = new CountDownLatch(1);
        var received = new AtomicInteger();
        var decoded = new AtomicInteger();
        var first = new CountDownLatch(1);
        var body =
                Flux.interval(Duration.ofMillis(1))
                        .take(10000)
                        .map(ignored -> frame)
                        .doOnCancel(cancelled::countDown);
        try (var upstream = new CompatibleSseBudgetTest.Upstream(body)) {
            var model = new CompatibleModels(upstream.settings(262144), new ObjectMapper());
            var output =
                    OutputBatching.apply(
                            new ModelPipeline(model)
                                    .output(
                                            model.chat(
                                                            List.of(
                                                                    new Models.Message(
                                                                            "user", "fixture")))
                                                    .doOnNext(ignored -> decoded.incrementAndGet()),
                                            (step, state) -> {}),
                            ignored -> {});
            var subscriber =
                    new BaseSubscriber<ServerEvent>() {
                        @Override
                        protected void hookOnSubscribe(
                                org.reactivestreams.Subscription subscription) {
                            request(1);
                        }

                        @Override
                        protected void hookOnNext(ServerEvent event) {
                            received.incrementAndGet();
                            first.countDown();
                        }
                    };
            try {
                output.subscribe(subscriber);
                assertTrue(first.await(3, TimeUnit.SECONDS));
                Thread.sleep(300);
                assertEquals(1, received.get(), "no extra downstream demand was granted");
                assertTrue(
                        decoded.get() >= 1 && decoded.get() <= 128,
                        "application decoding must stay within finite operator prefetch, not"
                                + " consume the whole response");
                subscriber.cancel();
                assertTrue(
                        cancelled.await(2, TimeUnit.SECONDS),
                        "cancelling the bounded consumer must cancel its HTTP subscription");
                int stopped = decoded.get();
                Thread.sleep(50);
                assertEquals(stopped, decoded.get());
                assertEquals(1, received.get());
            } finally {
                subscriber.cancel();
            }
        }
    }
}
