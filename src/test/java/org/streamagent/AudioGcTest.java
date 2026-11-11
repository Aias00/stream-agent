package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.infrastructure.output.AudioBlobs;
import org.streamagent.infrastructure.output.S3WireServer;
import org.streamagent.infrastructure.recovery.AudioGc;
import org.streamagent.proto.ServerEvent;

import java.nio.file.*;
import java.nio.file.attribute.*;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.*;

@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
@ResourceLock("java.lang.System.properties")
class AudioGcTest {
    static final long OLD = System.currentTimeMillis() - 10 * 86400000L;
    @TempDir Path root;
    AudioTransferTest helper;

    @BeforeEach
    void setup() {
        helper = new AudioTransferTest();
        helper.root = root;
        helper.credentials();
    }

    @AfterEach
    void restore() {
        helper.restore();
    }

    ServerEvent orphan(Path audio, byte value, boolean old) throws Exception {
        var event =
                new AudioBlobs(audio.toString())
                        .externalize(
                                ServerEvent.newBuilder()
                                        .setType("audio.chunk")
                                        .setAudio(ByteString.copyFrom(new byte[] {value, 2, 3, 4}))
                                        .build());
        if (old)
            Files.setLastModifiedTime(audio.resolve(event.getAudioRef()), FileTime.fromMillis(OLD));
        return event;
    }

    List<String> base(String backend, Path db, Path source) {
        var args =
                new ArrayList<>(
                        List.of(
                                "--backend",
                                backend,
                                "--connection-file",
                                db.toString(),
                                "--writers-stopped",
                                "true",
                                "--storage-exclusive",
                                "true"));
        args.addAll(
                List.of(
                        backend.equals("s3") ? "--storage-file" : "--audio-dir",
                        source.toString()));
        return args;
    }

    Map<String, Object> plan(String backend, Path db, Path source, Path report) throws Exception {
        var args = new ArrayList<>(List.of("plan"));
        args.addAll(base(backend, db, source));
        args.addAll(List.of("--report", report.toString()));
        return AudioGc.run(args.toArray(String[]::new));
    }

    Map<String, Object> apply(
            String backend, Path db, Path source, Path plan, String sha, Path work, Path report)
            throws Exception {
        var args = new ArrayList<>(List.of("apply"));
        args.addAll(base(backend, db, source));
        args.addAll(
                List.of(
                        "--report",
                        report.toString(),
                        "--plan-file",
                        plan.toString(),
                        "--expected-sha256",
                        sha,
                        "--work-dir",
                        work.toString()));
        return AudioGc.run(args.toArray(String[]::new));
    }

    @Test
    void localRetirementKeepsLiveAndYoungFilesAndDurablyQuarantinesOnlyOldOrphans()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"))) {
            Path audio = root.resolve("audio");
            var live = helper.seed(f, audio);
            Files.setLastModifiedTime(audio.resolve(live.getAudioRef()), FileTime.fromMillis(OLD));
            var old = orphan(audio, (byte) 9, true);
            var young = orphan(audio, (byte) 8, false);
            var db = helper.database(f);
            var planned = helper.report();
            var before = f.db.queryForList("SELECT * FROM agent_session");
            var preview = plan("local", db, audio, planned);
            assertEquals(1, preview.get("objects"));
            assertTrue(Files.exists(audio.resolve(old.getAudioRef())));
            var work = root.resolve("quarantine");
            var result =
                    apply(
                            "local",
                            db,
                            audio,
                            planned,
                            (String) preview.get("reportSha256"),
                            work,
                            helper.report());
            assertEquals("completed", result.get("status"));
            assertEquals(4L, result.get("retiredBytes"));
            assertFalse(Files.exists(audio.resolve(old.getAudioRef())));
            assertTrue(Files.exists(audio.resolve(live.getAudioRef())));
            assertTrue(Files.exists(audio.resolve(young.getAudioRef())));
            assertArrayEquals(
                    new byte[] {9, 2, 3, 4},
                    new AudioBlobs(work.resolve("objects").toString())
                            .hydrate(old)
                            .getAudio()
                            .toByteArray());
            assertEquals(before, f.db.queryForList("SELECT * FROM agent_session"));
            assertEquals(
                    PosixFilePermissions.fromString("rwx------"),
                    Files.getPosixFilePermissions(work));
            assertEquals(
                    PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(
                            work.resolve("objects").resolve(old.getAudioRef())));
            assertEquals(2, Files.readAllLines(work.resolve("actions.jsonl")).size());
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void paginatedS3RetirementUsesConditionalDeletionAndRecordsVersionMarkers(boolean versioned)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            server.pageSize = 1;
            server.versioned = versioned;
            Path audio = root.resolve("audio");
            var live = helper.seed(f, audio);
            var old = orphan(audio, (byte) 9, true);
            var young = orphan(audio, (byte) 8, false);
            var db = helper.database(f);
            var storage = helper.storage(server);
            helper.transfer("upload", db, storage, audio, helper.report());
            String prefix = "/test-audio/migration/audio/";
            server.modified.put(
                    prefix + old.getAudioRef(),
                    Instant.ofEpochMilli(OLD).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            server.modified.put(
                    prefix + live.getAudioRef(),
                    Instant.ofEpochMilli(OLD).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            var planned = helper.report();
            var preview = plan("s3", db, storage, planned);
            assertEquals(1, preview.get("objects"));
            assertEquals(0, server.deletes.get());
            var work = root.resolve("s3-quarantine");
            var result =
                    apply(
                            "s3",
                            db,
                            storage,
                            planned,
                            (String) preview.get("reportSha256"),
                            work,
                            helper.report());
            assertEquals("completed", result.get("status"));
            assertEquals(1, server.deletes.get());
            assertTrue(server.deleteConditional.get());
            assertFalse(server.objects.containsKey(prefix + old.getAudioRef()));
            assertTrue(server.objects.containsKey(prefix + young.getAudioRef()));
            assertTrue(server.objects.containsKey(prefix + live.getAudioRef()));
            assertArrayEquals(
                    new byte[] {9, 2, 3, 4},
                    new AudioBlobs(work.resolve("objects").toString())
                            .hydrate(old)
                            .getAudio()
                            .toByteArray());
            assertEquals(versioned ? 1 : 0, server.historical.size());
            var last =
                    new ObjectMapper()
                            .readTree(Files.readAllLines(work.resolve("actions.jsonl")).getLast());
            assertEquals(versioned, last.path("deleteMarker").asBoolean());
            if (versioned) assertEquals("fixture-delete-marker", last.path("version").asText());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"reference", "file", "mtime", "directory"})
    void changedReferencesOrStorageInvalidateTheEntirePlanBeforeAnyRetirement(String change)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"))) {
            Path audio = root.resolve("audio");
            helper.seed(f, audio);
            var old = orphan(audio, (byte) 9, true);
            var db = helper.database(f);
            var planned = helper.report();
            var preview = plan("local", db, audio, planned);
            switch (change) {
                case "reference" -> {
                    var binding = DurableStoreTest.bind(f.store);
                    var run =
                            f.store.claim(
                                    f.store
                                            .accept(
                                                    binding,
                                                    DurableStoreTest.command(1, "new reference"))
                                            .runId(),
                                    "worker",
                                    300000);
                    f.store.output(run, old);
                    f.store.complete(run, "done");
                }
                case "file" -> Files.write(audio.resolve(old.getAudioRef()), new byte[] {5, 5, 5});
                case "mtime" ->
                        Files.setLastModifiedTime(
                                audio.resolve(old.getAudioRef()),
                                FileTime.fromMillis(System.currentTimeMillis()));
                case "directory" -> {
                    Files.move(audio, root.resolve("original-audio"));
                    Files.createDirectory(audio);
                }
            }
            var work = root.resolve("must-not-exist");
            assertThrows(
                    Exception.class,
                    () ->
                            apply(
                                    "local",
                                    db,
                                    audio,
                                    planned,
                                    (String) preview.get("reportSha256"),
                                    work,
                                    helper.report()));
            assertFalse(Files.exists(work));
        }
    }

    @Test
    void invalidDigestExpiredPlansMissingLiveFilesAndSymlinksNeverCreateAnApplyWorkspace()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"))) {
            Path audio = root.resolve("audio");
            var live = helper.seed(f, audio);
            var old = orphan(audio, (byte) 9, true);
            var db = helper.database(f);
            var planned = helper.report();
            var preview = plan("local", db, audio, planned);
            var work = root.resolve("must-not-exist");
            assertThrows(
                    Exception.class,
                    () ->
                            apply(
                                    "local",
                                    db,
                                    audio,
                                    planned,
                                    "0".repeat(64),
                                    work,
                                    helper.report()));
            assertFalse(Files.exists(work));
            var json = new ObjectMapper().readTree(Files.readString(planned));
            ((com.fasterxml.jackson.databind.node.ObjectNode) json)
                    .put("createdAt", System.currentTimeMillis() - 7200000);
            Files.writeString(planned, json.toString());
            String hash =
                    HexFormat.of()
                            .formatHex(
                                    MessageDigest.getInstance("SHA-256")
                                            .digest(Files.readAllBytes(planned)));
            assertThrows(
                    Exception.class,
                    () -> apply("local", db, audio, planned, hash, work, helper.report()));
            assertFalse(Files.exists(work));
            Files.delete(audio.resolve(live.getAudioRef()));
            assertThrows(Exception.class, () -> plan("local", db, audio, helper.report()));
            Files.delete(audio.resolve(old.getAudioRef()));
            Files.createSymbolicLink(audio.resolve(old.getAudioRef()), root.resolve("outside"));
            assertThrows(Exception.class, () -> plan("local", db, audio, helper.report()));
        }
    }

    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void remoteRefusalOrAnEtagRaceLeavesCopiesAndPreparedJournalWithoutASuccessReceipt(boolean race)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path audio = root.resolve("audio");
            helper.seed(f, audio);
            var old = orphan(audio, (byte) 9, true);
            var db = helper.database(f);
            var storage = helper.storage(server);
            helper.transfer("upload", db, storage, audio, helper.report());
            String key = "/test-audio/migration/audio/" + old.getAudioRef();
            server.modified.put(
                    key,
                    Instant.ofEpochMilli(OLD).truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            var planned = helper.report();
            var preview = plan("s3", db, storage, planned);
            if (race) server.mutateOnDelete = true;
            else server.deleteStatus.set(403);
            var work = root.resolve("partial");
            var result = helper.report();
            assertThrows(
                    Exception.class,
                    () ->
                            apply(
                                    "s3",
                                    db,
                                    storage,
                                    planned,
                                    (String) preview.get("reportSha256"),
                                    work,
                                    result));
            assertFalse(Files.exists(result));
            assertTrue(server.objects.containsKey(key));
            assertArrayEquals(
                    new byte[] {9, 2, 3, 4},
                    new AudioBlobs(work.resolve("objects").toString())
                            .hydrate(old)
                            .getAudio()
                            .toByteArray());
            assertEquals(1, Files.readAllLines(work.resolve("actions.jsonl")).size());
        }
    }

    @Test
    void planDoesNotPublishSuccessWhenItsLastObjectReadExceedsTheDeadline() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer();
                var pool = java.util.concurrent.Executors.newVirtualThreadPerTaskExecutor()) {
            Path audio = root.resolve("audio");
            helper.seed(f, audio);
            var db = helper.database(f);
            var storage = helper.storage(server);
            helper.transfer("upload", db, storage, audio, helper.report());
            server.entered = new java.util.concurrent.CountDownLatch(1);
            server.release = new java.util.concurrent.CountDownLatch(1);
            var delayed =
                    pool.submit(
                            () -> {
                                try {
                                    assertTrue(
                                            server.entered.await(
                                                    5, java.util.concurrent.TimeUnit.SECONDS));
                                    Thread.sleep(3200);
                                } finally {
                                    server.release.countDown();
                                }
                                return null;
                            });
            var report = helper.report();
            var args = new ArrayList<>(List.of("plan"));
            args.addAll(base("s3", db, storage));
            args.addAll(List.of("--report", report.toString(), "--timeout-seconds", "3"));
            try {
                assertEquals(
                        "transfer_deadline",
                        assertThrows(
                                        Exception.class,
                                        () -> AudioGc.run(args.toArray(String[]::new)))
                                .getMessage());
                assertFalse(Files.exists(report));
                assertEquals(0, server.deletes.get());
            } finally {
                server.release.countDown();
            }
            delayed.get(5, java.util.concurrent.TimeUnit.SECONDS);
        }
    }

    @Test
    void requiredOperatorConstraintsAndUnsafeAgeAreRejected() throws Exception {
        assertThrows(
                Exception.class,
                () -> AudioGc.run("plan", "--backend", "local", "--writers-stopped", "true"));
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"))) {
            Path audio = root.resolve("audio");
            helper.seed(f, audio);
            var args = new ArrayList<>(List.of("plan"));
            args.addAll(base("local", helper.database(f), audio));
            args.addAll(List.of("--report", helper.report().toString(), "--min-age-ms", "0"));
            assertThrows(Exception.class, () -> AudioGc.run(args.toArray(String[]::new)));
        }
    }

    @Test
    void partialRemoteRetirementKeepsAllCopiesAndRequiresANewPlanToContinue() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path audio = root.resolve("audio");
            helper.seed(f, audio);
            var first = orphan(audio, (byte) 9, true);
            var second = orphan(audio, (byte) 8, true);
            var db = helper.database(f);
            var storage = helper.storage(server);
            helper.transfer("upload", db, storage, audio, helper.report());
            for (var ref : List.of(first, second))
                server.modified.put(
                        "/test-audio/migration/audio/" + ref.getAudioRef(),
                        Instant.ofEpochMilli(OLD)
                                .truncatedTo(java.time.temporal.ChronoUnit.SECONDS));
            var planned = helper.report();
            var preview = plan("s3", db, storage, planned);
            server.failDeleteAt = 2;
            var work = root.resolve("partial-batch");
            var result = helper.report();
            assertThrows(
                    Exception.class,
                    () ->
                            apply(
                                    "s3",
                                    db,
                                    storage,
                                    planned,
                                    (String) preview.get("reportSha256"),
                                    work,
                                    result));
            assertFalse(Files.exists(result));
            assertEquals(2, server.objects.size());
            assertEquals(3, Files.readAllLines(work.resolve("actions.jsonl")).size());
            assertTrue(Files.exists(work.resolve("objects").resolve(first.getAudioRef())));
            assertTrue(Files.exists(work.resolve("objects").resolve(second.getAudioRef())));
            server.failDeleteAt = 0;
            var retry = root.resolve("old-plan-retry");
            assertThrows(
                    Exception.class,
                    () ->
                            apply(
                                    "s3",
                                    db,
                                    storage,
                                    planned,
                                    (String) preview.get("reportSha256"),
                                    retry,
                                    helper.report()));
            assertFalse(Files.exists(retry));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AGENT_GC_TEST_JAR", matches = ".+")
    void packagedLocalCliProducesAPlanThenAppliesOnlyTheTrustedDigest() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"))) {
            Path audio = root.resolve("audio");
            helper.seed(f, audio);
            var old = orphan(audio, (byte) 9, true);
            var db = helper.database(f);
            var planned = helper.report();
            var args = new ArrayList<>(List.of("plan"));
            args.addAll(base("local", db, audio));
            args.addAll(List.of("--report", planned.toString()));
            assertEquals(0, cli(args));
            var preview = new ObjectMapper().readTree(Files.readString(root.resolve("gc-stdout")));
            String sha = preview.path("reportSha256").asText();
            var work = root.resolve("cli-quarantine");
            args = new ArrayList<>(List.of("apply"));
            args.addAll(base("local", db, audio));
            args.addAll(
                    List.of(
                            "--plan-file",
                            planned.toString(),
                            "--expected-sha256",
                            sha,
                            "--work-dir",
                            work.toString(),
                            "--report",
                            helper.report().toString()));
            assertEquals(0, cli(args));
            assertFalse(Files.exists(audio.resolve(old.getAudioRef())));
            assertTrue(Files.exists(work.resolve("objects").resolve(old.getAudioRef())));
            args.set(args.indexOf(sha), "0".repeat(64));
            args.set(args.indexOf("--report") + 1, helper.report().toString());
            assertEquals(2, cli(args));
            assertTrue(Files.readString(root.resolve("gc-stdout")).isBlank());
            assertTrue(
                    Files.readString(root.resolve("gc-stderr"))
                            .contains("trusted_plan_digest_mismatch"));
        }
    }

    private int cli(List<String> args) throws Exception {
        var command = new ArrayList<>(List.of("bash", "scripts/audio-gc.sh"));
        command.addAll(args);
        var builder = new ProcessBuilder(command);
        builder.environment().put("AGENT_AUDIO_GC_JAR", System.getenv("AGENT_GC_TEST_JAR"));
        var process =
                builder.redirectOutput(root.resolve("gc-stdout").toFile())
                        .redirectError(root.resolve("gc-stderr").toFile())
                        .start();
        if (!process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("GC CLI exceeded test deadline");
        }
        return process.exitValue();
    }
}
