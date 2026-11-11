package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.model.Models;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.tools.ArgumentsValidator;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.tools.ToolConcurrency;
import org.streamagent.worker.tools.ToolConcurrencySettings;
import org.streamagent.worker.tools.ToolEngine;
import org.streamagent.worker.tools.ToolRegistry;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.stream.Stream;

class ToolConcurrencyTest {
    @ParameterizedTest
    @MethodSource("databases")
    void longReadAdmissionMatchesAttemptDeadlineAndStillRejectsUnboundedLeases(String backend) {
        try (var n = new Nodes(backend, 2, 2, 2)) {
            var call = n.call("tenant", "mcp_community_collect");
            try (var permit =
                    n.first.acquire(
                            call.run(),
                            call.id(),
                            "mcp_community_collect",
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(540))) {
                assertEquals(1, n.size());
                long lease =
                        n.f.db.queryForObject(
                                "SELECT lease_until FROM agent_tool_permit WHERE call_id=?",
                                Long.class,
                                call.id());
                assertTrue(lease > n.f.store.now() + TimeUnit.SECONDS.toMillis(530));
            }
            assertEquals(0, n.size());
            var error =
                    assertThrows(
                            ToolFailure.class,
                            () ->
                                    n.first.acquire(
                                            call.run(),
                                            call.id(),
                                            "mcp_community_collect",
                                            System.nanoTime() + TimeUnit.SECONDS.toNanos(601)));
            assertEquals("tool_deadline_invalid", error.code());
            assertEquals(0, n.size());
        }
    }

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static long deadline() {
        return System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
    }

    static ExecutionTelemetry unavailableTelemetry() {
        var telemetry = mock(ExecutionTelemetry.class);
        doThrow(new IllegalStateException("fixture registry unavailable"))
                .when(telemetry)
                .event(anyString(), anyString());
        return telemetry;
    }

    record Call(DurableStore.Run run, String id) {}

    static final class Nodes implements AutoCloseable {
        final DurableStoreTest.Fixture f;
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ExecutionTelemetry telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
        final DurableStore second;
        final ToolLedger ledger;
        final ToolConcurrency first, other;

        Nodes(String backend, int global, int tenant, int tool) {
            f = new DurableStoreTest.Fixture(backend);
            second =
                    new DurableStore(
                            f.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())),
                            new ObjectMapper());
            var security =
                    new SessionSecurity(
                            f.db,
                            new ObjectMapper(),
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            for (var store : List.of(f.store, second))
                ReflectionTestUtils.setField(store, "security", security);
            ledger = new ToolLedger(f.db, f.store);
            var settings = new ToolConcurrencySettings(global, tenant, tool, 5000);
            first = new ToolConcurrency(f.db, f.store, settings, telemetry);
            other = new ToolConcurrency(f.db, second, settings, telemetry);
        }

        DurableStore.Run run(String tenant) {
            var identity =
                    new SessionSecurity.Identity(
                            tenant,
                            "alice",
                            Set.of("runs:read", "runs:execute"),
                            Map.of(),
                            System.currentTimeMillis() + 120000);
            var c = f.store.create(UUID.randomUUID().toString(), identity);
            var b = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var queued = f.store.accept(b, DurableStoreTest.command(1, "fixture"));
            return f.store.claim(queued.runId(), UUID.randomUUID().toString(), 60000);
        }

        Call call(String tenant, String tool) {
            var run = run(tenant);
            return new Call(
                    run, ledger.start(run, 1, "provider_call", tool, "{}", "fixture", false).id());
        }

        int size() {
            return f.db.queryForObject("SELECT COUNT(*) FROM agent_tool_permit", Integer.class);
        }

        void busy(ToolConcurrency node, Call call, String tool) {
            var error =
                    assertThrows(
                            ToolFailure.class,
                            () -> node.acquire(call.run(), call.id(), tool, deadline()));
            assertEquals("tool_capacity_exceeded", error.code());
            assertFalse(error.uncertain());
        }

        public void close() {
            meters.close();
            f.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void uncertainSandboxCleanupRetainsExpiredPermitUntilConfirmed(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var held = n.call("a", "sandbox_execute");
            var waiting = n.call("b", "sandbox_execute");
            var permit = n.first.acquire(held.run(), held.id(), "sandbox_execute", deadline());
            var journal = new org.streamagent.domain.tools.SandboxExecutions(n.f.db, n.f.store);
            var attempt =
                    journal.begin(
                            held.run(),
                            held.id(),
                            "fixture-daemon",
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(5));
            journal.pending(attempt.id(), "cleanup_failed");
            permit.close();
            assertEquals(1, n.size());
            assertEquals(
                    1,
                    n.f.db.queryForObject(
                            "SELECT release_requested FROM agent_tool_permit WHERE call_id=?",
                            Integer.class,
                            held.id()));
            n.f.db.update("UPDATE agent_tool_permit SET lease_until=1 WHERE call_id=?", held.id());
            n.busy(n.other, waiting, "sandbox_execute");
            var metrics =
                    new org.streamagent.infrastructure.observability.TaskMetrics(n.f.db, n.meters);
            metrics.collect();
            assertEquals(
                    1,
                    n.meters.get("agent.tools.permits").gauge().value(),
                    "uncertain cleanup remains charged after owner expiry");
            journal.cleanupConfirmed(attempt.id());
            try (var replacement =
                    n.other.acquire(waiting.run(), waiting.id(), "sandbox_execute", deadline())) {
                permit.close();
                assertEquals(1, n.size());
            }
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void inconsistentWorkerSettingsCannotOverwriteClusterCapacity(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            n.first.checkConfiguration();
            var drifted =
                    new ToolConcurrency(
                            n.f.db,
                            n.second,
                            new ToolConcurrencySettings(10, 10, 10, 5000),
                            n.telemetry);
            var call = n.call("a", "read_fixture");
            assertEquals(
                    "tool_capacity_policy_mismatch",
                    assertThrows(
                                    ToolFailure.class,
                                    () ->
                                            drifted.acquire(
                                                    call.run(),
                                                    call.id(),
                                                    "read_fixture",
                                                    deadline()))
                            .code());
            assertThrows(ToolFailure.class, drifted::checkConfiguration);
            assertEquals(
                    1,
                    n.f.db.queryForObject(
                            "SELECT max_concurrent FROM agent_tool_capacity_policy WHERE"
                                    + " policy_id=1",
                            Integer.class));
            assertEquals(0, n.size());
            try (var permit = n.first.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                assertEquals(1, n.size());
            }
            // An operator changes the shared policy while holding the same admission lock.
            n.f.store.transaction(
                    () -> {
                        n.f.db.queryForList(
                                "SELECT lock_id FROM agent_tool_capacity_lock WHERE lock_id=1 FOR"
                                        + " UPDATE");
                        n.f.db.update(
                                "UPDATE agent_tool_capacity_policy SET"
                                    + " revision=revision+1,max_concurrent=10,max_tenant_concurrent=10,max_tool_concurrent=10"
                                    + " WHERE policy_id=1");
                        return null;
                    });
            assertThrows(ToolFailure.class, n.first::checkConfiguration);
            drifted.checkConfiguration();
            try (var permit = drifted.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sandboxCapacityIsSharedAcrossWorkersAndTenants(String backend) {
        try (var n = new Nodes(backend, 10, 10, 10)) {
            var a = n.call("a", "sandbox_execute");
            var b = n.call("b", "sandbox_execute");
            var c = n.call("c", "sandbox_execute");
            try (var first = n.first.acquire(a.run(), a.id(), "sandbox_execute", deadline());
                    var second = n.other.acquire(b.run(), b.id(), "sandbox_execute", deadline())) {
                n.busy(n.other, c, "sandbox_execute");
                assertEquals(2, n.size());
                assertEquals(
                        1,
                        n.meters
                                .get("agent.operations")
                                .tags(
                                        "operation",
                                        "agent.tool.admission",
                                        "outcome",
                                        "sandbox_limited")
                                .counter()
                                .count());
            }
            try (var permit = n.other.acquire(c.run(), c.id(), "sandbox_execute", deadline())) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentWorkersShareTheGlobalLimitWithoutHoldingAnInvocationTransaction(String backend)
            throws Exception {
        try (var n = new Nodes(backend, 3, 32, 32);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = new ArrayList<Call>();
            for (int i = 0; i < 16; i++) calls.add(n.call("tenant-" + i, "read_fixture"));
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<ToolConcurrency.Permit>>();
            for (int i = 0; i < calls.size(); i++) {
                var call = calls.get(i);
                var node = i % 2 == 0 ? n.first : n.other;
                futures.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return node.acquire(
                                                call.run(), call.id(), "read_fixture", deadline());
                                    } catch (ToolFailure ex) {
                                        return null;
                                    }
                                }));
            }
            gate.countDown();
            var admitted = new ArrayList<ToolConcurrency.Permit>();
            for (var future : futures) {
                var permit = future.get(15, TimeUnit.SECONDS);
                if (permit != null) admitted.add(permit);
            }
            assertEquals(3, admitted.size());
            assertEquals(3, n.size());
            assertEquals(
                    13,
                    n.meters
                            .get("agent.operations")
                            .tags("operation", "agent.tool.admission", "outcome", "global_limited")
                            .counter()
                            .count());
            admitted.forEach(ToolConcurrency.Permit::close);
            assertEquals(0, n.size());
            var call = calls.getFirst();
            try (var ignored = n.other.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void tenantLimitsSpanToolsAndPreserveCaseSensitiveIdentity(String backend) {
        try (var n = new Nodes(backend, 10, 1, 10)) {
            var a = n.call("tenant-a", "read_fixture");
            var a2 = n.call("tenant-a", "other_fixture");
            var b = n.call("tenant-A", "read_fixture");
            try (var held = n.first.acquire(a.run(), a.id(), "read_fixture", deadline())) {
                n.busy(n.other, a2, "other_fixture");
                try (var distinct = n.other.acquire(b.run(), b.id(), "read_fixture", deadline())) {
                    assertEquals(2, n.size());
                }
                assertEquals(1, n.size());
            }
            try (var released = n.other.acquire(a2.run(), a2.id(), "other_fixture", deadline())) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void toolLimitsSpanTenantsAndAreSeparateFromGlobalAndTenantLimits(String backend) {
        try (var n = new Nodes(backend, 10, 10, 1)) {
            var a = n.call("a", "read_fixture");
            var b = n.call("b", "read_fixture");
            var c = n.call("b", "other_fixture");
            try (var held = n.first.acquire(a.run(), a.id(), "read_fixture", deadline())) {
                n.busy(n.other, b, "read_fixture");
                try (var distinct = n.other.acquire(c.run(), c.id(), "other_fixture", deadline())) {
                    assertEquals(2, n.size());
                }
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentReleaseAndReadmissionRespectAllThreeLimits(String backend) throws Exception {
        try (var n = new Nodes(backend, 3, 2, 2);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var calls = new ArrayList<Call>();
            for (int i = 0; i < 24; i++)
                calls.add(n.call("tenant-" + (i % 4), "fixture_" + (i % 3)));
            var active = new AtomicInteger();
            var tenants = new ConcurrentHashMap<String, AtomicInteger>();
            var tools = new ConcurrentHashMap<String, AtomicInteger>();
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < calls.size(); i++) {
                var call = calls.get(i);
                String tenant = "tenant-" + (i % 4), tool = "fixture_" + (i % 3);
                var node = i % 2 == 0 ? n.first : n.other;
                futures.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    for (int round = 0; round < 3; round++) {
                                        ToolConcurrency.Permit permit = null;
                                        long until =
                                                System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
                                        while (permit == null) {
                                            try {
                                                permit =
                                                        node.acquire(
                                                                call.run(),
                                                                call.id(),
                                                                tool,
                                                                deadline());
                                            } catch (ToolFailure limited) {
                                                if (System.nanoTime() > until)
                                                    throw new AssertionError(
                                                            "admission never became available");
                                                Thread.sleep(5);
                                            }
                                        }
                                        try (var held = permit) {
                                            int total = active.incrementAndGet(),
                                                    perTenant =
                                                            tenants.computeIfAbsent(
                                                                            tenant,
                                                                            k ->
                                                                                    new AtomicInteger())
                                                                    .incrementAndGet(),
                                                    perTool =
                                                            tools.computeIfAbsent(
                                                                            tool,
                                                                            k ->
                                                                                    new AtomicInteger())
                                                                    .incrementAndGet();
                                            try {
                                                assertTrue(total <= 3);
                                                assertTrue(perTenant <= 2);
                                                assertTrue(perTool <= 2);
                                                Thread.sleep(3);
                                            } finally {
                                                active.decrementAndGet();
                                                tenants.get(tenant).decrementAndGet();
                                                tools.get(tool).decrementAndGet();
                                            }
                                        }
                                    }
                                    return null;
                                }));
            }
            gate.countDown();
            for (var future : futures) future.get(30, TimeUnit.SECONDS);
            assertEquals(0, active.get());
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v17UpgradePreservesActiveRunAndToolLedger(String backend) {
        try (var n = new Nodes(backend, 2, 2, 2)) {
            org.flywaydb.core.Flyway.configure()
                    .dataSource(n.f.db.getDataSource())
                    .cleanDisabled(false)
                    .load()
                    .clean();
            org.flywaydb.core.Flyway.configure()
                    .dataSource(n.f.db.getDataSource())
                    .target("17")
                    .load()
                    .migrate();
            n.f.legacyOutput(true);
            // Seed the V17 writer's rows explicitly: the current writer requires V34 audit tables.
            var identity =
                    new SessionSecurity.Identity(
                            "legacy",
                            "alice",
                            Set.of("runs:read", "runs:execute"),
                            Map.of(),
                            System.currentTimeMillis() + 120000);
            var credentials = n.f.store.create(UUID.randomUUID().toString(), identity);
            String runId = UUID.randomUUID().toString(),
                    commandId = UUID.randomUUID().toString(),
                    owner = UUID.randomUUID().toString();
            long at = n.f.store.now();
            n.f.db.update(
                    "INSERT INTO"
                        + " agent_run(run_id,session_id,command_id,status,input_text,output_text,owner_id,execution_epoch,lease_until,created_at,updated_at,started_at)"
                        + " VALUES(?,?,?,'RUNNING','fixture','',?,1,?,?,?,?)",
                    runId,
                    credentials.session_id(),
                    commandId,
                    owner,
                    at + 60000,
                    at,
                    at,
                    at);
            n.f.db.update(
                    "INSERT INTO agent_command(command_id,session_id,client_seq,fingerprint,run_id)"
                            + " VALUES(?,?,1,?,?)",
                    commandId,
                    credentials.session_id(),
                    "0".repeat(64),
                    runId);
            n.f.db.update(
                    "UPDATE agent_session SET client_seq=1 WHERE session_id=?",
                    credentials.session_id());
            var legacyRun = n.f.store.run(runId);
            var call =
                    new Call(
                            legacyRun,
                            n.ledger
                                    .start(
                                            legacyRun,
                                            1,
                                            "provider_call",
                                            "read_fixture",
                                            "{}",
                                            "fixture",
                                            false)
                                    .id());
            var before = n.ledger.calls(call.run().sessionId(), call.run().id());
            org.flywaydb.core.Flyway.configure()
                    .dataSource(n.f.db.getDataSource())
                    .load()
                    .migrate();
            n.f.legacyOutput(false);
            assertEquals(call.run(), n.f.store.run(call.run().id()));
            assertEquals(before, n.ledger.calls(call.run().sessionId(), call.run().id()));
            assertTrue(n.f.store.active(call.run()));
            assertEquals(0, n.size());
            try (var permit = n.other.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiryRecoversCrashedSlotsAndStaleReleaseCannotDeleteReplacement(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var call = n.call("a", "read_fixture");
            var old = n.first.acquire(call.run(), call.id(), "read_fixture", deadline());
            var metrics =
                    new org.streamagent.infrastructure.observability.TaskMetrics(n.f.db, n.meters);
            metrics.collect();
            assertEquals(1, n.meters.get("agent.tools.permits").gauge().value());
            n.busy(n.other, call, "read_fixture");
            n.f.db.update("UPDATE agent_tool_permit SET lease_until=1 WHERE call_id=?", call.id());
            metrics.collect();
            assertEquals(
                    1,
                    n.meters.get("agent.tools.permits").gauge().value(),
                    "reuse the shared snapshot until its next refresh");
            n.f.db.update("UPDATE agent_task_metrics_snapshot SET next_at=0 WHERE slot_id=1");
            metrics.collect();
            assertEquals(0, n.meters.get("agent.tools.permits").gauge().value());
            try (var replacement =
                    n.other.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                old.close();
                old.close();
                assertEquals(1, n.size());
                assertEquals(
                        1,
                        n.meters
                                .get("agent.operations")
                                .tags("operation", "agent.tool.release", "outcome", "absent")
                                .counter()
                                .count());
            }
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void readOnlyCapacityRetryReleasesThePermitBeforeBackoff(String backend) throws Exception {
        try (var n = new Nodes(backend, 1, 1, 1);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var run = n.run("reader");
            var invoked = new AtomicInteger();
            var entered = new CountDownLatch(1);
            var blocker = n.call("holder", "other_fixture");
            var other = n.call("other", "read_fixture");
            var schema =
                    new ObjectMapper()
                            .readTree(
                                    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}");
            var definition =
                    new ToolRegistry.Definition(
                            "read_fixture",
                            "Fixture",
                            schema,
                            false,
                            (ctx, args) -> {
                                if (invoked.incrementAndGet() == 1) {
                                    entered.countDown();
                                    throw new java.io.IOException("transient fixture");
                                }
                                return Map.of("read", true);
                            },
                            new ArgumentsValidator(schema),
                            null);
            var settings =
                    new ToolSettings(
                            true, false, List.of("read_fixture"), 8, 3, 20000, 8000, 24000, "");
            var engine = new ToolEngine(n.ledger, n.f.store, settings, n.telemetry, n.other);
            ReflectionTestUtils.setField(engine, "backoffMs", 1000L);
            var call =
                    new Models.ToolCall(
                            "provider_read",
                            "function",
                            new Models.FunctionCall("read_fixture", "{}"));
            Future<String> result;
            try (var blocked =
                    n.first.acquire(blocker.run(), blocker.id(), "other_fixture", deadline())) {
                result =
                        threads.submit(
                                () ->
                                        engine.execute(
                                                run,
                                                call,
                                                1,
                                                Map.of("read_fixture", definition),
                                                deadline(),
                                                ""));
                long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
                while (n.meters
                                        .find("agent.operations")
                                        .tags(
                                                "operation",
                                                "agent.tool.admission",
                                                "outcome",
                                                "global_limited")
                                        .counter()
                                == null
                        && System.nanoTime() < waitUntil) Thread.sleep(5);
                assertNotNull(
                        n.meters
                                .find("agent.operations")
                                .tags(
                                        "operation",
                                        "agent.tool.admission",
                                        "outcome",
                                        "global_limited")
                                .counter());
                assertEquals(0, invoked.get());
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            long waitUntil = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (n.size() != 0 && System.nanoTime() < waitUntil) Thread.sleep(5);
            assertEquals(0, n.size());
            try (var held = n.first.acquire(other.run(), other.id(), "read_fixture", deadline())) {
                assertEquals(1, n.size());
            }
            assertTrue(result.get(8, TimeUnit.SECONDS).contains("\"ok\":true"));
            assertEquals(2, invoked.get());
            assertEquals(0, n.size());
            assertEquals(2, n.ledger.calls(run.sessionId(), run.id()).getFirst().get("attempts"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rejectsInvocationInsideAnOuterTransaction(String backend) {
        try (var n = new Nodes(backend, 2, 2, 2)) {
            var call = n.call("a", "read_fixture");
            n.f.store.transaction(
                    () -> {
                        assertThrows(
                                IllegalStateException.class,
                                () ->
                                        n.first.acquire(
                                                call.run(), call.id(), "read_fixture", deadline()));
                        return null;
                    });
            assertEquals(0, n.size());
            var permit = n.first.acquire(call.run(), call.id(), "read_fixture", deadline());
            n.f.store.transaction(
                    () -> {
                        assertThrows(IllegalStateException.class, permit::close);
                        return null;
                    });
            assertEquals(1, n.size());
            permit.close();
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void simultaneousClosesReleaseOnceAndCannotRemoveAReplacement(String backend) throws Exception {
        try (var n = new Nodes(backend, 1, 1, 1);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var call = n.call("a", "read_fixture");
            var permit = n.first.acquire(call.run(), call.id(), "read_fixture", deadline());
            var gate = new CountDownLatch(1);
            var futures = new ArrayList<Future<?>>();
            for (int i = 0; i < 16; i++)
                futures.add(
                        threads.submit(
                                () -> {
                                    gate.await();
                                    permit.close();
                                    return null;
                                }));
            gate.countDown();
            for (var future : futures) future.get(10, TimeUnit.SECONDS);
            assertEquals(0, n.size());
            try (var replacement =
                    n.other.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                permit.close();
                assertEquals(1, n.size());
            }
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void failedReleaseCanBeRetriedWithoutLeakingCapacityOrDeletingAReplacement(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var call = n.call("a", "read_fixture");
            var permit = n.first.acquire(call.run(), call.id(), "read_fixture", deadline());
            n.f.db.update("DELETE FROM agent_tool_capacity_lock WHERE lock_id=1");
            assertThrows(IllegalStateException.class, permit::close);
            assertEquals(1, n.size());
            assertEquals(
                    1,
                    n.meters
                            .get("agent.operations")
                            .tags("operation", "agent.tool.release", "outcome", "error")
                            .counter()
                            .count());
            n.f.db.update("INSERT INTO agent_tool_capacity_lock(lock_id) VALUES(1)");
            permit.close();
            assertEquals(0, n.size());
            assertEquals(
                    1,
                    n.meters
                            .get("agent.operations")
                            .tags("operation", "agent.tool.release", "outcome", "released")
                            .counter()
                            .count());
            try (var replacement =
                    n.other.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                permit.close();
                assertEquals(1, n.size());
            }
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void observationFailureCannotLoseAnAlreadyCommittedPermitOrFailItsRelease(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var broken = unavailableTelemetry();
            var node =
                    new ToolConcurrency(
                            n.f.db, n.f.store, new ToolConcurrencySettings(1, 1, 1, 5000), broken);
            var call = n.call("a", "read_fixture");
            var permit =
                    assertDoesNotThrow(
                            () -> node.acquire(call.run(), call.id(), "read_fixture", deadline()));
            assertNotNull(permit);
            assertEquals(1, n.size());
            verify(broken).event("agent.tool.admission", "accepted");
            assertDoesNotThrow(permit::close);
            assertEquals(0, n.size());
            try (var replacement =
                    n.other.acquire(call.run(), call.id(), "read_fixture", deadline())) {
                assertDoesNotThrow(permit::close);
                assertEquals(1, n.size());
            }
            assertEquals(0, n.size());
            verify(broken, times(1)).event("agent.tool.release", "released");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void observationFailureCannotReplaceCapacityRejection(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var broken = unavailableTelemetry();
            var node =
                    new ToolConcurrency(
                            n.f.db, n.f.store, new ToolConcurrencySettings(1, 1, 1, 5000), broken);
            var held = n.call("a", "read_fixture");
            var waiting = n.call("b", "read_fixture");
            try (var permit = n.first.acquire(held.run(), held.id(), "read_fixture", deadline())) {
                n.busy(node, waiting, "read_fixture");
                assertEquals(1, n.size());
                verify(broken).event("agent.tool.admission", "global_limited");
            }
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void observationFailureCannotReplacePolicyMismatch(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            n.first.checkConfiguration();
            var broken = unavailableTelemetry();
            var drifted =
                    new ToolConcurrency(
                            n.f.db, n.f.store, new ToolConcurrencySettings(2, 1, 1, 5000), broken);
            var failure = assertThrows(ToolFailure.class, drifted::checkConfiguration);
            assertEquals("tool_capacity_policy_mismatch", failure.code());
            assertFalse(failure.uncertain());
            assertEquals(0, n.size());
            verify(broken).event("agent.tool.admission", "policy_mismatch");
            assertDoesNotThrow(n.first::checkConfiguration);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void observationFailureCannotMaskDatabaseReleaseFailureOrPreventRetry(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var db = spy(n.f.db);
            var broken = unavailableTelemetry();
            var node =
                    new ToolConcurrency(
                            db, n.f.store, new ToolConcurrencySettings(1, 1, 1, 5000), broken);
            var call = n.call("a", "read_fixture");
            var permit = node.acquire(call.run(), call.id(), "read_fixture", deadline());
            var databaseFailure =
                    new org.springframework.dao.DataAccessResourceFailureException(
                            "fixture unavailable");
            doThrow(databaseFailure)
                    .doCallRealMethod()
                    .when(db)
                    .update(
                            eq("DELETE FROM agent_tool_permit WHERE call_id=? AND permit_token=?"),
                            any(Object[].class));
            assertSame(
                    databaseFailure,
                    assertThrows(
                            org.springframework.dao.DataAccessResourceFailureException.class,
                            permit::close));
            assertEquals(1, n.size());
            verify(broken).event("agent.tool.release", "error");
            assertDoesNotThrow(permit::close);
            assertEquals(0, n.size());
            verify(broken).event("agent.tool.release", "released");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void unavailableAdmissionTableFailsClosedBeforeInvoking(String backend) throws Exception {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var run = n.run("a");
            var invoked = new AtomicInteger();
            var schema =
                    new ObjectMapper()
                            .readTree(
                                    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}");
            var definition =
                    new ToolRegistry.Definition(
                            "write_fixture",
                            "Fixture",
                            schema,
                            true,
                            (ctx, args) -> {
                                invoked.incrementAndGet();
                                return Map.of("written", true);
                            },
                            new ArgumentsValidator(schema),
                            null);
            var engine =
                    new ToolEngine(
                            n.ledger,
                            n.f.store,
                            new ToolSettings(
                                    true,
                                    true,
                                    List.of("write_fixture"),
                                    8,
                                    3,
                                    20000,
                                    8000,
                                    24000,
                                    ""),
                            n.telemetry,
                            n.other);
            n.f.db.execute("DROP TABLE agent_tool_capacity_lock");
            String body =
                    engine.execute(
                            run,
                            new Models.ToolCall(
                                    "provider_write",
                                    "function",
                                    new Models.FunctionCall("write_fixture", "{}")),
                            1,
                            Map.of("write_fixture", definition),
                            deadline(),
                            "");
            assertEquals(0, invoked.get());
            assertEquals(0, n.size());
            assertFalse(body.contains("agent_tool_capacity_lock"));
            var row = n.ledger.calls(run.sessionId(), run.id()).getFirst();
            assertEquals("FAILED", row.get("status"));
            assertEquals(0, row.get("attempts"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void cancellationDoesNotFreeCapacityWhileAnInvokerMayStillBeRunning(String backend) {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var held = n.call("a", "write_fixture");
            var waiting = n.call("b", "write_fixture");
            try (var permit = n.first.acquire(held.run(), held.id(), "write_fixture", deadline())) {
                n.f.store.revoke(held.run().sessionId());
                assertFalse(n.f.store.active(held.run()));
                assertEquals(1, n.size());
                n.busy(n.other, waiting, "write_fixture");
                assertThrows(
                        CancellationException.class,
                        () -> n.other.acquire(held.run(), held.id(), "write_fixture", deadline()));
            }
            try (var afterReturn =
                    n.other.acquire(waiting.run(), waiting.id(), "write_fixture", deadline())) {
                assertEquals(1, n.size());
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiredBudgetAndWrongLedgerOwnershipNeverAllocateCapacity(String backend) {
        try (var n = new Nodes(backend, 2, 2, 2)) {
            var a = n.call("a", "read_fixture");
            var b = n.call("b", "read_fixture");
            assertThrows(
                    CancellationException.class,
                    () -> n.first.acquire(a.run(), a.id(), "read_fixture", System.nanoTime() - 1));
            assertThrows(
                    ToolFailure.class,
                    () ->
                            n.first.acquire(
                                    a.run(),
                                    a.id(),
                                    "read_fixture",
                                    System.nanoTime() + TimeUnit.SECONDS.toNanos(601)));
            assertThrows(
                    IllegalStateException.class,
                    () -> n.first.acquire(b.run(), a.id(), "read_fixture", deadline()));
            assertThrows(
                    IllegalStateException.class,
                    () -> n.first.acquire(a.run(), a.id(), "other_fixture", deadline()));
            assertEquals(0, n.size());
            n.ledger.finish(a.run(), a.id(), "COMPLETED", "{}", "");
            assertThrows(
                    IllegalStateException.class,
                    () -> n.first.acquire(a.run(), a.id(), "read_fixture", deadline()));
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void databaseLockWaitCountsAgainstTheBudget(String backend) throws Exception {
        try (var n = new Nodes(backend, 2, 2, 2);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var call = n.call("a", "read_fixture");
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var owner =
                    threads.submit(
                            () ->
                                    n.f.store.transaction(
                                            () -> {
                                                n.f.db.queryForList(
                                                        "SELECT lock_id FROM"
                                                                + " agent_tool_capacity_lock WHERE"
                                                                + " lock_id=1 FOR UPDATE");
                                                locked.countDown();
                                                try {
                                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException e) {
                                                    throw new RuntimeException(e);
                                                }
                                                return null;
                                            }));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            long expires = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(100);
            var waiter =
                    threads.submit(
                            () -> n.other.acquire(call.run(), call.id(), "read_fixture", expires));
            try {
                Thread.sleep(150);
            } finally {
                release.countDown();
            }
            owner.get(5, TimeUnit.SECONDS);
            var error =
                    assertThrows(ExecutionException.class, () -> waiter.get(5, TimeUnit.SECONDS));
            assertInstanceOf(CancellationException.class, error.getCause());
            assertEquals(0, n.size());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void capacityRejectionNeverInvokesOrRetriesAWritingToolAndSuccessReleasesItsSlot(String backend)
            throws Exception {
        try (var n = new Nodes(backend, 1, 1, 1)) {
            var held = n.call("a", "write_fixture");
            var run = n.run("b");
            var invoked = new AtomicInteger();
            var schema =
                    new ObjectMapper()
                            .readTree(
                                    "{\"type\":\"object\",\"properties\":{},\"additionalProperties\":false}");
            var definition =
                    new ToolRegistry.Definition(
                            "write_fixture",
                            "Fixture",
                            schema,
                            true,
                            (ctx, args) -> {
                                invoked.incrementAndGet();
                                return Map.of("written", true);
                            },
                            new ArgumentsValidator(schema),
                            null);
            var settings =
                    new ToolSettings(
                            true, true, List.of("write_fixture"), 8, 3, 20000, 8000, 24000, "");
            var engine = new ToolEngine(n.ledger, n.f.store, settings, n.telemetry, n.other);
            var call =
                    new Models.ToolCall(
                            "provider_write",
                            "function",
                            new Models.FunctionCall("write_fixture", "{}"));
            try (var permit = n.first.acquire(held.run(), held.id(), "write_fixture", deadline())) {
                String body =
                        engine.execute(
                                run, call, 1, Map.of("write_fixture", definition), deadline(), "");
                assertTrue(body.contains("tool_capacity_exceeded"));
                assertTrue(body.contains("\"outcome_uncertain\":false"));
                assertEquals(0, invoked.get());
                var row = n.ledger.calls(run.sessionId(), run.id()).getFirst();
                assertEquals("FAILED", row.get("status"));
                assertEquals(0, row.get("attempts"));
            }
            String body =
                    engine.execute(
                            run, call, 2, Map.of("write_fixture", definition), deadline(), "");
            // Within the same Run the existing ledger reuses an identical write outcome, including
            // definitive rejection.
            assertTrue(body.contains("tool_capacity_exceeded"));
            assertEquals(0, invoked.get());
            var different =
                    new Models.ToolCall(
                            "provider_read",
                            "function",
                            new Models.FunctionCall("write_fixture", "{ }"));
            var newRun = n.run("b");
            assertTrue(
                    engine.execute(
                                    newRun,
                                    different,
                                    1,
                                    Map.of("write_fixture", definition),
                                    deadline(),
                                    "")
                            .contains("\"ok\":true"));
            assertEquals(1, invoked.get());
            assertEquals(0, n.size());
            var uncertain =
                    new ToolRegistry.Definition(
                            "write_fixture",
                            "Fixture",
                            schema,
                            true,
                            (ctx, args) -> {
                                invoked.incrementAndGet();
                                throw new java.io.IOException("unconfirmed fixture write");
                            },
                            new ArgumentsValidator(schema),
                            null);
            var writing = n.run("b");
            assertThrows(
                    ToolLedger.UncertainOutcome.class,
                    () ->
                            engine.execute(
                                    writing,
                                    different,
                                    1,
                                    Map.of("write_fixture", uncertain),
                                    deadline(),
                                    ""));
            assertEquals(
                    "UNKNOWN",
                    n.ledger.calls(writing.sessionId(), writing.id()).getFirst().get("status"));
            assertEquals(2, invoked.get());
            assertEquals(0, n.size());
        }
    }
}
