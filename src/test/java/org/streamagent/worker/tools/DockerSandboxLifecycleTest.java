package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.domain.tools.SandboxPolicy;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Tests the Docker process boundary without claiming to execute a container or Python code. */
class DockerSandboxLifecycleTest {
    private static final String IMAGE = "python@sha256:" + "a".repeat(64);

    private static SandboxPolicy policy(long timeout, int output) {
        return new SandboxPolicy("python", "1", IMAGE, "", timeout, output);
    }

    private static SandboxSettings settings(long timeout, int output) {
        return new SandboxSettings(true, "trusted-docker", IMAGE, "", timeout, output, 1);
    }

    private static ToolRegistry.Invocation invocation(Runnable guard) {
        var run =
                new DurableStore.Run(
                        UUID.randomUUID().toString(),
                        "sandbox-session",
                        "command",
                        "RUNNING",
                        "text",
                        null,
                        "",
                        1,
                        "worker",
                        Long.MAX_VALUE);
        return new ToolRegistry.Invocation(
                run,
                UUID.randomUUID().toString(),
                System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                "",
                "tenant",
                "user",
                guard);
    }

    private static ToolRegistry.Invocation invocation() {
        return invocation(() -> {});
    }

    @Test
    void runsOnlyTheFrozenImageAndFixedIsolationAndReturnsBoundedOutput() throws Exception {
        var process = FakeProcess.finished(0, "42\n");
        var launcher = new Launcher(process);
        var outcomes = new CopyOnWriteArrayList<String>();
        var sandbox = new DockerSandbox(settings(3000, 1024), launcher, outcomes::add);
        assertEquals(
                Map.of("exit_code", 0, "stdout", "42\n", "isolated", true),
                sandbox.execute("print(42)", invocation(), policy(1000, 512)));
        var command =
                launcher.commands.stream()
                        .filter(c -> c.get(1).equals("run"))
                        .findFirst()
                        .orElseThrow();
        assertEquals("trusted-docker", command.getFirst());
        assertOption(command, "--network", "none");
        assertTrue(command.contains("--read-only"));
        assertTrue(command.contains("--rm"));
        assertTrue(command.contains("--pull=never"));
        assertOption(command, "--pids-limit", "64");
        assertOption(command, "--memory", "128m");
        assertOption(command, "--memory-swap", "128m");
        assertOption(command, "--cpus", "0.5");
        assertOption(command, "--user", "65534:65534");
        assertOption(command, "--cap-drop", "ALL");
        assertOption(command, "--security-opt", "no-new-privileges:true");
        assertOption(command, "--tmpfs", "/tmp:rw,noexec,nosuid,size=16m");
        assertFalse(command.contains("--privileged"));
        assertFalse(command.contains("--volume"));
        assertFalse(command.contains("--mount"));
        assertEquals(1, Collections.frequency(command, IMAGE));
        assertEquals("python", command.get(command.indexOf(IMAGE) + 1));
        assertTrue(command.contains("HTTP_PROXY="));
        assertTrue(command.contains("HTTPS_PROXY="));
        assertTrue(command.contains("ALL_PROXY="));
        assertFalse(command.contains("print(42)"));
        assertEquals("print(42)", process.stdin.toString(StandardCharsets.UTF_8));
        assertTrue(
                Double.parseDouble(command.getLast()) > 1_000_000_000,
                "supervisor receives an absolute Unix deadline");
        assertTrue(
                command.get(command.indexOf("-c") + 1)
                        .contains("float(sys.argv[2]) - time.time()"));
        assertEquals(
                "a".repeat(64),
                launcher.commands.getLast().getLast(),
                "cleanup targets inspected immutable ID");
        assertEquals(
                3,
                launcher.commands.stream().filter(c -> c.get(1).equals("info")).count(),
                "checks happen at creation/cleanup boundaries");
        assertEquals(List.of("removed"), outcomes);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void cancellationAndRevocationDuringExecutionStopTheProcessAndReleaseCapacity(boolean revoke)
            throws Exception {
        var running = FakeProcess.running("");
        var launcher = new Launcher(running, FakeProcess.finished(0, "next"));
        var sandbox = new DockerSandbox(settings(3000, 512), launcher, outcome -> {});
        var denied = new AtomicBoolean();
        var execution =
                start(
                        () ->
                                sandbox.execute(
                                        "while True: pass",
                                        invocation(
                                                () -> {
                                                    if (denied.get()) {
                                                        if (revoke)
                                                            throw new ToolRegistry
                                                                    .PolicyViolation();
                                                        throw new CancellationException(
                                                                "cancelled");
                                                    }
                                                }),
                                        policy(3000, 512)));
        assertTrue(running.waiting.await(3, TimeUnit.SECONDS));
        assertEquals(
                "sandbox_busy",
                assertThrows(
                                ToolFailure.class,
                                () -> sandbox.execute("print(1)", invocation(), policy(3000, 512)))
                        .code());
        assertEquals(1, launcher.runs.get());
        denied.set(true);
        execution.await();
        if (revoke) assertInstanceOf(ToolRegistry.PolicyViolation.class, execution.failure.get());
        else assertInstanceOf(CancellationException.class, execution.failure.get());
        assertTrue(running.destroyed.get());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(3000, 512)).get("stdout"));
    }

    @Test
    void executionTimeoutStopsTheProcessAndReleasesCapacity() throws Exception {
        var running = FakeProcess.running("");
        var launcher = new Launcher(running, FakeProcess.finished(0, "next"));
        var sandbox = new DockerSandbox(settings(100, 512), launcher, outcome -> {});
        assertEquals(
                "sandbox_timeout",
                assertThrows(
                                ToolFailure.class,
                                () ->
                                        sandbox.execute(
                                                "while True: pass", invocation(), policy(100, 512)))
                        .code());
        assertTrue(running.destroyed.get());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(100, 512)).get("stdout"));
    }

    @Test
    void outputOverflowStopsTheProcessAndUsesThePublishedOutputLimit() throws Exception {
        var running = FakeProcess.running("x".repeat(300));
        var launcher = new Launcher(running, FakeProcess.finished(0, "next"));
        var sandbox = new DockerSandbox(settings(3000, 1024), launcher, outcome -> {});
        assertEquals(
                "sandbox_output_limit",
                assertThrows(
                                ToolFailure.class,
                                () ->
                                        sandbox.execute(
                                                "print('large')", invocation(), policy(3000, 256)))
                        .code());
        assertTrue(running.destroyed.get());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(3000, 256)).get("stdout"));
    }

    @Test
    void rejectsDifferentAuthorityOrLargerBudgetsBeforeLaunchingAnyProcess() throws Exception {
        var launcher = new Launcher(FakeProcess.finished(0, "next"));
        var sandbox = new DockerSandbox(settings(1000, 512), launcher, outcome -> {});
        var differentImage =
                new SandboxPolicy("python", "1", "python@sha256:" + "b".repeat(64), "", 1000, 512);
        var differentRuntime = new SandboxPolicy("python", "1", IMAGE, "another", 1000, 512);
        for (var invalid :
                List.of(differentImage, differentRuntime, policy(1100, 512), policy(1000, 1024)))
            assertThrows(
                    ToolRegistry.PolicyViolation.class,
                    () -> sandbox.execute("print(1)", invocation(), invalid));
        assertEquals(
                "sandbox_input_limit",
                assertThrows(
                                ToolFailure.class,
                                () ->
                                        sandbox.execute(
                                                "x".repeat(8193), invocation(), policy(1000, 512)))
                        .code());
        var context = invocation();
        var invalidId =
                new ToolRegistry.Invocation(context.run(), null, context.deadlineNanos(), "");
        assertEquals(
                "sandbox_invalid_identity",
                assertThrows(
                                ToolFailure.class,
                                () -> sandbox.execute("print(1)", invalidId, policy(1000, 512)))
                        .code());
        assertEquals(0, launcher.runs.get());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(1000, 512)).get("stdout"));
    }

    @Test
    void processLaunchFailureDoesNotLaunchCleanupOrRetainCapacity() throws Exception {
        var launcher = new Launcher(FakeProcess.finished(0, "next"));
        launcher.failLaunch.set(true);
        var outcomes = new CopyOnWriteArrayList<String>();
        var sandbox = new DockerSandbox(settings(1000, 512), launcher, outcomes::add);
        assertEquals(
                "sandbox_backend_unavailable",
                assertThrows(
                                ToolFailure.class,
                                () -> sandbox.execute("print(1)", invocation(), policy(1000, 512)))
                        .code());
        assertEquals(List.of("not_started"), outcomes);
        assertEquals(2, launcher.commands.size());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(1000, 512)).get("stdout"));
    }

    @Test
    void interruptionDuringExecutionCleansUpAndRestoresInterruptFlag() throws Exception {
        var running = FakeProcess.running("");
        var launcher = new Launcher(running, FakeProcess.finished(0, "next"));
        var sandbox = new DockerSandbox(settings(3000, 512), launcher, outcome -> {});
        var execution =
                start(() -> sandbox.execute("while True: pass", invocation(), policy(3000, 512)));
        assertTrue(running.waiting.await(3, TimeUnit.SECONDS));
        execution.thread.interrupt();
        execution.await();
        assertInstanceOf(CancellationException.class, execution.failure.get());
        assertTrue(execution.interrupted.get());
        assertTrue(running.destroyed.get());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(3000, 512)).get("stdout"));
    }

    @Test
    void interruptionDuringCleanupStillWaitsForRemovalAndRestoresInterruptFlag() throws Exception {
        var removal = FakeProcess.running("");
        var launcher =
                new Launcher(FakeProcess.finished(0, "first"), FakeProcess.finished(0, "next"));
        launcher.removals.add(removal);
        var sandbox = new DockerSandbox(settings(3000, 512), launcher, outcome -> {});
        var execution = start(() -> sandbox.execute("print(1)", invocation(), policy(3000, 512)));
        assertTrue(removal.waiting.await(3, TimeUnit.SECONDS));
        execution.thread.interrupt();
        assertTrue(removal.interrupted.await(3, TimeUnit.SECONDS));
        removal.finish(0);
        execution.await();
        assertNull(execution.failure.get());
        assertTrue(execution.interrupted.get());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(3000, 512)).get("stdout"));
    }

    @Test
    void automaticRemovalIsConfirmedWithThePreviouslyInspectedContainerId() throws Exception {
        var launcher = new Launcher(FakeProcess.finished(0, "done"));
        launcher.removals.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(0, ""));
        var outcomes = new CopyOnWriteArrayList<String>();
        var sandbox = new DockerSandbox(settings(1000, 512), launcher, outcomes::add);
        assertEquals(
                "done", sandbox.execute("print(1)", invocation(), policy(1000, 512)).get("stdout"));
        assertEquals(List.of("absent"), outcomes);
        assertEquals(
                List.of(
                        "trusted-docker",
                        "container",
                        "ls",
                        "--all",
                        "--filter",
                        "id=" + "a".repeat(64),
                        "--format",
                        "{{.ID}}"),
                launcher.commands.stream()
                        .filter(c -> c.get(1).equals("container") && c.get(2).equals("ls"))
                        .findFirst()
                        .orElseThrow());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unreachableDaemonOrRemainingContainerCannotClaimCleanupSuccess(boolean remains)
            throws Exception {
        var launcher =
                new Launcher(FakeProcess.finished(0, "done"), FakeProcess.finished(0, "next"));
        launcher.removals.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(remains ? 0 : 1, remains ? "container-id\n" : ""));
        var outcomes = new CopyOnWriteArrayList<String>();
        var sandbox = new DockerSandbox(settings(1000, 512), launcher, outcomes::add);
        var failure =
                assertThrows(
                        ToolFailure.class,
                        () -> sandbox.execute("print(1)", invocation(), policy(1000, 512)));
        assertEquals("sandbox_cleanup_failed", failure.code());
        assertTrue(failure.uncertain());
        assertEquals(List.of("error"), outcomes);
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(1000, 512)).get("stdout"));
    }

    @Test
    void cleanupFailureDoesNotReplaceTheOriginalCancellation() throws Exception {
        var running = FakeProcess.running("");
        var launcher = new Launcher(running);
        launcher.removals.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(1, ""));
        var denied = new AtomicBoolean();
        var outcomes = new CopyOnWriteArrayList<String>();
        var sandbox = new DockerSandbox(settings(3000, 512), launcher, outcomes::add);
        var execution =
                start(
                        () ->
                                sandbox.execute(
                                        "while True: pass",
                                        invocation(
                                                () -> {
                                                    if (denied.get())
                                                        throw new CancellationException(
                                                                "original cancellation");
                                                }),
                                        policy(3000, 512)));
        assertTrue(running.waiting.await(3, TimeUnit.SECONDS));
        denied.set(true);
        execution.await();
        assertInstanceOf(CancellationException.class, execution.failure.get());
        assertEquals("original cancellation", execution.failure.get().getMessage());
        var suppressed = execution.failure.get().getSuppressed();
        assertEquals(1, suppressed.length);
        assertInstanceOf(ToolFailure.class, suppressed[0]);
        assertEquals("sandbox_cleanup_failed", ((ToolFailure) suppressed[0]).code());
        assertEquals(List.of("error"), outcomes);
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void unconfirmedCleanupAfterLimitFailureCannotReportAKnownOutcome(boolean overflow) {
        long timeout = overflow ? 3000 : 100;
        var launcher = new Launcher(FakeProcess.running(overflow ? "x".repeat(300) : ""));
        launcher.removals.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(1, ""));
        var sandbox = new DockerSandbox(settings(timeout, 256), launcher, outcome -> {});
        var failure =
                assertThrows(
                        ToolFailure.class,
                        () ->
                                sandbox.execute(
                                        "while True: pass", invocation(), policy(timeout, 256)));
        assertEquals("sandbox_cleanup_failed", failure.code());
        assertTrue(failure.uncertain());
        assertEquals(1, failure.getSuppressed().length);
        assertEquals(
                overflow ? "sandbox_output_limit" : "sandbox_timeout",
                assertInstanceOf(ToolFailure.class, failure.getSuppressed()[0]).code());
    }

    @Test
    void creationReceiptConfirmsRemovalWhenAttachedCliTerminationRacesWithAutoRemove() {
        var process = FakeProcess.running("");
        var launcher = new Launcher(process);
        launcher.inspections.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(0, ""));
        DockerSandbox.ProcessStarter receipt =
                builder -> {
                    var command = builder.command();
                    if (command.get(1).equals("run"))
                        java.nio.file.Files.writeString(
                                java.nio.file.Path.of(
                                        command.get(command.indexOf("--cidfile") + 1)),
                                "a".repeat(64));
                    return launcher.start(builder);
                };
        var outcomes = new ArrayList<String>();
        var sandbox = new DockerSandbox(settings(100, 512), receipt, outcomes::add);
        assertEquals(
                "sandbox_timeout",
                assertThrows(
                                ToolFailure.class,
                                () ->
                                        sandbox.execute(
                                                "while True: pass", invocation(), policy(100, 512)))
                        .code());
        assertEquals(List.of("absent"), outcomes);
        assertTrue(process.destroyed.get());
        var run =
                launcher.commands.stream()
                        .filter(c -> c.get(1).equals("run"))
                        .findFirst()
                        .orElseThrow();
        assertFalse(
                java.nio.file.Files.exists(
                        java.nio.file.Path.of(run.get(run.indexOf("--cidfile") + 1)).getParent()));
    }

    @Test
    void everyPhysicalAttemptHasAUniqueNameEvenForTheSameToolCall() throws Exception {
        var launcher = new Launcher(FakeProcess.finished(0, "one"), FakeProcess.finished(0, "two"));
        var sandbox = new DockerSandbox(settings(1000, 512), launcher, outcome -> {});
        var context = invocation();
        sandbox.execute("print(1)", context, policy(1000, 512));
        sandbox.execute("print(2)", context, policy(1000, 512));
        var runs =
                launcher.commands.stream().filter(command -> command.get(1).equals("run")).toList();
        assertNotEquals(
                runs.get(0).get(runs.get(0).indexOf("--name") + 1),
                runs.get(1).get(runs.get(1).indexOf("--name") + 1));
    }

    @Test
    void persistsBeforeLaunchAndConfirmsIdentityBeforeRecordingCleanup() throws Exception {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        when(journal.begin(eq(context.run()), eq(context.callId()), eq("daemon-one"), anyLong()))
                .thenReturn(execution);
        var launcher = new Launcher(FakeProcess.finished(0, "done"));
        DockerSandbox.ProcessStarter ordered =
                builder -> {
                    verify(journal)
                            .begin(
                                    eq(context.run()),
                                    eq(context.callId()),
                                    eq("daemon-one"),
                                    anyLong());
                    return launcher.start(builder);
                };
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), ordered, outcome -> {}, journal, () -> "daemon-one");
        assertEquals("done", sandbox.execute("print(1)", context, policy(1000, 512)).get("stdout"));
        var order = inOrder(journal);
        order.verify(journal)
                .begin(eq(context.run()), eq(context.callId()), eq("daemon-one"), anyLong());
        order.verify(journal).running(execution.id());
        order.verify(journal).observed(execution.id(), "a".repeat(64));
        order.verify(journal).cleanupConfirmed(execution.id());
    }

    @Test
    void lostExecutionReadinessStillCleansTheCurrentAttemptButRejectsTheNextStart()
            throws Exception {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        when(journal.begin(eq(context.run()), eq(context.callId()), eq("daemon-one"), anyLong()))
                .thenReturn(execution);
        var admissionReady = new AtomicBoolean(true);
        var launcher = new Launcher(FakeProcess.finished(0, "done"));
        DockerSandbox.ProcessStarter changed =
                builder -> {
                    if (builder.command().get(1).equals("run")) admissionReady.set(false);
                    return launcher.start(builder);
                };
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512),
                        changed,
                        outcome -> {},
                        journal,
                        () -> {
                            if (!admissionReady.get())
                                throw new IllegalStateException("image unavailable");
                            return "daemon-one";
                        },
                        () -> "daemon-one");
        assertEquals("done", sandbox.execute("print(1)", context, policy(1000, 512)).get("stdout"));
        verify(journal).cleanupConfirmed(execution.id());
        assertEquals("rm", launcher.commands.getLast().get(1));
        assertThrows(
                IllegalStateException.class,
                () -> sandbox.execute("print(2)", invocation(), policy(1000, 512)));
        assertEquals(1, launcher.runs.get());
    }

    @Test
    void unavailableJournalCannotStartADockerProcess() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        when(journal.begin(eq(context.run()), eq(context.callId()), eq("daemon-one"), anyLong()))
                .thenThrow(new IllegalStateException("journal unavailable"));
        var launcher = new Launcher();
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        var failure =
                assertThrows(
                        IllegalStateException.class,
                        () -> sandbox.execute("print(1)", context, policy(1000, 512)));
        assertEquals("journal unavailable", failure.getMessage());
        assertTrue(launcher.commands.isEmpty());
    }

    @Test
    void uncertainJournalCleanupCommitCannotReportAKnownOutcome() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        when(journal.begin(eq(context.run()), eq(context.callId()), eq("daemon-one"), anyLong()))
                .thenReturn(execution);
        doThrow(new IllegalStateException("ambiguous commit"))
                .when(journal)
                .cleanupConfirmed(execution.id());
        var launcher = new Launcher(FakeProcess.finished(0, "done"));
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        var failure =
                assertThrows(
                        ToolFailure.class,
                        () -> sandbox.execute("print(1)", context, policy(1000, 512)));
        assertEquals("sandbox_cleanup_failed", failure.code());
        assertTrue(failure.uncertain());
    }

    @Test
    void identityMismatchNeverRemovesAnotherContainer() {
        var launcher = new Launcher(FakeProcess.finished(0, "done"));
        launcher.inspections.add(
                FakeProcess.finished(0, "a".repeat(64) + "|another-attempt|wrong-backend"));
        var sandbox = new DockerSandbox(settings(1000, 512), launcher, outcome -> {});
        assertEquals(
                "sandbox_cleanup_failed",
                assertThrows(
                                ToolFailure.class,
                                () -> sandbox.execute("print(1)", invocation(), policy(1000, 512)))
                        .code());
        assertFalse(launcher.commands.stream().anyMatch(command -> command.get(1).equals("rm")));
    }

    @Test
    void recoveredUnobservedAttemptCannotReleaseCapacityFromOneEmptySnapshot() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        when(journal.claimCleanup(eq(execution), eq("daemon-one"), anyString())).thenReturn(true);
        when(journal.find(execution.id())).thenReturn(execution);
        var launcher = new Launcher();
        launcher.inspections.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(0, ""));
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        assertFalse(sandbox.reconcile(execution));
        verify(journal).pending(eq(execution.id()), anyString(), eq("unobserved"));
        verify(journal, never()).cleanupConfirmed(anyString(), anyString());
    }

    @Test
    void recoveredKnownContainerCanConfirmAbsenceAfterWorkerRestart() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "a".repeat(64));
        when(journal.claimCleanup(eq(execution), eq("daemon-one"), anyString())).thenReturn(true);
        when(journal.find(execution.id())).thenReturn(execution);
        var launcher = new Launcher();
        launcher.inspections.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(0, ""));
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        assertTrue(sandbox.reconcile(execution));
        verify(journal).cleanupConfirmed(eq(execution.id()), anyString());
    }

    @Test
    void backendIdentityChangeAfterClaimNeverIssuesARemovalOnTheOtherDaemon() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        when(journal.claimCleanup(eq(execution), eq("daemon-one"), anyString())).thenReturn(true);
        when(journal.find(execution.id())).thenReturn(execution);
        var launcher = new Launcher();
        var reads = new AtomicInteger();
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512),
                        launcher,
                        outcome -> {},
                        journal,
                        () -> reads.getAndIncrement() == 0 ? "daemon-one" : "daemon-two");
        assertFalse(sandbox.reconcile(execution));
        assertTrue(launcher.commands.isEmpty());
        verify(journal).pending(eq(execution.id()), anyString(), eq("backend_mismatch"));
        verify(journal, never()).cleanupConfirmed(anyString(), anyString());
    }

    @Test
    void aStaleReadinessIdentityCannotStartCodeOnADifferentPhysicalDaemon() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        when(journal.begin(eq(context.run()), eq(context.callId()), eq("daemon-one"), anyLong()))
                .thenReturn(execution);
        var launcher = new Launcher();
        launcher.infos.add(FakeProcess.finished(0, "daemon-two"));
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        var failure =
                assertThrows(
                        ToolFailure.class,
                        () -> sandbox.execute("print(1)", context, policy(1000, 512)));
        assertEquals("sandbox_backend_identity_changed", failure.code());
        assertFalse(failure.uncertain());
        assertEquals(0, launcher.runs.get());
        verify(journal).cleanupConfirmed(execution.id());
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void physicalDaemonChangesDuringCleanupCannotUseCachedReadinessToAuthorizeRemoval(
            boolean afterInspect) {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        when(journal.begin(eq(context.run()), eq(context.callId()), eq("daemon-one"), anyLong()))
                .thenReturn(execution);
        var launcher = new Launcher(FakeProcess.finished(0, "done"));
        launcher.infos.add(FakeProcess.finished(0, "daemon-one"));
        if (afterInspect) launcher.infos.add(FakeProcess.finished(0, "daemon-one"));
        launcher.infos.add(FakeProcess.finished(0, "daemon-two"));
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        var failure =
                assertThrows(
                        ToolFailure.class,
                        () -> sandbox.execute("print(1)", context, policy(1000, 512)));
        assertEquals("sandbox_cleanup_failed", failure.code());
        assertTrue(failure.uncertain());
        assertFalse(launcher.commands.stream().anyMatch(c -> c.get(1).equals("rm")));
        verify(journal).pending(execution.id(), "backend_mismatch");
        verify(journal, never()).cleanupConfirmed(anyString());
    }

    @Test
    void anEmptyViewAfterAHiddenDaemonSwitchCannotReleaseTheOriginalResource() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "a".repeat(64));
        when(journal.claimCleanup(eq(execution), eq("daemon-one"), anyString())).thenReturn(true);
        when(journal.find(execution.id())).thenReturn(execution);
        var launcher = new Launcher();
        launcher.infos.add(FakeProcess.finished(0, "daemon-one"));
        launcher.infos.add(FakeProcess.finished(0, "daemon-two"));
        launcher.inspections.add(FakeProcess.finished(1, ""));
        launcher.probes.add(FakeProcess.finished(0, ""));
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        assertFalse(sandbox.reconcile(execution));
        verify(journal).pending(eq(execution.id()), anyString(), eq("backend_mismatch"));
        verify(journal, never()).cleanupConfirmed(anyString(), anyString());
    }

    @Test
    void aStalledPhysicalIdentityProbeConsumesTheExistingBudgetAndNeverStartsCode()
            throws Exception {
        var probe = FakeProcess.running("");
        var launcher = new Launcher(FakeProcess.finished(0, "next"));
        launcher.infos.add(probe);
        var sandbox = new DockerSandbox(settings(100, 512), launcher, outcome -> {});
        assertEquals(
                "sandbox_backend_unavailable",
                assertThrows(
                                ToolFailure.class,
                                () -> sandbox.execute("print(1)", invocation(), policy(100, 512)))
                        .code());
        assertTrue(probe.destroyed.get());
        assertEquals(0, launcher.runs.get());
        assertEquals(
                "next", sandbox.execute("print(1)", invocation(), policy(100, 512)).get("stdout"));
    }

    @Test
    void reconcilerCannotTouchAnAttemptWhoseLiveOwnershipWasNotClaimed() {
        var context = invocation();
        var journal = mock(SandboxExecutions.class);
        var execution = execution(context, "daemon-one", "");
        var launcher = new Launcher();
        var sandbox =
                new DockerSandbox(
                        settings(1000, 512), launcher, outcome -> {}, journal, () -> "daemon-one");
        assertFalse(sandbox.reconcile(execution));
        assertTrue(launcher.commands.isEmpty());
        verify(journal, never()).cleanupConfirmed(anyString());
    }

    private static SandboxExecutions.Execution execution(
            ToolRegistry.Invocation context, String backend, String container) {
        String id = UUID.randomUUID().toString();
        return new SandboxExecutions.Execution(
                id,
                context.callId(),
                context.run().id(),
                context.run().sessionId(),
                context.run().epoch(),
                context.run().owner(),
                backend,
                "stream-agent-" + id.replace("-", ""),
                container,
                "STARTING",
                System.currentTimeMillis() + 1000);
    }

    private static void assertOption(List<String> command, String flag, String expected) {
        assertEquals(expected, command.get(command.indexOf(flag) + 1), flag);
    }

    private static Execution start(Callable<?> work) {
        var result = new Execution();
        result.thread =
                Thread.ofVirtual()
                        .start(
                                () -> {
                                    try {
                                        work.call();
                                    } catch (Throwable ex) {
                                        result.failure.set(ex);
                                    } finally {
                                        result.interrupted.set(
                                                Thread.currentThread().isInterrupted());
                                        result.done.countDown();
                                    }
                                });
        return result;
    }

    private static final class Execution {
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicBoolean interrupted = new AtomicBoolean();
        final CountDownLatch done = new CountDownLatch(1);
        Thread thread;

        void await() throws InterruptedException {
            assertTrue(done.await(5, TimeUnit.SECONDS), "sandbox call did not finish");
        }
    }

    private static final class Launcher implements DockerSandbox.ProcessStarter {
        final Queue<FakeProcess> executions = new ConcurrentLinkedQueue<>(),
                removals = new ConcurrentLinkedQueue<>(),
                probes = new ConcurrentLinkedQueue<>(),
                inspections = new ConcurrentLinkedQueue<>(),
                infos = new ConcurrentLinkedQueue<>();
        final List<List<String>> commands = new CopyOnWriteArrayList<>();
        final AtomicInteger runs = new AtomicInteger();
        final AtomicBoolean failLaunch = new AtomicBoolean();

        Launcher(FakeProcess... executions) {
            this.executions.addAll(List.of(executions));
        }

        @Override
        public Process start(ProcessBuilder builder) throws IOException {
            var command = List.copyOf(builder.command());
            commands.add(command);
            if (command.get(1).equals("info")) {
                var process = infos.poll();
                return process == null ? FakeProcess.finished(0, "daemon-one") : process;
            }
            if (command.get(1).equals("run")) {
                runs.incrementAndGet();
                if (failLaunch.getAndSet(false)) throw new IOException("fixture launch failure");
                return Objects.requireNonNull(executions.poll(), "unexpected sandbox execution");
            }
            if (command.get(1).equals("rm")) {
                var process = removals.poll();
                return process == null ? FakeProcess.finished(0, "") : process;
            }
            if (command.get(1).equals("container") && command.get(2).equals("inspect")) {
                var inspection = inspections.poll();
                if (inspection != null) return inspection;
                var run =
                        commands.stream()
                                .filter(c -> c.get(1).equals("run"))
                                .reduce((first, last) -> last)
                                .orElseThrow();
                String attempt =
                        run.stream()
                                .filter(s -> s.startsWith("stream-agent.execution="))
                                .findFirst()
                                .orElseThrow()
                                .substring("stream-agent.execution=".length());
                String backend =
                        run.stream()
                                .filter(s -> s.startsWith("stream-agent.backend="))
                                .findFirst()
                                .orElseThrow()
                                .substring("stream-agent.backend=".length());
                return FakeProcess.finished(0, "a".repeat(64) + "|" + attempt + "|" + backend);
            }
            if (command.get(1).equals("container"))
                return Objects.requireNonNull(probes.poll(), "unexpected absence query");
            throw new AssertionError("unexpected Docker operation");
        }
    }

    private static final class FakeProcess extends Process {
        final ByteArrayOutputStream stdin = new ByteArrayOutputStream();
        final InputStream stdout;
        final CountDownLatch exit,
                waiting = new CountDownLatch(1),
                interrupted = new CountDownLatch(1);
        final AtomicBoolean destroyed = new AtomicBoolean();
        volatile int code;

        private FakeProcess(boolean running, int code, String output) {
            this.code = code;
            exit = new CountDownLatch(running ? 1 : 0);
            stdout = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));
        }

        static FakeProcess running(String output) {
            return new FakeProcess(true, 0, output);
        }

        static FakeProcess finished(int code, String output) {
            return new FakeProcess(false, code, output);
        }

        void finish(int code) {
            this.code = code;
            exit.countDown();
        }

        @Override
        public OutputStream getOutputStream() {
            return stdin;
        }

        @Override
        public InputStream getInputStream() {
            return stdout;
        }

        @Override
        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        @Override
        public int waitFor() throws InterruptedException {
            exit.await();
            return code;
        }

        @Override
        public boolean waitFor(long timeout, TimeUnit unit) throws InterruptedException {
            waiting.countDown();
            try {
                return exit.await(timeout, unit);
            } catch (InterruptedException ex) {
                interrupted.countDown();
                throw ex;
            }
        }

        @Override
        public int exitValue() {
            if (isAlive()) throw new IllegalThreadStateException();
            return code;
        }

        @Override
        public boolean isAlive() {
            return exit.getCount() > 0;
        }

        @Override
        public void destroy() {
            destroyForcibly();
        }

        @Override
        public Process destroyForcibly() {
            destroyed.set(true);
            finish(137);
            return this;
        }
    }
}
