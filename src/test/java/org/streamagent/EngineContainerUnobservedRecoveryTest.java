package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.engine.EngineContainerLifecycle;
import org.streamagent.worker.tools.DockerSandbox;
import org.streamagent.worker.tools.SandboxSettings;

import java.io.IOException;
import java.nio.file.*;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.UUID;
import java.util.concurrent.*;

/**
 * Real journal transactions and a deterministic Docker CLI double; no Docker environment needed.
 */
class EngineContainerUnobservedRecoveryTest {
    private static final String IMAGE = "sha256:" + "a".repeat(64);
    @TempDir Path root;

    private Path cli(String fault) throws IOException {
        Files.writeString(root.resolve("fault"), fault);
        Path cli = root.resolve("docker-fixture");
        Files.writeString(
                cli,
                """
                #!/bin/sh
                cd -- '%s' || exit 91
                printf '%%s\n' "$*" >> calls
                fault=$(cat fault)
                case "$1" in
                  info)
                    if [ "$fault" = unavailable ]; then exit 1; fi
                    if [ "$fault" = changed ] || [ -f switched ]; then
                      printf 'daemon-two\n'
                    else
                      printf 'daemon-one\n'
                    fi ;;
                  container)
                    case "$2" in
                      inspect) exit 1 ;;
                      ls)
                        if [ "$fault" = lookup-failed ]; then exit 1; fi
                        if [ "$fault" = switch-after-lookup ]; then touch switched; fi
                        if [ "$fault" = nonempty ]; then printf '%%064d\n' 1; fi
                        if [ "$fault" = malformed ]; then printf ' \n'; fi ;;
                      *) exit 92 ;;
                    esac ;;
                  create) exit 125 ;;
                  *) exit 93 ;;
                esac
                """
                        .formatted(root.toString().replace("'", "'\\''")));
        Files.setPosixFilePermissions(cli, PosixFilePermissions.fromString("rwx------"));
        return cli;
    }

    private static DurableStore.Run run(DurableStoreTest.Fixture f) {
        var binding = DurableStoreTest.bind(f.store);
        return f.store.claim(
                f.store.accept(binding, DurableStoreTest.command(1, "engine-recovery")).runId(),
                "engine-owner",
                60000);
    }

    private static SandboxExecutions.Execution begin(
            SandboxExecutions journal, DurableStore.Run run) {
        return journal.beginEngine(
                run, "daemon-one", System.nanoTime() + TimeUnit.SECONDS.toNanos(60));
    }

    private static SandboxExecutions.Execution legacy(
            DurableStoreTest.Fixture f, SandboxExecutions journal, DurableStore.Run run) {
        var execution = begin(journal, run);
        f.db.update(
                "UPDATE agent_sandbox_execution SET engine_create_state='UNKNOWN' WHERE"
                        + " execution_id=?",
                execution.id());
        journal.requestEngineCleanup(execution.id());
        f.db.update(
                "UPDATE agent_sandbox_execution SET cleanup_error='unobserved' WHERE"
                        + " execution_id=?",
                execution.id());
        return journal.find(execution.id());
    }

    private DockerSandbox sandbox(Path cli, SandboxExecutions journal) {
        return new DockerSandbox(
                new SandboxSettings(true, cli.toString(), IMAGE, "", 3000, 8192, 1),
                ignored -> {},
                journal,
                () -> "daemon-one");
    }

    private static SandboxExecutions.EngineCreatorFence fence(
            SandboxExecutions.Execution execution) {
        return new SandboxExecutions.EngineCreatorFence(
                execution,
                "test-operator",
                "fixture creator joined; no in-flight daemon create request; receipt test-1");
    }

    @Test
    void legacyAbsenceRequiresExplicitCreatorEvidenceAndAuditsTheProof() throws Exception {
        Path cli = cli("ok");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal = new SandboxExecutions(f.db, f.store);
            var execution = legacy(f, journal, run);
            f.store.fail(run, "fixture failure");
            var sandbox = sandbox(cli, journal);
            assertFalse(
                    sandbox.reconcile(execution),
                    "periodic recovery cannot invent creator evidence");
            assertEquals("CLEANUP_PENDING", journal.find(execution.id()).status());
            f.db.update(
                    "UPDATE agent_sandbox_execution SET next_cleanup_at=0 WHERE execution_id=?",
                    execution.id());
            assertTrue(sandbox.reconcileUnobservedEngine(fence(execution)));
            var row =
                    f.db.queryForMap(
                            "SELECT * FROM agent_sandbox_execution WHERE execution_id=?",
                            execution.id());
            assertEquals("CLEANED", row.get("status"));
            assertEquals("", row.get("container_id"), "never invent a container receipt");
            assertEquals("UNKNOWN", row.get("engine_create_state"));
            assertEquals(
                    "unobserved",
                    row.get("cleanup_error"),
                    "retain original uncertainty as history");
            assertEquals("test-operator", row.get("cleanup_actor"));
            assertTrue(row.get("cleanup_reason").toString().contains("receipt test-1"));
            String calls = Files.readString(root.resolve("calls"));
            assertTrue(
                    calls.contains(
                            "container ls --all --filter label=stream-agent.execution="
                                    + execution.id()
                                    + " --no-trunc --format {{.ID}}"));
            assertFalse(calls.contains("rm "));
            assertFalse(
                    sandbox.reconcileUnobservedEngine(fence(execution)),
                    "completed proof is idempotent");
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "lookup-failed",
                "nonempty",
                "malformed",
                "changed",
                "unavailable",
                "switch-after-lookup"
            })
    void failedOrNonemptyLookupAndDaemonChangesNeverProveAbsence(String fault) throws Exception {
        Path cli = cli(fault);
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal = new SandboxExecutions(f.db, f.store);
            var execution = legacy(f, journal, run);
            f.store.fail(run, "fixture failure");
            assertFalse(sandbox(cli, journal).reconcileUnobservedEngine(fence(execution)));
            var row =
                    f.db.queryForMap(
                            "SELECT * FROM agent_sandbox_execution WHERE execution_id=?",
                            execution.id());
            assertEquals("CLEANUP_PENDING", row.get("status"));
            assertEquals("", row.get("cleanup_actor"));
            assertTrue(((Number) row.get("next_cleanup_at")).longValue() > f.store.now());
            assertFalse(Files.readString(root.resolve("calls")).contains("rm "));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"live", "expired", "missing", "wrong-owner", "wrong-session"})
    void unfencedOrUnverifiableOwnerCannotBeReconciled(String owner) throws Exception {
        Path cli = cli("ok");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal = new SandboxExecutions(f.db, f.store);
            var execution = legacy(f, journal, run);
            if (owner.equals("expired"))
                f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
            if (owner.equals("missing")) {
                String missingRun = UUID.randomUUID().toString();
                f.db.update(
                        "UPDATE agent_sandbox_execution SET run_id=?,engine_key=? WHERE"
                                + " execution_id=?",
                        missingRun,
                        missingRun + ":" + run.epoch(),
                        execution.id());
                execution = journal.find(execution.id());
            }
            if (owner.equals("wrong-owner"))
                f.db.update(
                        "UPDATE agent_run SET status='FAILED',owner_id='other' WHERE run_id=?",
                        run.id());
            if (owner.equals("wrong-session")) {
                var other = DurableStoreTest.bind(f.store);
                f.db.update(
                        "UPDATE agent_run SET status='FAILED',session_id=? WHERE run_id=?",
                        other.sessionId(),
                        run.id());
            }
            assertFalse(sandbox(cli, journal).reconcileUnobservedEngine(fence(execution)));
            assertEquals("CLEANUP_PENDING", journal.find(execution.id()).status());
            assertFalse(Files.exists(root.resolve("calls")), "fence check precedes all Docker I/O");
        }
    }

    @Test
    void blankEvidenceAndStaleSnapshotAreRejected() throws Exception {
        Path cli = cli("ok");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal = new SandboxExecutions(f.db, f.store);
            var execution = legacy(f, journal, run);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new SandboxExecutions.EngineCreatorFence(execution, "operator", ""));
            f.store.fail(run, "fixture failure");
            f.db.update(
                    "UPDATE agent_sandbox_execution SET owner_id='other' WHERE execution_id=?",
                    execution.id());
            assertFalse(sandbox(cli, journal).reconcileUnobservedEngine(fence(execution)));
            assertFalse(Files.exists(root.resolve("calls")));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"claim-expired", "claim-replaced", "creator-active", "observed"})
    void confirmationRechecksOwnershipAndClaimAfterPhysicalLookup(String race) throws Exception {
        Path cli = cli("ok");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal =
                    new SandboxExecutions(f.db, f.store) {
                        @Override
                        public boolean confirmEngineAbsent(EngineCreatorFence fence, String token) {
                            switch (race) {
                                case "claim-expired" ->
                                        f.db.update(
                                                "UPDATE agent_sandbox_execution SET"
                                                    + " cleanup_lease_until=0 WHERE execution_id=?",
                                                fence.execution().id());
                                case "claim-replaced" ->
                                        f.db.update(
                                                "UPDATE agent_sandbox_execution SET cleanup_token=?"
                                                        + " WHERE execution_id=?",
                                                UUID.randomUUID().toString(),
                                                fence.execution().id());
                                case "creator-active" ->
                                        f.db.update(
                                                "UPDATE agent_run SET status='RUNNING' WHERE"
                                                        + " run_id=?",
                                                run.id());
                                case "observed" ->
                                        observed(fence.execution().id(), token, "a".repeat(64));
                            }
                            return super.confirmEngineAbsent(fence, token);
                        }
                    };
            var execution = legacy(f, journal, run);
            f.store.fail(run, "fixture failure");
            assertFalse(sandbox(cli, journal).reconcileUnobservedEngine(fence(execution)));
            assertEquals("CLEANUP_PENDING", journal.find(execution.id()).status());
        }
    }

    @Test
    void validationFailureAfterRegistrationNeverIssuesCreateAndClosesPreparedJournal()
            throws Exception {
        Path cli = cli("ok");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal =
                    new SandboxExecutions(f.db, f.store) {
                        @Override
                        public Execution beginEngine(
                                DurableStore.Run owner, String backend, long deadline) {
                            var execution = super.beginEngine(owner, backend, deadline);
                            try {
                                Files.writeString(root.resolve("fault"), "changed");
                            } catch (IOException failure) {
                                throw new java.io.UncheckedIOException(failure);
                            }
                            return execution;
                        }
                    };
            try (var lifecycle =
                    new EngineContainerLifecycle(cli.toString(), IMAGE, f.store, journal)) {
                assertThrows(
                        IOException.class,
                        () ->
                                lifecycle.start(
                                        run, System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));
            }
            assertEquals(
                    "CLEANED",
                    f.db.queryForObject(
                            "SELECT status FROM agent_sandbox_execution", String.class));
            assertEquals(
                    "PREPARED",
                    f.db.queryForObject(
                            "SELECT engine_create_state FROM agent_sandbox_execution",
                            String.class));
            assertFalse(Files.readString(root.resolve("calls")).contains("create "));
        }
    }

    @Test
    void terminalRunDoesNotAllowConfirmationWhileLocalCreatorIsStillActive() throws Exception {
        Path cli = cli("ok");
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        try (var f = new DurableStoreTest.Fixture("h2");
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = run(f);
            var journal =
                    new SandboxExecutions(f.db, f.store) {
                        @Override
                        public void requestEngineCreate(DurableStore.Run owner, String id) {
                            super.requestEngineCreate(owner, id);
                            entered.countDown();
                            try {
                                if (!release.await(5, TimeUnit.SECONDS))
                                    throw new AssertionError("creator gate timed out");
                            } catch (InterruptedException interrupted) {
                                Thread.currentThread().interrupt();
                                throw new CancellationException();
                            }
                        }
                    };
            try (var lifecycle =
                    new EngineContainerLifecycle(cli.toString(), IMAGE, f.store, journal)) {
                var start =
                        threads.submit(
                                () ->
                                        assertThrows(
                                                IOException.class,
                                                () ->
                                                        lifecycle.start(
                                                                run,
                                                                System.nanoTime()
                                                                        + TimeUnit.SECONDS.toNanos(
                                                                                60))));
                try {
                    assertTrue(entered.await(5, TimeUnit.SECONDS));
                    String id =
                            f.db.queryForObject(
                                    "SELECT execution_id FROM agent_sandbox_execution",
                                    String.class);
                    f.store.fail(run, "fixture failure");
                    journal.requestEngineCleanup(id);
                    assertFalse(lifecycle.recoverUnobserved(fence(journal.find(id))));
                    assertFalse(Files.readString(root.resolve("calls")).contains("container ls"));
                } finally {
                    release.countDown();
                }
                start.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void abandonedPreparedAttemptCanBeFencedWithoutInferringPhysicalAbsence() throws Exception {
        Path cli = cli("unavailable");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal = new SandboxExecutions(f.db, f.store);
            var execution = begin(journal, run);
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
            assertTrue(sandbox(cli, journal).reconcile(execution));
            assertEquals("CLEANED", journal.find(execution.id()).status());
            assertThrows(
                    CancellationException.class,
                    () -> journal.requestEngineCreate(run, execution.id()));
            assertFalse(Files.exists(root.resolve("calls")));
        }
    }

    @Test
    void failedCreateExitDoesNotProveAbsence() throws Exception {
        Path cli = cli("ok");
        try (var f = new DurableStoreTest.Fixture("h2")) {
            var run = run(f);
            var journal = new SandboxExecutions(f.db, f.store);
            try (var lifecycle =
                    new EngineContainerLifecycle(cli.toString(), IMAGE, f.store, journal)) {
                assertThrows(
                        IOException.class,
                        () ->
                                lifecycle.start(
                                        run, System.nanoTime() + TimeUnit.SECONDS.toNanos(60)));
            }
            assertEquals(
                    "CLEANUP_PENDING",
                    f.db.queryForObject(
                            "SELECT status FROM agent_sandbox_execution", String.class));
            assertEquals(
                    "REQUESTED",
                    f.db.queryForObject(
                            "SELECT engine_create_state FROM agent_sandbox_execution",
                            String.class));
            assertEquals(
                    "unobserved",
                    f.db.queryForObject(
                            "SELECT cleanup_error FROM agent_sandbox_execution", String.class));
        }
    }
}
