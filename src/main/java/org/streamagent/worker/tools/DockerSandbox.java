package org.streamagent.worker.tools;

import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.domain.tools.SandboxPolicy;
import org.streamagent.domain.tools.ToolFailure;

import java.io.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * No host-code fallback or host mounts. The CLI endpoint must identify one stable daemon, never a
 * load balancer.
 */
public final class DockerSandbox {
    private Consumer<SandboxExecutions.Execution> engineCleanupEvidence = ignored -> {};

    /** Operator-installed metadata collector; it must be bounded and must not throw. */
    public DockerSandbox withEngineCleanupEvidence(
            Consumer<SandboxExecutions.Execution> collector) {
        engineCleanupEvidence = Objects.requireNonNull(collector);
        return this;
    }

    // Trusted non-dumpable PID 1 supervises both input and the child; never exec user code in PID
    // 1.
    private static final String SUPERVISOR =
            """
            import ctypes, os, signal, subprocess, sys, time
            if ctypes.CDLL(None).prctl(4, 0, 0, 0, 0) != 0:
                os._exit(125)
            signal.signal(signal.SIGALRM, lambda *args: os._exit(124))
            remaining = min(float(sys.argv[1]), float(sys.argv[2]) - time.time())
            if remaining <= 0:
                os._exit(124)
            signal.setitimer(signal.ITIMER_REAL, remaining)
            source = sys.stdin.buffer.read(16385)
            if len(source) > 16384:
                os._exit(125)
            os.mkdir('/tmp/workspace', 0o700)
            with open('/tmp/workspace/main.py', 'wb') as file:
                file.write(source)
            child = subprocess.Popen([sys.executable, '-I', '-B', '/tmp/workspace/main.py'], cwd='/tmp/workspace')
            status = child.wait()
            os._exit(status if 0 <= status < 124 else 1)
            """;
    private final SandboxSettings settings;
    private final Semaphore permits;
    private final ProcessStarter starter;
    private final Consumer<String> cleanupEvents;
    private final SandboxExecutions journal;
    private final Supplier<String> backendId;
    private final Supplier<String> cleanupBackendId;

    @FunctionalInterface
    interface ProcessStarter {
        Process start(ProcessBuilder builder) throws IOException;
    }

    public DockerSandbox(SandboxSettings settings) {
        this(settings, ProcessBuilder::start, outcome -> {});
    }

    public DockerSandbox(SandboxSettings settings, Consumer<String> cleanupEvents) {
        this(settings, ProcessBuilder::start, cleanupEvents);
    }

    DockerSandbox(
            SandboxSettings settings, ProcessStarter starter, Consumer<String> cleanupEvents) {
        this(settings, starter, cleanupEvents, null, () -> "standalone");
    }

    public DockerSandbox(
            SandboxSettings settings,
            Consumer<String> cleanupEvents,
            SandboxExecutions journal,
            Supplier<String> backendId) {
        this(
                settings,
                ProcessBuilder::start,
                cleanupEvents,
                Objects.requireNonNull(journal),
                backendId);
    }

    public DockerSandbox(
            SandboxSettings settings,
            Consumer<String> cleanupEvents,
            SandboxExecutions journal,
            Supplier<String> backendId,
            Supplier<String> cleanupBackendId) {
        this(
                settings,
                ProcessBuilder::start,
                cleanupEvents,
                Objects.requireNonNull(journal),
                backendId,
                cleanupBackendId);
    }

    DockerSandbox(
            SandboxSettings settings,
            ProcessStarter starter,
            Consumer<String> cleanupEvents,
            SandboxExecutions journal,
            Supplier<String> backendId) {
        this(settings, starter, cleanupEvents, journal, backendId, backendId);
    }

    DockerSandbox(
            SandboxSettings settings,
            ProcessStarter starter,
            Consumer<String> cleanupEvents,
            SandboxExecutions journal,
            Supplier<String> backendId,
            Supplier<String> cleanupBackendId) {
        this.settings = settings;
        this.starter = Objects.requireNonNull(starter);
        this.cleanupEvents = Objects.requireNonNull(cleanupEvents);
        this.journal = journal;
        this.backendId = Objects.requireNonNull(backendId);
        this.cleanupBackendId = Objects.requireNonNull(cleanupBackendId);
        permits = new Semaphore(settings.maxConcurrent());
    }

    public Map<String, Object> execute(String code, ToolRegistry.Invocation context)
            throws Exception {
        return execute(code, context, null);
    }

    /** A policy comes only from the trusted published contract, never from model arguments. */
    public Map<String, Object> execute(
            String code, ToolRegistry.Invocation context, SandboxPolicy policy) throws Exception {
        if (!settings.enabled()) throw new ToolFailure("sandbox_disabled", false);
        if (policy != null
                && (!settings.image().equals(policy.image())
                        || !settings.runtime().equals(policy.runtime())
                        || policy.timeoutMs() > settings.timeoutMs()
                        || policy.maxOutputBytes() > settings.maxOutputBytes()))
            throw new ToolRegistry.PolicyViolation();
        if (code == null
                || code.isBlank()
                || code.length() > SandboxPolicy.MAX_CODE_CHARACTERS
                || code.getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > SandboxPolicy.MAX_CODE_BYTES)
            throw new ToolFailure("sandbox_input_limit", false);
        context.checkActive();
        if (context.callId() == null
                || !context.callId().replace("-", "").matches("[a-fA-F0-9]{32}"))
            throw new ToolFailure("sandbox_invalid_identity", false);
        String backend = backendId.get();
        if (!permits.tryAcquire()) throw new ToolFailure("sandbox_busy", false);
        Process process = null;
        ExecutorService readers = null;
        Throwable failure = null;
        boolean interrupted = false;
        Attempt attempt = null;
        java.nio.file.Path receiptDirectory = null;
        try {
            long duration =
                    Math.min(
                            policy == null ? settings.timeoutMs() : policy.timeoutMs(),
                            context.remainingMs());
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(duration);
            long wallDeadline = System.currentTimeMillis() + duration;
            // Standalone isolation checks have no cached readiness service; bind their physical
            // attempt here.
            if (journal == null)
                backend = requirePhysicalBackend(null, deadline, context, new CleanupState(false));
            var execution =
                    journal == null
                            ? null
                            : journal.begin(context.run(), context.callId(), backend, deadline);
            String id = execution == null ? UUID.randomUUID().toString() : execution.id();
            attempt =
                    new Attempt(
                            id,
                            execution == null
                                    ? "stream-agent-" + id.replace("-", "")
                                    : execution.containerName(),
                            backend,
                            execution == null ? "" : execution.containerId());
            readers = Executors.newVirtualThreadPerTaskExecutor();
            int outputLimit = policy == null ? settings.maxOutputBytes() : policy.maxOutputBytes();
            String image = policy == null ? settings.image() : policy.image(),
                    runtime = policy == null ? settings.runtime() : policy.runtime();
            receiptDirectory = java.nio.file.Files.createTempDirectory("stream-agent-sandbox-");
            var command =
                    new ArrayList<>(
                            List.of(
                                    settings.dockerBinary(),
                                    "run",
                                    "--cidfile",
                                    receiptDirectory.resolve("container.id").toString(),
                                    "--pull=never",
                                    "--interactive",
                                    "--rm",
                                    "--name",
                                    attempt.name,
                                    "--label",
                                    "stream-agent.sandbox=1",
                                    "--label",
                                    "stream-agent.execution=" + id,
                                    "--label",
                                    "stream-agent.backend=" + TextTerms.hash(backend),
                                    "--label",
                                    "stream-agent.call=" + context.callId(),
                                    "--label",
                                    "stream-agent.run=" + context.run().id(),
                                    "--label",
                                    "stream-agent.epoch=" + context.run().epoch(),
                                    "--network",
                                    "none",
                                    "--read-only",
                                    "--pids-limit",
                                    Integer.toString(SandboxPolicy.PIDS_LIMIT),
                                    "--memory",
                                    SandboxPolicy.MEMORY_MIB + "m",
                                    "--memory-swap",
                                    SandboxPolicy.MEMORY_MIB + "m",
                                    "--cpus",
                                    SandboxPolicy.CPU_LIMIT,
                                    "--user",
                                    SandboxPolicy.UID + ":" + SandboxPolicy.UID,
                                    "--cap-drop",
                                    "ALL",
                                    "--security-opt",
                                    "no-new-privileges:true",
                                    "--log-driver",
                                    "none",
                                    "--tmpfs",
                                    "/tmp:rw,noexec,nosuid,size=" + SandboxPolicy.TMPFS_MIB + "m",
                                    "--workdir",
                                    "/tmp"));
            for (String variable :
                    List.of(
                            "HTTP_PROXY",
                            "HTTPS_PROXY",
                            "ALL_PROXY",
                            "NO_PROXY",
                            "FTP_PROXY",
                            "http_proxy",
                            "https_proxy",
                            "all_proxy",
                            "no_proxy",
                            "ftp_proxy")) command.addAll(List.of("--env", variable + "="));
            command.addAll(List.of("--env", "HOME=/tmp"));
            if (!runtime.isBlank()) command.addAll(List.of("--runtime", runtime));
            context.checkActive();
            // Cached readiness is an admission hint. Check the CLI's actual daemon before creating
            // resources.
            if (journal != null)
                requirePhysicalBackend(backend, deadline, context, new CleanupState(false));
            context.checkActive();
            long remaining = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime());
            if (remaining <= 0) throw new ToolFailure("sandbox_timeout", false);
            command.addAll(
                    List.of(
                            image,
                            "python",
                            "-I",
                            "-B",
                            "-c",
                            SUPERVISOR,
                            String.valueOf(remaining / 1000.0),
                            String.valueOf(wallDeadline / 1000.0)));
            try {
                process = starter.start(new ProcessBuilder(command).redirectErrorStream(true));
            } catch (IOException ex) {
                throw new ToolFailure("sandbox_backend_unavailable", false);
            }
            if (journal != null) journal.running(attempt.id);
            var child = process;
            var overflow = new AtomicBoolean();
            Future<?> input =
                    readers.submit(
                            () -> {
                                try (var stream = child.getOutputStream()) {
                                    stream.write(
                                            code.getBytes(java.nio.charset.StandardCharsets.UTF_8));
                                } catch (IOException ex) {
                                    throw new java.io.UncheckedIOException(ex);
                                }
                            });
            Future<byte[]> output =
                    readers.submit(
                            () -> {
                                var bytes = new ByteArrayOutputStream();
                                try (var stream = child.getInputStream()) {
                                    byte[] buffer = new byte[1024];
                                    int count;
                                    while ((count = stream.read(buffer)) >= 0) {
                                        if (bytes.size() + count > outputLimit) {
                                            overflow.set(true);
                                            break;
                                        }
                                        bytes.write(buffer, 0, count);
                                    }
                                }
                                return bytes.toByteArray();
                            });
            long recheck = 0;
            while (process.isAlive() && !overflow.get() && System.nanoTime() < deadline) {
                if (System.nanoTime() >= recheck) {
                    context.checkActive();
                    recheck = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
                }
                process.waitFor(25, TimeUnit.MILLISECONDS);
            }
            if (overflow.get()) throw new ToolFailure("sandbox_output_limit", false);
            if (process.isAlive()) throw new ToolFailure("sandbox_timeout", false);
            int status = process.exitValue();
            if (status == 124 || status == 137) throw new ToolFailure("sandbox_timeout", false);
            if (status >= 125) throw new ToolFailure("sandbox_backend_failed", false);
            input.get(1, TimeUnit.SECONDS);
            byte[] bytes = output.get(1, TimeUnit.SECONDS);
            if (overflow.get()) throw new ToolFailure("sandbox_output_limit", false);
            context.checkActive();
            return Map.of(
                    "exit_code",
                    status,
                    "stdout",
                    new String(bytes, java.nio.charset.StandardCharsets.UTF_8),
                    "isolated",
                    true);
        } catch (InterruptedException ex) {
            interrupted = true;
            var cancelled = new CancellationException("sandbox interrupted");
            cancelled.initCause(ex);
            failure = cancelled;
            throw cancelled;
        } catch (Exception | Error ex) {
            failure = ex;
            throw ex;
        } finally {
            // Local slots may be reused; the shared durable permit stays held until journal
            // CLEANED.
            var cleanup = new CleanupState(interrupted | Thread.interrupted());
            try {
                // Docker writes the immutable ID before starting code. --rm may remove the
                // container
                // before cleanup can inspect it; retain this creation receipt for absence checks.
                if (receiptDirectory != null && attempt != null)
                    try (var input =
                            java.nio.file.Files.newInputStream(
                                    receiptDirectory.resolve("container.id"))) {
                        String id =
                                new String(
                                                input.readNBytes(65),
                                                java.nio.charset.StandardCharsets.US_ASCII)
                                        .strip();
                        if (id.matches("[a-f0-9]{64}")) attempt.containerId = id;
                    } catch (IOException unavailable) {
                        /* Without a receipt, cleanup must still prove identity or remain uncertain. */
                    }
                String outcome = clean(process, attempt, cleanup, false);
                event(outcome);
                if (!confirmed(outcome)) {
                    var cleanupFailure = new ToolFailure("sandbox_cleanup_failed", true);
                    // Preserve cancellation/fencing. Other failures must not retain a false
                    // "known outcome" classification when container termination is unconfirmed.
                    if (failure instanceof CancellationException
                            || failure instanceof ToolRegistry.PolicyViolation
                            || failure instanceof Error) failure.addSuppressed(cleanupFailure);
                    else {
                        if (failure != null) cleanupFailure.addSuppressed(failure);
                        throw cleanupFailure;
                    }
                }
            } finally {
                try {
                    if (readers != null) readers.shutdownNow();
                    if (receiptDirectory != null)
                        try {
                            java.nio.file.Files.deleteIfExists(
                                    receiptDirectory.resolve("container.id"));
                            java.nio.file.Files.deleteIfExists(receiptDirectory);
                        } catch (IOException ignored) {
                            event("receipt_cleanup_error");
                        }
                } finally {
                    permits.release();
                    if (cleanup.interrupted | Thread.interrupted())
                        Thread.currentThread().interrupt();
                }
            }
        }
    }

    private void event(String outcome) {
        try {
            cleanupEvents.accept(outcome);
        } catch (RuntimeException ignored) {
            /* Metrics cannot suppress cleanup or replace the execution failure. */
        }
    }

    private static final class Attempt {
        final String id, name, backend, cleanupToken;
        String containerId;

        Attempt(String id, String name, String backend, String containerId) {
            this(id, name, backend, containerId, "");
        }

        Attempt(String id, String name, String backend, String containerId, String cleanupToken) {
            this.id = id;
            this.name = name;
            this.backend = backend;
            this.containerId = containerId;
            this.cleanupToken = cleanupToken;
        }
    }

    private static final class CleanupState {
        boolean interrupted;

        CleanupState(boolean interrupted) {
            this.interrupted = interrupted;
        }
    }

    /** Claims an expired/cleanup-pending attempt before issuing any Docker command. */
    public boolean reconcile(SandboxExecutions.Execution execution) {
        if (journal == null)
            throw new IllegalStateException("sandbox reconciliation requires a journal");
        String token = UUID.randomUUID().toString();
        if (!journal.claimCleanup(execution, cleanupBackendId.get(), token)) return false;
        if (execution.id().equals(execution.callId())) {
            try {
                engineCleanupEvidence.accept(execution);
            } catch (RuntimeException unavailable) {
                org.slf4j.LoggerFactory.getLogger(DockerSandbox.class)
                        .warn("pi_cleanup_evidence status=collection_failed");
            }
        }
        if (journal.cleanupPreparedEngine(execution.id(), token)) return true;
        execution = journal.find(execution.id());
        if (execution == null) return false;
        var state = new CleanupState(Thread.interrupted());
        try {
            String outcome =
                    clean(
                            null,
                            new Attempt(
                                    execution.id(),
                                    execution.containerName(),
                                    execution.backendId(),
                                    execution.containerId(),
                                    token),
                            state,
                            true);
            event(outcome);
            return confirmed(outcome);
        } finally {
            if (state.interrupted | Thread.interrupted()) Thread.currentThread().interrupt();
        }
    }

    /**
     * Trusted operator recovery, never called by the periodic scanner. The operator must prove the
     * old creator and outstanding create requests are quiescent, not merely that a CLI exited. This
     * method independently checks database fencing, daemon identity and physical absence. Nonempty
     * or failed lookups remain uncertain; this path never deletes containers.
     */
    public boolean reconcileUnobservedEngine(SandboxExecutions.EngineCreatorFence fence) {
        if (journal == null) throw new IllegalStateException("engine recovery requires a journal");
        var execution = fence.execution();
        if (!execution.containerId().isBlank()) return false;
        String token = UUID.randomUUID().toString();
        if (!journal.claimCleanup(execution, cleanupBackendId.get(), token)) return false;
        var state = new CleanupState(Thread.interrupted());
        String outcome = "creator_unfenced";
        boolean confirmed = false;
        try {
            if (!journal.engineAbsenceEligible(fence, token)) return false;
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
            outcome = physicalBackendFailure(execution.backendId(), deadline, state);
            if (outcome != null) return false;
            Process probe = null;
            outcome = "label_lookup_failed";
            try {
                probe =
                        starter.start(
                                new ProcessBuilder(
                                                settings.dockerBinary(),
                                                "container",
                                                "ls",
                                                "--all",
                                                "--filter",
                                                "label=stream-agent.execution=" + execution.id(),
                                                "--no-trunc",
                                                "--format",
                                                "{{.ID}}")
                                        .redirectError(ProcessBuilder.Redirect.DISCARD));
                if (!await(probe, deadline, state) || probe.exitValue() != 0) return false;
                try (var output = probe.getInputStream()) {
                    if (output.readNBytes(1).length != 0) {
                        outcome = "label_lookup_nonempty";
                        return false;
                    }
                }
            } finally {
                stop(probe);
            }
            outcome = physicalBackendFailure(execution.backendId(), deadline, state);
            if (outcome != null) return false;
            outcome = "creator_unfenced";
            confirmed = journal.confirmEngineAbsent(fence, token);
            if (confirmed) event("absent");
            return confirmed;
        } catch (IOException | RuntimeException unavailable) {
            outcome = "error";
            return false;
        } finally {
            try {
                if (!confirmed)
                    journal.pending(execution.id(), token, outcome == null ? "error" : outcome);
            } finally {
                if (state.interrupted | Thread.interrupted()) Thread.currentThread().interrupt();
            }
        }
    }

    private String clean(
            Process execution, Attempt attempt, CleanupState state, boolean recovering) {
        String outcome = cleanContainer(execution, attempt, state, recovering);
        if (journal != null && attempt != null) {
            try {
                if (attempt.cleanupToken.isEmpty()) {
                    if (confirmed(outcome)) journal.cleanupConfirmed(attempt.id);
                    else journal.pending(attempt.id, outcome);
                } else {
                    if (confirmed(outcome))
                        journal.cleanupConfirmed(attempt.id, attempt.cleanupToken);
                    else journal.pending(attempt.id, attempt.cleanupToken, outcome);
                }
            } catch (RuntimeException unavailable) {
                return "journal_unavailable";
            }
        }
        return outcome;
    }

    private static boolean confirmed(String outcome) {
        return Set.of("not_started", "removed", "absent").contains(outcome);
    }

    private String cleanContainer(
            Process execution, Attempt attempt, CleanupState state, boolean recovering) {
        if (!recovering && execution == null) return "not_started";
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
        Process removal = null, inspection = null;
        try {
            boolean absenceSafe =
                    execution != null
                            && !execution.isAlive()
                            && execution.exitValue() >= 0
                            && execution.exitValue() < 125;
            if (execution != null && execution.isAlive()) {
                execution.destroyForcibly();
                if (!await(
                        execution,
                        Math.min(deadline, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(500)),
                        state)) return "error";
            }
            if (journal != null && !attempt.backend.equals(cleanupBackendId.get()))
                return "backend_mismatch";
            String backendFailure = physicalBackendFailure(attempt.backend, deadline, state);
            if (backendFailure != null) return backendFailure;
            inspection =
                    starter.start(
                            new ProcessBuilder(
                                            settings.dockerBinary(),
                                            "container",
                                            "inspect",
                                            "--format",
                                            "{{.Id}}|{{index .Config.Labels"
                                                    + " \"stream-agent.execution\"}}|{{index"
                                                    + " .Config.Labels \"stream-agent.backend\"}}",
                                            attempt.containerId.isBlank()
                                                    ? attempt.name
                                                    : attempt.containerId)
                                    .redirectError(ProcessBuilder.Redirect.DISCARD));
            if (!await(inspection, deadline, state)) return "error";
            if (inspection.exitValue() == 0) {
                String[] identity;
                try (var output = inspection.getInputStream()) {
                    identity =
                            new String(
                                            output.readNBytes(512),
                                            java.nio.charset.StandardCharsets.UTF_8)
                                    .strip()
                                    .split("\\|", -1);
                }
                if (identity.length != 3
                        || !identity[0].matches("[a-f0-9]{64}")
                        || !identity[1].equals(attempt.id)
                        || !identity[2].equals(TextTerms.hash(attempt.backend))
                        || (!attempt.containerId.isBlank()
                                && !identity[0].equals(attempt.containerId)))
                    return "identity_mismatch";
                attempt.containerId = identity[0];
                if (journal != null) {
                    if (attempt.cleanupToken.isEmpty())
                        journal.observed(attempt.id, attempt.containerId);
                    else journal.observed(attempt.id, attempt.cleanupToken, attempt.containerId);
                }
            } else return absent(attempt, absenceSafe, deadline, state);
            // Delete the inspected immutable ID, never a reusable name from another physical
            // attempt.
            if (System.nanoTime() >= deadline) return "error";
            backendFailure = physicalBackendFailure(attempt.backend, deadline, state);
            if (backendFailure != null) return backendFailure;
            removal =
                    starter.start(
                            new ProcessBuilder(
                                            settings.dockerBinary(),
                                            "rm",
                                            "-f",
                                            attempt.containerId)
                                    .redirectError(ProcessBuilder.Redirect.DISCARD)
                                    .redirectOutput(ProcessBuilder.Redirect.DISCARD));
            if (!await(removal, deadline, state)) return "error";
            if (removal.exitValue() == 0) return "removed";
            return absent(attempt, true, deadline, state);
        } catch (IOException | RuntimeException ex) {
            return "error";
        } finally {
            stop(removal);
            stop(inspection);
            stop(execution);
        }
    }

    private String absent(Attempt attempt, boolean completed, long deadline, CleanupState state)
            throws IOException {
        if (System.nanoTime() >= deadline) return "error";
        Process probe = null;
        try {
            String filter =
                    attempt.containerId.isBlank()
                            ? "name=^/" + attempt.name + "$"
                            : "id=" + attempt.containerId;
            probe =
                    starter.start(
                            new ProcessBuilder(
                                            settings.dockerBinary(),
                                            "container",
                                            "ls",
                                            "--all",
                                            "--filter",
                                            filter,
                                            "--format",
                                            "{{.ID}}")
                                    .redirectError(ProcessBuilder.Redirect.DISCARD));
            if (!await(probe, deadline, state) || probe.exitValue() != 0) return "error";
            try (var output = probe.getInputStream()) {
                if (output.readNBytes(128).length != 0) return "error";
                // A successful empty query on a newly selected daemon cannot prove the old resource
                // is gone.
                String backendFailure = physicalBackendFailure(attempt.backend, deadline, state);
                if (backendFailure != null) return backendFailure;
                // A killed CLI can leave a delayed create request. An empty snapshot alone is
                // insufficient.
                return completed || !attempt.containerId.isBlank() ? "absent" : "unobserved";
            }
        } finally {
            stop(probe);
        }
    }

    private String requirePhysicalBackend(
            String expected, long deadline, ToolRegistry.Invocation context, CleanupState state) {
        final String actual;
        try {
            actual = physicalBackendId(deadline, context, state);
        } catch (IOException unavailable) {
            throw new ToolFailure("sandbox_backend_unavailable", false);
        }
        if (actual == null) throw new ToolFailure("sandbox_backend_unavailable", false);
        if (expected != null && !expected.equals(actual))
            throw new ToolFailure("sandbox_backend_identity_changed", false);
        return actual;
    }

    private String physicalBackendFailure(String expected, long deadline, CleanupState state)
            throws IOException {
        try {
            String actual = physicalBackendId(deadline, null, state);
            return actual == null
                    ? "backend_unavailable"
                    : expected.equals(actual) ? null : "backend_mismatch";
        } catch (IOException failure) {
            return "backend_unavailable";
        }
    }

    /** Bounded point-of-use check, never invoked by the periodic 100ms execution guard. */
    private String physicalBackendId(
            long deadline, ToolRegistry.Invocation context, CleanupState state) throws IOException {
        if (System.nanoTime() >= deadline) return null;
        Process probe = null;
        try {
            probe =
                    starter.start(
                            new ProcessBuilder(
                                            settings.dockerBinary(), "info", "--format", "{{.ID}}")
                                    .redirectError(ProcessBuilder.Redirect.DISCARD));
            if (context == null) {
                if (!await(probe, deadline, state)) return null;
            } else {
                long recheck = 0;
                while (probe.isAlive()) {
                    long at = System.nanoTime();
                    if (at >= deadline) return null;
                    if (at >= recheck) {
                        context.checkActive();
                        recheck = at + TimeUnit.MILLISECONDS.toNanos(100);
                    }
                    try {
                        probe.waitFor(
                                Math.min(TimeUnit.MILLISECONDS.toNanos(25), deadline - at),
                                TimeUnit.NANOSECONDS);
                    } catch (InterruptedException interrupted) {
                        state.interrupted = true;
                        Thread.currentThread().interrupt();
                        throw new CancellationException("sandbox backend probe interrupted");
                    }
                }
            }
            if (probe.exitValue() != 0 || System.nanoTime() >= deadline) return null;
            try (var output = probe.getInputStream()) {
                String actual =
                        new String(output.readNBytes(256), java.nio.charset.StandardCharsets.UTF_8)
                                .strip();
                return actual.matches("[A-Za-z0-9][A-Za-z0-9:_.-]{0,127}") ? actual : null;
            }
        } finally {
            stop(probe);
        }
    }

    private static boolean await(Process process, long deadline, CleanupState state) {
        while (process.isAlive()) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) return false;
            try {
                if (process.waitFor(remaining, TimeUnit.NANOSECONDS)) return true;
            } catch (InterruptedException ex) {
                state.interrupted = true;
            }
        }
        return true;
    }

    private static void stop(Process process) {
        if (process != null)
            try {
                if (process.isAlive()) process.destroyForcibly();
            } catch (RuntimeException ignored) {
            }
    }
}
