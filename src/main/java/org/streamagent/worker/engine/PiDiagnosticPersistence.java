package org.streamagent.worker.engine;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.*;

/** Worker-private metadata, never mounted in the engine or stored in its disposable directory. */
final class PiDiagnosticPersistence {
    static final int MAX_BYTES = 16384, MAX_FILES = 2048;
    private static final Semaphore WRITERS = new Semaphore(4);
    private static final Object FILE_LOCK = new Object();

    static Path root(Path workingRoot) {
        return workingRoot.resolveSibling(workingRoot.getFileName() + "-diagnostics");
    }

    static String bounded(Callable<String> capture) {
        if (!WRITERS.tryAcquire()) return "collection_busy";
        var task = new FutureTask<String>(capture);
        Thread.ofVirtual()
                .name("pi-diagnostic-capture")
                .start(
                        () -> {
                            try {
                                task.run();
                            } finally {
                                WRITERS.release();
                            }
                        });
        boolean interrupted = Thread.interrupted();
        try {
            return task.get(200, TimeUnit.MILLISECONDS);
        } catch (InterruptedException failure) {
            interrupted = true;
            task.cancel(true);
            return "collection_interrupted";
        } catch (TimeoutException failure) {
            task.cancel(true);
            return "collection_timeout";
        } catch (ExecutionException failure) {
            return "collection_failed";
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    // Call only from bounded(), with an internal UUID key and already allowlisted metadata.
    static String write(Path root, String key, Map<String, Object> record) throws Exception {
        if (root == null) return "storage_unconfigured";
        if (!key.matches("[a-f0-9-]{36}-(terminal|cleanup)")) return "identity_invalid";
        byte[] body = new ObjectMapper().writeValueAsBytes(record);
        if (body.length > MAX_BYTES) return "metadata_limit";
        synchronized (FILE_LOCK) {
            try {
                Files.createDirectory(
                        root,
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
            } catch (FileAlreadyExistsException exists) {
                if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return "storage_unsafe";
                if (!Files.getPosixFilePermissions(root, LinkOption.NOFOLLOW_LINKS)
                        .equals(PosixFilePermissions.fromString("rwx------")))
                    return "storage_unsafe";
            }
            Path target = root.resolve(key + ".json");
            if (Files.exists(target, LinkOption.NOFOLLOW_LINKS))
                return Files.isRegularFile(target, LinkOption.NOFOLLOW_LINKS)
                                && Files.size(target) <= MAX_BYTES
                        ? "already_recorded"
                        : "storage_unsafe";
            long cutoff = System.currentTimeMillis() - Duration.ofDays(7).toMillis();
            int count = 0;
            try (var files = Files.newDirectoryStream(root)) {
                for (Path file : files) {
                    if (++count > MAX_FILES) return "storage_capacity";
                    if (file.getFileName()
                                    .toString()
                                    .matches("[a-f0-9-]{36}-(terminal|cleanup)\\.json")
                            && Files.isRegularFile(file, LinkOption.NOFOLLOW_LINKS)
                            && Files.getLastModifiedTime(file, LinkOption.NOFOLLOW_LINKS).toMillis()
                                    < cutoff) {
                        Files.delete(file);
                        count--;
                    }
                }
            }
            if (count >= MAX_FILES) return "storage_capacity";
            Path temporary =
                    Files.createTempFile(
                            root,
                            ".capture-",
                            ".tmp",
                            PosixFilePermissions.asFileAttribute(
                                    PosixFilePermissions.fromString("rw-------")));
            try {
                try (var channel = FileChannel.open(temporary, StandardOpenOption.WRITE)) {
                    var buffer = ByteBuffer.wrap(body);
                    while (buffer.hasRemaining()) channel.write(buffer);
                    channel.force(true);
                }
                // Atomic first writer wins, including duplicate close and later reapers.
                // A reader never observes a half-written JSON file.
                try {
                    Files.createLink(target, temporary);
                } catch (FileAlreadyExistsException exists) {
                    return "already_recorded";
                }
                try (var directory = FileChannel.open(root, StandardOpenOption.READ)) {
                    directory.force(true);
                }
                return "persisted";
            } finally {
                Files.deleteIfExists(temporary);
            }
        }
    }
}
