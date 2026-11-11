package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;

import java.io.*;
import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Fake Docker processes exercise the admission boundary without connecting to any daemon. */
class SandboxBackendTest {
    static final String IMAGE = "python@sha256:" + "a".repeat(64);
    static final String VERSION = "{\"client\":\"27.5\",\"server\":\"27.5\"}";
    static final String INSPECT =
            "{\"id\":\"sha256:" + "b".repeat(64) + "\",\"digests\":[\"" + IMAGE + "\"]}";

    static String info(String id) {
        return "{\"id\":\"" + id + "\",\"runtimes\":{\"runc\":{}},\"defaultRuntime\":\"runc\"}";
    }

    static SandboxSettings settings(boolean enabled, String runtime) {
        return new SandboxSettings(enabled, "test-only-docker", IMAGE, runtime, 3000, 8192, 2);
    }

    static SandboxBackendSettings limits(String id) {
        return new SandboxBackendSettings(id, 100, 1000, 2000);
    }

    static final class Launcher implements SandboxBackend.ProcessStarter {
        final Queue<FakeProcess> results = new ArrayDeque<>();
        final List<List<String>> commands = new CopyOnWriteArrayList<>();

        Launcher add(String output) {
            results.add(new FakeProcess(0, output));
            return this;
        }

        Launcher healthy(String id) {
            return add(VERSION).add(info(id)).add(INSPECT);
        }

        public Process start(List<String> command) throws IOException {
            commands.add(command);
            var process = results.poll();
            if (process == null) throw new IOException("test CLI unavailable");
            return process;
        }
    }

    static final class FakeProcess extends Process {
        final Integer code;
        final InputStream output;
        final AtomicBoolean destroyed = new AtomicBoolean();
        Runnable waited = () -> {};

        FakeProcess(Integer code, String output) {
            this.code = code;
            this.output = new ByteArrayInputStream(output.getBytes(StandardCharsets.UTF_8));
        }

        public OutputStream getOutputStream() {
            return OutputStream.nullOutputStream();
        }

        public InputStream getInputStream() {
            return output;
        }

        public InputStream getErrorStream() {
            return InputStream.nullInputStream();
        }

        public int waitFor() {
            waited.run();
            return code == null ? 1 : code;
        }

        public boolean waitFor(long timeout, TimeUnit unit) {
            waited.run();
            return code != null;
        }

        public int exitValue() {
            if (code == null && !destroyed.get()) throw new IllegalThreadStateException();
            return code == null ? 1 : code;
        }

        public void destroy() {
            destroyed.set(true);
        }

        public Process destroyForcibly() {
            destroy();
            return this;
        }

        public boolean isAlive() {
            return code == null && !destroyed.get();
        }
    }

    SandboxBackend backend(Launcher launch, AtomicLong clock) {
        return new SandboxBackend(
                settings(true, ""), limits(""), new ObjectMapper(), launch, clock::get);
    }

    @Test
    void startsUnconfirmedAndOnlyAdmitsAfterAllReadOnlyChecksPass() {
        var launch = new Launcher().healthy("daemon-a");
        try (var backend = backend(launch, new AtomicLong())) {
            assertFalse(backend.ready());
            assertEquals("not_probed", backend.snapshot().reason());
            assertFalse(backend.cleanupReady());
            assertThrows(IllegalStateException.class, backend::requireCleanupBackendId);
            assertThrows(IllegalStateException.class, backend::requireBackendId);
            backend.probeNow();
            assertTrue(backend.ready());
            assertEquals("daemon-a", backend.requireBackendId());
            assertTrue(backend.cleanupReady());
            assertEquals("daemon-a", backend.requireCleanupBackendId());
            assertEquals(
                    List.of("version", "info", "image"),
                    launch.commands.stream().map(command -> command.get(1)).toList());
            assertEquals(IMAGE, launch.commands.getLast().getLast());
            assertTrue(
                    launch.commands.stream()
                            .flatMap(Collection::stream)
                            .noneMatch(Set.of("pull", "run", "create", "start")::contains));
        }
    }

    @Test
    void cachedAdmissionNeverExecutesDockerAndExpiresWithoutAnotherProbe() {
        var launch = new Launcher().healthy("daemon-a");
        var clock = new AtomicLong();
        try (var backend = backend(launch, clock)) {
            backend.probeNow();
            for (int i = 0; i < 100; i++) {
                assertTrue(backend.ready());
                assertEquals("daemon-a", backend.requireBackendId());
            }
            assertEquals(3, launch.commands.size());
            clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(2000));
            assertFalse(backend.ready());
            assertEquals("probe_expired", backend.snapshot().reason());
            assertFalse(backend.cleanupReady());
            assertEquals("probe_expired", backend.cleanupSnapshot().reason());
            assertThrows(IllegalStateException.class, backend::requireBackendId);
            assertEquals(3, launch.commands.size());
        }
    }

    @Test
    void unavailableCliFailsClosedAndCanRecoverOnTheNextProbe() {
        var launch = new Launcher();
        try (var backend = backend(launch, new AtomicLong())) {
            backend.probeNow();
            assertFalse(backend.ready());
            launch.healthy("daemon-a");
            backend.probeNow();
            assertTrue(backend.ready());
        }
    }

    @Test
    void missingImageStopsAdmissionUntilItIsPreloaded() {
        var launch = new Launcher().healthy("daemon-a").add(VERSION).add(info("daemon-a"));
        launch.results.add(new FakeProcess(1, "image not found"));
        try (var backend = backend(launch, new AtomicLong())) {
            backend.probeNow();
            assertTrue(backend.ready());
            backend.probeNow();
            assertFalse(backend.ready());
            assertEquals("image_unavailable", backend.snapshot().reason());
            assertTrue(backend.cleanupReady());
            assertEquals("daemon-a", backend.requireCleanupBackendId());
            assertThrows(IllegalStateException.class, backend::requireBackendId);
            launch.healthy("daemon-a");
            backend.probeNow();
            assertTrue(backend.ready());
        }
    }

    @Test
    void cleanupIdentityHasItsOwnFreshnessWhileTheImageRemainsUnavailable() {
        var clock = new AtomicLong();
        var launch = new Launcher().healthy("daemon-a");
        try (var backend = backend(launch, clock)) {
            backend.probeNow();
            clock.set(TimeUnit.MILLISECONDS.toNanos(1500));
            launch.add(VERSION).add(info("daemon-a"));
            launch.results.add(new FakeProcess(1, "missing image"));
            backend.probeNow();
            assertFalse(backend.ready());
            assertTrue(backend.cleanupReady());
            clock.set(TimeUnit.MILLISECONDS.toNanos(2500));
            assertEquals("daemon-a", backend.requireCleanupBackendId());
            assertFalse(backend.ready());
            clock.set(TimeUnit.MILLISECONDS.toNanos(3500));
            assertFalse(backend.cleanupReady());
            assertEquals("probe_expired", backend.cleanupSnapshot().reason());
            assertThrows(IllegalStateException.class, backend::requireCleanupBackendId);
            launch.add(VERSION).add(info("daemon-a"));
            launch.results.add(new FakeProcess(1, "missing image"));
            backend.probeNow();
            assertTrue(backend.cleanupReady());
            assertFalse(backend.ready());
        }
    }

    @Test
    void lostDaemonImmediatelyInvalidatesThePreviousCleanupIdentity() {
        var launch = new Launcher().healthy("daemon-a").add(VERSION);
        launch.results.add(new FakeProcess(1, "daemon unavailable"));
        try (var backend = backend(launch, new AtomicLong())) {
            backend.probeNow();
            assertTrue(backend.cleanupReady());
            backend.probeNow();
            assertFalse(backend.cleanupReady());
            assertEquals("daemon_unavailable", backend.cleanupSnapshot().reason());
            assertEquals("daemon-a", backend.cleanupSnapshot().backendId());
            assertThrows(IllegalStateException.class, backend::requireCleanupBackendId);
            launch.healthy("daemon-a");
            backend.probeNow();
            assertTrue(backend.cleanupReady());
            backend.probeNow();
            assertFalse(backend.cleanupReady());
            assertThrows(IllegalStateException.class, backend::requireCleanupBackendId);
        }
    }

    @Test
    void configuredBackendIdCannotInventOrOverrideDaemonIdentity() {
        var launch = new Launcher().healthy("daemon-a");
        try (var backend =
                new SandboxBackend(
                        settings(true, ""),
                        limits("some-worker-uuid"),
                        new ObjectMapper(),
                        launch,
                        System::nanoTime)) {
            backend.probeNow();
            assertFalse(backend.ready());
            assertEquals("backend_identity_mismatch", backend.snapshot().reason());
            assertThrows(IllegalStateException.class, backend::requireBackendId);
            assertFalse(backend.cleanupReady());
            assertThrows(IllegalStateException.class, backend::requireCleanupBackendId);
        }
    }

    @Test
    void workersUsingTheSameRemoteDaemonDeriveTheSameBackendId() {
        try (var first = backend(new Launcher().healthy("remote-daemon"), new AtomicLong());
                var second = backend(new Launcher().healthy("remote-daemon"), new AtomicLong())) {
            first.probeNow();
            second.probeNow();
            assertEquals(first.requireBackendId(), second.requireBackendId());
        }
    }

    @Test
    void daemonIdentityChangeRequiresAnExplicitRestartAndNeverRebindsCleanupOwnership() {
        var launch = new Launcher().healthy("daemon-a").add(VERSION).add(info("daemon-b"));
        try (var backend = backend(launch, new AtomicLong())) {
            backend.probeNow();
            backend.probeNow();
            assertFalse(backend.ready());
            assertEquals("backend_identity_changed", backend.snapshot().reason());
            assertFalse(backend.cleanupReady());
            assertThrows(IllegalStateException.class, backend::requireCleanupBackendId);
            assertEquals("daemon-a", backend.snapshot().backendId());
            launch.healthy("daemon-a");
            backend.probeNow();
            assertFalse(backend.ready());
            assertFalse(backend.cleanupReady());
            assertEquals(5, launch.commands.size());
        }
    }

    @Test
    void missingConfiguredRuntimeIsUnhealthyWithoutExecutingAContainer() {
        var launch = new Launcher().healthy("daemon-a");
        try (var backend =
                new SandboxBackend(
                        settings(true, "runsc"),
                        limits(""),
                        new ObjectMapper(),
                        launch,
                        System::nanoTime)) {
            backend.probeNow();
            assertFalse(backend.ready());
            assertEquals("runtime_unavailable", backend.snapshot().reason());
            assertEquals(2, launch.commands.size());
            assertTrue(backend.cleanupReady());
            assertEquals("daemon-a", backend.requireCleanupBackendId());
        }
    }

    @Test
    void pinnedDigestMustMatchAnInstalledRepoDigest() {
        var launch =
                new Launcher()
                        .add(VERSION)
                        .add(info("daemon-a"))
                        .add(INSPECT.replace("a".repeat(64), "c".repeat(64)));
        try (var backend = backend(launch, new AtomicLong())) {
            backend.probeNow();
            assertFalse(backend.ready());
            assertEquals("image_digest_mismatch", backend.snapshot().reason());
            assertTrue(backend.cleanupReady());
            assertEquals("daemon-a", backend.requireCleanupBackendId());
        }
    }

    @Test
    void probeTimeoutKillsTheCliAndDoesNotPermanentlyPreventRecovery() {
        var launch = new Launcher();
        var stuck = new FakeProcess(null, "");
        launch.results.add(stuck);
        try (var backend = backend(launch, new AtomicLong())) {
            backend.probeNow();
            assertTrue(stuck.destroyed.get());
            assertEquals("probe_timeout", backend.snapshot().reason());
            launch.healthy("daemon-a");
            backend.probeNow();
            assertTrue(backend.ready());
        }
    }

    @Test
    void probeCommandsShareOneTotalDeadline() {
        var clock = new AtomicLong();
        var launch = new Launcher().healthy("daemon-a");
        var processes = new ArrayList<>(launch.results);
        processes.get(0).waited = () -> clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(900));
        processes.get(1).waited = () -> clock.addAndGet(TimeUnit.MILLISECONDS.toNanos(200));
        try (var backend = backend(launch, clock)) {
            backend.probeNow();
            assertEquals("probe_timeout", backend.snapshot().reason());
            assertEquals(2, launch.commands.size());
        }
    }

    @Test
    void excessiveCliOutputIsBoundedAndDoesNotAppearInHealthDetails() {
        var launch = new Launcher().add("secret-marker".repeat(6000));
        try (var backend = backend(launch, new AtomicLong())) {
            backend.probeNow();
            assertFalse(backend.ready());
            assertEquals("probe_output_limit", backend.snapshot().reason());
            assertFalse(backend.snapshot().toString().contains("secret-marker"));
        }
    }

    @Test
    void disabledSandboxAndClosedBackendDoNotLaunchProbes() {
        var launch = new Launcher();
        try (var disabled =
                new SandboxBackend(
                        settings(false, ""),
                        limits(""),
                        new ObjectMapper(),
                        launch,
                        System::nanoTime)) {
            disabled.start();
            disabled.probeNow();
            assertFalse(disabled.enabled());
            assertFalse(disabled.ready());
            assertTrue(launch.commands.isEmpty());
            assertFalse(disabled.cleanupReady());
        }
        var backend = backend(new Launcher().healthy("daemon-a"), new AtomicLong());
        backend.probeNow();
        backend.close();
        assertFalse(backend.ready());
        assertEquals("stopped", backend.snapshot().reason());
        assertThrows(IllegalStateException.class, backend::requireBackendId);
        assertFalse(backend.cleanupReady());
        assertThrows(IllegalStateException.class, backend::requireCleanupBackendId);
    }
}
