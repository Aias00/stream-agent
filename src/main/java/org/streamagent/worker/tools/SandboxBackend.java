package org.streamagent.worker.tools;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import jakarta.annotation.PreDestroy;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;
import org.streamagent.bootstrap.deployment.EnabledRole;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Cached admission and cleanup identity state. Docker commands run only on the bounded background
 * probe.
 */
@Component
@EnabledRole("worker")
@EnableConfigurationProperties(SandboxBackendSettings.class)
public class SandboxBackend implements SmartLifecycle, AutoCloseable {
    public record Snapshot(
            boolean ready, String backendId, String reason, long checkedAtEpochMillis) {}

    @FunctionalInterface
    interface ProcessStarter {
        Process start(List<String> command) throws IOException;
    }

    private static final int MAX_OUTPUT_BYTES = 65536;
    private final SandboxSettings settings;
    private final SandboxBackendSettings limits;
    private final ObjectMapper json;
    private final ProcessStarter starter;
    private final LongSupplier nanoTime;
    private final ScheduledExecutorService probes =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon(true).name("sandbox-backend-probe").factory());
    // A stuck stream cannot create an unbounded number of readers or queued probes.
    private final ThreadPoolExecutor readers =
            new ThreadPoolExecutor(
                    1,
                    1,
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(1),
                    Thread.ofVirtual().name("sandbox-probe-output-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy());
    private final AtomicReference<Process> activeProcess = new AtomicReference<>();
    private volatile Snapshot state;
    private volatile long successfulAt;
    private volatile Snapshot cleanupState;
    private volatile long cleanupSuccessfulAt;
    private volatile boolean running, closed;
    private String boundBackendId;
    private boolean identityChanged;

    @Autowired
    public SandboxBackend(
            SandboxSettings settings, SandboxBackendSettings limits, ObjectMapper json) {
        this(
                settings,
                limits,
                json,
                command -> new ProcessBuilder(command).redirectErrorStream(true).start(),
                System::nanoTime);
    }

    SandboxBackend(
            SandboxSettings settings,
            SandboxBackendSettings limits,
            ObjectMapper json,
            ProcessStarter starter,
            LongSupplier nanoTime) {
        this.settings = settings;
        this.limits = limits;
        this.json = json;
        this.starter = starter;
        this.nanoTime = nanoTime;
        state = new Snapshot(false, null, settings.enabled() ? "not_probed" : "disabled", 0);
        cleanupState = state;
    }

    public boolean enabled() {
        return settings.enabled();
    }

    public Snapshot snapshot() {
        Snapshot value = state;
        if (closed)
            return new Snapshot(false, value.backendId(), "stopped", value.checkedAtEpochMillis());
        if (value.ready()
                && nanoTime.getAsLong() - successfulAt
                        >= TimeUnit.MILLISECONDS.toNanos(limits.staleAfterMs()))
            return new Snapshot(
                    false, value.backendId(), "probe_expired", value.checkedAtEpochMillis());
        return value;
    }

    public boolean ready() {
        return snapshot().ready();
    }

    public String requireBackendId() {
        Snapshot value = snapshot();
        if (!value.ready())
            throw new IllegalStateException("sandbox backend unavailable: " + value.reason());
        return value.backendId();
    }

    /**
     * Cleanup needs a recently verified daemon identity, not an installed execution image/runtime.
     */
    public Snapshot cleanupSnapshot() {
        Snapshot value = cleanupState;
        if (closed)
            return new Snapshot(false, value.backendId(), "stopped", value.checkedAtEpochMillis());
        if (value.ready()
                && nanoTime.getAsLong() - cleanupSuccessfulAt
                        >= TimeUnit.MILLISECONDS.toNanos(limits.staleAfterMs()))
            return new Snapshot(
                    false, value.backendId(), "probe_expired", value.checkedAtEpochMillis());
        return value;
    }

    public boolean cleanupReady() {
        return cleanupSnapshot().ready();
    }

    public String requireCleanupBackendId() {
        Snapshot value = cleanupSnapshot();
        if (!value.ready())
            throw new IllegalStateException(
                    "sandbox cleanup backend unavailable: " + value.reason());
        return value.backendId();
    }

    @Override
    public synchronized void start() {
        if (closed) throw new IllegalStateException("sandbox backend closed");
        if (running) return;
        running = true;
        if (enabled())
            probes.scheduleWithFixedDelay(
                    this::probeNow, 0, limits.probeIntervalMs(), TimeUnit.MILLISECONDS);
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public int getPhase() {
        return -100;
    }

    /**
     * Package-private seam for process-boundary tests; never called from admission/claim
     * transactions.
     */
    synchronized void probeNow() {
        if (closed || !enabled()) return;
        long deadline =
                nanoTime.getAsLong() + TimeUnit.MILLISECONDS.toNanos(limits.probeTimeoutMs());
        boolean identityVerified = false;
        try {
            if (identityChanged) throw new ProbeFailure("backend_identity_changed");
            JsonNode version =
                    command(
                            deadline,
                            "version_unavailable",
                            "version",
                            "--format",
                            "{\"client\":{{json .Client.Version}},\"server\":{{json"
                                    + " .Server.Version}}}");
            if (version.path("client").asText().isBlank()
                    || version.path("server").asText().isBlank())
                throw new ProbeFailure("version_unavailable");
            JsonNode info =
                    command(
                            deadline,
                            "daemon_unavailable",
                            "info",
                            "--format",
                            "{\"id\":{{json .ID}},\"runtimes\":{{json"
                                    + " .Runtimes}},\"defaultRuntime\":{{json .DefaultRuntime}}}");
            String backendId = info.path("id").asText();
            if (!backendId.matches("[A-Za-z0-9][A-Za-z0-9:_.-]{0,127}"))
                throw new ProbeFailure("backend_identity_missing");
            if (boundBackendId != null && !boundBackendId.equals(backendId)) {
                identityChanged = true;
                throw new ProbeFailure("backend_identity_changed");
            }
            if (!limits.id().isEmpty() && !limits.id().equals(backendId))
                throw new ProbeFailure("backend_identity_mismatch");
            boundBackendId = backendId;
            if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            cleanupSuccessfulAt = nanoTime.getAsLong();
            cleanupState = new Snapshot(true, backendId, "ready", System.currentTimeMillis());
            identityVerified = true;
            String runtime =
                    settings.runtime().isEmpty()
                            ? info.path("defaultRuntime").asText()
                            : settings.runtime();
            if (runtime.isBlank() || !info.path("runtimes").has(runtime))
                throw new ProbeFailure("runtime_unavailable");
            JsonNode image =
                    command(
                            deadline,
                            "image_unavailable",
                            "image",
                            "inspect",
                            "--format",
                            "{\"id\":{{json .Id}},\"digests\":{{json .RepoDigests}}}",
                            settings.image());
            if (!image.path("id").asText().matches("sha256:[0-9a-f]{64}"))
                throw new ProbeFailure("image_unavailable");
            int digest = settings.image().indexOf("@sha256:");
            if (digest >= 0) {
                String expected = settings.image().substring(digest);
                boolean present = false;
                for (JsonNode entry : image.path("digests"))
                    if (entry.asText().endsWith(expected)) {
                        present = true;
                        break;
                    }
                if (!present) throw new ProbeFailure("image_digest_mismatch");
            }
            if (closed || Thread.currentThread().isInterrupted()) throw new InterruptedException();
            successfulAt = nanoTime.getAsLong();
            state = new Snapshot(true, backendId, "ready", System.currentTimeMillis());
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            unavailable("stopped");
            cleanupUnavailable("stopped");
        } catch (ProbeFailure failure) {
            unavailable(failure.reason);
            if (!identityVerified) cleanupUnavailable(failure.reason);
        } catch (Exception failure) {
            unavailable("probe_failed");
            if (!identityVerified) cleanupUnavailable("probe_failed");
        }
    }

    private void unavailable(String reason) {
        state = new Snapshot(false, boundBackendId, reason, System.currentTimeMillis());
    }

    private void cleanupUnavailable(String reason) {
        cleanupState = new Snapshot(false, boundBackendId, reason, System.currentTimeMillis());
    }

    private JsonNode command(long deadline, String reason, String... arguments) throws Exception {
        remaining(deadline);
        var command = new ArrayList<String>();
        command.add(settings.dockerBinary());
        command.addAll(List.of(arguments));
        Process process = starter.start(List.copyOf(command));
        activeProcess.set(process);
        Future<byte[]> output = null;
        try {
            if (closed) throw new InterruptedException();
            output = readers.submit(() -> readBounded(process.getInputStream()));
            if (!process.waitFor(remaining(deadline), TimeUnit.NANOSECONDS))
                throw new ProbeFailure("probe_timeout");
            byte[] bytes;
            try {
                bytes = output.get(remaining(deadline), TimeUnit.NANOSECONDS);
            } catch (TimeoutException timeout) {
                throw new ProbeFailure("probe_timeout");
            } catch (ExecutionException failure) {
                if (failure.getCause() instanceof ProbeFailure known) throw known;
                throw new ProbeFailure(reason);
            }
            if (process.exitValue() != 0) throw new ProbeFailure(reason);
            JsonNode value = json.readTree(new String(bytes, StandardCharsets.UTF_8));
            if (value == null || !value.isObject()) throw new ProbeFailure(reason);
            return value;
        } finally {
            activeProcess.compareAndSet(process, null);
            if (process.isAlive()) process.destroyForcibly();
            close(process.getInputStream());
            close(process.getErrorStream());
            close(process.getOutputStream());
            if (output != null) output.cancel(true);
            readers.purge();
        }
    }

    private long remaining(long deadline) throws ProbeFailure {
        long value = deadline - nanoTime.getAsLong();
        if (value <= 0) throw new ProbeFailure("probe_timeout");
        return value;
    }

    private static byte[] readBounded(InputStream input) throws IOException, ProbeFailure {
        byte[] bytes = input.readNBytes(MAX_OUTPUT_BYTES + 1);
        if (bytes.length > MAX_OUTPUT_BYTES) throw new ProbeFailure("probe_output_limit");
        return bytes;
    }

    private static void close(Closeable stream) {
        try {
            stream.close();
        } catch (IOException ignored) {
        }
    }

    private static final class ProbeFailure extends Exception {
        final String reason;

        ProbeFailure(String reason) {
            this.reason = reason;
        }
    }

    @Override
    public void stop() {
        close();
    }

    @PreDestroy
    @Override
    public void close() {
        closed = true;
        running = false;
        unavailable("stopped");
        cleanupUnavailable("stopped");
        probes.shutdownNow();
        readers.shutdownNow();
        Process process = activeProcess.getAndSet(null);
        if (process != null) process.destroyForcibly();
    }
}
