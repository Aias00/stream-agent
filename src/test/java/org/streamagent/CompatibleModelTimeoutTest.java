package org.streamagent;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.core.io.buffer.DefaultDataBufferFactory;
import org.springframework.http.*;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.web.reactive.function.client.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.model.ExecutionSelection.ExecutionProfile;
import org.streamagent.worker.model.CompatibleModels;

import reactor.core.publisher.*;
import reactor.test.StepVerifier;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.TimeoutException;
import java.util.function.Supplier;

class CompatibleModelTimeoutTest {
    static final ObjectMapper JSON = new ObjectMapper();
    static final String ROLE = "data: {\"choices\":[{\"delta\":{\"role\":\"assistant\"}}]}\n\n";
    static final String ANSWER =
            "data: {\"choices\":[{\"delta\":{\"content\":\"answer\"}}]}\n\ndata: [DONE]\n\n";
    static final Duration VERIFY = Duration.ofSeconds(5);

    static ExecutionProfile profile(int first, int idle) {
        return new ExecutionProfile(
                "timeout", 1, "Timeout", true, 120, 90, first, idle, 16000, 2048, 64000);
    }

    static CompatibleModels upstream(Supplier<Flux<String>> body) {
        var settings = new ModelSettings();
        settings.setChatModel("timeout-fixture");
        var model = new CompatibleModels(settings, JSON);
        // Keep WebClient's real SSE decoder, but control transport bytes and
        // virtual time without a real socket or a 15+ second wall-clock sleep.
        var client =
                WebClient.builder()
                        .exchangeFunction(
                                request ->
                                        Mono.fromSupplier(
                                                () ->
                                                        ClientResponse.create(HttpStatus.OK)
                                                                .header(
                                                                        HttpHeaders.CONTENT_TYPE,
                                                                        MediaType
                                                                                .TEXT_EVENT_STREAM_VALUE)
                                                                .body(
                                                                        body.get()
                                                                                .map(
                                                                                        frame ->
                                                                                                DefaultDataBufferFactory
                                                                                                        .sharedInstance
                                                                                                        .wrap(
                                                                                                                frame
                                                                                                                        .getBytes(
                                                                                                                                StandardCharsets
                                                                                                                                        .UTF_8))))
                                                                .build()))
                        .build();
        ReflectionTestUtils.setField(
                ReflectionTestUtils.getField(model, "transport"), "http", client);
        return model;
    }

    static Flux<String> chat(CompatibleModels model, ExecutionProfile profile, boolean tools) {
        var specs =
                tools
                        ? List.of(
                                new Models.ToolSpec(
                                        "function",
                                        new Models.FunctionSpec(
                                                "lookup",
                                                "Lookup",
                                                JSON.createObjectNode().put("type", "object"))))
                        : List.<Models.ToolSpec>of();
        if (profile != null) ExecutionSelection.enter(new ExecutionSelection(null, profile));
        try {
            return model.chat(List.of(new Models.Message("user", "hello")), specs)
                    .map(Models.ChatChunk::content);
        } finally {
            ExecutionSelection.clear();
        }
    }

    @Test
    void configuredFirstResponseCanExceedFifteenSecondsAndDifferFromIdle() {
        var model = upstream(() -> Mono.delay(Duration.ofSeconds(20)).thenMany(Flux.just(ANSWER)));
        StepVerifier.withVirtualTime(() -> chat(model, profile(40, 2), false))
                .thenAwait(Duration.ofSeconds(20))
                .expectNext("answer")
                .expectComplete()
                .verify(VERIFY);
    }

    @Test
    void configuredIdleCanExceedFifteenSecondsAfterTheFirstFrame() {
        var model =
                upstream(
                        () ->
                                Flux.concat(
                                        Flux.just(ROLE),
                                        Mono.delay(Duration.ofSeconds(20))
                                                .thenMany(Flux.just(ANSWER))));
        StepVerifier.withVirtualTime(() -> chat(model, profile(2, 40), false))
                .thenAwait(Duration.ofSeconds(20))
                .expectNext("answer")
                .expectComplete()
                .verify(VERIFY);
    }

    @Test
    void aCommentIsAFirstResponseEvenBeforeTextArrives() {
        var model =
                upstream(
                        () ->
                                Flux.concat(
                                        Flux.just(": heartbeat\n\n"),
                                        Mono.delay(Duration.ofSeconds(3))
                                                .thenMany(Flux.just(ANSWER))));
        StepVerifier.withVirtualTime(() -> chat(model, profile(1, 5), false))
                .thenAwait(Duration.ofSeconds(3))
                .expectNext("answer")
                .expectComplete()
                .verify(VERIFY);
    }

    @Test
    void responseHeadersAndAnIncompleteFrameDoNotSatisfyFirstResponse() {
        var model = upstream(() -> Flux.concat(Flux.just("data: {\"choices\":"), Flux.never()));
        StepVerifier.withVirtualTime(() -> chat(model, profile(3, 40), false))
                .thenAwait(Duration.ofSeconds(3))
                .expectError(TimeoutException.class)
                .verify(VERIFY);
    }

    @Test
    void afterTheFirstFrameTheIndependentIdleBudgetApplies() {
        var model = upstream(() -> Flux.concat(Flux.just(ROLE), Flux.never()));
        StepVerifier.withVirtualTime(() -> chat(model, profile(40, 4), false))
                .thenAwait(Duration.ofSeconds(4))
                .expectError(TimeoutException.class)
                .verify(VERIFY);
    }

    @Test
    void unprofiledTextAndToolRequestsUseTheSixtySecondFirstResponseDefault() {
        for (boolean tools : List.of(false, true)) {
            var model = upstream(Flux::never);
            StepVerifier.withVirtualTime(() -> chat(model, null, tools))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofSeconds(59))
                    .thenAwait(Duration.ofSeconds(1))
                    .expectError(TimeoutException.class)
                    .verify(VERIFY);
        }
    }

    @Test
    void unprofiledTextAndToolRequestsUseTheSixtySecondIdleDefault() {
        for (boolean tools : List.of(false, true)) {
            var model = upstream(() -> Flux.concat(Flux.just(ROLE), Flux.never()));
            StepVerifier.withVirtualTime(() -> chat(model, null, tools))
                    .expectSubscription()
                    .expectNoEvent(Duration.ofSeconds(59))
                    .thenAwait(Duration.ofSeconds(1))
                    .expectError(TimeoutException.class)
                    .verify(VERIFY);
        }
    }

    @Test
    void aHealthyBufferedSseResponseSurvivesDownstreamBackpressureBeyondIdle() {
        String frame = "data: {\"choices\":[{\"delta\":{\"content\":\"x\"}}]}\n\n";
        var model =
                upstream(
                        () ->
                                Flux.concat(
                                        Flux.range(0, 100).map(ignored -> frame),
                                        Flux.just("data: [DONE]\n\n")));
        StepVerifier.withVirtualTime(
                        () -> chat(model, profile(5, 2), false),
                        reactor.test.scheduler.VirtualTimeScheduler::create,
                        1)
                .expectNext("x")
                .thenAwait(Duration.ofSeconds(20))
                .thenRequest(100)
                .expectNextCount(99)
                .expectComplete()
                .verify(VERIFY);
    }

    @Test
    void firstResponseClockWaitsForTheFirstRequest() {
        var model = upstream(Flux::never);
        StepVerifier.withVirtualTime(
                        () -> chat(model, profile(3, 2), false),
                        reactor.test.scheduler.VirtualTimeScheduler::create,
                        0)
                .thenAwait(Duration.ofSeconds(20))
                .thenRequest(1)
                .thenAwait(Duration.ofSeconds(3))
                .expectError(TimeoutException.class)
                .verify(VERIFY);
    }
}
