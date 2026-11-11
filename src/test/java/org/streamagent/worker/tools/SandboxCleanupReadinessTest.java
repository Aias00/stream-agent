package org.streamagent.worker.tools;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.context.TextTerms;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;

import java.io.IOException;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;

/** Real durable cleanup/permit transitions with fake Docker processes, never a live daemon. */
class SandboxCleanupReadinessTest {
    private static final String DAEMON = "daemon-a", CONTAINER = "c".repeat(64);

    @ParameterizedTest
    @ValueSource(strings = {"image", "runtime"})
    void unavailableExecutionPrerequisiteDoesNotRetainAConfirmedCleanupPermit(String unavailable)
            throws Exception {
        var settings =
                SandboxBackendTest.settings(true, unavailable.equals("runtime") ? "runsc" : "");
        var probes =
                new SandboxBackendTest.Launcher()
                        .add(SandboxBackendTest.VERSION)
                        .add(SandboxBackendTest.info(DAEMON));
        if (unavailable.equals("image"))
            probes.results.add(new SandboxBackendTest.FakeProcess(1, "image unavailable"));
        try (var f = new Fixture();
                var backend =
                        new SandboxBackend(
                                settings,
                                SandboxBackendTest.limits(""),
                                new ObjectMapper(),
                                probes,
                                () -> 0)) {
            var execution = f.pending();
            var physical = new PhysicalCleanup(execution, DAEMON);
            backend.probeNow();
            assertFalse(backend.ready());
            assertTrue(backend.cleanupReady());
            assertThrows(IllegalStateException.class, backend::requireBackendId);
            String nextCall =
                    f.ledger.start(f.run, 2, "next", "sandbox_execute", "{}", "schema").id();
            assertEquals(
                    "tool_capacity_exceeded",
                    assertThrows(
                                    ToolFailure.class,
                                    () ->
                                            f.capacity.acquire(
                                                    f.run, nextCall, "sandbox_execute", deadline()))
                            .code());
            try (var reconciler =
                    new SandboxReconciler(settings, backend, f.journal, f.telemetry, physical)) {
                reconciler.tick();
                await(
                        () ->
                                SandboxExecutions.CLEANED.equals(
                                        f.journal.find(execution.id()).status()));
            }
            assertEquals(
                    List.of("info", "container", "info", "rm"),
                    physical.commands.stream().map(c -> c.get(1)).toList());
            assertEquals(CONTAINER, physical.commands.get(1).getLast());
            assertEquals(CONTAINER, physical.commands.getLast().getLast());
            assertEquals(
                    "UNKNOWN",
                    f.db.queryForObject(
                            "SELECT status FROM agent_tool_call WHERE call_id=?",
                            String.class,
                            execution.callId()));
            assertFalse(f.journal.blocksPermitRelease(execution.callId()));
            try (var permit = f.capacity.acquire(f.run, nextCall, "sandbox_execute", deadline())) {
                assertEquals(
                        0,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tool_permit WHERE call_id=?",
                                Integer.class,
                                execution.callId()));
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tool_permit", Integer.class));
            }
            assertEquals(
                    0,
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_tool_permit", Integer.class));
            assertFalse(backend.ready(), "cleanup never restores execution admission");
        }
    }

    @Test
    void physicalDaemonChangeAfterTheCachedProbeCannotDeleteOrReleaseTheOldPermit()
            throws Exception {
        var settings = SandboxBackendTest.settings(true, "");
        var probes =
                new SandboxBackendTest.Launcher()
                        .add(SandboxBackendTest.VERSION)
                        .add(SandboxBackendTest.info(DAEMON));
        probes.results.add(new SandboxBackendTest.FakeProcess(1, "missing image"));
        try (var f = new Fixture();
                var backend =
                        new SandboxBackend(
                                settings,
                                SandboxBackendTest.limits(""),
                                new ObjectMapper(),
                                probes,
                                () -> 0)) {
            var execution = f.pending();
            var physical = new PhysicalCleanup(execution, "daemon-b");
            backend.probeNow();
            assertTrue(backend.cleanupReady());
            try (var reconciler =
                    new SandboxReconciler(settings, backend, f.journal, f.telemetry, physical)) {
                reconciler.tick();
                await(
                        () ->
                                "backend_mismatch"
                                        .equals(
                                                f.db.queryForObject(
                                                        "SELECT cleanup_error FROM"
                                                                + " agent_sandbox_execution WHERE"
                                                                + " execution_id=?",
                                                        String.class,
                                                        execution.id())));
            }
            assertEquals(List.of("info"), physical.commands.stream().map(c -> c.get(1)).toList());
            assertEquals("CLEANUP_PENDING", f.journal.find(execution.id()).status());
            assertTrue(f.journal.blocksPermitRelease(execution.callId()));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT release_requested FROM agent_tool_permit WHERE call_id=?",
                            Integer.class,
                            execution.callId()));
            assertEquals(
                    "UNKNOWN",
                    f.db.queryForObject(
                            "SELECT status FROM agent_tool_call WHERE call_id=?",
                            String.class,
                            execution.callId()));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"not_probed", "expired", "lost", "changed", "mismatch", "disabled"})
    void reconcilerNeverUsesAnUnconfirmedOrStaleCachedIdentity(String unavailable) {
        var settings = SandboxBackendTest.settings(!unavailable.equals("disabled"), "");
        var probes = new SandboxBackendTest.Launcher().healthy(DAEMON);
        var clock = new AtomicLong();
        var journal = mock(SandboxExecutions.class);
        var telemetry = mock(ExecutionTelemetry.class);
        try (var backend =
                        new SandboxBackend(
                                settings,
                                SandboxBackendTest.limits(
                                        unavailable.equals("mismatch") ? "expected-daemon" : ""),
                                new ObjectMapper(),
                                probes,
                                clock::get);
                var reconciler =
                        new SandboxReconciler(
                                settings,
                                backend,
                                journal,
                                telemetry,
                                builder -> {
                                    throw new AssertionError(
                                            "ineligible cleanup must not launch Docker");
                                })) {
            if (!unavailable.equals("not_probed")) backend.probeNow();
            if (unavailable.equals("expired")) clock.set(TimeUnit.MILLISECONDS.toNanos(2000));
            if (unavailable.equals("lost")) backend.probeNow();
            if (unavailable.equals("changed")) {
                probes.add(SandboxBackendTest.VERSION).add(SandboxBackendTest.info("daemon-b"));
                backend.probeNow();
            }
            assertFalse(backend.cleanupReady());
            reconciler.tick();
            verifyNoInteractions(journal);
        }
    }

    private static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    }

    private static void await(BooleanSupplier completed) throws InterruptedException {
        long until = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!completed.getAsBoolean() && System.nanoTime() < until) Thread.sleep(10);
        assertTrue(completed.getAsBoolean(), "reconciler did not finish");
    }

    private static final class PhysicalCleanup implements DockerSandbox.ProcessStarter {
        final SandboxExecutions.Execution execution;
        final String daemon;
        final List<List<String>> commands = new CopyOnWriteArrayList<>();

        PhysicalCleanup(SandboxExecutions.Execution execution, String daemon) {
            this.execution = execution;
            this.daemon = daemon;
        }

        @Override
        public Process start(ProcessBuilder builder) throws IOException {
            var command = List.copyOf(builder.command());
            commands.add(command);
            return switch (command.get(1)) {
                case "info" -> new SandboxBackendTest.FakeProcess(0, daemon);
                case "container" -> {
                    assertEquals("inspect", command.get(2));
                    assertEquals(CONTAINER, command.getLast());
                    yield new SandboxBackendTest.FakeProcess(
                            0, CONTAINER + "|" + execution.id() + "|" + TextTerms.hash(DAEMON));
                }
                case "rm" -> {
                    assertEquals(CONTAINER, command.getLast());
                    yield new SandboxBackendTest.FakeProcess(0, "");
                }
                default ->
                        throw new AssertionError(
                                "cleanup cannot create a new container: " + command.get(1));
            };
        }
    }

    private static final class Fixture implements AutoCloseable {
        final JdbcTemplate db;
        final DurableStore store;
        final ToolLedger ledger;
        final ToolConcurrency capacity;
        final SandboxExecutions journal;
        final DurableStore.Run run;
        final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);

        Fixture() {
            var source =
                    new DriverManagerDataSource(
                            "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                            "sa",
                            "");
            Flyway.configure().dataSource(source).load().migrate();
            db = new JdbcTemplate(source);
            store =
                    new DurableStore(
                            db,
                            new TransactionTemplate(new DataSourceTransactionManager(source)),
                            new ObjectMapper());
            ledger = new ToolLedger(db, store);
            capacity =
                    new ToolConcurrency(
                            db, store, new ToolConcurrencySettings(1, 1, 1, 5000), telemetry);
            journal = new SandboxExecutions(db, store);
            var session = store.create(UUID.randomUUID().toString());
            var binding =
                    store.attach(
                            session.session_id(),
                            session.resume_token(),
                            session.client_stream_id(),
                            0);
            var accepted =
                    store.accept(
                            binding,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(),
                                    1,
                                    "text.submit",
                                    "sandbox cleanup",
                                    "",
                                    null));
            run = store.claim(accepted.runId(), "worker", 60000);
            assertNotNull(run);
        }

        SandboxExecutions.Execution pending() {
            String call = ledger.start(run, 1, "first", "sandbox_execute", "{}", "schema").id();
            SandboxExecutions.Execution execution;
            try (var permit = capacity.acquire(run, call, "sandbox_execute", deadline())) {
                execution = journal.begin(run, call, DAEMON, deadline());
                journal.observed(execution.id(), CONTAINER);
                journal.pending(execution.id(), "cleanup_failed");
                ledger.finish(run, call, "UNKNOWN", "", "sandbox_cleanup_failed");
            }
            db.update(
                    "UPDATE agent_sandbox_execution SET next_cleanup_at=0 WHERE execution_id=?",
                    execution.id());
            assertEquals(
                    1,
                    db.queryForObject(
                            "SELECT release_requested FROM agent_tool_permit WHERE call_id=?",
                            Integer.class,
                            call));
            return journal.find(execution.id());
        }

        @Override
        public void close() {
            db.execute("DROP ALL OBJECTS");
        }
    }
}
