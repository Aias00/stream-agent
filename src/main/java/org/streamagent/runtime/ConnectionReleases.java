package org.streamagent.runtime;

import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.concurrent.*;

/** Best-effort lease release. Overflow and database failures fall back to lease expiry. */
final class ConnectionReleases implements AutoCloseable {
    private final ThreadPoolExecutor workers;
    private final DurableStore store;
    private final ExecutionTelemetry telemetry;

    ConnectionReleases(
            DurableStore store, ExecutionTelemetry telemetry, int capacity, int concurrency) {
        this.store = store;
        this.telemetry = telemetry;
        workers =
                new ThreadPoolExecutor(
                        concurrency,
                        concurrency,
                        0,
                        TimeUnit.MILLISECONDS,
                        new ArrayBlockingQueue<>(capacity),
                        Thread.ofVirtual().name("runtime-release-", 0).factory(),
                        new ThreadPoolExecutor.AbortPolicy());
        telemetry.gauge("agent.runtime.release.active", v -> workers.getActiveCount(), this);
        telemetry.gauge("agent.runtime.release.pending", v -> workers.getQueue().size(), this);
    }

    boolean release(DurableStore.Binding binding) {
        try {
            workers.execute(
                    () -> {
                        try {
                            store.detach(binding);
                            telemetry.event("runtime.connection_release", "success");
                        } catch (RuntimeException ex) {
                            telemetry.event("runtime.connection_release", "error");
                        }
                    });
            return true;
        } catch (RejectedExecutionException ex) {
            telemetry.event("runtime.connection_release", "deferred");
            return false;
        }
    }

    @Override
    public void close() {
        workers.shutdown();
    }
}
