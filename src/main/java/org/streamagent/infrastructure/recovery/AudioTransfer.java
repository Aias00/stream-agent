package org.streamagent.infrastructure.recovery;

import static org.streamagent.infrastructure.recovery.RecoveryFiles.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import org.streamagent.infrastructure.output.AudioStorageSettings;
import org.streamagent.infrastructure.output.S3AudioStorage;
import org.streamagent.proto.ServerEvent;

import java.io.*;
import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.sql.*;
import java.time.Instant;
import java.util.*;

/**
 * Offline immutable audio transfer. Never changes database rows, deployment configuration or source
 * objects.
 */
public final class AudioTransfer {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> OPTIONS =
            Set.of(
                    "connection-file",
                    "storage-file",
                    "audio-dir",
                    "report",
                    "writers-stopped",
                    "max-bytes",
                    "max-objects",
                    "timeout-seconds");

    record Blob(String ref, long bytes, String sha256) {}

    record Options(
            String command,
            Map<String, String> values,
            long maxBytes,
            int maxObjects,
            long deadline) {
        String required(String key) throws Failure {
            String value = values.get(key);
            if (value == null || value.isBlank()) throw new Failure("missing_option_" + key);
            return value;
        }

        Path path(String key) throws Failure {
            return Path.of(required(key)).toAbsolutePath().normalize();
        }

        void check() throws Failure {
            if (System.nanoTime() > deadline) throw new Failure("transfer_deadline");
        }
    }

    public static void main(String[] args) {
        var logger = org.slf4j.LoggerFactory.getLogger("org.flywaydb");
        if (logger instanceof ch.qos.logback.classic.Logger logback)
            logback.setLevel(ch.qos.logback.classic.Level.OFF);
        try {
            System.out.println(JSON.writeValueAsString(run(args)));
        } catch (Exception ex) {
            System.err.println(
                    "audio_transfer_failed: "
                            + (ex instanceof Failure failure ? failure.code : "operation_failed")
                            + "; no application configuration changed");
            System.exit(2);
        }
    }

    public static Map<String, Object> run(String... args) throws Exception {
        var options = options(args);
        var config = new RecoveryConnection(options.path("connection-file"), 30000);
        var settings = settings(options.path("storage-file"));
        Path audio = options.path("audio-dir"), report = options.path("report");
        privatePath(report.getParent(), true);
        if (report.startsWith(audio)) throw new Failure("report_must_be_outside_audio_directory");
        if (Files.exists(report, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("report_destination_exists");
        boolean export = options.command().equals("export"),
                plan = options.command().equals("plan-upload");
        if (export) {
            privatePath(audio.getParent(), true);
            if (Files.exists(audio, LinkOption.NOFOLLOW_LINKS))
                throw new Failure("audio_destination_exists");
        } else if (!Files.isDirectory(audio, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("audio_directory_required");
        String version = MysqlSnapshot.validate(config, config.database),
                id = UUID.randomUUID().toString();
        String started = Instant.now().toString();
        try (var connection = config.open(config.database)) {
            RecoveryState.requireReady(connection);
            var tables = MysqlSnapshot.tables(connection);
            MysqlSnapshot.foreignKeys(connection);
            options.check();
            MysqlSnapshot.lock(connection, tables);
            RecoveryState.requireReady(connection);
            var references = references(connection, options, settings.maxBlobBytes());
            var inventory = export ? references : local(audio, options, settings.maxBlobBytes());
            for (var item : references.entrySet())
                if (!item.getValue().equals(inventory.get(item.getKey())))
                    throw new Failure("referenced_audio_missing_or_changed");
            var metadata = new HashMap<String, MysqlSnapshot.Blob>();
            references
                    .values()
                    .forEach(
                            blob ->
                                    metadata.put(
                                            "audio/" + blob.ref(),
                                            new MysqlSnapshot.Blob(
                                                    "audio/" + blob.ref(),
                                                    blob.bytes(),
                                                    blob.sha256())));
            MysqlSnapshot.events(connection, metadata, options::check);
            options.check();
            if (!plan) {
                if (export) directory(audio);
                try (var remote = new S3AudioStorage(settings, null)) {
                    for (var blob : inventory.values()) {
                        options.check();
                        var reference = event(blob);
                        if (export) {
                            byte[] bytes = remote.hydrate(reference).getAudio().toByteArray();
                            Path path = file(audio.resolve(blob.ref()));
                            try (var output =
                                    Files.newOutputStream(path, StandardOpenOption.WRITE)) {
                                output.write(bytes);
                            }
                            force(path, false);
                        } else {
                            byte[] bytes =
                                    read(audio.resolve(blob.ref()), blob, settings.maxBlobBytes());
                            var saved =
                                    remote.externalize(
                                            reference.toBuilder()
                                                    .setAudio(ByteString.copyFrom(bytes))
                                                    .build());
                            if (!saved.getAudioRef().equals(blob.ref())
                                    || saved.getAudioLength() != blob.bytes()
                                    || !saved.getAudioSha256().equals(blob.sha256()))
                                throw new Failure("transferred_audio_mismatch");
                        }
                        options.check();
                    }
                }
                // Verify every local destination after the full export, before certifying it.
                if (export) {
                    for (var blob : inventory.values()) {
                        options.check();
                        read(audio.resolve(blob.ref()), blob, settings.maxBlobBytes());
                    }
                    force(audio, true);
                }
            }
            if (!export && !inventory.equals(local(audio, options, settings.maxBlobBytes())))
                throw new Failure("audio_inventory_changed");
            if (!MysqlSnapshot.tables(connection).equals(tables))
                throw new Failure("schema_changed_during_transfer");
            options.check();
            var receipt = new LinkedHashMap<String, Object>();
            receipt.put("format", 1);
            receipt.put("transferId", id);
            receipt.put("status", plan ? "planned" : "verified");
            receipt.put("command", options.command());
            receipt.put("database", config.database);
            receipt.put("schemaVersion", version);
            receipt.put("startedAt", started);
            receipt.put("completedAt", Instant.now().toString());
            receipt.put(
                    "storage",
                    Map.of(
                            "bucket",
                            settings.bucket(),
                            "region",
                            settings.region(),
                            "endpoint",
                            settings.endpoint(),
                            "prefix",
                            settings.prefix()));
            receipt.put("audioDirectory", audio.toString());
            receipt.put("referencedObjects", references.size());
            receipt.put("objects", inventory.size());
            receipt.put("bytes", total(inventory, options));
            receipt.put("referencesSha256", inventoryHash(references));
            receipt.put("inventorySha256", inventoryHash(inventory));
            receipt.put("files", List.copyOf(inventory.values()));
            byte[] encoded = JSON.writeValueAsBytes(receipt);
            if (encoded.length > MAX_MANIFEST) throw new Failure("report_size_limit");
            Path workspace = workspace(report.getParent());
            try {
                Path staged = file(workspace.resolve("receipt.json"));
                Files.write(staged, encoded);
                force(staged, false);
                Files.createLink(report, staged);
                force(report.getParent(), true);
            } finally {
                clean(workspace);
            }
            return Map.of(
                    "status",
                    plan ? "planned" : "verified",
                    "transferId",
                    id,
                    "objects",
                    inventory.size(),
                    "bytes",
                    total(inventory, options),
                    "report",
                    report.toString(),
                    "reportSha256",
                    hexDigest(encoded));
        }
    }

    static SortedMap<String, Blob> references(Connection connection, Options options, int maxBlob)
            throws Exception {
        var result = new TreeMap<String, Blob>();
        try (var query =
                connection.prepareStatement(
                        "SELECT OCTET_LENGTH(event_payload),event_payload FROM agent_event ORDER BY"
                                + " session_id,server_seq",
                        ResultSet.TYPE_FORWARD_ONLY,
                        ResultSet.CONCUR_READ_ONLY)) {
            query.setFetchSize(16);
            query.setQueryTimeout(30);
            try (var rows = query.executeQuery()) {
                while (rows.next()) {
                    options.check();
                    if (rows.getLong(1) > 16 * 1024 * 1024)
                        throw new Failure("event_payload_limit");
                    ServerEvent event;
                    try (var input = rows.getBinaryStream(2)) {
                        var coded = com.google.protobuf.CodedInputStream.newInstance(input);
                        coded.setSizeLimit(16 * 1024 * 1024);
                        event = ServerEvent.parseFrom(coded);
                    }
                    if (event.getAudioRef().isEmpty()) continue;
                    if (!event.getAudioSha256().matches("[a-f0-9]{64}")
                            || !event.getAudioRef().equals(event.getAudioSha256() + ".pcm")
                            || event.getAudioLength() < 1
                            || event.getAudioLength() > maxBlob
                            || !event.getAudio().isEmpty())
                        throw new Failure("invalid_audio_reference");
                    var blob =
                            new Blob(
                                    event.getAudioRef(),
                                    event.getAudioLength(),
                                    event.getAudioSha256());
                    var previous = result.putIfAbsent(blob.ref(), blob);
                    if (previous != null && !previous.equals(blob))
                        throw new Failure("conflicting_audio_reference");
                    if (result.size() > options.maxObjects())
                        throw new Failure("object_count_limit");
                }
            }
        }
        total(result, options);
        return result;
    }

    static SortedMap<String, Blob> local(Path root, Options options, int maxBlob) throws Exception {
        var result = new TreeMap<String, Blob>();
        long bytes = 0;
        try (var entries = Files.newDirectoryStream(root)) {
            for (Path path : entries) {
                options.check();
                String name = path.getFileName().toString();
                if (name.matches("pending-[A-Za-z0-9_-]+\\.pcm")
                        && Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) continue;
                if (!name.matches("[a-f0-9]{64}\\.pcm")
                        || !Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS))
                    throw new Failure("unexpected_audio_entry");
                long length = Files.size(path);
                if (length < 1 || length > maxBlob) throw new Failure("audio_object_size_limit");
                if (length > options.maxBytes() - bytes) throw new Failure("transfer_size_limit");
                bytes += length;
                var blob = new Blob(name, length, name.substring(0, 64));
                read(path, blob, maxBlob);
                result.put(name, blob);
                if (result.size() > options.maxObjects()) throw new Failure("object_count_limit");
            }
        }
        total(result, options);
        return result;
    }

    static byte[] read(Path path, Blob blob, int maxBlob) throws Exception {
        regular(path);
        var before =
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (before.size() != blob.bytes() || before.size() > maxBlob)
            throw new Failure("audio_changed_or_corrupt");
        byte[] bytes;
        try (var input = Files.newInputStream(path, LinkOption.NOFOLLOW_LINKS)) {
            bytes = input.readNBytes((int) blob.bytes() + 1);
        }
        var after =
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        if (bytes.length != blob.bytes()
                || !Objects.equals(before.fileKey(), after.fileKey())
                || before.size() != after.size()
                || !hexDigest(bytes).equals(blob.sha256()))
            throw new Failure("audio_changed_or_corrupt");
        return bytes;
    }

    private static long total(Map<String, Blob> blobs, Options options) throws Failure {
        long bytes = 0;
        for (var blob : blobs.values()) {
            if (blob.bytes() > options.maxBytes() - bytes) throw new Failure("transfer_size_limit");
            bytes += blob.bytes();
        }
        return bytes;
    }

    static String inventoryHash(SortedMap<String, Blob> blobs) {
        var hash = digest();
        for (var blob : blobs.values()) {
            hash.update(blob.sha256().getBytes(java.nio.charset.StandardCharsets.US_ASCII));
            number(hash, blob.bytes());
        }
        return hex(hash);
    }

    private static String hexDigest(byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    static ServerEvent event(Blob blob) {
        return ServerEvent.newBuilder()
                .setAudioRef(blob.ref())
                .setAudioSha256(blob.sha256())
                .setAudioLength((int) blob.bytes())
                .build();
    }

    private static Options options(String[] args) throws Failure {
        if (args.length < 1
                || !Set.of("plan-upload", "upload", "export").contains(args[0])
                || (args.length - 1) % 2 != 0) throw new Failure("usage_plan_upload_export");
        var values = new HashMap<String, String>();
        for (int i = 1; i < args.length; i += 2)
            if (!args[i].startsWith("--")
                    || !OPTIONS.contains(args[i].substring(2))
                    || values.putIfAbsent(args[i].substring(2), args[i + 1]) != null)
                throw new Failure("invalid_or_duplicate_option");
        if (!"true".equals(values.get("writers-stopped")))
            throw new Failure("stop_all_writers_and_audio_gc_first");
        try {
            long bytes =
                    Long.parseLong(values.getOrDefault("max-bytes", String.valueOf(DEFAULT_LIMIT)));
            int count = Integer.parseInt(values.getOrDefault("max-objects", "100000"));
            int seconds = Integer.parseInt(values.getOrDefault("timeout-seconds", "1800"));
            if (bytes < 1
                    || bytes > 1024L * DEFAULT_LIMIT
                    || count < 1
                    || count > MAX_ENTRIES
                    || seconds < 1
                    || seconds > 21600) throw new NumberFormatException();
            return new Options(
                    args[0],
                    Map.copyOf(values),
                    bytes,
                    count,
                    System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds));
        } catch (NumberFormatException ex) {
            throw new Failure("invalid_transfer_limits");
        }
    }

    static AudioStorageSettings settings(Path path) throws Exception {
        privatePath(path, false);
        if (Files.size(path) > 16384) throw new Failure("storage_file_too_large");
        var p = new Properties();
        try (var input = Files.newBufferedReader(path)) {
            p.load(input);
        }
        if (!Set.of(
                        "bucket",
                        "region",
                        "endpoint",
                        "prefix",
                        "pathStyle",
                        "maxBlobBytes",
                        "callTimeoutMs",
                        "attemptTimeoutMs",
                        "connectTimeoutMs")
                .containsAll(p.stringPropertyNames()))
            throw new Failure("unknown_storage_property");
        String style = p.getProperty("pathStyle", "false");
        if (!Set.of("true", "false").contains(style)) throw new Failure("invalid_path_style");
        try {
            return new AudioStorageSettings(
                    "s3",
                    p.getProperty("bucket", ""),
                    p.getProperty("region", "us-east-1"),
                    p.getProperty("endpoint", ""),
                    p.getProperty("prefix", "audio/"),
                    Boolean.parseBoolean(style),
                    1,
                    Integer.parseInt(p.getProperty("maxBlobBytes", "4194304")),
                    Long.parseLong(p.getProperty("callTimeoutMs", "5000")),
                    Long.parseLong(p.getProperty("attemptTimeoutMs", "2000")),
                    Long.parseLong(p.getProperty("connectTimeoutMs", "1000")));
        } catch (RuntimeException ex) {
            throw new Failure("invalid_storage_configuration");
        }
    }
}
