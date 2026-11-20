package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.execution.*;
import org.streamagent.worker.execution.ExternalEngineExecutor;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class ExternalEngineExecutorTest {
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void piErrorSettlementRejectsEarlierAnswerButRetryCanRecover(boolean recover) throws Exception {
        var json = new com.fasterxml.jackson.databind.ObjectMapper();
        var records = new ArrayList<com.fasterxml.jackson.databind.JsonNode>();
        records.add(json.readTree("""
                {"type":"response","id":"prompt","command":"prompt","success":true,
                 "data":{"disposition":"started"}}
                """));
        String success = """
                {"type":"message_end","message":{"role":"assistant","stopReason":"stop",
                 "content":[{"type":"text","text":"authoritative"}],"usage":{"input":12,"output":3}}}
                """;
        if (!recover) records.add(json.readTree(success));
        records.add(json.readTree("""
                {"type":"message_end","message":{"role":"assistant","stopReason":"error",
                 "content":[{"type":"text","text":"partial"}],"errorMessage":"synthetic private error"}}
                """));
        records.add(json.readTree("{\"type\":\"agent_end\"}"));
        if (recover) {
            records.add(json.readTree("{\"type\":\"auto_retry_start\",\"attempt\":1}"));
            records.add(json.readTree(success));
        }
        records.add(json.readTree("{\"type\":\"agent_settled\",\"aborted\":false}"));
        var protocol = new org.streamagent.worker.engine.PiRpcProtocol();
        var engine = new Engine(Flux.fromIterable(records).concatMapIterable(protocol::accept));
        var observed = new ArrayList<EngineEvent>();
        var executor = new ExternalEngineExecutor(4, 10);
        var context = context(new ExecutionCancellation(), 2000, () -> {});
        var spec = new ExecutionEngine.StartSpec(REF, null, List.of(), Set.of());
        if (recover)
            assertEquals("authoritative", executor.execute(engine, spec, context, ignored -> {}, observed::add));
        else
            assertEquals(EngineEvent.Code.PROTOCOL, assertThrows(EngineEvent.Failure.class,
                    () -> executor.execute(engine, spec, context, ignored -> {}, observed::add)).code());
        var completed = observed.stream().filter(EngineEvent.ModelCompleted.class::isInstance)
                .map(EngineEvent.ModelCompleted.class::cast).toList();
        assertEquals(2, completed.size());
        assertEquals(List.of(1, 2), completed.stream().map(EngineEvent.ModelCompleted::attempt).toList());
        var errored = completed.get(recover ? 0 : 1);
        assertNull(errored.input(), "missing provider usage must remain unknown");
        assertNull(errored.output());
        assertEquals(List.of(recover ? "SUCCESS" : "PROTOCOL"), engine.captures);
        assertEquals(recover ? ExecutionEngine.CancelStage.CLOSE_INPUT : ExecutionEngine.CancelStage.ABORT,
                engine.stops.getFirst());
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void piExecutorDiagnosticSeparatesMissingAnswerFromUnmatchedAccounting(boolean accounting) {
        var logger =
                (ch.qos.logback.classic.Logger)
                        org.slf4j.LoggerFactory.getLogger(ExternalEngineExecutor.class);
        var appender =
                new ch.qos.logback.core.read.ListAppender<
                        ch.qos.logback.classic.spi.ILoggingEvent>();
        appender.start();
        logger.addAppender(appender);
        try {
            var e =
                    new Engine(
                            accounting
                                    ? Flux.just(
                                            new EngineEvent.ModelCompleted(
                                                    1, "chat", null, null, null, null))
                                    : Flux.just(new EngineEvent.Settled(false)));
            assertEquals(
                    EngineEvent.Code.PROTOCOL,
                    assertThrows(
                                    EngineEvent.Failure.class,
                                    () ->
                                            new ExternalEngineExecutor(4, 10)
                                                    .execute(
                                                            e,
                                                            new ExecutionEngine.StartSpec(
                                                                    new ExecutionEngineSelection(
                                                                            "pi", "1.5.2", null),
                                                                    null,
                                                                    List.of(),
                                                                    Set.of()),
                                                            context(
                                                                    new ExecutionCancellation(),
                                                                    2000,
                                                                    () -> {}),
                                                            ignored -> {}))
                            .code());
            var logs =
                    appender.list.stream()
                            .filter(
                                    event ->
                                            event.getFormattedMessage()
                                                    .startsWith(
                                                            "external_engine_protocol_failure "))
                            .toList();
            assertEquals(1, logs.size());
            String message = logs.getFirst().getFormattedMessage();
            assertTrue(message.contains("run=run epoch=1"), message);
            assertTrue(
                    message.contains(
                            "branch="
                                    + (accounting
                                            ? "model_completion_unmatched"
                                            : "settled_missing_answer")),
                    message);
            assertNull(logs.getFirst().getThrowableProxy());
            assertEquals(ExecutionEngine.CancelStage.ABORT, e.stops.getFirst());
        } finally {
            logger.detachAppender(appender);
            appender.stop();
        }
    }

    @Test
    void settledEngineMustConfirmResourceRelease() {
        var engine =
                new Engine(
                        Flux.just(
                                new EngineEvent.AssistantCompleted("answer"),
                                new EngineEvent.Settled(false)));
        engine.stoppedAt = null;
        var failure =
                assertThrows(
                        EngineEvent.Failure.class,
                        () ->
                                execute(
                                        engine,
                                        context(new ExecutionCancellation(), 1000, () -> {}),
                                        new ArrayList<>()));
        assertEquals(EngineEvent.Code.STOP_FAILED, failure.code());
        assertEquals(
                List.of(
                        ExecutionEngine.CancelStage.CLOSE_INPUT,
                        ExecutionEngine.CancelStage.TERMINATE,
                        ExecutionEngine.CancelStage.KILL),
                engine.stops);
    }

    static final ExecutionEngineSelection REF = new ExecutionEngineSelection("fixture", "1", null);

    static ExecutionContext context(ExecutionCancellation cancel, long millis, Runnable fence) {
        return new ExecutionContext(
                "run",
                "session",
                1,
                "",
                cancel,
                System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis),
                fence);
    }

    static final class Engine implements ExecutionEngine {
        Flux<EngineEvent> source;
        final List<CancelStage> stops = new CopyOnWriteArrayList<>();
        CancelStage stoppedAt = CancelStage.CLOSE_INPUT;
        final List<String> captures = new CopyOnWriteArrayList<>();

        Engine(Flux<EngineEvent> source) {
            this.source = source;
        }

        public AgentRuntime.Descriptor descriptor() {
            return new AgentRuntime.Descriptor(
                    "fixture", "1", Set.of("streaming", "cancellation", "structured_result"));
        }

        public void validate(com.fasterxml.jackson.databind.JsonNode config) {}

        public EngineRun start(StartSpec spec, ExecutionContext context) {
            return new EngineRun() {
                public void captureDiagnostics(String outcome, String branch) {
                    assertTrue(stops.isEmpty(), "capture must precede any stop stage");
                    captures.add(outcome);
                }

                public Flux<EngineEvent> events() {
                    return source;
                }

                public Mono<Boolean> stop(CancelReason reason, CancelStage stage) {
                    stops.add(stage);
                    return Mono.just(stage == stoppedAt);
                }
            };
        }
    }

    String execute(Engine e, ExecutionContext c, List<String> previews) {
        return new ExternalEngineExecutor(4, 10)
                .execute(
                        e,
                        new ExecutionEngine.StartSpec(REF, null, List.of(), Set.of()),
                        c,
                        previews::add);
    }

    @Test
    void finalMessageIsAuthoritativeAndProcessIsClosed() {
        var e =
                new Engine(
                        Flux.just(
                                new EngineEvent.TextDelta("preview is not the result"),
                                new EngineEvent.AssistantCompleted("{\"answer\":\"first\"}"),
                                new EngineEvent.AssistantCompleted("{\"answer\":\"last\"}"),
                                new EngineEvent.Settled(false)));
        var previews = new ArrayList<String>();
        assertEquals(
                "{\"answer\":\"last\"}",
                execute(e, context(new ExecutionCancellation(), 1000, () -> {}), previews));
        assertEquals(List.of("preview is not the result"), previews);
        assertEquals(List.of(ExecutionEngine.CancelStage.CLOSE_INPUT), e.stops);
        assertEquals(List.of("SUCCESS"), e.captures);
    }

    @Test
    void eofAndMissingAuthoritativeMessageNeverBecomeSuccess() {
        for (var flux :
                List.of(
                        Flux.<EngineEvent>just(new EngineEvent.TextDelta("partial")),
                        Flux.<EngineEvent>just(new EngineEvent.Settled(false)))) {
            var e = new Engine(flux);
            assertThrows(
                    EngineEvent.Failure.class,
                    () ->
                            execute(
                                    e,
                                    context(new ExecutionCancellation(), 1000, () -> {}),
                                    new ArrayList<>()));
            assertEquals(ExecutionEngine.CancelStage.ABORT, e.stops.getFirst());
        }
    }

    @Test
    void deadlineStopsAHungEngineAndEscalatesAllStages() {
        var e = new Engine(Flux.never());
        e.stoppedAt = ExecutionEngine.CancelStage.KILL;
        var failure =
                assertThrows(
                        EngineEvent.Failure.class,
                        () ->
                                execute(
                                        e,
                                        context(new ExecutionCancellation(), 60, () -> {}),
                                        new ArrayList<>()));
        assertEquals(EngineEvent.Code.DEADLINE, failure.code());
        assertEquals(List.of("DEADLINE"), e.captures);
        assertEquals(List.of(ExecutionEngine.CancelStage.values()), e.stops);
    }

    @Test
    void cancellationWakesTheWaiterAndPreservesInterruptCleanup() throws Exception {
        var entered = new CountDownLatch(1);
        var cancel = new ExecutionCancellation();
        var e = new Engine(Flux.<EngineEvent>never().doOnSubscribe(s -> entered.countDown()));
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var f =
                    pool.submit(
                            () -> execute(e, context(cancel, 5000, () -> {}), new ArrayList<>()));
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            cancel.cancel();
            assertInstanceOf(
                    CancellationException.class,
                    assertThrows(ExecutionException.class, () -> f.get(1, TimeUnit.SECONDS))
                            .getCause());
            assertFalse(e.stops.isEmpty());
            assertEquals(List.of("CANCELLED"), e.captures);
        }
    }

    @Test
    void revocationRejectsLateEventsBeforeThePreviewCallback() {
        var allowed = new AtomicBoolean(true);
        var previews = new ArrayList<String>();
        var e =
                new Engine(
                        Flux.defer(
                                () -> {
                                    allowed.set(false);
                                    return Flux.just(new EngineEvent.TextDelta("late"));
                                }));
        assertThrows(
                CancellationException.class,
                () ->
                        execute(
                                e,
                                context(
                                        new ExecutionCancellation(),
                                        1000,
                                        () -> {
                                            if (!allowed.get())
                                                throw new CancellationException("fenced");
                                        }),
                                previews));
        assertTrue(previews.isEmpty());
    }

    @Test
    void overflowIsBoundedAndTerminatesTheEngine() {
        var e =
                new Engine(
                        Flux.create(
                                sink -> {
                                    for (int i = 0; i < 1000; i++)
                                        sink.next(new EngineEvent.TextDelta("x"));
                                },
                                reactor.core.publisher.FluxSink.OverflowStrategy.IGNORE));
        var f =
                assertThrows(
                        EngineEvent.Failure.class,
                        () ->
                                execute(
                                        e,
                                        context(new ExecutionCancellation(), 1000, () -> {}),
                                        new ArrayList<>()));
        assertEquals(EngineEvent.Code.BACKPRESSURE, f.code());
        assertFalse(e.stops.isEmpty());
    }

    @Test
    void batchedPreviewPreservesBurstAndFlushesBeforeAccounting() {
        var seen = new ArrayList<String>();
        var batch = org.streamagent.worker.execution.OutputBatching.preview(seen::add);
        var events =
                Flux.<EngineEvent>concat(
                        Flux.just(new EngineEvent.ModelStarted(1, "chat")),
                        Flux.range(0, 2048).map(i -> new EngineEvent.TextDelta("x")),
                        Flux.just(
                                new EngineEvent.ModelCompleted(1, "chat", null, null, null, null),
                                new EngineEvent.AssistantCompleted("authoritative"),
                                new EngineEvent.Settled(false)));
        var engine = new Engine(events);
        String answer =
                new ExternalEngineExecutor(4, 10)
                        .execute(
                                engine,
                                new ExecutionEngine.StartSpec(REF, null, List.of(), Set.of()),
                                context(new ExecutionCancellation(), 5000, () -> {}),
                                batch,
                                event -> {
                                    if (event instanceof EngineEvent.ModelCompleted)
                                        assertEquals("x".repeat(2048), String.join("", seen));
                                });
        assertEquals("authoritative", answer);
        assertEquals("x", seen.getFirst());
        assertEquals("x".repeat(2048), String.join("", seen));
        assertTrue(seen.size() <= 130);
    }

    @Test
    void failedEngineDiscardsBufferedPreview() {
        var seen = new ArrayList<String>();
        var batch = org.streamagent.worker.execution.OutputBatching.preview(seen::add);
        var engine =
                new Engine(
                        Flux.just(
                                new EngineEvent.TextDelta("first"),
                                new EngineEvent.TextDelta("pending"),
                                new EngineEvent.Failed(EngineEvent.Code.EXITED)));
        assertThrows(
                EngineEvent.Failure.class,
                () ->
                        new ExternalEngineExecutor(4, 10)
                                .execute(
                                        engine,
                                        new ExecutionEngine.StartSpec(
                                                REF, null, List.of(), Set.of()),
                                        context(new ExecutionCancellation(), 5000, () -> {}),
                                        batch));
        batch.flush();
        assertEquals(List.of("first"), seen);
    }

    @Test
    void demandHonoringBurstsDoNotFailValidExecutions() {
        var e =
                new Engine(
                        Flux.concat(
                                Flux.range(0, 1000).map(i -> new EngineEvent.TextDelta("x")),
                                Flux.just(
                                        new EngineEvent.AssistantCompleted("answer"),
                                        new EngineEvent.Settled(false))));
        var previews = new ArrayList<String>();
        assertEquals(
                "answer",
                execute(e, context(new ExecutionCancellation(), 5000, () -> {}), previews));
        assertEquals(1000, previews.size());
    }
}
