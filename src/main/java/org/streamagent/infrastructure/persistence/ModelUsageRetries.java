package org.streamagent.infrastructure.persistence;

import io.micrometer.core.instrument.MeterRegistry;

import jakarta.annotation.PreDestroy;

import org.springframework.context.SmartLifecycle;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.infrastructure.observability.FailureDiagnostics;

import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Bounded process-local compensation for already received, frozen provider usage. */
@Component
@EnabledRole("worker")
public class ModelUsageRetries implements SmartLifecycle, AutoCloseable {
    private static final org.slf4j.Logger LOG =
            org.slf4j.LoggerFactory.getLogger(ModelUsageRetries.class);

    private record Pending(
            String callId,
            String runId,
            long input,
            long output,
            Long cachedInput,
            Long cacheWrite,
            String cacheStatus,
            int attempts) {}

    private final ConcurrentLinkedQueue<Pending> pending = new ConcurrentLinkedQueue<>();
    private final Semaphore capacity = new Semaphore(1024);
    private final AtomicBoolean processing = new AtomicBoolean();
    private final ScheduledExecutorService timer =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofVirtual().name("usage-retry-", 0).factory());
    private final JdbcTemplate db;
    private final MeterRegistry meters;
    private volatile boolean started, closed;

    public ModelUsageRetries(JdbcTemplate db, MeterRegistry meters) {
        this.db = db;
        this.meters = meters;
        meters.gauge(
                "agent.model.usage.retry.pending",
                capacity,
                value -> 1024 - value.availablePermits());
    }

    public synchronized boolean defer(String callId, String runId, long input, long output) {
        return defer(callId, runId, input, output, null, null, "UNKNOWN");
    }

    public synchronized boolean defer(
            String callId,
            String runId,
            long input,
            long output,
            Long cachedInput,
            Long cacheWrite,
            String cacheStatus) {
        if (input < 0 || output < 0 || callId == null || runId == null)
            throw new IllegalArgumentException("invalid frozen usage");
        if (closed || !capacity.tryAcquire()) {
            event("rejected");
            return false;
        }
        pending.add(
                new Pending(callId, runId, input, output, cachedInput, cacheWrite, cacheStatus, 0));
        event("deferred");
        return true;
    }

    public void retry() {
        if (closed || !processing.compareAndSet(false, true)) return;
        try {
            if (org.springframework.transaction.support.TransactionSynchronizationManager
                    .isActualTransactionActive())
                throw new IllegalStateException("usage retries require standalone writes");
            int batch = Math.min(16, pending.size());
            for (int i = 0; i < batch && !closed; i++) {
                var item = pending.poll();
                if (item == null) break;
                try {
                    int written =
                            db.update(
                                    "UPDATE agent_model_usage SET"
                                        + " actual_input_tokens=?,actual_output_tokens=?,cached_input_tokens=?,cache_write_input_tokens=?,cache_usage_status=?"
                                        + " WHERE call_id=? AND run_id=?",
                                    item.input(),
                                    item.output(),
                                    item.cachedInput(),
                                    item.cacheWrite(),
                                    item.cacheStatus(),
                                    item.callId(),
                                    item.runId());
                    capacity.release();
                    event(written == 1 ? "recovered" : "missing_row");
                    if (written != 1)
                        LOG.warn(
                                "Usage retry row missing run_id={} call_id={}",
                                item.runId(),
                                item.callId());
                } catch (RuntimeException failure) {
                    event("retry_error");
                    if (item.attempts() + 1 < 3)
                        pending.add(
                                new Pending(
                                        item.callId(),
                                        item.runId(),
                                        item.input(),
                                        item.output(),
                                        item.cachedInput(),
                                        item.cacheWrite(),
                                        item.cacheStatus(),
                                        item.attempts() + 1));
                    else {
                        capacity.release();
                        event("exhausted");
                        LOG.warn(
                                "Usage retry exhausted run_id={} call_id={} error_detail={}",
                                item.runId(),
                                item.callId(),
                                FailureDiagnostics.describe(failure));
                    }
                }
            }
        } finally {
            processing.set(false);
        }
    }

    private void event(String outcome) {
        meters.counter("agent.model.usage.persistence", "outcome", outcome).increment();
    }

    @Override
    public synchronized void start() {
        if (started || closed) return;
        started = true;
        timer.scheduleWithFixedDelay(
                () -> {
                    try {
                        retry();
                    } catch (RuntimeException failure) {
                        LOG.warn(
                                "Usage retry dispatch failed error_detail={}",
                                FailureDiagnostics.describe(failure));
                    }
                },
                1000,
                1000,
                TimeUnit.MILLISECONDS);
    }

    @Override
    public int getPhase() {
        return 0;
    }

    @Override
    public boolean isRunning() {
        return started && !closed;
    }

    @Override
    public void stop() {
        close();
    }

    @PreDestroy
    @Override
    public synchronized void close() {
        if (closed) return;
        closed = true;
        timer.shutdown();
        int outstanding = 1024 - capacity.availablePermits();
        if (outstanding > 0) {
            meters.counter("agent.model.usage.persistence", "outcome", "shutdown_pending")
                    .increment(outstanding);
            LOG.warn("Usage retries remain at shutdown count={}", outstanding);
        }
        // No interruption of JDBC. Pending values are process-local and must not be described as
        // crash-durable.
    }
}
