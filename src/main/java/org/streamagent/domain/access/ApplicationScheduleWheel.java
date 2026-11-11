package org.streamagent.domain.access;

import io.micrometer.core.instrument.MeterRegistry;
import io.netty.util.HashedWheelTimer;
import io.netty.util.Timeout;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A shared, bounded timing wheel per worker. It only publishes durable ready markers, never
 * business effects.
 */
@Component
@EnabledRole("worker")
@ConditionalOnProperty(
        name = {"agent.api.enabled", "agent.schedules.wheel.enabled"},
        havingValue = "true",
        matchIfMissing = true)
public final class ApplicationScheduleWheel implements SmartLifecycle {
    private record Key(String client, String schedule) {}

    private static final class Entry {
        final ApplicationSchedules.Due due;
        volatile Timeout timeout;

        Entry(ApplicationSchedules.Due due) {
            this.due = due;
        }

        void cancel() {
            if (timeout != null) timeout.cancel();
        }
    }

    private final ApplicationSchedules schedules;
    private final MeterRegistry meters;
    private final long tickMs, recoveryMs, horizonMs;
    private final int slots, maxPending;
    private final ConcurrentHashMap<Key, Entry> entries = new ConcurrentHashMap<>();
    private final AtomicBoolean refreshQueued = new AtomicBoolean();
    private volatile boolean running;
    private HashedWheelTimer timer;
    private ThreadPoolExecutor writes;
    private ScheduledExecutorService recovery;

    public ApplicationScheduleWheel(
            ApplicationSchedules schedules,
            MeterRegistry meters,
            @Value("${agent.schedules.wheel.tick-ms:1000}") long tickMs,
            @Value("${agent.schedules.wheel.slots:512}") int slots,
            @Value("${agent.schedules.wheel.recovery-ms:30000}") long recoveryMs,
            @Value("${agent.schedules.wheel.horizon-ms:300000}") long horizonMs,
            @Value("${agent.schedules.wheel.max-pending:4096}") int maxPending) {
        if (tickMs < 10
                || tickMs > 5000
                || slots < 64
                || slots > 65536
                || Integer.bitCount(slots) != 1
                || recoveryMs < 100
                || recoveryMs > 60000
                || horizonMs < recoveryMs
                || horizonMs > 86400000
                || maxPending < 1
                || maxPending > 100000)
            throw new IllegalArgumentException("invalid schedule timing wheel settings");
        this.schedules = schedules;
        this.meters = meters;
        this.tickMs = tickMs;
        this.slots = slots;
        this.recoveryMs = recoveryMs;
        this.horizonMs = horizonMs;
        this.maxPending = maxPending;
        meters.gauge("agent.schedule.wheel.pending", entries, Map::size);
    }

    @Override
    public synchronized void start() {
        if (running) return;
        timer =
                new HashedWheelTimer(
                        Thread.ofPlatform().daemon().name("schedule-wheel-", 0).factory(),
                        tickMs,
                        TimeUnit.MILLISECONDS,
                        slots,
                        false,
                        maxPending);
        writes =
                new ThreadPoolExecutor(
                        1,
                        1,
                        0,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(Math.min(maxPending, 1024)),
                        Thread.ofPlatform().daemon().name("schedule-ready-", 0).factory(),
                        new ThreadPoolExecutor.AbortPolicy());
        recovery =
                Executors.newSingleThreadScheduledExecutor(
                        Thread.ofPlatform().daemon().name("schedule-recovery-", 0).factory());
        running = true;
        timer.start();
        recovery.scheduleWithFixedDelay(this::refreshSoon, 0, recoveryMs, TimeUnit.MILLISECONDS);
    }

    public void refreshSoon() {
        if (!running || !refreshQueued.compareAndSet(false, true)) return;
        if (!submit(
                () -> {
                    try {
                        refresh();
                    } finally {
                        refreshQueued.set(false);
                    }
                })) refreshQueued.set(false);
    }

    private boolean submit(Runnable work) {
        var executor = writes;
        if (!running || executor == null) return false;
        try {
            executor.execute(
                    () -> {
                        try {
                            work.run();
                        } catch (RuntimeException failed) {
                            meters.counter("agent.schedule.wheel.events", "outcome", "failed")
                                    .increment();
                        }
                    });
            return true;
        } catch (RejectedExecutionException full) {
            meters.counter("agent.schedule.wheel.events", "outcome", "deferred").increment();
            return false;
        }
    }

    private void refresh() {
        if (!running) return;
        var window = schedules.wheelWindow(horizonMs, maxPending);
        var desired = new HashMap<Key, ApplicationSchedules.Due>();
        for (var d : window.entries()) desired.put(new Key(d.client(), d.schedule()), d);
        // Also removes paused, deleted, already-ready and now out-of-window registrations.
        for (var pair : entries.entrySet())
            if (!Objects.equals(desired.get(pair.getKey()), pair.getValue().due)
                    && entries.remove(pair.getKey(), pair.getValue())) pair.getValue().cancel();
        for (var due : window.entries()) {
            if (!running) return;
            var key = new Key(due.client(), due.schedule());
            var existing = entries.get(key);
            if (existing != null && existing.due.equals(due)) continue;
            if (entries.size() >= maxPending) break;
            var entry = new Entry(due);
            if (entries.putIfAbsent(key, entry) != null) continue;
            try {
                entry.timeout =
                        timer.newTimeout(
                                ignored -> {
                                    if (!entries.remove(key, entry) || !running) return;
                                    submit(
                                            () -> {
                                                long lag = schedules.markReady(due);
                                                if (lag >= 0) {
                                                    meters.counter(
                                                                    "agent.schedule.wheel.events",
                                                                    "outcome",
                                                                    "ready")
                                                            .increment();
                                                    meters.timer("agent.schedule.ready.lag")
                                                            .record(lag, TimeUnit.MILLISECONDS);
                                                }
                                            });
                                },
                                Math.max(0, due.dueAt() - window.now()),
                                TimeUnit.MILLISECONDS);
                if (!running || entries.get(key) != entry) {
                    entries.remove(key, entry);
                    entry.cancel();
                }
            } catch (RejectedExecutionException | IllegalStateException full) {
                entries.remove(key, entry);
                entry.cancel();
                meters.counter("agent.schedule.wheel.events", "outcome", "deferred").increment();
            }
        }
    }

    @Override
    public synchronized void stop() {
        if (!running) return;
        running = false;
        recovery.shutdownNow();
        for (var e : entries.values()) e.cancel();
        entries.clear();
        timer.stop();
        writes.shutdownNow();
        try {
            writes.awaitTermination(5, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
        refreshQueued.set(false);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return Integer.MAX_VALUE - 100;
    }
}
