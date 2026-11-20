package org.streamagent.worker.engine;

import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.tools.*;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

/** Operator-owned, network-disabled Pi container lifecycle. No enabled production backend. */
public final class EngineContainerLifecycle implements AutoCloseable {
    private final String docker, image, backend;
    private final DurableStore store;
    private final SandboxExecutions journal;
    private final DockerSandbox cleanup;
    private final EngineContainerIdentity identity;
    private java.nio.file.Path diagnosticRoot;

    public EngineContainerLifecycle withDiagnosticsRoot(java.nio.file.Path workingRoot) {
        diagnosticRoot = PiDiagnosticPersistence.root(workingRoot.toAbsolutePath());
        return this;
    }

    private final ScheduledExecutorService timers =
            Executors.newSingleThreadScheduledExecutor(
                    Thread.ofPlatform().daemon().name("engine-container-deadlines").factory());
    private final ExecutorService recovery = Executors.newVirtualThreadPerTaskExecutor();
    private final Set<Attempt> active = ConcurrentHashMap.newKeySet();
    private final Set<String> creating = ConcurrentHashMap.newKeySet();
    private final AtomicBoolean closed = new AtomicBoolean(), scanning = new AtomicBoolean();

    public EngineContainerLifecycle(
            String docker, String image, DurableStore store, SandboxExecutions journal)
            throws IOException, InterruptedException {
        this(docker, image, store, journal, EngineContainerIdentity.defaults());
    }

    public EngineContainerLifecycle(
            String docker,
            String image,
            DurableStore store,
            SandboxExecutions journal,
            EngineContainerIdentity identity)
            throws IOException, InterruptedException {
        if (docker == null || docker.isBlank() || !image.matches("sha256:[a-f0-9]{64}"))
            throw new IllegalArgumentException("immutable local engine image required");
        this.docker = docker;
        this.image = image;
        this.store = store;
        this.journal = journal;
        this.identity = Objects.requireNonNull(identity);
        backend = command(List.of("info", "--format", "{{.ID}}"), 5000).strip();
        if (backend.isEmpty() || backend.length() > 128)
            throw new IllegalArgumentException("invalid Docker daemon identity");
        cleanup =
                new DockerSandbox(
                                new SandboxSettings(true, docker, image, "", 3000, 8192, 1),
                                ignored -> {},
                                journal,
                                () -> backend)
                        .withEngineCleanupEvidence(this::captureCleanup);
    }

    public final class Attempt implements AutoCloseable {
        private final SandboxExecutions.Execution execution;
        private final Process process;
        private final AtomicBoolean stopping = new AtomicBoolean();
        private volatile ScheduledFuture<?> deadline;
        private Runnable diagnosticCapture = () -> {};

        public synchronized void beforeClose(Runnable capture) {
            if (stopping.get()) capture.run();
            else diagnosticCapture = Objects.requireNonNull(capture);
        }

        private Attempt(SandboxExecutions.Execution execution, Process process) {
            this.execution = execution;
            this.process = process;
        }

        public Process process() {
            return process;
        }

        public String id() {
            return execution.id();
        }

        /** Read-only, identity-checked exit evidence, before physical cleanup removes it. */
        public org.streamagent.domain.execution.EngineEvent.Code exitFailure() {
            var generic = org.streamagent.domain.execution.EngineEvent.Code.EXITED;
            try {
                if (!backend.equals(command(List.of("info", "--format", "{{.ID}}"), 1000).strip()))
                    return generic;
                var observed = journal.find(execution.id());
                if (observed == null || !observed.containerId().matches("[a-f0-9]{64}"))
                    return generic;
                long until = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(1000);
                do {
                    String format =
                            "{{.Id}}|{{index .Config.Labels \"stream-agent.execution\"}}|{{index"
                                + " .Config.Labels"
                                + " \"stream-agent.backend\"}}|{{.State.OOMKilled}}|{{.State.Running}}";
                    String[] evidence =
                            command(
                                            List.of(
                                                    "inspect",
                                                    "--format",
                                                    format,
                                                    observed.containerId()),
                                            500)
                                    .strip()
                                    .split("\\|", -1);
                    if (evidence.length != 5
                            || !evidence[0].equals(observed.containerId())
                            || !evidence[1].equals(execution.id())
                            || !evidence[2].equals(TextTerms.hash(backend))) return generic;
                    if (evidence[4].equals("false"))
                        return evidence[3].equals("true")
                                ? org.streamagent.domain.execution.EngineEvent.Code.OOM
                                : generic;
                    Thread.sleep(25);
                } while (System.nanoTime() < until);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            } catch (IOException | RuntimeException unavailable) {
                // A disappeared container or daemon cannot prove a resource failure.
            }
            return generic;
        }

        @Override
        public void close() {
            synchronized (this) {
                if (!stopping.compareAndSet(false, true)) return;
                try {
                    diagnosticCapture.run();
                } catch (RuntimeException unavailable) {
                    org.slf4j.LoggerFactory.getLogger(EngineContainerLifecycle.class)
                            .warn("pi_diagnostic_capture status=collection_failed");
                }
            }
            if (deadline != null) deadline.cancel(false);
            captureCleanup(execution);
            process.destroyForcibly();
            // Pending is persisted before I/O; failed deletion remains eligible for later scans.
            journal.requestEngineCleanup(execution.id());
            cleanup.reconcile(journal.find(execution.id()));
            active.remove(this);
        }
    }

    /** Independent of task success; also used by the identity-fenced recovery cleaner. */
    private void captureCleanup(SandboxExecutions.Execution execution) {
        if (execution == null) {
            org.slf4j.LoggerFactory.getLogger(EngineContainerLifecycle.class)
                    .warn("pi_cleanup_evidence status=journal_unavailable");
            return;
        }
        String status =
                PiDiagnosticPersistence.bounded(
                        () -> {
                            var record = new LinkedHashMap<String, Object>();
                            record.put("schema", 1);
                            record.put("engine", "pi@1.5.2");
                            record.put("executionId", safeId(execution.id()));
                            record.put("runId", safeId(execution.runId()));
                            record.put("epoch", execution.epoch());
                            record.put("taskId", "unavailable_join_via_runId");
                            record.put("timestamp", java.time.Instant.now().toString());
                            record.put("phase", "pre_cleanup");
                            // A snapshot, not an assertion that a later racing capture cannot arrive.
                            var terminal = diagnosticRoot.resolve(execution.id() + "-terminal.json");
                            record.put("terminalCaptureAtCleanup", java.nio.file.Files.isRegularFile(terminal,
                                java.nio.file.LinkOption.NOFOLLOW_LINKS) ? "present" : "missing_at_cleanup_snapshot");
                            record.put("terminalMissingReason", "unknown_if_not_present_no_inferred_cause");
                            record.put("protocol", "unavailable_see_terminal_record_if_captured");
                            record.put(
                                    "stderrSummary",
                                    "unavailable_after_worker_loss_never_read_raw_logs");
                            record.put("signal", "unavailable_no_signal_api");
                            record.put("collection", "unavailable");
                            try {
                                // Attempt keeps its STARTING snapshot; refresh the immutable ID
                                // observed after create, without trusting a changed Run/epoch.
                                var observed = journal.find(execution.id());
                                boolean sameOwner =
                                        observed != null
                                                && observed.id().equals(execution.id())
                                                && observed.runId().equals(execution.runId())
                                                && observed.sessionId()
                                                        .equals(execution.sessionId())
                                                && observed.epoch() == execution.epoch()
                                                && observed.backendId()
                                                        .equals(execution.backendId())
                                                && observed.owner().equals(execution.owner());
                                if (!sameOwner)
                                    record.put("collection", "journal_identity_unavailable");
                                if (sameOwner
                                        && backend.equals(observed.backendId())
                                        && backend.equals(
                                                command(List.of("info", "--format", "{{.ID}}"), 60)
                                                        .strip())
                                        && observed.containerId().matches("[a-f0-9]{64}")) {
                                    String format =
                                            "{{.Id}}|{{index .Config.Labels"
                                                + " \"stream-agent.execution\"}}|{{index"
                                                + " .Config.Labels"
                                                + " \"stream-agent.backend\"}}|{{.State.ExitCode}}|{{.State.OOMKilled}}|{{.State.Running}}";
                                    String[] fields =
                                            command(
                                                            List.of(
                                                                    "inspect",
                                                                    "--format",
                                                                    format,
                                                                    observed.containerId()),
                                                            60)
                                                    .strip()
                                                    .split("\\|", -1);
                                    if (fields.length == 6
                                            && fields[0].equals(observed.containerId())
                                            && fields[1].equals(execution.id())
                                            && fields[2].equals(TextTerms.hash(backend))
                                            && fields[3].matches("[0-9]{1,3}")
                                            && Set.of("true", "false").contains(fields[4])
                                            && Set.of("true", "false").contains(fields[5])) {
                                        record.put("collection", "identity_verified");
                                        record.put(
                                                "containerExit",
                                                fields[5].equals("true")
                                                        ? "running"
                                                        : Integer.parseInt(fields[3]));
                                        record.put("oomKilled", Boolean.parseBoolean(fields[4]));
                                        record.put("running", Boolean.parseBoolean(fields[5]));
                                    } else record.put("collection", "identity_mismatch");
                                }
                            } catch (IOException | RuntimeException unavailable) {
                                record.put("collection", "collection_failed");
                            }
                            record.putIfAbsent("containerExit", "unavailable");
                            record.putIfAbsent("oomKilled", "unavailable");
                            return PiDiagnosticPersistence.write(
                                    diagnosticRoot, execution.id() + "-cleanup", record);
                        });
        org.slf4j.LoggerFactory.getLogger(EngineContainerLifecycle.class)
                .warn(
                        "pi_cleanup_evidence run={} epoch={} execution={} status={}",
                        safeId(execution.runId()),
                        execution.epoch(),
                        safeId(execution.id()),
                        status);
    }

    private static String safeId(String value) {
        return value.matches("[A-Za-z0-9_-]{1,80}") ? value : "redacted";
    }

    /** Starts only the fixed offline Pi RPC entrypoint; no caller-controlled command or mounts. */
    public Attempt start(DurableStore.Run run, long deadlineNanos)
            throws IOException, InterruptedException {
        return start(run, deadlineNanos, null);
    }

    /** Linux-only private channel mount; never a caller-selected workspace mount. */
    public Attempt startWithChannels(
            DurableStore.Run run, long deadlineNanos, java.nio.file.Path directory)
            throws IOException, InterruptedException {
        identity.requirePlatform();
        validateChannelDirectory(directory, identity);
        return start(run, deadlineNanos, directory);
    }

    static void validateChannelDirectory(java.nio.file.Path directory) throws IOException {
        validateChannelDirectory(directory, EngineContainerIdentity.defaults());
    }

    static void validateChannelDirectory(
            java.nio.file.Path directory, EngineContainerIdentity identity) throws IOException {
        if (!System.getProperty("os.name").equals("Linux"))
            throw new IllegalArgumentException(
                    "engine socket mounts require Linux host validation");
        if (!directory.isAbsolute()
                || directory.toString().contains(",")
                || !directory.toRealPath().equals(directory.normalize())
                || !java.nio.file.Files.isDirectory(
                        directory, java.nio.file.LinkOption.NOFOLLOW_LINKS))
            throw new IllegalArgumentException("invalid engine channel directory");
        if ((int) java.nio.file.Files.getAttribute(directory, "unix:uid") != identity.uid()
                || !java.nio.file.Files.getPosixFilePermissions(directory)
                        .equals(
                                java.nio.file.attribute.PosixFilePermissions.fromString(
                                        "rwx------")))
            throw new IllegalArgumentException(
                    "engine channel directory requires Worker ownership and mode 0700");
        try (var paths = java.nio.file.Files.list(directory)) {
            for (var path : paths.toList()) {
                String name = path.getFileName().toString();
                if (!Set.of(
                                        "manifest.json",
                                        "model.sock",
                                        "mcp.sock",
                                        "o.sock",
                                        "system-prompt.txt")
                                .contains(name)
                        || java.nio.file.Files.isSymbolicLink(path)
                        || (int) java.nio.file.Files.getAttribute(path, "unix:uid")
                                != identity.uid()
                        || !java.nio.file.Files.getPosixFilePermissions(path)
                                .equals(
                                        java.nio.file.attribute.PosixFilePermissions.fromString(
                                                "rw-------")))
                    throw new IllegalArgumentException("invalid engine channel entry");
                int mode = (int) java.nio.file.Files.getAttribute(path, "unix:mode");
                boolean socket = name.endsWith(".sock");
                if (socket ? (mode & 0170000) != 0140000 : !java.nio.file.Files.isRegularFile(path))
                    throw new IllegalArgumentException("invalid engine channel entry type");
                if (!socket
                        && java.nio.file.Files.size(path)
                                > (name.equals("manifest.json") ? 16384 : 262144))
                    throw new IllegalArgumentException("engine channel file exceeds limit");
            }
        }
        if (!java.nio.file.Files.exists(directory.resolve("manifest.json"))
                || !java.nio.file.Files.exists(directory.resolve("model.sock")))
            throw new IllegalArgumentException("engine model channel missing");
    }

    private Attempt start(DurableStore.Run run, long deadlineNanos, java.nio.file.Path channels)
            throws IOException, InterruptedException {
        String key = run.id() + ":" + run.epoch();
        synchronized (active) {
            if (closed.get()) throw new IllegalStateException("engine container lifecycle closed");
            if (!creating.add(key))
                throw new IllegalStateException("engine creator already active");
        }
        try {
            return startRegistered(run, deadlineNanos, channels);
        } finally {
            creating.remove(key);
        }
    }

    private Attempt startRegistered(
            DurableStore.Run run, long deadlineNanos, java.nio.file.Path channels)
            throws IOException, InterruptedException {
        if (closed.get()) throw new IllegalStateException("engine container lifecycle closed");
        check(run, deadlineNanos);
        if (!backend.equals(command(List.of("info", "--format", "{{.ID}}"), 5000).strip()))
            throw new IOException("engine Docker daemon changed");
        if (channels != null) validateChannelDirectory(channels, identity);
        check(run, deadlineNanos);
        var execution = journal.beginEngine(run, backend, deadlineNanos);
        Process attached = null;
        try {
            check(run, deadlineNanos);
            if (!backend.equals(command(List.of("info", "--format", "{{.ID}}"), 5000).strip()))
                throw new IOException("engine Docker daemon changed");
            check(run, deadlineNanos);
            var args =
                    new ArrayList<>(
                            List.of(
                                    "create",
                                    "-i",
                                    "--pull=never",
                                    "--name",
                                    execution.containerName(),
                                    "--network",
                                    "none",
                                    "--read-only",
                                    "--user",
                                    identity.dockerUser(),
                                    "--cap-drop",
                                    "ALL",
                                    "--security-opt",
                                    "no-new-privileges:true",
                                    "--pids-limit",
                                    "32",
                                    "--memory",
                                    "512m",
                                    "--memory-swap",
                                    "512m",
                                    "--cpus",
                                    "1",
                                    "--ulimit",
                                    "nofile=256:256",
                                    "--tmpfs",
                                    "/tmp:rw,nosuid,nodev,noexec,size=64m,mode=1777",
                                    "--label",
                                    "stream-agent.execution=" + execution.id(),
                                    "--label",
                                    "stream-agent.backend=" + TextTerms.hash(backend),
                                    image,
                                    "--mode",
                                    "rpc",
                                    "--no-session",
                                    "--no-tools",
                                    "--no-extensions",
                                    "--no-skills",
                                    "--no-mcp",
                                    "--no-context-files",
                                    "--no-prompt-templates",
                                    "--no-themes"));
            if (channels != null) {
                // Retain point-of-use validation; PREPARED can be safely cleaned if this fails.
                validateChannelDirectory(channels, identity);
                int imageIndex = args.indexOf(image);
                args.subList(imageIndex, args.size()).clear();
                args.addAll(
                        List.of(
                                "--mount",
                                "type=bind,src="
                                        + channels
                                        + ",dst=/run/streamagent,readonly,bind-propagation=rslave",
                                "--entrypoint",
                                "node",
                                image,
                                "/opt/pi/relay/container-entry.mjs"));
            }
            check(run, deadlineNanos);
            journal.requestEngineCreate(run, execution.id());
            String id =
                    command(
                                    args,
                                    Math.min(
                                            5000,
                                            Math.max(
                                                    1,
                                                    TimeUnit.NANOSECONDS.toMillis(
                                                            deadlineNanos - System.nanoTime()))))
                            .strip();
            journal.observed(execution.id(), id);
            check(run, deadlineNanos);
            attached = builder(List.of("start", "-a", "-i", id)).start();
            var attempt = new Attempt(execution, attached);
            synchronized (active) {
                if (closed.get())
                    throw new CancellationException("engine container lifecycle closed");
                active.add(attempt);
                attempt.deadline =
                        timers.schedule(
                                attempt::close,
                                Math.max(0, deadlineNanos - System.nanoTime()),
                                TimeUnit.NANOSECONDS);
            }
            journal.running(execution.id());
            return attempt;
        } catch (IOException | InterruptedException | RuntimeException failure) {
            captureCleanup(execution);
            if (attached != null) attached.destroyForcibly();
            journal.requestEngineCleanup(execution.id());
            if (!journal.cleanupPreparedEngine(execution.id(), ""))
                cleanup.reconcile(journal.find(execution.id()));
            throw failure;
        }
    }

    private void check(DurableStore.Run run, long deadline) {
        if (closed.get()
                || Thread.currentThread().isInterrupted()
                || System.nanoTime() >= deadline
                || !store.active(run))
            throw new CancellationException("engine container owner expired");
    }

    /** One scan at a time; backend identity is rechecked by the shared cleanup executor. */
    @org.springframework.scheduling.annotation.Scheduled(
            fixedDelayString = "${agent.execution.pi.container-recovery-delay-ms:2000}")
    public void tick() {
        if (closed.get() || !scanning.compareAndSet(false, true)) return;
        try {
            recovery.execute(this::scanClaimed);
        } catch (RejectedExecutionException stopped) {
            scanning.set(false);
        }
    }

    public void recover() {
        if (closed.get() || !scanning.compareAndSet(false, true)) return;
        scanClaimed();
    }

    /**
     * Trusted operator boundary; remote/old-process quiescence still requires external evidence.
     */
    public boolean recoverUnobserved(SandboxExecutions.EngineCreatorFence fence) {
        synchronized (active) {
            var execution = fence.execution();
            if (closed.get()
                    || creating.contains(execution.runId() + ":" + execution.epoch())
                    || active.stream().anyMatch(attempt -> attempt.id().equals(execution.id())))
                return false;
            // Exclude new local creators for the duration of the physical proof and DB
            // confirmation.
            return cleanup.reconcileUnobservedEngine(fence);
        }
    }

    private void scanClaimed() {
        try {
            for (var execution : journal.engineReconcileCandidates(backend, 4)) {
                if (closed.get() || Thread.currentThread().isInterrupted()) break;
                cleanup.reconcile(execution);
            }
        } finally {
            scanning.set(false);
        }
    }

    private ProcessBuilder builder(List<String> args) {
        var command = new ArrayList<String>();
        command.add(docker);
        command.addAll(args);
        return new ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD);
    }

    private String command(List<String> args, long timeoutMs)
            throws IOException, InterruptedException {
        Process process = builder(args).start();
        try {
            process.getOutputStream().close();
            if (!process.waitFor(timeoutMs, TimeUnit.MILLISECONDS))
                throw new IOException("engine Docker command timed out");
            byte[] bytes = process.getInputStream().readNBytes(8193);
            if (process.exitValue() != 0 || bytes.length > 8192)
                throw new IOException("engine Docker command failed");
            return new String(bytes, StandardCharsets.UTF_8);
        } finally {
            process.destroyForcibly();
            process.getInputStream().close();
        }
    }

    @Override
    public void close() {
        synchronized (active) {
            if (!closed.compareAndSet(false, true)) return;
        }
        timers.shutdownNow();
        recovery.shutdownNow();
        for (var attempt : active) attempt.close();
    }
}
