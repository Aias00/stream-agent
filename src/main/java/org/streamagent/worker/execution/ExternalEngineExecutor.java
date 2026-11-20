package org.streamagent.worker.execution;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.execution.*;

import reactor.core.publisher.Mono;

import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.function.Consumer;

/** Owns bounded event consumption and shutdown. Only the owning worker calls durable callbacks. */
@Component
@EnabledRole("worker")
public final class ExternalEngineExecutor {
    private final int queueCapacity;
    private final Duration stageTimeout;

    public ExternalEngineExecutor(
            @Value("${agent.execution.engines.queue-capacity:64}") int queueCapacity,
            @Value("${agent.execution.engines.stop-stage-ms:500}") long stageTimeoutMs) {
        if (queueCapacity < 1
                || queueCapacity > 256
                || stageTimeoutMs < 10
                || stageTimeoutMs > 5000)
            throw new IllegalArgumentException("invalid external engine limits");
        this.queueCapacity = queueCapacity;
        stageTimeout = Duration.ofMillis(stageTimeoutMs);
    }

    public String execute(
            ExecutionEngine engine,
            ExecutionEngine.StartSpec spec,
            ExecutionContext context,
            Consumer<String> preview) {
        return execute(engine, spec, context, preview, event -> {});
    }

    public String execute(
            ExecutionEngine engine,
            ExecutionEngine.StartSpec spec,
            ExecutionContext context,
            Consumer<String> preview,
            Consumer<EngineEvent> accounting) {
        context.checkActive();
        var run = java.util.Objects.requireNonNull(engine.start(spec, context));
        var reason = ExecutionEngine.CancelReason.FAILURE;
        boolean settled = false;
        String failureBranch = "engine_stream";
        String lastEvent = "none";
        String diagnosticOutcome = "FAILURE";
        try {
            String answer = null;
            var activeAttempts = new java.util.HashMap<Integer, String>();
            var completedAttempts = new java.util.HashSet<Integer>();
            var events =
                    context.cancellation()
                            .guard(
                                    (spec.tools() == null
                                                    ? run.events()
                                                    : reactor.core.publisher.Flux.merge(
                                                            run.events(), spec.tools().events()))
                                            .limitRate(queueCapacity)
                                            .onErrorMap(
                                                    reactor.core.Exceptions::isOverflow,
                                                    ignored ->
                                                            new EngineEvent.Failure(
                                                                    EngineEvent.Code.BACKPRESSURE))
                                            .takeUntilOther(
                                                    Mono.delay(
                                                                    Duration.ofNanos(
                                                                            context
                                                                                    .remainingNanos()))
                                                            .then(
                                                                    Mono.error(
                                                                            new EngineEvent.Failure(
                                                                                    EngineEvent.Code
                                                                                            .DEADLINE)))));
            try (var stream = events.toStream(1)) {
                var iterator = stream.iterator();
                while (iterator.hasNext()) {
                    context.checkActive();
                    var event = iterator.next();
                    lastEvent = event.getClass().getSimpleName();
                    failureBranch = "engine_stream";
                    if (preview instanceof OutputBatching.Preview batch
                            && !(event instanceof EngineEvent.TextDelta)
                            && !(event instanceof EngineEvent.Failed)
                            && !(event instanceof EngineEvent.Settled end && end.aborted()))
                        batch.flush();
                    if (event instanceof EngineEvent.ToolRequested request) {
                        failureBranch = "tool_bridge_dispatch";
                        if (spec.tools() == null)
                            throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
                        spec.tools().execute(request);
                    } else if (event instanceof EngineEvent.Ready) {
                        /* startup only */
                    } else if (event instanceof EngineEvent.ModelStarted call) {
                        failureBranch = "model_attempt_duplicate";
                        if (activeAttempts.putIfAbsent(call.attempt(), call.purpose()) != null
                                || completedAttempts.contains(call.attempt()))
                            throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
                        failureBranch = "accounting_callback";
                        accounting.accept(call);
                    } else if (event instanceof EngineEvent.ModelCompleted call) {
                        failureBranch = "model_completion_unmatched";
                        if (!call.purpose().equals(activeAttempts.remove(call.attempt())))
                            throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
                        completedAttempts.add(call.attempt());
                        failureBranch = "accounting_callback";
                        accounting.accept(call);
                    } else if (event instanceof EngineEvent.TextDelta delta)
                        preview.accept(delta.text());
                    else if (event instanceof EngineEvent.AssistantCompleted completed)
                        answer = completed.text();
                    else if (event instanceof EngineEvent.Failed failure)
                        throw new EngineEvent.Failure(failure.code());
                    else if (event instanceof EngineEvent.Settled end) {
                        if (end.aborted()) throw new CancellationException("engine aborted");
                        failureBranch = "settled_missing_answer";
                        if (answer == null)
                            throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
                        context.checkActive();
                        settled = true;
                        diagnosticOutcome = "SUCCESS";
                        failureBranch = "engine_stream";
                        return answer;
                    } else {
                        failureBranch = "unexpected_engine_event";
                        throw new EngineEvent.Failure(EngineEvent.Code.PROTOCOL);
                    }
                    failureBranch = "engine_stream";
                }
            }
            throw new EngineEvent.Failure(EngineEvent.Code.EXITED);
        } catch (EngineEvent.Failure failure) {
            diagnosticOutcome = failure.code().name();
            if (failure.code() == EngineEvent.Code.PROTOCOL
                    && spec.engine().key().equals("pi@1.5.2"))
                org.slf4j.LoggerFactory.getLogger(ExternalEngineExecutor.class)
                        .warn(
                                "external_engine_protocol_failure run={} epoch={} branch={}"
                                        + " lastEvent={}",
                                context.runId().matches("[A-Za-z0-9_-]{1,80}")
                                        ? context.runId()
                                        : "redacted",
                                context.epoch(),
                                failureBranch,
                                lastEvent);
            reason =
                    failure.code() == EngineEvent.Code.DEADLINE
                            ? ExecutionEngine.CancelReason.DEADLINE
                            : failure.code() == EngineEvent.Code.BACKPRESSURE
                                    ? ExecutionEngine.CancelReason.BACKPRESSURE
                                    : ExecutionEngine.CancelReason.FAILURE;
            throw failure;
        } catch (CancellationException failure) {
            reason =
                    context.cancellation().getAsBoolean()
                            ? ExecutionEngine.CancelReason.CANCELLED
                            : ExecutionEngine.CancelReason.FENCED;
            diagnosticOutcome = reason.name();
            throw failure;
        } finally {
            if (preview instanceof OutputBatching.Preview batch) batch.discard();
            boolean interrupted = Thread.interrupted();
            try {
                try {
                    run.captureDiagnostics(diagnosticOutcome, failureBranch);
                } catch (RuntimeException unavailable) {
                    // Diagnostic failure cannot suppress shutdown or replace the primary result.
                    org.slf4j.LoggerFactory.getLogger(ExternalEngineExecutor.class)
                            .warn("pi_diagnostic_capture status=collection_failed");
                }
                shutdown(run, reason, settled);
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }
    }

    private void shutdown(
            ExecutionEngine.EngineRun run, ExecutionEngine.CancelReason reason, boolean settled) {
        for (var stage : ExecutionEngine.CancelStage.values()) {
            if (settled && stage == ExecutionEngine.CancelStage.ABORT) continue;
            try {
                if (Boolean.TRUE.equals(run.stop(reason, stage).block(stageTimeout))) return;
            } catch (RuntimeException ignored) {
                /* Escalate; a failed abort must not suppress kill. */
            }
        }
        if (settled) throw new EngineEvent.Failure(EngineEvent.Code.STOP_FAILED);
        // Preserve the primary execution failure. A failed stop is not reported as successful
        // cleanup.
    }
}
