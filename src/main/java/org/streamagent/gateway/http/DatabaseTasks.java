package org.streamagent.gateway.http;

import io.micrometer.core.instrument.*;

import jakarta.annotation.PreDestroy;

import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

import reactor.core.publisher.Mono;

import java.util.concurrent.*;

/** HTTP cancellation must not interrupt shared file-database I/O. Admission remains bounded. */
@Component
@org.streamagent.bootstrap.deployment.EnabledRole("gateway")
public class DatabaseTasks implements org.streamagent.infrastructure.persistence.DatabaseWork {
    private final ExecutorService threads = Executors.newVirtualThreadPerTaskExecutor();
    private final Semaphore admission;
    private final Counter rejected;

    public DatabaseTasks() {
        this(64, null);
    }

    @org.springframework.beans.factory.annotation.Autowired
    public DatabaseTasks(
            @org.springframework.beans.factory.annotation.Value(
                            "${agent.database.http-concurrency:64}")
                    int concurrency,
            MeterRegistry meters) {
        if (concurrency < 1 || concurrency > 1024)
            throw new IllegalArgumentException("invalid database HTTP concurrency");
        admission = new Semaphore(concurrency);
        rejected = meters == null ? null : meters.counter("agent.database.http.rejected");
        if (meters != null) {
            meters.gauge(
                    "agent.database.http.active",
                    admission,
                    s -> concurrency - s.availablePermits());
            meters.gauge("agent.database.http.limit", this, t -> concurrency);
        }
    }

    public static final class Rejected extends ResponseStatusException {
        private Rejected() {
            super(HttpStatus.SERVICE_UNAVAILABLE, "database request limit");
        }
    }

    private ResponseStatusException unavailable() {
        if (rejected != null) rejected.increment();
        return new Rejected();
    }

    public <T> Mono<T> call(Callable<T> work) {
        return Mono.defer(
                () -> {
                    if (!admission.tryAcquire()) return Mono.error(unavailable());
                    var result = new CompletableFuture<T>();
                    try {
                        threads.execute(
                                () -> {
                                    try {
                                        T value;
                                        // Completing the future can synchronously submit the next
                                        // operation.
                                        // Return capacity once the database work ends, before
                                        // notifying subscribers.
                                        try {
                                            value = work.call();
                                        } finally {
                                            admission.release();
                                        }
                                        result.complete(value);
                                    } catch (Exception ex) {
                                        result.completeExceptionally(ex);
                                    } catch (Error ex) {
                                        result.completeExceptionally(ex);
                                        throw ex;
                                    }
                                });
                    } catch (RejectedExecutionException ex) {
                        admission.release();
                        return Mono.error(unavailable());
                    }
                    return Mono.fromFuture(result, true);
                });
    }

    @PreDestroy
    public void close() {
        threads.shutdown();
    }
}
