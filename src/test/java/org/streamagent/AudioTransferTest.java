package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.google.protobuf.ByteString;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.api.parallel.ResourceLock;
import org.streamagent.infrastructure.output.AudioBlobs;
import org.streamagent.infrastructure.output.S3WireServer;
import org.streamagent.infrastructure.recovery.AudioTransfer;
import org.streamagent.proto.ServerEvent;

import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.*;
import java.util.concurrent.*;

@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
@ResourceLock("java.lang.System.properties")
class AudioTransferTest {
    @TempDir Path root;
    private String oldKey, oldSecret;

    @BeforeEach
    void credentials() {
        oldKey = System.getProperty("aws.accessKeyId");
        oldSecret = System.getProperty("aws.secretAccessKey");
        System.setProperty("aws.accessKeyId", "transfer-test-key");
        System.setProperty("aws.secretAccessKey", "transfer-test-secret");
    }

    @AfterEach
    void restore() {
        property("aws.accessKeyId", oldKey);
        property("aws.secretAccessKey", oldSecret);
    }

    private static void property(String key, String value) {
        if (value == null) System.clearProperty(key);
        else System.setProperty(key, value);
    }

    Path privateFile(String value) throws Exception {
        Path p = root.resolve(UUID.randomUUID() + ".properties");
        Files.createFile(
                p,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(p, value);
        return p;
    }

    Path database(DurableStoreTest.Fixture f) throws Exception {
        var uri = URI.create(System.getenv("MYSQL_TEST_URL").substring(5));
        return privateFile(
                "host="
                        + uri.getHost()
                        + "\nport="
                        + uri.getPort()
                        + "\ndatabase="
                        + f.mysqlName
                        + "\nuser=root\npassword=test-password\nsslMode=DISABLED\n");
    }

    Path storage(S3WireServer server) throws Exception {
        return privateFile(
                "bucket=test-audio\nprefix=migration/audio/\nendpoint="
                        + server.endpoint()
                        + "\npathStyle=true\n");
    }

    Path report() {
        return root.resolve(UUID.randomUUID() + ".json");
    }

    Map<String, Object> transfer(
            String command, Path db, Path storage, Path audio, Path report, String... extra)
            throws Exception {
        var args =
                new ArrayList<>(
                        List.of(
                                command,
                                "--connection-file",
                                db.toString(),
                                "--storage-file",
                                storage.toString(),
                                "--writers-stopped",
                                "true",
                                "--audio-dir",
                                audio.toString(),
                                "--report",
                                report.toString()));
        args.addAll(List.of(extra));
        return AudioTransfer.run(args.toArray(String[]::new));
    }

    ServerEvent seed(DurableStoreTest.Fixture f, Path source) throws Exception {
        var binding = DurableStoreTest.bind(f.store);
        var run =
                f.store.claim(
                        f.store
                                .accept(binding, DurableStoreTest.command(1, "audio transfer"))
                                .runId(),
                        "worker",
                        300000);
        var event =
                new AudioBlobs(source.toString())
                        .externalize(
                                ServerEvent.newBuilder()
                                        .setType("audio.chunk")
                                        .setAudio(ByteString.copyFrom(new byte[] {0, 1, 2, -1}))
                                        .build());
        f.store.output(run, event);
        f.store.output(run, event);
        f.store.complete(run, "done");
        return event;
    }

    @Test
    void planUploadRetryAndExportPreserveDatabaseAndSourceButExportOnlyReferencedObjects()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path source = root.resolve("source");
            var event = seed(f, source);
            var extra =
                    new AudioBlobs(source.toString())
                            .externalize(
                                    ServerEvent.newBuilder()
                                            .setAudio(ByteString.copyFrom(new byte[] {8, 9}))
                                            .build());
            var db = database(f);
            var storage = storage(server);
            var before = f.db.queryForList("SELECT * FROM agent_session");
            var plan = transfer("plan-upload", db, storage, source, report());
            assertEquals("planned", plan.get("status"));
            assertEquals(2, plan.get("objects"));
            assertTrue(server.paths.isEmpty());
            var receipt = report();
            var result = transfer("upload", db, storage, source, receipt);
            assertEquals("verified", result.get("status"));
            assertEquals(2, server.objects.size());
            assertEquals(
                    PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(receipt));
            var json = new ObjectMapper().readTree(Files.readString(receipt));
            assertEquals(1, json.path("referencedObjects").asInt());
            assertEquals(6, json.path("bytes").asLong());
            assertEquals(2, json.path("files").size());
            assertFalse(Files.readString(receipt).contains("transfer-test-secret"));
            transfer("upload", db, storage, source, report());
            assertEquals(2, server.objects.size());
            assertArrayEquals(
                    new byte[] {8, 9},
                    new AudioBlobs(source.toString()).hydrate(extra).getAudio().toByteArray());
            Path destination = root.resolve("export");
            transfer("export", db, storage, destination, report());
            assertArrayEquals(
                    new byte[] {0, 1, 2, -1},
                    new AudioBlobs(destination.toString()).hydrate(event).getAudio().toByteArray());
            assertFalse(Files.exists(destination.resolve(extra.getAudioRef())));
            assertEquals(before, f.db.queryForList("SELECT * FROM agent_session"));
        }
    }

    @Test
    void missingCorruptUnexpectedAndSymlinkedSourceFilesFailBeforeAnyUpload() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path source = root.resolve("source");
            var event = seed(f, source);
            var db = database(f);
            var storage = storage(server);
            Path file = source.resolve(event.getAudioRef());
            Files.write(file, new byte[] {9, 9, 9, 9});
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, report()));
            Files.delete(file);
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, report()));
            Path outside = privateFile("not audio");
            Files.createSymbolicLink(file, outside);
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, report()));
            Files.delete(file);
            new AudioBlobs(source.toString())
                    .externalize(
                            ServerEvent.newBuilder()
                                    .setAudio(ByteString.copyFrom(new byte[] {0, 1, 2, -1}))
                                    .build());
            Files.writeString(source.resolve("unexpected.txt"), "invalid");
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, report()));
            assertTrue(server.paths.isEmpty());
        }
    }

    @Test
    void limitsPrivateFilesAndExistingDestinationsCannotBeBypassed() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path source = root.resolve("source");
            seed(f, source);
            var db = database(f);
            var storage = storage(server);
            assertThrows(
                    Exception.class,
                    () -> transfer("upload", db, storage, source, report(), "--max-bytes", "3"));
            var existing = privateFile("keep");
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, existing));
            assertEquals("keep", Files.readString(existing));
            assertThrows(Exception.class, () -> transfer("export", db, storage, source, report()));
            Files.setPosixFilePermissions(storage, PosixFilePermissions.fromString("rw-r--r--"));
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, report()));
            assertTrue(server.paths.isEmpty());
            assertThrows(
                    Exception.class,
                    () -> AudioTransfer.run("upload", "--writers-stopped", "false"));
            assertThrows(
                    Exception.class,
                    () ->
                            AudioTransfer.run(
                                    "upload",
                                    "--writers-stopped",
                                    "true",
                                    "--writers-stopped",
                                    "true"));
        }
    }

    @Test
    void remoteFailureOrCorruptExistingObjectNeverGetsAVerifiedReceiptAndRetryIsSafe()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path source = root.resolve("source");
            var event = seed(f, source);
            var db = database(f);
            var storage = storage(server);
            var receipt = report();
            server.putStatus.set(403);
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, receipt));
            assertFalse(Files.exists(receipt));
            assertArrayEquals(
                    new byte[] {0, 1, 2, -1},
                    new AudioBlobs(source.toString()).hydrate(event).getAudio().toByteArray());
            server.putStatus.set(0);
            server.objects.put(
                    "/test-audio/migration/audio/" + event.getAudioRef(), new byte[] {9, 9, 9, 9});
            assertThrows(Exception.class, () -> transfer("upload", db, storage, source, receipt));
            assertFalse(Files.exists(receipt));
            assertArrayEquals(new byte[] {9, 9, 9, 9}, server.objects.values().iterator().next());
            server.objects.clear();
            assertEquals(
                    "verified", transfer("upload", db, storage, source, receipt).get("status"));
        }
    }

    @Test
    void missingExportObjectLeavesAnUncertifiedDirectoryAndDoesNotChangeDatabase()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path source = root.resolve("source");
            seed(f, source);
            var db = database(f);
            var storage = storage(server);
            var target = root.resolve("partial");
            var receipt = report();
            var before = f.db.queryForList("SELECT * FROM agent_session");
            assertThrows(Exception.class, () -> transfer("export", db, storage, target, receipt));
            assertTrue(Files.isDirectory(target));
            assertFalse(Files.exists(receipt));
            assertEquals(before, f.db.queryForList("SELECT * FROM agent_session"));
            assertThrows(Exception.class, () -> transfer("export", db, storage, target, report()));
        }
    }

    @Test
    void tableReadLocksProtectTheReferenceSnapshotUntilTransferAndReceiptFinish() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Path source = root.resolve("source");
            seed(f, source);
            var db = database(f);
            var storage = storage(server);
            server.entered = new CountDownLatch(1);
            server.release = new CountDownLatch(1);
            var copying = pool.submit(() -> transfer("upload", db, storage, source, report()));
            assertTrue(server.entered.await(5, TimeUnit.SECONDS));
            try {
                var writer =
                        pool.submit(
                                () ->
                                        f.db.update(
                                                "UPDATE agent_session SET"
                                                        + " created_at=created_at+1"));
                Thread.sleep(100);
                assertFalse(writer.isDone());
                server.release.countDown();
                assertEquals("verified", copying.get(10, TimeUnit.SECONDS).get("status"));
                assertEquals(1, writer.get(5, TimeUnit.SECONDS));
            } finally {
                server.release.countDown();
            }
        }
    }

    @Test
    void inconsistentAudioMetadataAndCorruptEventIdentityAreRejectedBeforeUploading()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path source = root.resolve("source");
            seed(f, source);
            var db = database(f);
            var storage = storage(server);
            var rows =
                    f.db.queryForList(
                            "SELECT event_id,event_payload FROM agent_event ORDER BY server_seq");
            for (var row : rows) {
                byte[] bytes = (byte[]) row.get("event_payload");
                var event = ServerEvent.parseFrom(bytes);
                if (!event.getType().equals("audio.chunk")) continue;
                f.db.update(
                        "UPDATE agent_event SET event_payload=? WHERE event_id=?",
                        event.toBuilder().setAudioLength(3).build().toByteArray(),
                        row.get("event_id"));
                assertEquals(
                        "conflicting_audio_reference",
                        assertThrows(
                                        Exception.class,
                                        () -> transfer("upload", db, storage, source, report()))
                                .getMessage());
                f.db.update(
                        "UPDATE agent_event SET event_payload=? WHERE event_id=?",
                        event.toBuilder().setServerSeq(999).build().toByteArray(),
                        row.get("event_id"));
                assertEquals(
                        "output_payload_mismatch",
                        assertThrows(
                                        Exception.class,
                                        () -> transfer("upload", db, storage, source, report()))
                                .getMessage());
                f.db.update(
                        "UPDATE agent_event SET event_payload=? WHERE event_id=?",
                        bytes,
                        row.get("event_id"));
                break;
            }
            assertTrue(server.paths.isEmpty());
        }
    }

    @Test
    void expirationAfterAnInFlightObjectWriteDoesNotCertifyAnIncompleteTransfer() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Path source = root.resolve("source");
            seed(f, source);
            var db = database(f);
            var storage = storage(server);
            var receipt = report();
            Files.writeString(
                    storage,
                    "callTimeoutMs=6000\nattemptTimeoutMs=5000\n",
                    StandardOpenOption.APPEND);
            server.entered = new CountDownLatch(1);
            server.release = new CountDownLatch(1);
            var delayed =
                    pool.submit(
                            () -> {
                                try {
                                    assertTrue(server.entered.await(5, TimeUnit.SECONDS));
                                    Thread.sleep(3200);
                                } finally {
                                    server.release.countDown();
                                }
                                return null;
                            });
            try {
                assertEquals(
                        "transfer_deadline",
                        assertThrows(
                                        Exception.class,
                                        () ->
                                                transfer(
                                                        "upload",
                                                        db,
                                                        storage,
                                                        source,
                                                        receipt,
                                                        "--timeout-seconds",
                                                        "3"))
                                .getMessage());
                assertFalse(Files.exists(receipt));
                assertEquals(1, server.objects.size());
            } finally {
                server.release.countDown();
            }
            delayed.get(5, TimeUnit.SECONDS);
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "AGENT_TRANSFER_TEST_JAR", matches = ".+")
    void packagedCliUploadsExportsAndEmitsOnlyAMachineReceiptOrSanitizedFailure() throws Exception {
        try (var f = new DurableStoreTest.Fixture(System.getenv("MYSQL_TEST_URL"));
                var server = new S3WireServer()) {
            Path source = root.resolve("source");
            var event = seed(f, source);
            var db = database(f);
            var storage = storage(server);
            var uploaded = report();
            var success = cli("upload", db, storage, source, uploaded);
            assertEquals(0, success.exitValue());
            assertEquals(
                    "verified",
                    new ObjectMapper()
                            .readTree(Files.readString(root.resolve("cli-stdout")))
                            .path("status")
                            .asText());
            Path target = root.resolve("cli-export");
            assertEquals(0, cli("export", db, storage, target, report()).exitValue());
            assertArrayEquals(
                    new byte[] {0, 1, 2, -1},
                    new AudioBlobs(target.toString()).hydrate(event).getAudio().toByteArray());
            server.putStatus.set(403);
            Path failed = report();
            assertEquals(2, cli("upload", db, storage, source, failed).exitValue());
            assertFalse(Files.exists(failed));
            assertTrue(Files.readString(root.resolve("cli-stdout")).isBlank());
            String error = Files.readString(root.resolve("cli-stderr"));
            assertTrue(error.contains("audio_transfer_failed: operation_failed"));
            assertFalse(error.contains("fixture sensitive remote body"));
            assertFalse(error.contains("transfer-test-secret"));
        }
    }

    private Process cli(String command, Path db, Path storage, Path audio, Path report)
            throws Exception {
        var builder =
                new ProcessBuilder(
                        "bash",
                        "scripts/audio-transfer.sh",
                        command,
                        "--connection-file",
                        db.toString(),
                        "--storage-file",
                        storage.toString(),
                        "--writers-stopped",
                        "true",
                        "--audio-dir",
                        audio.toString(),
                        "--report",
                        report.toString());
        builder.environment()
                .put("AGENT_AUDIO_TRANSFER_JAR", System.getenv("AGENT_TRANSFER_TEST_JAR"));
        builder.environment().put("AWS_ACCESS_KEY_ID", "transfer-test-key");
        builder.environment().put("AWS_SECRET_ACCESS_KEY", "transfer-test-secret");
        var process =
                builder.redirectOutput(root.resolve("cli-stdout").toFile())
                        .redirectError(root.resolve("cli-stderr").toFile())
                        .start();
        if (!process.waitFor(30, TimeUnit.SECONDS)) {
            process.destroyForcibly();
            fail("packaged audio transfer exceeded deadline");
        }
        return process;
    }
}
