package org.streamagent.infrastructure.recovery;

import java.io.*;
import java.nio.ByteBuffer;
import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.*;
import java.util.*;

final class RecoveryFiles {
    static final long DEFAULT_LIMIT = 64L * 1024 * 1024 * 1024;
    static final int MAX_ENTRIES = 100_000, MAX_MANIFEST = 64 * 1024 * 1024;
    static final Set<PosixFilePermission> FILE_MODE = PosixFilePermissions.fromString("rw-------"),
            DIR_MODE = PosixFilePermissions.fromString("rwx------");

    static final class Failure extends IOException {
        final String code;

        Failure(String code) {
            super(code);
            this.code = code;
        }
    }

    record Content(long bytes, String sha256) {}

    private RecoveryFiles() {}

    static void regular(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("regular_file_required");
    }

    static void privatePath(Path path, boolean directory) throws IOException {
        if (directory
                ? !Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS)
                : !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("private_path_required");
        var mode = Files.getPosixFilePermissions(path, LinkOption.NOFOLLOW_LINKS);
        if (!Files.getOwner(path, LinkOption.NOFOLLOW_LINKS)
                        .getName()
                        .equals(System.getProperty("user.name"))
                || mode.stream()
                        .anyMatch(
                                p ->
                                        p.name().startsWith("GROUP_")
                                                || p.name().startsWith("OTHERS_")))
            throw new Failure("private_owner_and_mode_required");
    }

    static Path file(Path path) throws IOException {
        return Files.createFile(path, PosixFilePermissions.asFileAttribute(FILE_MODE));
    }

    static Path directory(Path path) throws IOException {
        return Files.createDirectory(path, PosixFilePermissions.asFileAttribute(DIR_MODE));
    }

    static Path workspace(Path parent) throws IOException {
        privatePath(parent, true);
        return Files.createTempDirectory(
                parent, ".agent-recovery-", PosixFilePermissions.asFileAttribute(DIR_MODE));
    }

    static MessageDigest digest() {
        try {
            return MessageDigest.getInstance("SHA-256");
        } catch (Exception ex) {
            throw new IllegalStateException(ex);
        }
    }

    static Content copy(InputStream source, OutputStream target, long limit) throws IOException {
        var digest = digest();
        long count = 0;
        byte[] buffer = new byte[65536];
        int read;
        while ((read = source.read(buffer)) != -1) {
            if (read > limit - count) throw new Failure("archive_size_limit");
            count += read;
            digest.update(buffer, 0, read);
            target.write(buffer, 0, read);
        }
        return new Content(count, HexFormat.of().formatHex(digest.digest()));
    }

    static Content content(Path path, long limit) throws IOException {
        regular(path);
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            return copy(input, OutputStream.nullOutputStream(), limit);
        }
    }

    static void number(MessageDigest digest, long value) {
        digest.update(ByteBuffer.allocate(8).putLong(value).array());
    }

    static String hex(MessageDigest digest) {
        return HexFormat.of().formatHex(digest.digest());
    }

    static void force(Path path, boolean directory) throws IOException {
        try (var channel =
                java.nio.channels.FileChannel.open(
                        path, directory ? StandardOpenOption.READ : StandardOpenOption.WRITE)) {
            channel.force(true);
        }
    }

    static void clean(Path root) throws IOException {
        Files.walkFileTree(
                root,
                new SimpleFileVisitor<>() {
                    @Override
                    public FileVisitResult visitFile(Path file, BasicFileAttributes attrs)
                            throws IOException {
                        Files.delete(file);
                        return FileVisitResult.CONTINUE;
                    }

                    @Override
                    public FileVisitResult postVisitDirectory(Path dir, IOException error)
                            throws IOException {
                        if (error != null) throw error;
                        Files.delete(dir);
                        return FileVisitResult.CONTINUE;
                    }
                });
    }
}
