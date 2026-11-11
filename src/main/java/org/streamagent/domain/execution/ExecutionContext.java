package org.streamagent.domain.execution;

import java.util.Objects;
import java.util.concurrent.CancellationException;

/**
 * Engine-facing invocation identity and controls. Persistence and task state remain owned by the
 * Worker.
 */
public record ExecutionContext(
        String runId,
        String sessionId,
        long epoch,
        String traceParent,
        ExecutionCancellation cancellation,
        long deadlineNanos,
        Runnable revalidate) {
    public ExecutionContext {
        Objects.requireNonNull(runId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(cancellation);
        Objects.requireNonNull(revalidate);
        traceParent = traceParent == null ? "" : traceParent;
        if (runId.isBlank() || sessionId.isBlank() || epoch < 1)
            throw new IllegalArgumentException("invalid execution context");
    }

    public void checkActive() {
        remainingNanos();
        revalidate.run();
        remainingNanos();
    }

    public long remainingNanos() {
        long remaining = deadlineNanos - System.nanoTime();
        if (cancellation.getAsBoolean() || Thread.currentThread().isInterrupted() || remaining <= 0)
            throw new CancellationException("execution cancelled or expired");
        return remaining;
    }
}
