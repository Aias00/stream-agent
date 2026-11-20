package org.streamagent.worker.engine;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.tools.SandboxExecutions;

import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;

class PiDiagnosticPersistenceTest {
    @TempDir Path root;
    final ObjectMapper json = new ObjectMapper();
    static final String EXECUTION = "550e8400-e29b-41d4-a716-446655440000";

    PiProtocolDiagnostics diagnostics() {
        return new PiProtocolDiagnostics(
                new ExecutionContext(
                        "run",
                        "session",
                        1,
                        "",
                        new ExecutionCancellation(),
                        System.nanoTime() + TimeUnit.SECONDS.toNanos(10),
                        () -> {}),
                1024,
                Set.of());
    }

    @Test
    void bridgeMetadataPersistsWithPhysicalIdentityAndNeverClaimsUpstreamStatus() throws Exception {
        var first = diagnostics();
        var isolated = diagnostics();
        first.record(json.readTree("{\"type\":\"streamagent_transport_status\",\"peer\":\"model_bridge\",\"status\":429,\"headers\":\"SECRET\",\"errorMessage\":\"SECRET\"}"));
        first.record(json.readTree("{\"type\":\"streamagent_transport_status\",\"peer\":\"model_bridge\",\"status\":\"503\"}"));
        first.persist(root, null, EXECUTION, "PROTOCOL", "engine_stream");
        String body = Files.readString(root.resolve(EXECUTION + "-terminal.json"));
        var record = json.readTree(body);
        assertEquals(429, record.path("bridgeHttpStatus").intValue());
        assertEquals("unknown", record.path("upstreamHttpStatus").asText());
        assertEquals("run", record.path("runId").asText());
        assertEquals(1, record.path("epoch").intValue());
        assertEquals(EXECUTION, record.path("executionId").asText());
        assertFalse(body.contains("SECRET"));
        String other = "550e8400-e29b-41d4-a716-446655440001";
        isolated.persist(root, null, other, "STARTUP", "engine_stream");
        assertTrue(json.readTree(root.resolve(other + "-terminal.json").toFile()).path("bridgeHttpStatus").isNull());
    }

    @Test
    void concurrentPhysicalCapturesDoNotShareBridgeStatus() throws Exception {
        try (var executor = Executors.newVirtualThreadPerTaskExecutor()) {
            var futures = new ArrayList<Future<?>>();
            // Existing capture policy admits four writers; excess capture is intentionally skipped.
            for (int i = 0; i < 4; i++) {
                final int status = 400 + i;
                futures.add(executor.submit(() -> {
                    try {
                        var diagnostic = diagnostics();
                        String execution = UUID.randomUUID().toString();
                        diagnostic.record(json.createObjectNode().put("type", "streamagent_transport_status")
                                .put("peer", "model_bridge").put("status", status));
                        diagnostic.persist(root, null, execution, "PROTOCOL", "engine_stream");
                        assertEquals(status, json.readTree(root.resolve(execution + "-terminal.json").toFile())
                                .path("bridgeHttpStatus").asInt());
                    } catch (Exception failure) { throw new RuntimeException(failure); }
                }));
            }
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "SUCCESS",
                "PROTOCOL",
                "STARTUP",
                "FAILURE",
                "DEADLINE",
                "CANCELLED",
                "FENCED"
            })
    void everyTerminalPathWritesBeforeRemovalAndDuplicateCannotOverwrite(String outcome)
            throws Exception {
        Path disposable = Files.createDirectory(root.resolve("disposable"));
        Path store = PiDiagnosticPersistence.root(disposable);
        var diagnostics = diagnostics();
        diagnostics.phase("wait_state");
        diagnostics.branch("state_write");
        diagnostics.persist(store, null, EXECUTION, outcome, "engine_stream");
        Path file = store.resolve(EXECUTION + "-terminal.json");
        assertTrue(Files.exists(file), "evidence must precede physical removal");
        byte[] first = Files.readAllBytes(file);
        Files.delete(disposable);
        assertEquals(outcome, json.readTree(file.toFile()).path("outcome").asText());
        diagnostics.persist(store, null, EXECUTION, "FAILURE", "stop");
        // A fresh instance simulates a later reaper/retry in another worker.
        diagnostics().persist(store, null, EXECUTION, "FAILURE", "stop");
        assertArrayEquals(first, Files.readAllBytes(file));
        assertEquals(
                PosixFilePermissions.fromString("rw-------"), Files.getPosixFilePermissions(file));
        assertEquals(
                PosixFilePermissions.fromString("rwx------"), Files.getPosixFilePermissions(store));
    }

    @Test
    void untrustedContentAndOversizedStderrAreDiscardedBeforePersistence() throws Exception {
        var diagnostic = diagnostics();
        String secret = "secret-token-PRIVATE-model-PR-payload";
        for (int i = 0; i < 1000; i++) {
            diagnostic.record(
                    json.readTree(
                            "{\"type\":\""
                                    + secret
                                    + "\",\"id\":\""
                                    + secret
                                    + "\",\"error\":\""
                                    + secret
                                    + "\"}"));
            diagnostic.stderr(4096);
        }
        Path store = root.resolve("evidence");
        diagnostic.persist(store, null, EXECUTION, "PROTOCOL", secret);
        Path file = store.resolve(EXECUTION + "-terminal.json");
        String body = Files.readString(file);
        var record = json.readTree(body);
        assertFalse(body.contains(secret));
        assertTrue(Files.size(file) < PiDiagnosticPersistence.MAX_BYTES);
        assertTrue(record.path("stderrTruncated").asBoolean());
        assertEquals(0, record.path("stderrRetainedBytes").asInt());
        assertEquals(16, record.path("history").size());
        assertTrue(record.path("historyTruncated").asBoolean());
        assertEquals("other", record.path("executorBranch").asText());
    }

    @Test
    void failedOrSlowCollectionDoesNotPreventCleanupAndReportsUnavailable() throws Exception {
        Path disposable = Files.createDirectory(root.resolve("disposable"));
        Path unsafe = root.resolve("unsafe");
        Files.writeString(unsafe, "do not follow or overwrite");
        var diagnostic = diagnostics();
        assertDoesNotThrow(
                () -> diagnostic.persist(unsafe, null, EXECUTION, "PROTOCOL", "engine_stream"));
        Files.delete(disposable);
        assertEquals("do not follow or overwrite", Files.readString(unsafe));
        assertTimeout(
                Duration.ofSeconds(1),
                () ->
                        assertEquals(
                                "collection_timeout",
                                PiDiagnosticPersistence.bounded(
                                        () -> {
                                            Thread.sleep(2000);
                                            return "incorrect";
                                        })));
        assertEquals(
                "collection_failed",
                PiDiagnosticPersistence.bounded(
                        () -> {
                            throw new java.io.IOException("PRIVATE");
                        }));
    }

    @Test
    void symlinkStorageIsRejectedAndRetentionIsBounded() throws Exception {
        Path outside = Files.createDirectory(root.resolve("outside"));
        Path link = Files.createSymbolicLink(root.resolve("link"), outside);
        assertEquals(
                "storage_unsafe",
                PiDiagnosticPersistence.bounded(
                        () ->
                                PiDiagnosticPersistence.write(
                                        link, EXECUTION + "-terminal", Map.of("safe", true))));
        Path store =
                Files.createDirectory(
                        root.resolve("store"),
                        PosixFilePermissions.asFileAttribute(
                                PosixFilePermissions.fromString("rwx------")));
        Path old = store.resolve(EXECUTION + "-cleanup.json");
        Files.writeString(old, "old");
        Files.setLastModifiedTime(
                old,
                java.nio.file.attribute.FileTime.fromMillis(
                        System.currentTimeMillis() - Duration.ofDays(8).toMillis()));
        assertEquals(
                "persisted",
                PiDiagnosticPersistence.bounded(
                        () ->
                                PiDiagnosticPersistence.write(
                                        store, EXECUTION + "-terminal", Map.of("safe", true))));
        assertFalse(Files.exists(old));
        assertEquals(
                "identity_invalid",
                PiDiagnosticPersistence.bounded(
                        () ->
                                PiDiagnosticPersistence.write(
                                        store, "../escape", Map.of("safe", true))));
    }

    @ParameterizedTest
    @ValueSource(strings = {"normal", "probe-fail", "mismatch", "storage-fail"})
    void reaperPersistsIdentityCheckedMetadataBeforeRemovalEvenWhenProbeFails(String fault)
            throws Exception {
        String container = "a".repeat(64);
        String hash = TextTerms.hash("daemon");
        Path working = Files.createDirectory(root.resolve("runs"));
        Path evidence = PiDiagnosticPersistence.root(working).resolve(EXECUTION + "-cleanup.json");
        if (fault.equals("storage-fail")) Files.writeString(evidence.getParent(), "preserve");
        Path marker = Files.writeString(root.resolve("container-present"), "present");
        Path cli = root.resolve("docker-fixture");
        Files.writeString(
                cli,
                """
                #!/bin/sh
                cd '%s' || exit 90
                case "$1" in
                  info) echo daemon ;;
                  inspect)
                    [ '%s' != probe-fail ] || exit 1
                    if [ '%s' = mismatch ]; then
                      echo '%s|wrong-execution|%s|137|true|false'
                    else
                      echo '%s|%s|%s|137|true|false'
                    fi ;;
                  container)
                    case "$2" in
                      inspect) [ -f container-present ] || exit 1
                        echo '%s|%s|%s' ;;
                      ls) [ ! -f container-present ] || echo '%s' ;;
                      *) exit 92 ;;
                    esac ;;
                  rm)
                    if [ '%s' != storage-fail ]; then [ -f '%s' ] || exit 91; fi
                    /bin/rm -f container-present ;;
                  *) exit 93 ;;
                esac
                """
                        .formatted(
                                root, fault, fault, container, hash, container, EXECUTION, hash,
                                container, EXECUTION, hash, container, fault, evidence));
        Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"));
        var execution =
                new SandboxExecutions.Execution(
                        EXECUTION,
                        EXECUTION,
                        "run",
                        "session",
                        1,
                        "owner",
                        "daemon",
                        "stream-agent-fixture",
                        container,
                        "CLEANUP_PENDING",
                        0);
        var journal =
                new SandboxExecutions(null, null) {
                    public List<Execution> engineReconcileCandidates(String backend, int limit) {
                        return List.of(execution);
                    }

                    public boolean claimCleanup(Execution value, String backend, String token) {
                        return true;
                    }

                    public boolean cleanupPreparedEngine(String id, String token) {
                        return false;
                    }

                    public Execution find(String id) {
                        return execution;
                    }

                    public void observed(String id, String token, String containerId) {}

                    public void cleanupConfirmed(String id, String token) {}

                    public void pending(String id, String token, String reason) {}
                };
        try (var lifecycle =
                new EngineContainerLifecycle(cli.toString(), "sha256:" + container, null, journal)
                        .withDiagnosticsRoot(working)) {
            lifecycle.recover();
            assertFalse(
                    Files.exists(marker),
                    "physical removal requires a previously persisted record");
            if (fault.equals("storage-fail")) {
                assertEquals("preserve", Files.readString(evidence.getParent()));
                return;
            }
            byte[] first = Files.readAllBytes(evidence);
            var record = json.readTree(first);
            assertEquals("pre_cleanup", record.path("phase").asText());
            assertEquals(
                    fault.equals("normal")
                            ? "identity_verified"
                            : fault.equals("mismatch") ? "identity_mismatch" : "collection_failed",
                    record.path("collection").asText());
            if (fault.equals("normal")) {
                assertEquals(137, record.path("containerExit").asInt());
                assertTrue(record.path("oomKilled").asBoolean());
            } else assertEquals("unavailable", record.path("oomKilled").asText());
            lifecycle.recover();
            assertArrayEquals(
                    first,
                    Files.readAllBytes(evidence),
                    "later absent observation cannot overwrite original evidence");
        }
    }
}
