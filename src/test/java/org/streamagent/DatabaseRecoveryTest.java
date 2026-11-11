package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;

import org.junit.jupiter.api.*;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.streamagent.infrastructure.output.AudioBlobs;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.infrastructure.recovery.DatabaseRecovery;
import org.streamagent.infrastructure.recovery.RecoveryState;
import org.streamagent.proto.ServerEvent;

import java.io.*;
import java.net.URI;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;
import java.util.zip.*;

@EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
@EnabledIfEnvironmentVariable(named = "RECOVERY_AGE_BIN", matches = ".+")
@EnabledIfEnvironmentVariable(named = "RECOVERY_MYSQL_BIN_DIR", matches = ".+")
class DatabaseRecoveryTest {
    @Test
    @org.junit.jupiter.api.parallel.ResourceLock("java.lang.System.properties")
    void referencedS3ExportCanFeedTheExistingEncryptedQuarantinedRecoveryWorkflow()
            throws Exception {
        String keyBefore = System.getProperty("aws.accessKeyId"),
                secretBefore = System.getProperty("aws.secretAccessKey");
        System.setProperty("aws.accessKeyId", "export-recovery-test");
        System.setProperty("aws.secretAccessKey", "export-recovery-test-secret");
        try (var f = new DurableStoreTest.Fixture(backend);
                var remote = new org.streamagent.infrastructure.output.S3WireServer()) {
            Path source = directory.resolve("upload-source");
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(
                                            binding,
                                            DurableStoreTest.command(1, "S3 backup export"))
                                    .runId(),
                            "worker",
                            300000);
            var event =
                    new AudioBlobs(source.toString())
                            .externalize(
                                    ServerEvent.newBuilder()
                                            .setType("audio.chunk")
                                            .setAudio(ByteString.copyFrom(new byte[] {4, 3, 2, 1}))
                                            .build());
            f.store.output(run, event);
            f.store.complete(run, "done");
            Path config = config(f.mysqlName),
                    storage =
                            privateFile(
                                    "storage.properties",
                                    "bucket=test-audio\nprefix=recovery/audio/\nendpoint="
                                            + remote.endpoint()
                                            + "\npathStyle=true\n"),
                    exported = directory.resolve("s3-export");
            org.streamagent.infrastructure.recovery.AudioTransfer.run(
                    "upload",
                    "--connection-file",
                    config.toString(),
                    "--storage-file",
                    storage.toString(),
                    "--writers-stopped",
                    "true",
                    "--audio-dir",
                    source.toString(),
                    "--report",
                    directory.resolve("upload.json").toString());
            org.streamagent.infrastructure.recovery.AudioTransfer.run(
                    "export",
                    "--connection-file",
                    config.toString(),
                    "--storage-file",
                    storage.toString(),
                    "--writers-stopped",
                    "true",
                    "--audio-dir",
                    exported.toString(),
                    "--report",
                    directory.resolve("export.json").toString());
            Path key = identity(), archive = directory.resolve("s3-export.age");
            var saved = backup(config, key, exported, archive);
            Path targetAudio = directory.resolve("restored-s3-audio");
            String target = target();
            var restored =
                    restore(
                            config,
                            key,
                            archive,
                            target,
                            targetAudio,
                            (String) saved.get("sha256"));
            assertEquals("verified_quarantined", restored.get("status"));
            assertArrayEquals(
                    new byte[] {4, 3, 2, 1},
                    new AudioBlobs(targetAudio.toString()).hydrate(event).getAudio().toByteArray());
            assertEquals(
                    1,
                    db(target)
                            .queryForObject(
                                    "SELECT quarantined FROM agent_recovery_state WHERE state_id=1",
                                    Integer.class));
            assertEquals(1, remote.objects.size());
            assertEquals("COMPLETED", f.store.run(run.id()).status());
        } finally {
            if (keyBefore == null) System.clearProperty("aws.accessKeyId");
            else System.setProperty("aws.accessKeyId", keyBefore);
            if (secretBefore == null) System.clearProperty("aws.secretAccessKey");
            else System.setProperty("aws.secretAccessKey", secretBefore);
        }
    }

    @TempDir Path directory;
    final List<String> restored = new ArrayList<>();
    final String age = System.getenv("RECOVERY_AGE_BIN"),
            mysql = System.getenv("RECOVERY_MYSQL_BIN_DIR"),
            backend = System.getenv("MYSQL_TEST_URL");

    Path privateFile(String name, String text) throws Exception {
        var file = directory.resolve(name);
        Files.createFile(
                file,
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------")));
        Files.writeString(file, text);
        return file;
    }

    Path config(String database) throws Exception {
        var uri = URI.create(backend.substring(5));
        return privateFile(
                "connection-" + UUID.randomUUID() + ".properties",
                "host="
                        + uri.getHost()
                        + "\nport="
                        + (uri.getPort() < 0 ? 3306 : uri.getPort())
                        + "\ndatabase="
                        + database
                        + "\nuser=root\npassword=test-password\nsslMode=DISABLED\n");
    }

    Path identity() throws Exception {
        var key = directory.resolve("key-" + UUID.randomUUID() + ".txt");
        var process =
                new ProcessBuilder(
                                Path.of(age).getParent().resolve("age-keygen").toString(),
                                "-o",
                                key.toString())
                        .redirectError(directory.resolve("keygen.log").toFile())
                        .start();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        return key;
    }

    String recipient(Path identity) throws Exception {
        var process =
                new ProcessBuilder(
                                Path.of(age).getParent().resolve("age-keygen").toString(),
                                "-y",
                                identity.toString())
                        .start();
        String result = new String(process.getInputStream().readAllBytes()).trim();
        assertTrue(process.waitFor(10, TimeUnit.SECONDS));
        assertEquals(0, process.exitValue());
        return result;
    }

    String hash(Path file) throws Exception {
        return HexFormat.of()
                .formatHex(MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(file)));
    }

    Map<String, Object> backup(Path config, Path key, Path audio, Path output) throws Exception {
        return DatabaseRecovery.run(
                "backup",
                "--connection-file",
                config.toString(),
                "--age-bin",
                age,
                "--mysql-bin-dir",
                mysql,
                "--recipient",
                recipient(key),
                "--writers-stopped",
                "true",
                "--audio-dir",
                audio.toString(),
                "--output",
                output.toString(),
                "--timeout-seconds",
                "30");
    }

    Map<String, Object> restore(
            Path config, Path key, Path archive, String target, Path audio, String sha)
            throws Exception {
        return DatabaseRecovery.run(
                "restore",
                "--connection-file",
                config.toString(),
                "--age-bin",
                age,
                "--mysql-bin-dir",
                mysql,
                "--identity-file",
                key.toString(),
                "--archive",
                archive.toString(),
                "--expected-sha256",
                sha,
                "--target-database",
                target,
                "--audio-target",
                audio.toString(),
                "--timeout-seconds",
                "30");
    }

    String target() {
        String name = "agent_restore_" + UUID.randomUUID().toString().replace("-", "");
        restored.add(name);
        return name;
    }

    JdbcTemplate db(String name) {
        int slash = backend.lastIndexOf('/');
        return new JdbcTemplate(
                new DriverManagerDataSource(
                        backend.substring(0, slash + 1) + name, "root", "test-password"));
    }

    boolean exists(String name) {
        return db("stream_agent")
                        .queryForObject(
                                "SELECT COUNT(*) FROM information_schema.schemata WHERE"
                                        + " schema_name=?",
                                Integer.class,
                                name)
                > 0;
    }

    @AfterEach
    void clean() {
        for (String name : restored)
            if (exists(name)) db("stream_agent").execute("DROP DATABASE `" + name + "`");
    }

    @Test
    void encryptedSnapshotRestoresAllRowsAudioAndPoliciesButQuarantinesEveryRuntimeCapability()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var projection =
                    new org.streamagent.infrastructure.output.ActiveProjection(
                            f.db,
                            f.store,
                            new org.streamagent.infrastructure.output.OutputMaintenanceSettings(),
                            new org.streamagent.infrastructure.output.ActiveProjectionSettings());
            projection.register("a".repeat(64));
            var s = new UserLoginsTest.Setup(f);
            var account = s.create("alice", false);
            var issued = s.login("alice");
            var identity = s.identity(issued);
            var invitations =
                    new org.streamagent.domain.security.AccountInvitations(
                            f.db,
                            f.store,
                            s.organization.base.governance,
                            s.organization.org,
                            s.logins,
                            s.organization.base.audit,
                            s.organization.base.json);
            invitations.create(
                    "team",
                    new org.streamagent.domain.security.AccountInvitations.Draft(
                            "pending", "Pending", Set.of("member")),
                    "test-admin");
            s.organization.organization("Team", true);
            var c = f.store.create("completed", identity);
            var b = s.organization.base.attach(c);
            var done =
                    f.store.claim(
                            f.store
                                    .accept(b, DurableStoreTest.command(1, "恢复🙂 ' \\ text"))
                                    .runId(),
                            "worker",
                            300000);
            Path audio = directory.resolve("source-audio");
            var blobs = new AudioBlobs(audio.toString());
            var event =
                    blobs.externalize(
                            ServerEvent.newBuilder()
                                    .setType("audio.chunk")
                                    .setGenerationId(done.id())
                                    .setAudio(ByteString.copyFrom(new byte[] {0, 1, 2, -1, 42, 3}))
                                    .build());
            f.store.output(done, event);
            f.store.complete(done, "completed 汉字🙂");
            var active = f.store.create("active", identity);
            var activeBinding = s.organization.base.attach(active);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(activeBinding, DurableStoreTest.command(1, "active"))
                                    .runId(),
                            "worker",
                            300000);
            f.store.step(run, "LLM", "RUNNING");
            new ToolLedger(f.db, f.store)
                    .start(run, 1, "external-call", "business_write", "{}", "schema", true);
            var queued = f.store.create("queued", identity);
            f.store.accept(
                    s.organization.base.attach(queued), DurableStoreTest.command(1, "queued"));
            var knowledge =
                    new org.streamagent.domain.context.KnowledgeService(
                            f.db, f.store, s.organization.base.json);
            knowledge.ingest(c.session_id(), "Private", "source", "private knowledge 汉字");
            f.db.update(
                    "INSERT INTO"
                        + " agent_tool_permit(call_id,permit_token,run_id,execution_epoch,tenant_key,tool_key,lease_until)"
                        + " VALUES(?,?,?,?,?,?,?)",
                    UUID.randomUUID().toString(),
                    UUID.randomUUID().toString(),
                    run.id(),
                    run.epoch(),
                    "t".repeat(64),
                    "k".repeat(64),
                    f.store.now() + 300000);
            var maintenance =
                    new org.streamagent.infrastructure.output.OutputMaintenance(
                            f.db,
                            f.store,
                            new org.streamagent.infrastructure.output.OutputMaintenanceSettings());
            assertNotNull(maintenance.claim("a".repeat(64), "projection"));
            assertNotNull(projection.claim("a".repeat(64)));
            f.db.update(
                    "INSERT INTO"
                        + " agent_oidc_logout_event(provider_key,jti_hash,subject_hash,sid_hash,issued_at,expires_at)"
                        + " VALUES(?,?,?,?,?,?)",
                    "a".repeat(64),
                    "b".repeat(64),
                    "c".repeat(64),
                    "d".repeat(64),
                    f.store.now(),
                    f.store.now() + 900000);
            Path config = config(f.mysqlName),
                    key = identity(),
                    archive = directory.resolve("snapshot.age");
            var before = f.db.queryForList("SELECT * FROM agent_session ORDER BY session_id");
            var result = backup(config, key, audio, archive);
            assertFalse(
                    new String(Files.readAllBytes(archive), java.nio.charset.StandardCharsets.UTF_8)
                            .contains("completed 汉字"));
            assertEquals(
                    PosixFilePermissions.fromString("rw-------"),
                    Files.getPosixFilePermissions(archive));
            String target = target();
            Path targetAudio = directory.resolve("restored-audio");
            var report =
                    restore(
                            config,
                            key,
                            archive,
                            target,
                            targetAudio,
                            (String) result.get("sha256"));
            assertEquals("verified_quarantined", report.get("status"));
            var restored = db(target);
            assertEquals(
                    before, f.db.queryForList("SELECT * FROM agent_session ORDER BY session_id"));
            assertEquals("RUNNING", f.store.run(run.id()).status());
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT quarantined FROM agent_recovery_state", Integer.class));
            assertEquals(
                    "COMPLETED",
                    restored.queryForObject(
                            "SELECT status FROM agent_run WHERE run_id=?",
                            String.class,
                            done.id()));
            assertEquals(
                    "completed 汉字🙂",
                    restored.queryForObject(
                            "SELECT output_text FROM agent_run WHERE run_id=?",
                            String.class,
                            done.id()));
            assertEquals(
                    2,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_run WHERE status='RECOVERY_REQUIRED'",
                            Integer.class));
            assertEquals(
                    "UNKNOWN",
                    restored.queryForObject(
                            "SELECT status FROM agent_tool_call WHERE run_id=?",
                            String.class,
                            run.id()));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE connection_lease_until<>0 OR"
                                    + " identity_expires_at<>-1 OR token_hash<>''",
                            Integer.class));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_token", Integer.class));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_session WHERE revoked=0",
                            Integer.class));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_tool_permit", Integer.class));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_output_maintenance", Integer.class));
            assertEquals(
                    16,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_output_maintenance", Integer.class));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_output_active", Integer.class));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_output_projection_scope", Integer.class));
            assertEquals(
                    3,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_output_active", Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_output_projection_scope", Integer.class));
            assertEquals(
                    f.db.queryForList("SELECT * FROM agent_oidc_logout_event"),
                    restored.queryForList("SELECT * FROM agent_oidc_logout_event"));
            assertEquals(
                    1,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_oidc_logout_lock", Integer.class));
            assertEquals(
                    1,
                    restored.queryForObject(
                            "SELECT quarantined FROM agent_recovery_state", Integer.class));
            assertThrows(
                    IllegalStateException.class,
                    () -> RecoveryState.requireReady(restored.getDataSource()));
            assertEquals(
                    List.of("Team", "team"),
                    restored.queryForList(
                            "SELECT tenant_id FROM agent_organization ORDER BY tenant_id",
                            String.class));
            assertEquals(
                    1,
                    restored.queryForObject("SELECT COUNT(*) FROM agent_document", Integer.class));
            assertEquals(
                    account.userId(),
                    restored.queryForObject(
                            "SELECT user_id FROM agent_user_account WHERE login_name='alice'",
                            String.class));
            assertArrayEquals(
                    new byte[] {0, 1, 2, -1, 42, 3},
                    new AudioBlobs(targetAudio.toString()).hydrate(event).getAudio().toByteArray());
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_user_account WHERE invitation_hash IS NOT"
                                    + " NULL",
                            Integer.class));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_user_account WHERE invitation_hash IS NOT"
                                    + " NULL",
                            Integer.class));
            assertThrows(
                    Exception.class,
                    () ->
                            restore(
                                    config,
                                    key,
                                    archive,
                                    target,
                                    directory.resolve("other-audio"),
                                    (String) result.get("sha256")));
            assertEquals(
                    "completed 汉字🙂",
                    restored.queryForObject(
                            "SELECT output_text FROM agent_run WHERE run_id=?",
                            String.class,
                            done.id()));
        }
    }

    @Test
    void encryptedSnapshotPreservesScimOwnershipAndTombstonesWhileRevokingOldLogins()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var provider = new OidcLoginTest.Provider();
                var setup = new OidcLoginTest.Setup(f, provider)) {
            var users = ScimUsersTest.service(f, setup);
            var deleted = users.create("team", ScimUsersTest.HEADERS, ScimUsersTest.draft(true));
            users.delete("team", ScimUsersTest.HEADERS, deleted.id(), deleted.revision());
            users.create("team", ScimUsersTest.HEADERS, ScimUsersTest.draft(true));
            setup.finish(provider.begin(setup.first, "team", null));
            f.db.update(
                    "UPDATE agent_tenant_policy SET"
                            + " scim_mutation_window=?,scim_mutation_attempts=17 WHERE"
                            + " tenant_id='team'",
                    f.store.now());
            var budget =
                    f.db.queryForMap(
                            "SELECT scim_mutation_window,scim_mutation_attempts FROM"
                                    + " agent_tenant_policy WHERE tenant_id='team'");
            var rows = f.db.queryForList("SELECT * FROM agent_scim_user ORDER BY resource_id");
            Path connection = config(f.mysqlName),
                    key = identity(),
                    archive = directory.resolve("scim.age");
            var snapshot = backup(connection, key, directory.resolve("no-audio"), archive);
            String target = target();
            restore(
                    connection,
                    key,
                    archive,
                    target,
                    directory.resolve("scim-audio"),
                    (String) snapshot.get("sha256"));
            var restored = db(target);
            assertEquals(
                    rows,
                    restored.queryForList("SELECT * FROM agent_scim_user ORDER BY resource_id"));
            assertEquals(
                    1,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_scim_user WHERE deleted=1 AND external_hash"
                                    + " IS NULL",
                            Integer.class));
            assertEquals(
                    budget,
                    restored.queryForMap(
                            "SELECT scim_mutation_window,scim_mutation_attempts FROM"
                                    + " agent_tenant_policy WHERE tenant_id='team'"));
            assertEquals(
                    0,
                    restored.queryForObject(
                            "SELECT COUNT(*) FROM agent_login_session WHERE revoked=0",
                            Integer.class));
            assertEquals(
                    1,
                    restored.queryForObject(
                            "SELECT quarantined FROM agent_recovery_state", Integer.class));
            assertThrows(
                    IllegalStateException.class,
                    () -> RecoveryState.requireReady(restored.getDataSource()));
        }
    }

    @Test
    void tamperTruncationWrongKeyUnsafeTargetAndExistingAudioFailBeforeCreatingADatabase()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Path config = config(f.mysqlName),
                    key = identity(),
                    archive = directory.resolve("snapshot.age");
            var result = backup(config, key, directory.resolve("no-audio"), archive);
            byte[] original = Files.readAllBytes(archive), bad = original.clone();
            bad[bad.length / 2] ^= 1;
            Path tampered = directory.resolve("tampered.age");
            Files.write(tampered, bad);
            String target = target();
            assertThrows(
                    Exception.class,
                    () ->
                            restore(
                                    config,
                                    key,
                                    tampered,
                                    target,
                                    directory.resolve("failed-audio"),
                                    (String) result.get("sha256")));
            assertFalse(exists(target));
            // Even a receipt recomputed by a test for a damaged encrypted file cannot bypass age
            // authentication.
            assertThrows(
                    Exception.class,
                    () ->
                            restore(
                                    config,
                                    key,
                                    tampered,
                                    target,
                                    directory.resolve("failed-audio"),
                                    hash(tampered)));
            assertFalse(exists(target));
            Path truncated = directory.resolve("truncated.age");
            Files.write(truncated, Arrays.copyOf(original, original.length - 9));
            assertThrows(
                    Exception.class,
                    () ->
                            restore(
                                    config,
                                    key,
                                    truncated,
                                    target,
                                    directory.resolve("failed-audio"),
                                    hash(truncated)));
            assertFalse(exists(target));
            Path wrong = identity();
            assertThrows(
                    Exception.class,
                    () ->
                            restore(
                                    config,
                                    wrong,
                                    archive,
                                    target,
                                    directory.resolve("failed-audio"),
                                    (String) result.get("sha256")));
            assertFalse(exists(target));
            assertThrows(
                    Exception.class,
                    () ->
                            restore(
                                    config,
                                    key,
                                    archive,
                                    f.mysqlName,
                                    directory.resolve("failed-audio"),
                                    (String) result.get("sha256")));
            Files.createDirectory(directory.resolve("existing"));
            assertThrows(
                    Exception.class,
                    () ->
                            restore(
                                    config,
                                    key,
                                    archive,
                                    target,
                                    directory.resolve("existing"),
                                    (String) result.get("sha256")));
            assertFalse(exists(target));
            assertThrows(
                    Exception.class,
                    () -> backup(config, key, directory.resolve("no-audio"), archive));
            assertArrayEquals(original, Files.readAllBytes(archive));
            try (var paths = Files.list(directory)) {
                assertTrue(
                        paths.noneMatch(
                                path ->
                                        path.getFileName()
                                                .toString()
                                                .startsWith(".agent-recovery-")));
            }
        }
    }

    @Test
    void authenticatedArchiveWithTraversalOrUnexpectedEntriesIsRejectedWithoutFilesystemEscape()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Path config = config(f.mysqlName), key = identity();
            String recipient = recipient(key);
            for (String entry :
                    List.of(
                            "../escaped",
                            "/tmp/escaped",
                            "audio/../../escaped",
                            "unexpected.txt")) {
                Path plain = directory.resolve("payload.zip");
                try (var zip = new ZipOutputStream(Files.newOutputStream(plain))) {
                    zip.putNextEntry(new ZipEntry(entry));
                    zip.write("bad".getBytes());
                    zip.closeEntry();
                }
                Path archive = directory.resolve("bad-" + UUID.randomUUID() + ".age");
                var process =
                        new ProcessBuilder(
                                        age,
                                        "--encrypt",
                                        "--recipient",
                                        recipient,
                                        "-o",
                                        archive.toString(),
                                        plain.toString())
                                .start();
                assertTrue(process.waitFor(10, TimeUnit.SECONDS));
                assertEquals(0, process.exitValue());
                String target = target();
                assertThrows(
                        Exception.class,
                        () ->
                                restore(
                                        config,
                                        key,
                                        archive,
                                        target,
                                        directory.resolve("failed-audio"),
                                        hash(archive)));
                assertFalse(exists(target));
                assertFalse(Files.exists(directory.resolve("escaped")));
            }
        }
    }

    @Test
    void missingOrCorruptReferencedAudioAndNonPrivateCredentialsNeverPublishABackup()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Path config = config(f.mysqlName),
                    key = identity(),
                    audio = directory.resolve("source-audio"),
                    archive = directory.resolve("snapshot.age");
            var blobs = new AudioBlobs(audio.toString());
            var c = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store.accept(c, DurableStoreTest.command(1, "audio")).runId(),
                            "worker",
                            300000);
            var event =
                    blobs.externalize(
                            ServerEvent.newBuilder()
                                    .setType("audio.chunk")
                                    .setGenerationId(run.id())
                                    .setAudio(ByteString.copyFrom(new byte[] {1, 2, 3, 4}))
                                    .build());
            f.store.output(run, event);
            Files.delete(audio.resolve(event.getAudioRef()));
            assertThrows(Exception.class, () -> backup(config, key, audio, archive));
            assertFalse(Files.exists(archive));
            Files.write(audio.resolve(event.getAudioRef()), new byte[] {9, 9, 9, 9});
            assertThrows(Exception.class, () -> backup(config, key, audio, archive));
            assertFalse(Files.exists(archive));
            Files.setPosixFilePermissions(config, PosixFilePermissions.fromString("rw-r--r--"));
            assertThrows(Exception.class, () -> backup(config, key, audio, archive));
            assertFalse(Files.exists(archive));
        }
    }

    @Test
    void quarantinedDatabaseCannotStartAWorkerOrAutomaticallyClaimAnAcceptedTask()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            String run =
                    f.store
                            .accept(binding, DurableStoreTest.command(1, "must stay queued"))
                            .runId();
            f.db.update(
                    "UPDATE agent_recovery_state SET"
                            + " quarantined=1,backup_id=?,recovery_id=?,restored_at=1",
                    UUID.randomUUID().toString(),
                    UUID.randomUUID().toString());
            int slash = backend.lastIndexOf('/');
            String url = backend.substring(0, slash + 1) + f.mysqlName;
            Path log = directory.resolve("startup.log");
            var builder =
                    new ProcessBuilder(
                                    Path.of(System.getProperty("java.home"), "bin", "java")
                                            .toString(),
                                    "-Xmx192m",
                                    "-cp",
                                    System.getProperty(
                                            "surefire.test.class.path",
                                            System.getProperty("java.class.path")),
                                    "org.streamagent.Application",
                                    "--agent.deployment.role=worker",
                                    "--server.port=0",
                                    "--agent.grpc.port=0",
                                    "--agent.worker.poll-ms=10",
                                    "--agent.models.mode=fake",
                                    "--agent.kafka.enabled=false",
                                    "--agent.redis.enabled=false",
                                    "--spring.datasource.url=" + url,
                                    "--spring.datasource.username=root")
                            .redirectErrorStream(true)
                            .redirectOutput(log.toFile());
            builder.environment().put("SPRING_DATASOURCE_PASSWORD", "test-password");
            var child = builder.start();
            try {
                assertTrue(child.waitFor(30, TimeUnit.SECONDS));
                assertNotEquals(0, child.exitValue());
                assertTrue(Files.readString(log).contains("database is quarantined"));
                assertEquals("CREATED", f.store.run(run).status());
            } finally {
                if (child.isAlive()) {
                    child.destroyForcibly();
                    assertTrue(child.waitFor(5, TimeUnit.SECONDS));
                }
            }
        }
    }

    @Test
    void readLocksHoldOneSnapshotUntilDumpAudioAndFingerprintsAreFinished() throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            f.db.update(
                    "INSERT INTO"
                        + " agent_organization(tenant_id,revision,name,managed,enabled,updated_at)"
                        + " VALUES('snapshot',1,'before',0,1,0)");
            Path config = config(f.mysqlName),
                    key = identity(),
                    archive = directory.resolve("locked.age"),
                    entered = directory.resolve("entered"),
                    release = directory.resolve("release"),
                    wrapper = Files.createDirectory(directory.resolve("native"));
            String script =
                    "#!/bin/sh\n: > "
                            + quote(entered.toString())
                            + "\nwhile [ ! -e "
                            + quote(release.toString())
                            + " ]; do sleep 0.05; done\nexec "
                            + quote(Path.of(mysql).resolve("mysqldump").toString())
                            + " \"$@\"\n";
            Files.writeString(wrapper.resolve("mysqldump"), script);
            Files.setPosixFilePermissions(
                    wrapper.resolve("mysqldump"), PosixFilePermissions.fromString("rwx------"));
            String recipient = recipient(key);
            var backup =
                    pool.submit(
                            () ->
                                    DatabaseRecovery.run(
                                            "backup",
                                            "--connection-file",
                                            config.toString(),
                                            "--age-bin",
                                            age,
                                            "--mysql-bin-dir",
                                            wrapper.toString(),
                                            "--recipient",
                                            recipient,
                                            "--writers-stopped",
                                            "true",
                                            "--audio-dir",
                                            directory.resolve("no-audio").toString(),
                                            "--output",
                                            archive.toString(),
                                            "--timeout-seconds",
                                            "30"));
            Future<Integer> write;
            try {
                long end = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
                while (!Files.exists(entered) && System.nanoTime() < end) Thread.sleep(10);
                assertTrue(Files.exists(entered));
                write =
                        pool.submit(
                                () ->
                                        f.db.update(
                                                "UPDATE agent_organization SET name='after' WHERE"
                                                        + " tenant_id='snapshot'"));
                assertThrows(TimeoutException.class, () -> write.get(150, TimeUnit.MILLISECONDS));
            } finally {
                Files.writeString(release, "");
            }
            var result = backup.get(30, TimeUnit.SECONDS);
            assertEquals(1, write.get(5, TimeUnit.SECONDS));
            assertEquals(
                    "after",
                    f.db.queryForObject(
                            "SELECT name FROM agent_organization WHERE tenant_id='snapshot'",
                            String.class));
            String target = target();
            restore(
                    config,
                    key,
                    archive,
                    target,
                    directory.resolve("locked-audio"),
                    (String) result.get("sha256"));
            assertEquals(
                    "before",
                    db(target)
                            .queryForObject(
                                    "SELECT name FROM agent_organization WHERE"
                                            + " tenant_id='snapshot'",
                                    String.class));
        }
    }

    static String quote(String value) {
        return "'" + value.replace("'", "'\"'\"'") + "'";
    }

    @Test
    void extraSchemaObjectsAndMissingExpectedTablesCannotBecomeAnApparentlyCompleteBackup()
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            Path config = config(f.mysqlName),
                    key = identity(),
                    archive = directory.resolve("incomplete.age");
            f.db.execute("CREATE TABLE agent_unmanaged_extension(id INT PRIMARY KEY)");
            assertThrows(
                    Exception.class,
                    () -> backup(config, key, directory.resolve("no-audio"), archive));
            assertFalse(Files.exists(archive));
            f.db.execute("DROP TABLE agent_unmanaged_extension");
            f.db.execute("RENAME TABLE agent_oidc_flow TO agent_hidden_flow");
            assertThrows(
                    Exception.class,
                    () -> backup(config, key, directory.resolve("no-audio"), archive));
            assertFalse(Files.exists(archive));
        }
    }

    @Test
    void nativeCommandDeadlinePublishesNothingAndReleasesAllSourceLocks() throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            Path config = config(f.mysqlName),
                    key = identity(),
                    archive = directory.resolve("timeout.age"),
                    wrapper = Files.createDirectory(directory.resolve("slow-native"));
            Files.writeString(wrapper.resolve("mysqldump"), "#!/bin/sh\nexec sleep 30\n");
            Files.setPosixFilePermissions(
                    wrapper.resolve("mysqldump"), PosixFilePermissions.fromString("rwx------"));
            long started = System.nanoTime();
            assertThrows(
                    Exception.class,
                    () ->
                            DatabaseRecovery.run(
                                    "backup",
                                    "--connection-file",
                                    config.toString(),
                                    "--age-bin",
                                    age,
                                    "--mysql-bin-dir",
                                    wrapper.toString(),
                                    "--recipient",
                                    recipient(key),
                                    "--writers-stopped",
                                    "true",
                                    "--audio-dir",
                                    directory.resolve("no-audio").toString(),
                                    "--output",
                                    archive.toString(),
                                    "--timeout-seconds",
                                    "1"));
            assertTrue(System.nanoTime() - started < TimeUnit.SECONDS.toNanos(10));
            assertFalse(Files.exists(archive));
            assertEquals(
                    1,
                    pool.submit(
                                    () ->
                                            f.db.update(
                                                    "UPDATE agent_recovery_state SET restored_at=0"
                                                            + " WHERE state_id=1"))
                            .get(3, TimeUnit.SECONDS));
            try (var paths = Files.list(directory)) {
                assertTrue(
                        paths.noneMatch(
                                path ->
                                        path.getFileName()
                                                .toString()
                                                .startsWith(".agent-recovery-")));
            }
        }
    }
}
