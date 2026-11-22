package org.streamagent.domain.review;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.access.ApiProblem;

import java.nio.channels.FileChannel;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/** Real subprocesses and file locks, offline. Linux supervisor adoption tests are separate. */
class ReviewSourceCleanupTest {
    @TempDir Path temporary;
    private static final String SHA = "a".repeat(40);

    private Path cache() throws Exception {
        // /var is a symlink on macOS; source-cache validation intentionally rejects it.
        Path path = Files.createDirectory(temporary.toRealPath().resolve("cache"));
        Files.writeString(path.resolve("HEAD"), "ref: refs/heads/main\n");
        Files.writeString(
                path.resolve("config"), "[core]\n repositoryformatversion = 0\n bare = true\n");
        Files.createDirectories(path.resolve("objects/info"));
        Files.createDirectories(path.resolve("refs/heads"));
        return path;
    }

    private Path wrapper(String body) throws Exception {
        Path file = Files.createTempFile(temporary, "supervisor-", ".sh");
        Files.writeString(file, "#!/bin/sh\n" + body + "\n");
        assertTrue(file.toFile().setExecutable(true));
        return file;
    }

    private ReviewSourceCache.ProcessGit git(Path wrapper) {
        return new ReviewSourceCache.ProcessGit(wrapper.toString(), Map.of());
    }

    private long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
    }

    private void error(String expected, org.junit.jupiter.api.function.Executable action) {
        assertEquals(expected, assertThrows(ApiProblem.class, action).code);
    }

    private void marker(Path cache) throws Exception {
        assertEquals(
                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                Files.readString(cache.resolve(ReviewSourceCache.BLOCKED)));
        error("REVIEW_SOURCE_PATH_UNSAFE", () -> ReviewSourceCache.safePath(cache));
    }

    private void unlocked(Path cache) throws Exception {
        try (var channel =
                        FileChannel.open(
                                cache.resolve("stream-agent-fetch.lock"),
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                var lock = channel.tryLock()) {
            assertNotNull(lock);
        }
    }

    private void locked(Path cache) throws Exception {
        var probe =
                new ProcessBuilder(
                                "python3",
                                "-c",
                                "import fcntl,sys\n"
                                        + "f=open(sys.argv[1],'r+')\n"
                                        + "try: fcntl.lockf(f,fcntl.LOCK_EX|fcntl.LOCK_NB)\n"
                                        + "except BlockingIOError: sys.exit(73)\n"
                                        + "sys.exit(0)",
                                cache.resolve("stream-agent-fetch.lock").toString())
                        .start();
        assertTrue(probe.waitFor(3, TimeUnit.SECONDS));
        assertEquals(
                73,
                probe.exitValue(),
                "OS record lock, not only the JVM lock table, must remain held");
    }

    @Test
    void realGitOutputAndNonzeroCommandHaveConfirmedCleanup() throws Exception {
        Path cache = cache();
        Path wrapper =
                wrapper(
                        "shift 2\n"
                                + "/usr/bin/git \"$@\" </dev/null 2>/dev/null\n"
                                + "code=$?\n"
                                + "printf 'REVIEW_SOURCE_QUIESCENT_V1 %s\\n"
                                + "' \"$code\" >&2\n"
                                + "exit 0");
        var git = git(wrapper);
        var result = git.run(cache, deadline(), "rev-parse", "--is-bare-repository");
        assertEquals(0, result.exit());
        assertEquals("true", result.text().strip());
        assertNotEquals(0, git.run(cache, deadline(), "cat-file", "-e", SHA + "^{commit}").exit());
        assertFalse(Files.exists(cache.resolve(ReviewSourceCache.BLOCKED)));
        ReviewSourceCache.safePath(cache);
    }

    private Path cancellable(Path cache) throws Exception {
        // An owned child keeps running until the Java caller closes supervisor stdin.
        // Reap it before issuing the lifecycle receipt. No detached test jobs.
        return wrapper(
                "sleep 30 &\nchild=$!\nprintf '%s' \"$child\" > '"
                        + cache.resolve("child")
                        + "'\n"
                        + "read command || :\n"
                        + "kill -KILL \"$child\"\n"
                        + "wait \"$child\" 2>/dev/null || :\n"
                        + "printf 'REVIEW_SOURCE_QUIESCENT_V1 124\\n"
                        + "' >&2\n"
                        + "exit 0");
    }

    private long child(Path cache) throws Exception {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
        while (!Files.exists(cache.resolve("child")) && System.nanoTime() < until) Thread.sleep(10);
        return Long.parseLong(Files.readString(cache.resolve("child")));
    }

    private boolean alive(long pid) {
        return ProcessHandle.of(pid).map(ProcessHandle::isAlive).orElse(false);
    }

    @Test
    void nativeSupervisorIsFailClosedOffLinuxAndQualifiedOnLinux() throws Exception {
        Path root = Path.of(System.getProperty("user.dir"));
        Path binary = temporary.resolve("git-supervisor");
        var compile =
                new ProcessBuilder(
                                "cc",
                                "-std=c11",
                                "-O2",
                                "-Wall",
                                "-Wextra",
                                "-Werror",
                                root.resolve("scripts/review-source/git-supervisor.c").toString(),
                                "-o",
                                binary.toString())
                        .redirectErrorStream(true)
                        .redirectOutput(temporary.resolve("compile.log").toFile())
                        .start();
        assertTrue(compile.waitFor(30, TimeUnit.SECONDS));
        assertEquals(0, compile.exitValue());
        Path cache = cache();
        Path wrapper =
                wrapper(
                        "budget=$1\ncache=$2\nshift 2\nexec '"
                                + binary
                                + "' \"$budget\" \"$cache\" -- /usr/bin/git \"$@\"");
        if (System.getProperty("os.name").equals("Linux")) {
            var result = git(wrapper).run(cache, deadline(), "rev-parse", "--is-bare-repository");
            assertEquals(0, result.exit());
            assertEquals("true", result.text().strip());
            assertFalse(Files.exists(cache.resolve(ReviewSourceCache.RUNNING)));
            var fixture =
                    new ProcessBuilder(
                                    "python3",
                                    root.resolve("scripts/review-source/test_supervisor.py")
                                            .toString())
                            .redirectErrorStream(true)
                            .redirectOutput(temporary.resolve("native.log").toFile())
                            .start();
            assertTrue(fixture.waitFor(60, TimeUnit.SECONDS));
            assertEquals(
                    0,
                    fixture.exitValue(),
                    () -> {
                        try {
                            return Files.readString(temporary.resolve("native.log"));
                        } catch (Exception e) {
                            return e.getClass().getSimpleName();
                        }
                    });
        } else {
            error(
                    "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                    () -> git(wrapper).run(cache, deadline(), "rev-parse", "--is-bare-repository"));
            marker(cache);
        }
    }

    @Test
    void timeoutStopsAndReapsChildBeforeReleasingCacheLock() throws Exception {
        Path cache = cache();
        var process = git(cancellable(cache));
        ReviewSourceCache.Git shortRun =
                (p, d, a) ->
                        process.run(p, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(300), a);
        error(
                "REVIEW_SOURCE_FETCH_TIMEOUT",
                () -> new ReviewSourceCache(cache, shortRun).prepare(SHA, SHA, () -> SHA));
        assertFalse(alive(child(cache)));
        assertFalse(Files.exists(cache.resolve(ReviewSourceCache.BLOCKED)));
        unlocked(cache);
    }

    @Test
    void interruptionStillReapsOwnedChildAndPreservesInterrupt() throws Exception {
        Path cache = cache();
        var process = git(cancellable(cache));
        var code = new AtomicReference<String>();
        var interrupted = new AtomicBoolean();
        Thread worker =
                new Thread(
                        () -> {
                            try {
                                new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA);
                            } catch (ApiProblem failure) {
                                code.set(failure.code);
                            } finally {
                                interrupted.set(Thread.currentThread().isInterrupted());
                            }
                        });
        worker.start();
        long pid = child(cache);
        locked(cache);
        error(
                "REVIEW_SOURCE_CACHE_BUSY",
                () -> new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA));
        locked(cache);
        worker.interrupt();
        worker.join(8000);
        assertFalse(worker.isAlive());
        assertEquals("REVIEW_SOURCE_FETCH_INTERRUPTED", code.get());
        assertTrue(interrupted.get());
        assertFalse(alive(pid));
        unlocked(cache);
        assertFalse(Files.exists(cache.resolve(ReviewSourceCache.BLOCKED)));
    }

    @Test
    void preexistingInterruptionNeverStartsAProcess() throws Exception {
        Path cache = cache();
        var process = git(cancellable(cache));
        Thread.currentThread().interrupt();
        try {
            error(
                    "REVIEW_SOURCE_FETCH_INTERRUPTED",
                    () -> process.run(cache, deadline(), "version"));
        } finally {
            assertTrue(Thread.interrupted());
        }
        assertFalse(Files.exists(cache.resolve("child")));
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "",
                "REVIEW_SOURCE_QUIESCENT_V1 256\n",
                "REVIEW_SOURCE_QUIESCENT_V1 0\nextra\n",
                "REVIEW_SOURCE_QUIESCENT_V1 00\n",
                "REVIEW_SOURCE_QUIESCENT_V1 0"
            })
    void missingOrMalformedReceiptQuarantinesAndRetainsLock(String receipt) throws Exception {
        Path cache = cache();
        Path proof = temporary.resolve("receipt");
        Files.writeString(proof, receipt);
        var process = git(wrapper("cat '" + proof + "' >&2\nexit 0"));
        error(
                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                () -> new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA));
        marker(cache);
        locked(cache);
        // Even deleting the marker externally cannot release the in-JVM OS lock.
        Files.delete(cache.resolve(ReviewSourceCache.BLOCKED));
        error(
                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                () -> new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA));
        marker(cache);
        locked(cache);
    }

    @Test
    void helperFailureCannotForgeCleanupWithSuccessReceipt() throws Exception {
        Path cache = cache();
        var process = git(wrapper("printf 'REVIEW_SOURCE_QUIESCENT_V1 0\\n' >&2\nexit 3"));
        error("REVIEW_SOURCE_CLEANUP_UNCONFIRMED", () -> process.run(cache, deadline(), "version"));
        marker(cache);
    }

    @Test
    void successReceiptCannotUnsealAStillPresentActiveGuard() throws Exception {
        Path cache = cache();
        var process =
                git(
                        wrapper(
                                "printf 'surviving owner' > '"
                                        + cache.resolve(ReviewSourceCache.RUNNING)
                                        + "'\n"
                                        + "printf 'REVIEW_SOURCE_QUIESCENT_V1 0\\n"
                                        + "' >&2\n"
                                        + "exit 0"));
        error(
                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                () -> new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA));
        assertEquals("surviving owner", Files.readString(cache.resolve(ReviewSourceCache.RUNNING)));
        marker(cache);
        locked(cache);
    }

    @Test
    void existingGuardBytesAndTimeSurviveRealCleanupFailure() throws Exception {
        Path cache = cache();
        Path blocked = cache.resolve(ReviewSourceCache.BLOCKED);
        Path original = temporary.resolve("original");
        Files.writeString(original, "original fault\n");
        var process = git(wrapper("cp -p '" + original + "' '" + blocked + "'\nexit 3"));
        var time = Files.getLastModifiedTime(original);
        error("REVIEW_SOURCE_CLEANUP_UNCONFIRMED", () -> process.run(cache, deadline(), "version"));
        assertEquals("original fault\n", Files.readString(blocked));
        assertEquals(time, Files.getLastModifiedTime(blocked));
        error("REVIEW_SOURCE_PATH_UNSAFE", () -> process.run(cache, deadline(), "version"));
    }

    @Test
    void symlinkMarkerCannotOverwriteOutsideFile() throws Exception {
        Path cache = cache();
        Path outside = temporary.resolve("outside");
        Files.writeString(outside, "protected");
        var process =
                git(
                        wrapper(
                                "ln -s '"
                                        + outside
                                        + "' '"
                                        + cache.resolve(ReviewSourceCache.BLOCKED)
                                        + "'\nexit 3"));
        error("REVIEW_SOURCE_CLEANUP_UNCONFIRMED", () -> process.run(cache, deadline(), "version"));
        assertEquals("protected", Files.readString(outside));
        assertTrue(Files.isSymbolicLink(cache.resolve(ReviewSourceCache.BLOCKED)));
    }

    @Test
    void outputOverflowIsBoundedAndCleanupIsStillRequired() throws Exception {
        Path cache = cache();
        var process =
                git(
                        wrapper(
                                "dd if=/dev/zero bs=1048576 count=9 2>/dev/null\n"
                                        + "printf 'REVIEW_SOURCE_QUIESCENT_V1 0\\n"
                                        + "' >&2"));
        error("REVIEW_SOURCE_FETCH_FAILED", () -> process.run(cache, deadline(), "version"));
        assertFalse(Files.exists(cache.resolve(ReviewSourceCache.BLOCKED)));
    }

    @Test
    void unresponsiveSupervisorIsBoundedAndCannotReleaseCacheLock() throws Exception {
        Path cache = cache();
        // exec means no orphaned fixture child: Java owns this exact Process object.
        var process =
                git(
                        wrapper(
                                "printf '%s' \"$$\" > '"
                                        + cache.resolve("child")
                                        + "'\nexec sleep 30"));
        ReviewSourceCache.Git shortRun =
                (p, d, a) ->
                        process.run(p, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100), a);
        assertTimeoutPreemptively(
                Duration.ofSeconds(8),
                () ->
                        error(
                                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                                () ->
                                        new ReviewSourceCache(cache, shortRun)
                                                .prepare(SHA, SHA, () -> SHA)));
        assertFalse(alive(child(cache)));
        marker(cache);
        locked(cache);
    }

    @Test
    void uncertainFetchDoesNotRenamePossiblyLiveWritersShallowLock() throws Exception {
        Path cache = cache();
        var process =
                git(
                        wrapper(
                                "printf 'owned writer' > '"
                                        + cache.resolve("shallow.lock")
                                        + "'\nexit 3"));
        ReviewSourceCache.Git sequence =
                (p, d, a) ->
                        switch (a[0]) {
                            case "rev-parse" -> new ReviewSourceCache.Result(0, "true");
                            case "config" -> new ReviewSourceCache.Result(0, "");
                            case "cat-file" -> new ReviewSourceCache.Result(1, "");
                            default -> process.run(p, d, a);
                        };
        error(
                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED",
                () -> new ReviewSourceCache(cache, sequence).prepare(SHA, SHA, () -> SHA));
        assertEquals("owned writer", Files.readString(cache.resolve("shallow.lock")));
        marker(cache);
        locked(cache);
        try (var paths = Files.list(cache)) {
            assertFalse(
                    paths.anyMatch(
                            p -> p.getFileName().toString().startsWith("stream-agent-aborted-")));
        }
    }

    @Test
    void concurrentMaintenanceIsBusyWithoutStartingGitOrWeakeningPathChecks() throws Exception {
        Path cache = cache();
        var called = new AtomicBoolean();
        ReviewSourceCache.Git process =
                (p, d, a) -> {
                    called.set(true);
                    throw new AssertionError();
                };
        try (var channel =
                        FileChannel.open(
                                cache.resolve("stream-agent-fetch.lock"),
                                StandardOpenOption.CREATE,
                                StandardOpenOption.WRITE);
                var held = channel.lock()) {
            error(
                    "REVIEW_SOURCE_CACHE_BUSY",
                    () -> new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA));
            assertFalse(called.get());
            Files.writeString(cache.resolve(ReviewSourceCache.BLOCKED), "blocked");
            error(
                    "REVIEW_SOURCE_PATH_UNSAFE",
                    () -> new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "HEAD",
                "config",
                "objects",
                "objects/pack",
                "refs/heads/main",
                "objects/info/alternates",
                "objects/info/http-alternates",
                "stream-agent-maintenance-blocked",
                "stream-agent-maintenance-running",
                "stream-agent-process.lock"
            })
    void symlinksAtEveryCacheBoundaryFailClosed(String entry) throws Exception {
        Path cache = cache();
        Path target = temporary.resolve("external");
        Files.createDirectory(target);
        Path link = cache.resolve(entry);
        Files.createDirectories(link.getParent());
        if (Files.isDirectory(link, LinkOption.NOFOLLOW_LINKS)) {
            try (var paths = Files.walk(link)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList())
                    Files.delete(p);
            }
        } else Files.deleteIfExists(link);
        Files.createSymbolicLink(link, target);
        error("REVIEW_SOURCE_PATH_UNSAFE", () -> ReviewSourceCache.safePath(cache));
    }

    @Test
    void relativeTraversalParentSymlinksAndAlternateFilesRemainUnsafe() throws Exception {
        Path cache = cache();
        error("REVIEW_SOURCE_PATH_UNSAFE", () -> ReviewSourceCache.safePath(Path.of("cache")));
        error(
                "REVIEW_SOURCE_PATH_UNSAFE",
                () -> ReviewSourceCache.safePath(cache.resolve("../cache")));
        Path link = temporary.resolve("alias");
        Files.createSymbolicLink(link, cache);
        error("REVIEW_SOURCE_PATH_UNSAFE", () -> ReviewSourceCache.safePath(link));
        for (String name : List.of("alternates", "http-alternates")) {
            Path file = cache.resolve("objects/info/" + name);
            Files.writeString(file, "/unowned/objects");
            error("REVIEW_SOURCE_PATH_UNSAFE", () -> ReviewSourceCache.safePath(cache));
            Files.delete(file);
        }
    }

    @Test
    void unsafeGitConfigurationStillFailsBeforeFetchAndReleasesConfirmedLock() throws Exception {
        Path cache = cache();
        Files.writeString(
                cache.resolve("config"),
                "[core]\n repositoryformatversion = 0\n bare = true\n hooksPath = /unowned\n");
        var process =
                git(
                        wrapper(
                                "shift 2\n"
                                        + "/usr/bin/git \"$@\" </dev/null 2>/dev/null\n"
                                        + "code=$?\n"
                                        + "printf 'REVIEW_SOURCE_QUIESCENT_V1 %s\\n"
                                        + "' \"$code\" >&2\n"
                                        + "exit 0"));
        error(
                "REVIEW_SOURCE_CONFIG_UNSAFE",
                () -> new ReviewSourceCache(cache, process).prepare(SHA, SHA, () -> SHA));
        assertFalse(Files.exists(cache.resolve(ReviewSourceCache.BLOCKED)));
        unlocked(cache);
    }
}
