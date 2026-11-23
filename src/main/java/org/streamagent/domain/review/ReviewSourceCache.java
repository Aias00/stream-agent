package org.streamagent.domain.review;

import org.streamagent.domain.access.ApiProblem;

import java.io.*;
import java.nio.channels.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;

/** Business cache maintenance only. Not a ResourceProvider, agent tool, URL or ref API. */
final class ReviewSourceCache {
    static final String BLOCKED = "stream-agent-maintenance-blocked";
    static final String RUNNING = "stream-agent-maintenance-running";
    // A failed cleanup retains the OS cache lock until this JVM exits. The durable
    // marker also fences other roles and survives a restart; only origin may unseal.
    private static final Map<Path, HeldLock> QUARANTINED = new ConcurrentHashMap<>();
    // POSIX record locks can be dropped by closing another descriptor for the
    // same inode in this JVM. Never open a second channel while one is owned.
    private static final Set<Path> ACTIVE_LOCKS = ConcurrentHashMap.newKeySet();

    private record HeldLock(FileChannel channel, FileLock lock) {}

    static final String REMOTE = "https://github.com/apache/shenyu.git";

    record Result(int exit, String text) {}

    interface Git {
        Result run(Path path, long deadline, String... args);
    }

    private final Path cache;
    private final Git git;

    ReviewSourceCache(Path cache, Git git) {
        this.cache = cache;
        this.git = git;
    }

    static String sha(String value) {
        return ReviewStore.sha(value);
    }

    static void safePath(Path path) {
        try {
            if (!path.isAbsolute() || !path.normalize().equals(path)) throw new IOException();
            for (Path p = path; p != null; p = p.getParent())
                if (Files.isSymbolicLink(p)) throw new IOException();
            if (!Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                    || !Files.isRegularFile(path.resolve("HEAD"), LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(path.resolve("HEAD"))
                    || !Files.isDirectory(path.resolve("objects"), LinkOption.NOFOLLOW_LINKS)
                    || Files.isSymbolicLink(path.resolve("config"))
                    || Files.exists(path.resolve(BLOCKED), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(path.resolve(RUNNING), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(
                            path.resolve("objects/info/alternates"), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(
                            path.resolve("objects/info/http-alternates"),
                            LinkOption.NOFOLLOW_LINKS)) throw new IOException();
            // Object/ref symlinks could make a source escape its owned cache even without a
            // checkout.
            try (var walk = Files.walk(path)) {
                var it = walk.iterator();
                int n = 0;
                while (it.hasNext()) {
                    if (++n > 200000 || Files.isSymbolicLink(it.next())) throw new IOException();
                }
            }
        } catch (IOException | UncheckedIOException e) {
            throw new ApiProblem(409, "REVIEW_SOURCE_PATH_UNSAFE");
        }
    }

    private String checked(long deadline, String... args) {
        var r = git.run(cache, deadline, args);
        if (r.exit() != 0) throw new ApiProblem(409, "REVIEW_SOURCE_COMMAND_FAILED");
        return r.text().strip();
    }

    private void configuration(long deadline) {
        if (!checked(deadline, "rev-parse", "--is-bare-repository").equals("true"))
            throw new ApiProblem(409, "REVIEW_SOURCE_NOT_BARE");
        String raw = checked(deadline, "config", "--local", "--null", "--list");
        for (String row : raw.split("\u0000")) {
            if (row.isEmpty()) continue;
            int at = row.indexOf('\n');
            if (at < 1) throw new ApiProblem(409, "REVIEW_SOURCE_CONFIG_UNSAFE");
            String k = row.substring(0, at), v = row.substring(at + 1);
            boolean safe =
                    switch (k) {
                        case "core.repositoryformatversion" -> Set.of("0", "1").contains(v);
                        case "core.filemode",
                                "core.logallrefupdates",
                                "core.ignorecase",
                                "core.precomposeunicode" ->
                                Set.of("true", "false").contains(v);
                        case "core.bare" -> v.equals("true");
                        case "core.sharedrepository" -> v.equals("0640");
                        case "remote.origin.tagopt" -> v.equals("--no-tags");
                        case "gc.auto" -> v.equals("0");
                        case "maintenance.auto", "fetch.prune" -> v.equals("false");
                        case "extensions.objectformat" -> Set.of("sha1", "sha256").contains(v);
                        case "remote.origin.url" -> v.equals(REMOTE);
                        case "remote.origin.fetch" ->
                                v.equals("+refs/*:refs/*")
                                        || v.equals("+refs/heads/*:refs/remotes/origin/*");
                        case "remote.origin.mirror" -> v.equals("true");
                        default -> false;
                    };
            if (!safe) throw new ApiProblem(409, "REVIEW_SOURCE_CONFIG_UNSAFE");
        }
    }

    private void ensure(String revision, long deadline) {
        revision = sha(revision);
        if (git.run(cache, deadline, "cat-file", "-e", revision + "^{commit}").exit() != 0) {
            Path shallowLock = cache.resolve("shallow.lock");
            boolean existed = Files.exists(shallowLock, LinkOption.NOFOLLOW_LINKS);
            try {
                checked(
                        deadline,
                        "fetch",
                        "--no-tags",
                        "--no-recurse-submodules",
                        "--no-write-fetch-head",
                        "--no-auto-maintenance",
                        "--depth=1",
                        "--",
                        REMOTE,
                        revision);
            } catch (RuntimeException failure) {
                // Never rotate a writer's lock after uncertain process cleanup.
                if (failure instanceof ApiProblem problem
                        && problem.code.equals("REVIEW_SOURCE_CLEANUP_UNCONFIRMED")) throw failure;
                if (!existed
                        && !Files.exists(cache.resolve(BLOCKED), LinkOption.NOFOLLOW_LINKS)
                        && Files.exists(shallowLock, LinkOption.NOFOLLOW_LINKS)) {
                    try {
                        Files.move(
                                shallowLock,
                                cache.resolve(
                                        "stream-agent-aborted-" + UUID.randomUUID() + ".lock"));
                    } catch (IOException unsafe) {
                        throw new ApiProblem(409, "REVIEW_SOURCE_CLEANUP_UNCONFIRMED");
                    }
                }
                throw failure;
            }
            checked(deadline, "cat-file", "-e", revision + "^{commit}");
        }
        // Traverses the pinned commit's tree closure. Shallow history is fine; missing trees/blobs
        // are not.
        String objects =
                checked(
                        deadline,
                        "rev-list",
                        "--objects",
                        "--no-object-names",
                        "--missing=print",
                        "--max-count=1",
                        revision);
        if (objects.isEmpty()
                || objects.lines().anyMatch(x -> !x.matches("[a-f0-9]{40}|[a-f0-9]{64}")))
            throw new ApiProblem(409, "REVIEW_SOURCE_OBJECTS_INCOMPLETE");
    }

    String prepare(String base, String head, java.util.function.Supplier<String> comparison) {
        sha(base);
        sha(head);
        if (QUARANTINED.containsKey(cache)) {
            ProcessGit.quarantine(cache);
            throw new ApiProblem(409, "REVIEW_SOURCE_CLEANUP_UNCONFIRMED");
        }
        safePath(cache);
        Path lock = cache.resolve("stream-agent-fetch.lock");
        if (Files.isSymbolicLink(lock)) throw new ApiProblem(409, "REVIEW_SOURCE_PATH_UNSAFE");
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(90);
        FileChannel channel = null;
        FileLock held = null;
        boolean uncertain = false;
        if (!ACTIVE_LOCKS.add(cache)) throw new ApiProblem(409, "REVIEW_SOURCE_CACHE_BUSY");
        try {
            channel =
                    FileChannel.open(
                            lock,
                            StandardOpenOption.CREATE,
                            StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS);
            try {
                held = channel.tryLock();
            } catch (OverlappingFileLockException busy) {
                held = null;
            }
            if (held == null) throw new ApiProblem(409, "REVIEW_SOURCE_CACHE_BUSY");
            safePath(cache);
            configuration(deadline);
            ensure(base, deadline);
            ensure(head, deadline);
            String merge = sha(comparison.get());
            ensure(merge, deadline);
            return merge;
        } catch (ApiProblem failure) {
            uncertain = failure.code.equals("REVIEW_SOURCE_CLEANUP_UNCONFIRMED");
            if (uncertain) ProcessGit.quarantine(cache);
            throw failure;
        } catch (IOException failure) {
            throw new ApiProblem(409, "REVIEW_SOURCE_CACHE_UNAVAILABLE");
        } finally {
            if (held != null
                    && (uncertain
                            || Files.exists(cache.resolve(BLOCKED), LinkOption.NOFOLLOW_LINKS)
                            || Files.exists(cache.resolve(RUNNING), LinkOption.NOFOLLOW_LINKS))) {
                QUARANTINED.putIfAbsent(cache, new HeldLock(channel, held));
            } else {
                try {
                    if (held != null) held.release();
                } catch (IOException ignored) {
                }
                try {
                    if (channel != null) channel.close();
                } catch (IOException ignored) {
                }
                ACTIVE_LOCKS.remove(cache);
            }
        }
    }

    /**
     * The wrapper must implement git-supervisor.c's private lifecycle protocol. No numeric PID/PGID
     * is sent to a second process after the owner has exited. stdout/stderr use owned files: no
     * common-pool reader or inherited-pipe wait can outlive a cache operation. Git stderr never
     * enters the receipt channel.
     */
    static final class ProcessGit implements Git {
        private static final long MAX_OUTPUT = 8 * 1024 * 1024;
        private final String binary;
        private final Map<String, String> network;

        ProcessGit(String binary, Map<String, String> network) {
            this.binary = binary;
            this.network = Map.copyOf(network);
        }

        public Result run(Path path, long deadline, String... args) {
            if (Thread.currentThread().isInterrupted())
                throw new ApiProblem(409, "REVIEW_SOURCE_FETCH_INTERRUPTED");
            if (System.nanoTime() >= deadline)
                throw new ApiProblem(409, "REVIEW_SOURCE_FETCH_TIMEOUT");
            if (Files.exists(path.resolve(BLOCKED), LinkOption.NOFOLLOW_LINKS)
                    || Files.exists(path.resolve(RUNNING), LinkOption.NOFOLLOW_LINKS))
                throw new ApiProblem(409, "REVIEW_SOURCE_PATH_UNSAFE");
            long milliseconds =
                    Math.min(
                            90000,
                            Math.max(
                                    1,
                                    TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            var cmd =
                    new ArrayList<>(
                            List.of(
                                    binary,
                                    Long.toString(milliseconds),
                                    path.toString(),
                                    "--no-replace-objects",
                                    "--git-dir=.",
                                    "-c",
                                    "core.hooksPath=/dev/null",
                                    "-c",
                                    "credential.helper=",
                                    "-c",
                                    "protocol.allow=never",
                                    "-c",
                                    "protocol.https.allow=always",
                                    "-c",
                                    "http.followRedirects=false",
                                    "-c",
                                    "http.sslVerify=true",
                                    "-c",
                                    "submodule.recurse=false",
                                    "-c",
                                    "fetch.fsckObjects=true",
                                    "-c",
                                    "transfer.fsckObjects=true",
                                    "-c",
                                    "gc.auto=0",
                                    "-c",
                                    "maintenance.auto=false"));
            cmd.addAll(List.of(args));
            Process process = null;
            Path scratch = null;
            int exit = -1;
            try {
                scratch = Files.createTempDirectory("review-source-");
                var b =
                        new ProcessBuilder(cmd)
                                .directory(path.toFile())
                                .redirectOutput(scratch.resolve("output").toFile())
                                .redirectError(scratch.resolve("lifecycle").toFile());
                var env = b.environment();
                env.clear();
                env.putAll(network);
                env.put("PATH", "/usr/bin:/bin");
                env.put("LC_ALL", "C");
                env.put("GIT_CONFIG_NOSYSTEM", "1");
                env.put("GIT_CONFIG_GLOBAL", "/dev/null");
                env.put("GIT_TERMINAL_PROMPT", "0");
                env.put("GIT_NO_LAZY_FETCH", "1");
                env.put("GIT_ALLOW_PROTOCOL", "https");
                process = b.start();
                // Keep stdin open: EOF asks the supervisor to stop and reap its
                // owned tree. It is deliberately not Git's stdin.
                try {
                    while (!process.waitFor(20, TimeUnit.MILLISECONDS)) {
                        if (System.nanoTime() >= deadline)
                            throw new ApiProblem(409, "REVIEW_SOURCE_FETCH_TIMEOUT");
                        if (Files.size(scratch.resolve("output")) > MAX_OUTPUT
                                || Files.size(scratch.resolve("lifecycle")) > 128)
                            throw new ApiProblem(409, "REVIEW_SOURCE_FETCH_FAILED");
                    }
                } finally {
                    exit = finish(path, process, scratch.resolve("lifecycle"));
                }
                if (Files.size(scratch.resolve("output")) > MAX_OUTPUT)
                    throw new ApiProblem(409, "REVIEW_SOURCE_FETCH_FAILED");
                return new Result(
                        exit, Files.readString(scratch.resolve("output"), StandardCharsets.UTF_8));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new ApiProblem(409, "REVIEW_SOURCE_FETCH_INTERRUPTED");
            } catch (IOException e) {
                throw new ApiProblem(409, "REVIEW_SOURCE_FETCH_FAILED");
            } finally {
                if (scratch != null) {
                    // Exact owned scratch entries only. Never cache cleanup/prune.
                    for (String name : List.of("output", "lifecycle"))
                        try {
                            Files.deleteIfExists(scratch.resolve(name));
                        } catch (IOException ignored) {
                        }
                    try {
                        Files.deleteIfExists(scratch);
                    } catch (IOException ignored) {
                    }
                }
            }
        }

        private static int finish(Path cache, Process process, Path receipt) {
            boolean interrupted = Thread.interrupted();
            try {
                try {
                    process.getOutputStream().close();
                } catch (IOException ignored) {
                }
                long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (process.isAlive() && System.nanoTime() < until) {
                    try {
                        process.waitFor(20, TimeUnit.MILLISECONDS);
                    } catch (InterruptedException e) {
                        interrupted = true;
                    }
                }
                if (process.isAlive()) {
                    // Only our direct Process object, never an old PID/group. Its
                    // death alone cannot certify Git cleanup, so always quarantine.
                    process.destroyForcibly();
                    until = System.nanoTime() + TimeUnit.SECONDS.toNanos(1);
                    while (process.isAlive() && System.nanoTime() < until) {
                        try {
                            process.waitFor(20, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException e) {
                            interrupted = true;
                        }
                    }
                    throw new IOException();
                }
                if (Files.size(receipt) > 128
                        || Files.exists(cache.resolve(BLOCKED), LinkOption.NOFOLLOW_LINKS)
                        || Files.exists(cache.resolve(RUNNING), LinkOption.NOFOLLOW_LINKS))
                    throw new IOException();
                String text = Files.readString(receipt, StandardCharsets.US_ASCII);
                if (process.exitValue() == 126
                        && text.equals("REVIEW_SOURCE_IDENTITY_REJECTED_V1\n"))
                    throw new ApiProblem(409, "REVIEW_SOURCE_IDENTITY_UNSAFE");
                if (process.exitValue() != 0) throw new IOException();
                if (!text.matches("REVIEW_SOURCE_QUIESCENT_V1 (?:0|[1-9][0-9]{0,2})\\n"))
                    throw new IOException();
                int exit =
                        Integer.parseInt(
                                text.substring("REVIEW_SOURCE_QUIESCENT_V1 ".length()).strip());
                if (exit > 255) throw new IOException();
                return exit;
            } catch (IOException failure) {
                quarantine(cache);
                throw new ApiProblem(409, "REVIEW_SOURCE_CLEANUP_UNCONFIRMED");
            } finally {
                if (interrupted) Thread.currentThread().interrupt();
            }
        }

        private static void quarantine(Path cache) {
            // CREATE_NEW preserves the original marker's exact bytes/time and
            // refuses symlinks. Failure to persist is still cleanup uncertainty;
            // prepare retains its lock even on a read-only/full filesystem.
            try (var channel =
                    FileChannel.open(
                            cache.resolve(BLOCKED),
                            StandardOpenOption.CREATE_NEW,
                            StandardOpenOption.WRITE,
                            LinkOption.NOFOLLOW_LINKS)) {
                var bytes =
                        java.nio.ByteBuffer.wrap(
                                "REVIEW_SOURCE_CLEANUP_UNCONFIRMED"
                                        .getBytes(StandardCharsets.US_ASCII));
                while (bytes.hasRemaining()) channel.write(bytes);
                channel.force(true);
            } catch (IOException ignored) {
            }
        }
    }
}
