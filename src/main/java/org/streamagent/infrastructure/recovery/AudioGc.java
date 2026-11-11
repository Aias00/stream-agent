package org.streamagent.infrastructure.recovery;

import static org.streamagent.infrastructure.recovery.RecoveryFiles.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.infrastructure.output.S3ObjectMaintenance;

import java.nio.file.*;
import java.nio.file.attribute.BasicFileAttributes;
import java.time.Instant;
import java.util.*;

/** Offline plan-bound retirement with private copies and a durable per-object journal. */
public final class AudioGc {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final long DAY = 86400000L, PLAN_TTL = 3600000;

    private record Entry(String ref, long bytes, long modified, String identity, String version) {}

    private record Plan(
            int format,
            String status,
            String id,
            String backend,
            Map<String, String> source,
            Map<String, String> target,
            long createdAt,
            long minAgeMs,
            String referencesSha256,
            List<Entry> files,
            List<String> candidates) {}

    private record Arguments(
            String command,
            String backend,
            Map<String, String> values,
            AudioTransfer.Options budget) {
        Path path(String name) throws Failure {
            String value = values.get(name);
            if (value == null || value.isBlank()) throw new Failure("missing_option_" + name);
            return Path.of(value).toAbsolutePath().normalize();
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
                    "audio_gc_failed: "
                            + (ex instanceof Failure failure ? failure.code : "operation_failed")
                            + "; inspect the private work journal before retrying");
            System.exit(2);
        }
    }

    public static Map<String, Object> run(String... args) throws Exception {
        var a = arguments(args);
        boolean apply = a.command().equals("apply"), s3 = a.backend().equals("s3");
        var budget = a.budget();
        var database = new RecoveryConnection(a.path("connection-file"), 30000);
        Path report = a.path("report");
        privatePath(report.getParent(), true);
        if (Files.exists(report, LinkOption.NOFOLLOW_LINKS))
            throw new Failure("report_destination_exists");
        Path root = s3 ? null : a.path("audio-dir");
        if (root != null
                && (report.startsWith(root) || !Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)))
            throw new Failure("invalid_audio_or_report_directory");
        var settings = s3 ? AudioTransfer.settings(a.path("storage-file")) : null;
        Plan previous = null;
        byte[] planBytes = null;
        Path work = null;
        if (apply) {
            Path plan = a.path("plan-file");
            privatePath(plan, false);
            if (Files.size(plan) > MAX_MANIFEST) throw new Failure("plan_size_limit");
            try (var input = Files.newInputStream(plan, LinkOption.NOFOLLOW_LINKS)) {
                planBytes = input.readNBytes(MAX_MANIFEST + 1);
            }
            if (planBytes.length > MAX_MANIFEST) throw new Failure("plan_size_limit");
            String expected = a.values().get("expected-sha256");
            if (expected == null
                    || !expected.matches("[a-f0-9]{64}")
                    || !hash(planBytes).equals(expected))
                throw new Failure("trusted_plan_digest_mismatch");
            previous = JSON.readValue(planBytes, Plan.class);
            long now = System.currentTimeMillis();
            if (previous.format() != 1
                    || !"planned".equals(previous.status())
                    || previous.id() == null
                    || !previous.id().matches("[a-f0-9]{8}(-[a-f0-9]{4}){3}-[a-f0-9]{12}")
                    || previous.createdAt() < 0
                    || previous.createdAt() > now
                    || now - previous.createdAt() > PLAN_TTL
                    || previous.minAgeMs() < DAY
                    || previous.minAgeMs() > 365 * DAY)
                throw new Failure("invalid_or_expired_plan");
            work = a.path("work-dir");
            privatePath(work.getParent(), true);
            if (Files.exists(work, LinkOption.NOFOLLOW_LINKS)
                    || root != null && work.startsWith(root))
                throw new Failure("new_private_work_directory_required");
        }
        long created = apply ? previous.createdAt() : System.currentTimeMillis(),
                age = apply ? previous.minAgeMs() : age(a.values());
        String id = apply ? previous.id() : UUID.randomUUID().toString();
        String schema = MysqlSnapshot.validate(database, database.database);
        try (var connection = database.open(database.database);
                var remote = s3 ? new S3ObjectMaintenance(settings) : null) {
            RecoveryState.requireReady(connection);
            var tables = MysqlSnapshot.tables(connection);
            MysqlSnapshot.foreignKeys(connection);
            MysqlSnapshot.lock(connection, tables);
            RecoveryState.requireReady(connection);
            budget.check();
            var refs =
                    AudioTransfer.references(
                            connection, budget, s3 ? settings.maxBlobBytes() : 16777216);
            var metadata = new HashMap<String, MysqlSnapshot.Blob>();
            refs.values()
                    .forEach(
                            blob ->
                                    metadata.put(
                                            "audio/" + blob.ref(),
                                            new MysqlSnapshot.Blob(
                                                    "audio/" + blob.ref(),
                                                    blob.bytes(),
                                                    blob.sha256())));
            MysqlSnapshot.events(connection, metadata, budget::check);
            var files = inventory(root, remote, budget);
            validateReferences(refs, files);
            if (s3)
                for (var entry : files) {
                    budget.check();
                    remote.read(entry.ref(), (int) entry.bytes());
                }
            Map<String, String> source =
                    Map.of(
                            "host",
                            database.required("host"),
                            "port",
                            database.required("port"),
                            "database",
                            database.database,
                            "schemaVersion",
                            schema);
            Map<String, String> target =
                    s3
                            ? Map.of(
                                    "bucket",
                                    settings.bucket(),
                                    "prefix",
                                    settings.prefix(),
                                    "region",
                                    settings.region(),
                                    "endpoint",
                                    settings.endpoint())
                            : Map.of("directory", root.toString(), "identity", identity(root));
            var candidates =
                    files.stream()
                            .filter(
                                    entry ->
                                            entry.modified() <= created - age
                                                    && !refs.containsKey(entry.ref()))
                            .map(Entry::ref)
                            .toList();
            var plan =
                    new Plan(
                            1,
                            "planned",
                            id,
                            a.backend(),
                            source,
                            target,
                            created,
                            age,
                            AudioTransfer.inventoryHash(refs),
                            files,
                            candidates);
            if (apply && !plan.equals(previous))
                throw new Failure("plan_no_longer_matches_database_or_storage");
            budget.check();
            if (!apply)
                return publish(
                        report, JSON.writeValueAsBytes(plan), "planned", id, candidates.size(), 0);
            directory(work);
            Path objects = directory(work.resolve("objects")),
                    journal = file(work.resolve("actions.jsonl"));
            Path copy = file(work.resolve("plan.json"));
            Files.write(copy, planBytes);
            force(copy, false);
            force(work, true);
            var index = new TreeMap<String, Entry>();
            files.forEach(entry -> index.put(entry.ref(), entry));
            // Every candidate has a durable verified copy before the first retirement.
            for (String ref : candidates) {
                budget.check();
                Entry entry = index.get(ref);
                byte[] bytes =
                        s3
                                ? remote.read(ref, (int) entry.bytes())
                                : AudioTransfer.read(root.resolve(ref), blob(entry), 16777216);
                Path saved = file(objects.resolve(ref));
                Files.write(saved, bytes);
                force(saved, false);
                AudioTransfer.read(saved, blob(entry), 16777216);
            }
            force(objects, true);
            force(work, true);
            force(work.getParent(), true);
            if (!files.equals(inventory(root, remote, budget)))
                throw new Failure("inventory_changed_before_retirement");
            int retired = 0;
            long retiredBytes = 0;
            for (String ref : candidates) {
                budget.check();
                Entry entry = index.get(ref);
                journal(journal, Map.of("action", "prepared", "ref", ref, "bytes", entry.bytes()));
                if (s3) {
                    var result =
                            remote.retire(
                                    new S3ObjectMaintenance.ObjectInfo(
                                            ref,
                                            entry.bytes(),
                                            entry.modified(),
                                            entry.identity(),
                                            entry.version()));
                    journal(
                            journal,
                            Map.of(
                                    "action",
                                    "retired",
                                    "ref",
                                    ref,
                                    "deleteMarker",
                                    result.deleteMarker(),
                                    "version",
                                    result.version()));
                } else {
                    if (!entry.equals(localEntry(root.resolve(ref))))
                        throw new Failure("file_changed_before_retirement");
                    AudioTransfer.read(root.resolve(ref), blob(entry), 16777216);
                    Files.delete(root.resolve(ref));
                    force(root, true);
                    journal(journal, Map.of("action", "retired", "ref", ref));
                }
                retired++;
                retiredBytes += entry.bytes();
                budget.check();
            }
            var remaining = inventory(root, remote, budget);
            var candidateSet = new HashSet<>(candidates);
            var expected =
                    files.stream().filter(entry -> !candidateSet.contains(entry.ref())).toList();
            if (!remaining.equals(expected)) throw new Failure("unexpected_final_inventory");
            if (!MysqlSnapshot.tables(connection).equals(tables))
                throw new Failure("schema_changed_during_gc");
            budget.check();
            var receipt =
                    Map.of(
                            "format",
                            1,
                            "status",
                            "completed",
                            "planId",
                            id,
                            "backend",
                            a.backend(),
                            "retiredObjects",
                            retired,
                            "retiredBytes",
                            retiredBytes,
                            "workDirectory",
                            work.toString(),
                            "planSha256",
                            hash(planBytes),
                            "completedAt",
                            Instant.now().toString());
            return publish(
                    report,
                    JSON.writeValueAsBytes(receipt),
                    "completed",
                    id,
                    retired,
                    retiredBytes);
        }
    }

    private static List<Entry> inventory(
            Path root, S3ObjectMaintenance remote, AudioTransfer.Options budget) throws Exception {
        budget.check();
        var result = new ArrayList<Entry>();
        if (remote != null)
            for (var entry :
                    remote.inventory(budget.maxObjects(), budget.maxBytes(), budget::check)
                            .values())
                result.add(
                        new Entry(
                                entry.ref(),
                                entry.bytes(),
                                entry.modified(),
                                entry.etag(),
                                entry.version()));
        else
            for (var blob : AudioTransfer.local(root, budget, 16777216).values()) {
                budget.check();
                result.add(localEntry(root.resolve(blob.ref())));
            }
        return List.copyOf(result);
    }

    private static Entry localEntry(Path path) throws Exception {
        regular(path);
        var attrs =
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS);
        String name = path.getFileName().toString();
        return new Entry(
                name, attrs.size(), attrs.lastModifiedTime().toMillis(), identity(path), "");
    }

    private static String identity(Path path) throws Exception {
        Object key =
                Files.readAttributes(path, BasicFileAttributes.class, LinkOption.NOFOLLOW_LINKS)
                        .fileKey();
        if (key == null) throw new Failure("stable_file_identity_required");
        return key.toString();
    }

    private static AudioTransfer.Blob blob(Entry entry) {
        return new AudioTransfer.Blob(entry.ref(), entry.bytes(), entry.ref().substring(0, 64));
    }

    private static void validateReferences(Map<String, AudioTransfer.Blob> refs, List<Entry> files)
            throws Failure {
        var inventory = new HashMap<String, Entry>();
        files.forEach(entry -> inventory.put(entry.ref(), entry));
        for (var ref : refs.values()) {
            var file = inventory.get(ref.ref());
            if (file == null || file.bytes() != ref.bytes())
                throw new Failure("referenced_audio_missing_or_changed");
        }
    }

    private static void journal(Path path, Map<String, Object> entry) throws Exception {
        Files.writeString(path, JSON.writeValueAsString(entry) + "\n", StandardOpenOption.APPEND);
        force(path, false);
    }

    private static Map<String, Object> publish(
            Path report, byte[] bytes, String status, String id, int objects, long retiredBytes)
            throws Exception {
        if (bytes.length > MAX_MANIFEST) throw new Failure("report_size_limit");
        Path work = workspace(report.getParent());
        try {
            Path staged = file(work.resolve("report.json"));
            Files.write(staged, bytes);
            force(staged, false);
            Files.createLink(report, staged);
            force(report.getParent(), true);
        } finally {
            clean(work);
        }
        return Map.of(
                "status",
                status,
                "planId",
                id,
                "objects",
                objects,
                "retiredBytes",
                retiredBytes,
                "report",
                report.toString(),
                "reportSha256",
                hash(bytes));
    }

    private static String hash(byte[] bytes) {
        return HexFormat.of().formatHex(digest().digest(bytes));
    }

    private static long age(Map<String, String> values) throws Failure {
        try {
            long age = Long.parseLong(values.getOrDefault("min-age-ms", String.valueOf(7 * DAY)));
            if (age < DAY || age > 365 * DAY) throw new NumberFormatException();
            return age;
        } catch (NumberFormatException ex) {
            throw new Failure("invalid_minimum_age");
        }
    }

    private static Arguments arguments(String[] args) throws Failure {
        if (args.length < 1
                || !Set.of("plan", "apply").contains(args[0])
                || (args.length - 1) % 2 != 0) throw new Failure("usage_plan_or_apply");
        var values = new HashMap<String, String>();
        var known =
                Set.of(
                        "backend",
                        "connection-file",
                        "storage-file",
                        "audio-dir",
                        "report",
                        "writers-stopped",
                        "storage-exclusive",
                        "min-age-ms",
                        "max-bytes",
                        "max-objects",
                        "timeout-seconds",
                        "plan-file",
                        "expected-sha256",
                        "work-dir");
        for (int i = 1; i < args.length; i += 2)
            if (!args[i].startsWith("--")
                    || !known.contains(args[i].substring(2))
                    || values.putIfAbsent(args[i].substring(2), args[i + 1]) != null)
                throw new Failure("invalid_or_duplicate_option");
        if (!"true".equals(values.get("writers-stopped"))
                || !"true".equals(values.get("storage-exclusive")))
            throw new Failure("stopped_writers_and_exclusive_database_storage_required");
        String backend = values.get("backend");
        if (!Set.of("local", "s3").contains(backend == null ? "" : backend))
            throw new Failure("backend_required");
        if (args[0].equals("apply") && values.containsKey("min-age-ms"))
            throw new Failure("apply_age_is_bound_to_plan");
        try {
            long bytes =
                    Long.parseLong(values.getOrDefault("max-bytes", String.valueOf(DEFAULT_LIMIT)));
            int count = Integer.parseInt(values.getOrDefault("max-objects", "100000")),
                    seconds = Integer.parseInt(values.getOrDefault("timeout-seconds", "1800"));
            if (bytes < 1
                    || bytes > 1024L * DEFAULT_LIMIT
                    || count < 1
                    || count > MAX_ENTRIES
                    || seconds < 1
                    || seconds > 21600) throw new NumberFormatException();
            return new Arguments(
                    args[0],
                    backend,
                    Map.copyOf(values),
                    new AudioTransfer.Options(
                            "gc",
                            Map.of(),
                            bytes,
                            count,
                            System.nanoTime()
                                    + java.util.concurrent.TimeUnit.SECONDS.toNanos(seconds)));
        } catch (NumberFormatException ex) {
            throw new Failure("invalid_gc_limits");
        }
    }
}
