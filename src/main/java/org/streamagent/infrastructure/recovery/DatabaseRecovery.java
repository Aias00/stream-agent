package org.streamagent.infrastructure.recovery;

import static org.streamagent.infrastructure.recovery.RecoveryFiles.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.*;
import java.time.Instant;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

/**
 * Offline encrypted MySQL + local AudioBlobs snapshots. Restore always creates a quarantined
 * database.
 */
public final class DatabaseRecovery {
    private static final ObjectMapper JSON = new ObjectMapper();

    public record Manifest(
            int format,
            String backupId,
            String sourceDatabase,
            String schemaVersion,
            String createdAt,
            List<MysqlSnapshot.Table> tables,
            List<MysqlSnapshot.Blob> files) {}

    record Options(String command, Map<String, String> values) {
        String required(String name) throws Failure {
            var value = values.get(name);
            if (value == null || value.isBlank()) throw new Failure("missing_option_" + name);
            return value;
        }

        Path path(String name) throws Failure {
            return Path.of(required(name)).toAbsolutePath().normalize();
        }

        long limit() throws Failure {
            try {
                long value =
                        Long.parseLong(
                                values.getOrDefault("max-bytes", String.valueOf(DEFAULT_LIMIT)));
                if (value < 1024 || value > 1024L * DEFAULT_LIMIT)
                    throw new NumberFormatException();
                return value;
            } catch (NumberFormatException ex) {
                throw new Failure("invalid_size_limit");
            }
        }

        int timeout() throws Failure {
            try {
                int value = Integer.parseInt(values.getOrDefault("timeout-seconds", "1800"));
                if (value < 1 || value > 21600) throw new NumberFormatException();
                return value;
            } catch (NumberFormatException ex) {
                throw new Failure("invalid_timeout");
            }
        }
    }

    public static void main(String[] args) {
        // This is an offline CLI: keep stdout a single machine-readable receipt, without altering
        // server logging.
        var logger = org.slf4j.LoggerFactory.getLogger("org.flywaydb");
        if (logger instanceof ch.qos.logback.classic.Logger logback)
            logback.setLevel(ch.qos.logback.classic.Level.OFF);
        try {
            System.out.println(JSON.writeValueAsString(run(args)));
        } catch (Exception ex) {
            System.err.println(
                    "recovery_failed: "
                            + (ex instanceof Failure failure ? failure.code : "operation_failed")
                            + "; no restored database is activated");
            System.exit(2);
        }
    }

    public static Map<String, Object> run(String... args) throws Exception {
        var options = options(args);
        var config = new RecoveryConnection(options.path("connection-file"));
        return switch (options.command()) {
            case "backup" -> backup(options, config);
            case "restore" -> restore(options, config);
            default -> throw new Failure("unknown_recovery_command");
        };
    }

    private static Options options(String[] args) throws Failure {
        if (args.length < 1 || (args.length - 1) % 2 != 0)
            throw new Failure("usage_backup_or_restore_with_named_options");
        var values = new HashMap<String, String>();
        var common =
                Set.of(
                        "connection-file",
                        "age-bin",
                        "mysql-bin-dir",
                        "timeout-seconds",
                        "max-bytes");
        var known = new HashSet<>(common);
        if (args[0].equals("backup"))
            known.addAll(Set.of("output", "recipient", "audio-dir", "writers-stopped"));
        else if (args[0].equals("restore"))
            known.addAll(
                    Set.of(
                            "archive",
                            "expected-sha256",
                            "identity-file",
                            "target-database",
                            "audio-target"));
        else throw new Failure("unknown_recovery_command");
        for (int i = 1; i < args.length; i += 2)
            if (!args[i].startsWith("--")
                    || !known.contains(args[i].substring(2))
                    || values.putIfAbsent(args[i].substring(2), args[i + 1]) != null)
                throw new Failure("invalid_or_duplicate_option");
        return new Options(args[0], Map.copyOf(values));
    }

    private static Map<String, Object> backup(Options options, RecoveryConnection config)
            throws Exception {
        if (!options.required("writers-stopped").equals("true"))
            throw new Failure("stop_all_writers_and_audio_gc_first");
        String recipient = options.required("recipient");
        if (!recipient.matches("age1[0-9a-z]{40,100}"))
            throw new Failure("x25519_age_recipient_required");
        Path output = options.path("output"),
                parent = output.getParent(),
                audio = options.path("audio-dir");
        privatePath(parent, true);
        if (Files.exists(output, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("backup_destination_exists");
        if (Files.exists(audio, LinkOption.NOFOLLOW_LINKS)
                && !Files.isDirectory(audio, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("audio_directory_required");
        String version = MysqlSnapshot.validate(config, config.database),
                id = UUID.randomUUID().toString();
        Path work = workspace(parent);
        try {
            Path client = config.clientFile(work), encrypted = file(work.resolve("snapshot.age"));
            var files = new ArrayList<MysqlSnapshot.Blob>();
            long remaining = options.limit();
            try (var connection = config.open(config.database)) {
                RecoveryState.requireReady(connection);
                var tables = MysqlSnapshot.tables(connection);
                MysqlSnapshot.foreignKeys(connection);
                MysqlSnapshot.lock(connection, tables);
                try (var age =
                        job(
                                options,
                                List.of(
                                        options.path("age-bin").toString(),
                                        "--encrypt",
                                        "--recipient",
                                        recipient),
                                work,
                                encrypted)) {
                    try (var zip = new ZipOutputStream(age.process.getOutputStream())) {
                        var dumpArgs =
                                new ArrayList<>(
                                        List.of(
                                                options.path("mysql-bin-dir")
                                                        .resolve("mysqldump")
                                                        .toString(),
                                                "--defaults-file=" + client,
                                                "--no-login-paths",
                                                "--single-transaction",
                                                "--skip-lock-tables",
                                                "--no-tablespaces",
                                                "--set-gtid-purged=OFF",
                                                "--hex-blob",
                                                "--skip-add-locks",
                                                "--skip-add-drop-table",
                                                "--skip-comments",
                                                "--skip-triggers",
                                                "--column-statistics=0",
                                                "--ignore-table="
                                                        + config.database
                                                        + "."
                                                        + RecoveryState.TABLE,
                                                config.database));
                        dumpArgs.addAll(
                                tables.stream()
                                        .filter(table -> !table.equals(RecoveryState.TABLE))
                                        .toList());
                        try (var dump = job(options, dumpArgs, work, null)) {
                            dump.process.getOutputStream().close();
                            zip.putNextEntry(new ZipEntry("database.sql"));
                            var content = copy(dump.process.getInputStream(), zip, remaining);
                            remaining -= content.bytes();
                            files.add(
                                    new MysqlSnapshot.Blob(
                                            "database.sql", content.bytes(), content.sha256()));
                            zip.closeEntry();
                            dump.success();
                        }
                        if (Files.exists(audio))
                            try (var entries = Files.newDirectoryStream(audio)) {
                                for (Path path : entries) {
                                    String name = path.getFileName().toString();
                                    if (name.matches("pending-[A-Za-z0-9_-]+\\.pcm")) continue;
                                    if (!name.matches("[a-f0-9]{64}\\.pcm")
                                            || !Files.isRegularFile(
                                                    path, LinkOption.NOFOLLOW_LINKS))
                                        throw new Failure("unexpected_audio_entry");
                                    if (files.size() >= MAX_ENTRIES - 2)
                                        throw new Failure("too_many_archive_entries");
                                    var before =
                                            Files.readAttributes(
                                                    path,
                                                    BasicFileAttributes.class,
                                                    LinkOption.NOFOLLOW_LINKS);
                                    zip.putNextEntry(new ZipEntry("audio/" + name));
                                    Content content;
                                    try (var input =
                                            Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
                                        content = copy(input, zip, remaining);
                                    }
                                    remaining -= content.bytes();
                                    zip.closeEntry();
                                    var after =
                                            Files.readAttributes(
                                                    path,
                                                    BasicFileAttributes.class,
                                                    LinkOption.NOFOLLOW_LINKS);
                                    if (content.bytes() != before.size()
                                            || !Objects.equals(before.fileKey(), after.fileKey())
                                            || before.size() != after.size()
                                            || !content.sha256().equals(name.substring(0, 64)))
                                        throw new Failure("audio_changed_or_corrupt");
                                    files.add(
                                            new MysqlSnapshot.Blob(
                                                    "audio/" + name,
                                                    content.bytes(),
                                                    content.sha256()));
                                }
                            }
                        if (!MysqlSnapshot.tables(connection).equals(tables))
                            throw new Failure("schema_changed_during_backup");
                        var blobs = new HashMap<String, MysqlSnapshot.Blob>();
                        files.forEach(blob -> blobs.put(blob.name(), blob));
                        MysqlSnapshot.events(connection, blobs);
                        var manifest =
                                new Manifest(
                                        1,
                                        id,
                                        config.database,
                                        version,
                                        Instant.now().toString(),
                                        MysqlSnapshot.fingerprint(connection, tables),
                                        List.copyOf(files));
                        byte[] encoded = JSON.writeValueAsBytes(manifest);
                        if (encoded.length > MAX_MANIFEST || encoded.length > remaining)
                            throw new Failure("manifest_size_limit");
                        zip.putNextEntry(new ZipEntry("manifest.json"));
                        zip.write(encoded);
                        zip.closeEntry();
                    }
                    age.success();
                }
            }
            // A hard link publishes without replacing an existing path, including concurrent
            // backups.
            force(encrypted, false);
            var hash = content(encrypted, options.limit() + 1024L * 1024 * 1024);
            Files.createLink(output, encrypted);
            force(parent, true);
            return Map.of(
                    "status",
                    "encrypted_backup_created",
                    "backupId",
                    id,
                    "sha256",
                    hash.sha256(),
                    "bytes",
                    hash.bytes());
        } finally {
            clean(work);
        }
    }

    private static Map<String, Object> restore(Options options, RecoveryConnection config)
            throws Exception {
        String target = RecoveryConnection.name(options.required("target-database"));
        if (!target.startsWith("agent_restore_") || target.equals(config.database))
            throw new Failure("new_isolated_database_name_required");
        Path archive = options.path("archive"),
                identity = options.path("identity-file"),
                audio = options.path("audio-target"),
                parent = audio.getParent();
        regular(archive);
        privatePath(identity, false);
        privatePath(parent, true);
        String expected = options.required("expected-sha256");
        if (!expected.matches("[a-f0-9]{64}"))
            throw new Failure("trusted_ciphertext_receipt_mismatch");
        if (Files.size(identity) > 16384) throw new Failure("plain_x25519_identity_required");
        var keys =
                Files.readString(identity)
                        .lines()
                        .filter(line -> !line.isBlank() && !line.startsWith("#"))
                        .toList();
        if (keys.size() != 1 || !keys.getFirst().matches("AGE-SECRET-KEY-1[0-9A-Z]+"))
            throw new Failure("plain_x25519_identity_required");
        if (Files.exists(audio, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("audio_destination_exists");
        if (Files.exists(
                parent.resolve(target + ".restore-report.json"), LinkOption.NOFOLLOW_LINKS))
            throw new Failure("restore_report_destination_exists");
        try (var server = config.open(null)) {
            absent(server, target);
        }
        Path work = workspace(parent);
        boolean created = false;
        try {
            Path staged = file(work.resolve("verified.age"));
            Content receipt;
            try (var input = Files.newInputStream(archive, LinkOption.NOFOLLOW_LINKS);
                    var output = Files.newOutputStream(staged)) {
                receipt = copy(input, output, options.limit() + 1024L * 1024 * 1024);
            }
            if (!receipt.sha256().equals(expected))
                throw new Failure("trusted_ciphertext_receipt_mismatch");
            Manifest manifest;
            var files = new HashMap<String, MysqlSnapshot.Blob>();
            long remaining = options.limit();
            try (var age =
                    job(
                            options,
                            List.of(
                                    options.path("age-bin").toString(),
                                    "--decrypt",
                                    "--identity",
                                    identity.toString(),
                                    staged.toString()),
                            work,
                            null)) {
                age.process.getOutputStream().close();
                try (var plain = age.process.getInputStream();
                        var zip = new ZipInputStream(plain)) {
                    byte[] manifestBytes = null;
                    var names = new HashSet<String>();
                    ZipEntry entry;
                    while ((entry = zip.getNextEntry()) != null) {
                        String name = entry.getName();
                        if (entry.isDirectory()
                                || !validEntry(name)
                                || !names.add(name)
                                || names.size() > MAX_ENTRIES)
                            throw new Failure("invalid_archive_entry");
                        if (name.equals("manifest.json")) {
                            var output = new ByteArrayOutputStream();
                            var value = copy(zip, output, Math.min(remaining, MAX_MANIFEST));
                            remaining -= value.bytes();
                            manifestBytes = output.toByteArray();
                        } else {
                            Path path = work.resolve(name);
                            if (name.startsWith("audio/") && !Files.exists(path.getParent()))
                                directory(path.getParent());
                            file(path);
                            Content value;
                            try (var output = Files.newOutputStream(path)) {
                                value = copy(zip, output, remaining);
                            }
                            remaining -= value.bytes();
                            files.put(
                                    name,
                                    new MysqlSnapshot.Blob(name, value.bytes(), value.sha256()));
                        }
                        zip.closeEntry();
                    }
                    // ZipInputStream stops at the central directory. Drain age to authenticate the
                    // complete encrypted stream.
                    copy(plain, OutputStream.nullOutputStream(), remaining);
                    age.success();
                    if (manifestBytes == null) throw new Failure("manifest_missing");
                    manifest = JSON.readValue(manifestBytes, Manifest.class);
                }
            }
            validateManifest(manifest, files);
            String backupId = manifest.backupId(), recoveryId = UUID.randomUUID().toString();
            Path client = config.clientFile(work);
            try (var server = config.open(null);
                    var sql = server.createStatement()) {
                absent(server, target);
                sql.execute(
                        "CREATE DATABASE `"
                                + target
                                + "` CHARACTER SET utf8mb4 COLLATE utf8mb4_bin");
                created = true;
            }
            try (var connection = config.open(target);
                    var sql = connection.createStatement()) {
                sql.execute(RecoveryState.DDL);
                try (var insert =
                        connection.prepareStatement(
                                "INSERT INTO "
                                        + RecoveryState.TABLE
                                        + "(state_id,quarantined,backup_id,recovery_id,restored_at)"
                                        + " VALUES(1,1,?,?,?)")) {
                    insert.setString(1, backupId);
                    insert.setString(2, recoveryId);
                    insert.setLong(3, System.currentTimeMillis());
                    insert.executeUpdate();
                }
            }
            try (var mysql =
                    job(
                            options,
                            List.of(
                                    options.path("mysql-bin-dir").resolve("mysql").toString(),
                                    "--defaults-file=" + client,
                                    "--no-login-paths",
                                    "--binary-mode",
                                    "--local-infile=0",
                                    "--database=" + target),
                            work,
                            null)) {
                try (var output = mysql.process.getOutputStream();
                        var input = Files.newInputStream(work.resolve("database.sql"))) {
                    input.transferTo(output);
                }
                mysql.success();
            }
            try (var connection = config.open(target)) {
                var tables = MysqlSnapshot.tables(connection);
                if (!MysqlSnapshot.fingerprint(connection, tables).equals(manifest.tables()))
                    throw new Failure("restored_row_fingerprint_mismatch");
                if (!MysqlSnapshot.validate(config, target).equals(manifest.schemaVersion()))
                    throw new Failure("schema_version_mismatch");
                MysqlSnapshot.foreignKeys(connection);
                MysqlSnapshot.events(connection, files);
                var quarantine = MysqlSnapshot.quarantine(connection, backupId, recoveryId);
                directory(audio);
                for (var blob : files.values())
                    if (blob.name().startsWith("audio/")) {
                        force(work.resolve(blob.name()), false);
                        Files.createLink(
                                audio.resolve(blob.name().substring(6)), work.resolve(blob.name()));
                    }
                force(audio, true);
                var report =
                        Map.<String, Object>of(
                                "status",
                                "verified_quarantined",
                                "backupId",
                                backupId,
                                "recoveryId",
                                recoveryId,
                                "database",
                                target,
                                "schemaVersion",
                                manifest.schemaVersion(),
                                "tablesVerified",
                                manifest.tables().size(),
                                "quarantine",
                                quarantine,
                                "audioFiles",
                                files.size() - 1);
                Path reportPath = file(parent.resolve(target + ".restore-report.json"));
                Files.writeString(reportPath, JSON.writeValueAsString(report));
                force(reportPath, false);
                force(parent, true);
                return report;
            }
        } catch (Exception ex) {
            if (created)
                throw new Failure("isolated_restore_incomplete_database_remains_quarantined");
            throw ex;
        } finally {
            clean(work);
        }
    }

    private static void validateManifest(Manifest manifest, Map<String, MysqlSnapshot.Blob> files)
            throws Exception {
        if (manifest == null
                || manifest.format() != 1
                || manifest.backupId() == null
                || !manifest.backupId().matches("[a-f0-9-]{36}")
                || manifest.tables() == null
                || manifest.tables().isEmpty()
                || manifest.tables().size() > 256
                || manifest.files() == null
                || manifest.files().size() > MAX_ENTRIES
                || !files.containsKey("database.sql")) throw new Failure("invalid_manifest");
        RecoveryConnection.name(manifest.sourceDatabase());
        Instant.parse(manifest.createdAt());
        var declared = new HashMap<String, MysqlSnapshot.Blob>();
        for (var blob : manifest.files()) {
            if (blob == null
                    || !validEntry(blob.name())
                    || blob.name().equals("manifest.json")
                    || blob.bytes() < 0
                    || blob.sha256() == null
                    || !blob.sha256().matches("[a-f0-9]{64}")
                    || declared.putIfAbsent(blob.name(), blob) != null
                    || blob.name().startsWith("audio/")
                            && !blob.name().equals("audio/" + blob.sha256() + ".pcm"))
                throw new Failure("invalid_manifest_file");
        }
        if (!declared.equals(files)) throw new Failure("archive_integrity_mismatch");
        var names = new HashSet<String>();
        for (var table : manifest.tables())
            if (table == null
                    || !names.add(RecoveryConnection.name(table.name()))
                    || table.name().equals(RecoveryState.TABLE)
                    || table.rows() < 0
                    || table.sha256() == null
                    || !table.sha256().matches("[a-f0-9]{64}"))
                throw new Failure("invalid_manifest_table");
    }

    static boolean validEntry(String name) {
        return name != null
                && (name.equals("database.sql")
                        || name.equals("manifest.json")
                        || name.matches("audio/[a-f0-9]{64}\\.pcm"));
    }

    private static void absent(Connection server, String target) throws Exception {
        try (var query =
                server.prepareStatement(
                        "SELECT COUNT(*) FROM information_schema.schemata WHERE schema_name=?")) {
            query.setString(1, target);
            try (var rows = query.executeQuery()) {
                rows.next();
                if (rows.getInt(1) != 0) throw new Failure("database_destination_exists");
            }
        }
    }

    private static Job job(Options options, List<String> arguments, Path work, Path output)
            throws Exception {
        return new Job(arguments, work, output, options.timeout());
    }

    private static final class Job implements AutoCloseable {
        final Process process;
        final ScheduledExecutorService timer =
                Executors.newSingleThreadScheduledExecutor(
                        r -> {
                            var thread = new Thread(r, "recovery-command-deadline");
                            thread.setDaemon(true);
                            return thread;
                        });
        final ScheduledFuture<?> deadline;

        Job(List<String> arguments, Path work, Path output, int timeout) throws Exception {
            Path error = file(work.resolve("command-" + UUID.randomUUID() + ".log"));
            var builder = new ProcessBuilder(arguments).redirectError(error.toFile());
            if (output != null) builder.redirectOutput(output.toFile());
            process = builder.start();
            deadline =
                    timer.schedule(
                            () -> {
                                process.descendants().forEach(ProcessHandle::destroyForcibly);
                                process.destroyForcibly();
                            },
                            timeout,
                            TimeUnit.SECONDS);
        }

        void success() throws Exception {
            int exit = process.waitFor();
            if (exit != 0) throw new Failure("native_command_failed");
        }

        @Override
        public void close() {
            deadline.cancel(false);
            if (process.isAlive()) {
                process.descendants().forEach(ProcessHandle::destroyForcibly);
                process.destroyForcibly();
            }
            timer.shutdownNow();
        }
    }
}
