package org.streamagent.worker.tools;

import jakarta.annotation.PreDestroy;

import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Cleans physical attempts after loss of ownership; never repeats user code or changes tool
 * UNKNOWN.
 */
@Component
@EnabledRole("worker")
public class SandboxReconciler implements AutoCloseable {
    private final SandboxSettings settings;
    private final SandboxBackend backend;
    private final SandboxExecutions journal;
    private final ExecutionTelemetry telemetry;
    private final DockerSandbox sandbox;
    private final ExecutorService executor = Executors.newVirtualThreadPerTaskExecutor();
    private final AtomicBoolean active = new AtomicBoolean();
    private volatile boolean closed;

    @org.springframework.beans.factory.annotation.Autowired
    public SandboxReconciler(
            SandboxSettings settings,
            SandboxBackend backend,
            SandboxExecutions journal,
            ExecutionTelemetry telemetry) {
        this(settings, backend, journal, telemetry, ProcessBuilder::start);
    }

    SandboxReconciler(
            SandboxSettings settings,
            SandboxBackend backend,
            SandboxExecutions journal,
            ExecutionTelemetry telemetry,
            DockerSandbox.ProcessStarter starter) {
        this.settings = settings;
        this.backend = backend;
        this.journal = journal;
        this.telemetry = telemetry;
        sandbox =
                new DockerSandbox(
                        settings,
                        starter,
                        outcome -> telemetry.event("agent.sandbox.cleanup", outcome),
                        journal,
                        backend::requireBackendId,
                        backend::requireCleanupBackendId);
    }

    @Scheduled(fixedDelayString = "${agent.sandbox.cleanup-delay-ms:2000}")
    public void tick() {
        if (closed
                || !settings.enabled()
                || !backend.cleanupReady()
                || !active.compareAndSet(false, true)) return;
        try {
            executor.execute(
                    () -> {
                        try {
                            reconcile();
                        } catch (RuntimeException failure) {
                            telemetry.event("agent.sandbox.reconcile", "error");
                        } finally {
                            active.set(false);
                        }
                    });
        } catch (java.util.concurrent.RejectedExecutionException stopped) {
            active.set(false);
        }
    }

    private void reconcile() {
        String backendId = backend.requireCleanupBackendId();
        for (var execution : journal.reconcileCandidates(backendId, 4)) {
            if (closed || Thread.currentThread().isInterrupted() || !backend.cleanupReady()) return;
            sandbox.reconcile(execution);
        }
    }

    @Override
    @PreDestroy
    public void close() {
        closed = true;
        executor.shutdownNow();
    }
}
