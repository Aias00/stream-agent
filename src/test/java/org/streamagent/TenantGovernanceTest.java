package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.model.ModelSettings;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.worker.model.ModelBudget;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class TenantGovernanceTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void blockingPreservesFinishedStepAudit(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var tx =
                    new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var gov = new TenantGovernance(f.db, tx, true, 2, 1000, 2000);
            ReflectionTestUtils.setField(gov, "store", f.store);
            var security =
                    new SessionSecurity(
                            f.db,
                            new ObjectMapper(),
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            ReflectionTestUtils.setField(f.store, "security", security);
            ReflectionTestUtils.setField(f.store, "governance", gov);
            var identity =
                    new SessionSecurity.Identity(
                            "audit-tenant",
                            "alice",
                            Set.of("runs:read", "runs:execute"),
                            Map.of(),
                            System.currentTimeMillis() + 60000);
            var credentials = f.store.create("audit", identity);
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "audit steps"))
                                    .runId(),
                            "worker",
                            60000);
            f.store.step(run, "RAG", "COMPLETED");
            f.store.step(run, "MEMORY", "FAILED");
            f.store.step(run, "LLM", "RUNNING");
            f.db.update(
                    "UPDATE agent_step SET started_at=17,updated_at=23,finished_at=23 WHERE"
                            + " run_id=? AND step_key IN ('RAG','MEMORY')",
                    run.id());
            var completed =
                    f.db.queryForList(
                            "SELECT * FROM agent_step WHERE run_id=? AND step_key IN"
                                    + " ('RAG','MEMORY') ORDER BY step_key",
                            run.id());
            gov.block(identity.tenant(), identity.user(), true);
            assertEquals(
                    completed,
                    f.db.queryForList(
                            "SELECT * FROM agent_step WHERE run_id=? AND step_key IN"
                                    + " ('RAG','MEMORY') ORDER BY step_key",
                            run.id()));
            var cancelled =
                    f.db.queryForMap(
                            "SELECT status,finished_at,updated_at FROM agent_step WHERE run_id=?"
                                    + " AND step_key='LLM'",
                            run.id());
            assertEquals("CANCELLED", cancelled.get("status"));
            assertTrue(((Number) cancelled.get("finished_at")).longValue() > 23);
            assertEquals(cancelled.get("finished_at"), cancelled.get("updated_at"));
            assertEquals("CANCELLED", f.store.run(run.id()).status());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void serializesReservationsAcrossSessionsAndReopen(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var tx =
                    new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var gov = new TenantGovernance(f.db, tx, true, 2, 100, 150);
            var a = f.store.create("stream_a");
            var b = f.store.create("stream_b");
            f.db.update(
                    "UPDATE agent_session SET tenant_id='tenant-a' WHERE session_id IN (?,?)",
                    a.session_id(),
                    b.session_id());
            gov.update("tenant-a", new TenantGovernance.Policy(2, 100, 150));
            try (var threads = Executors.newVirtualThreadPerTaskExecutor()) {
                var gate = new CountDownLatch(1);
                var results = new ArrayList<Future<Boolean>>();
                for (int i = 0; i < 12; i++) {
                    String session = i % 2 == 0 ? a.session_id() : b.session_id();
                    results.add(
                            threads.submit(
                                    () -> {
                                        gate.await();
                                        try {
                                            gov.session(
                                                    session,
                                                    () -> {
                                                        gov.reserve(session, 20, 1704067200000L);
                                                        return null;
                                                    });
                                            return true;
                                        } catch (TenantGovernance.Limited ex) {
                                            return false;
                                        }
                                    }));
                }
                gate.countDown();
                int successes = 0;
                for (var future : results) if (future.get(10, TimeUnit.SECONDS)) successes++;
                assertEquals(5, successes);
            }
            assertEquals(
                    200,
                    f.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_tenant_usage", Integer.class));
            var reopened = new TenantGovernance(f.db, tx, true, 2, 100, 150);
            reopened.session(
                    a.session_id(),
                    () -> {
                        reopened.reserve(a.session_id(), 50, 1704153600000L);
                        return null;
                    });
            assertThrows(
                    TenantGovernance.Limited.class,
                    () ->
                            reopened.session(
                                    b.session_id(),
                                    () -> {
                                        reopened.reserve(b.session_id(), 1, 1704240000000L);
                                        return null;
                                    }));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_tenant_usage WHERE"
                                    + " period_key='d:2024-01-03'",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void modelRequestAndTenantReservationsCommitTogether(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var tx =
                    new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var gov = new TenantGovernance(f.db, tx, true, 2, 500, 1000);
            var security =
                    new SessionSecurity(
                            f.db,
                            new ObjectMapper(),
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            ReflectionTestUtils.setField(f.store, "security", security);
            ReflectionTestUtils.setField(f.store, "governance", gov);
            var identity =
                    new SessionSecurity.Identity(
                            "budget-tenant",
                            "alice",
                            Set.of("runs:read", "runs:execute", "knowledge:read"),
                            Map.of(),
                            System.currentTimeMillis() + 60000);
            var c = f.store.create("model_budget", identity);
            var binding = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "model request"))
                                    .runId(),
                            "worker",
                            10000);
            var budget = new ModelBudget(f.db, f.store, new ModelSettings());
            ReflectionTestUtils.setField(budget, "governance", gov);
            try (var scope = budget.open(run)) {
                ModelBudget.reserve(200, 200, "chat");
                assertThrows(
                        TenantGovernance.Limited.class, () -> ModelBudget.reserve(50, 100, "plan"));
            }
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            run.id()));
            assertEquals(
                    800,
                    f.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_tenant_usage", Integer.class));
            var ledger = new org.streamagent.infrastructure.persistence.ToolLedger(f.db, f.store);
            ledger.start(run, 1, "write_pending", "memory_put", "{}", "schema", true);
            f.store.refreshIdentity(
                    c.session_id(),
                    c.resume_token(),
                    c.client_stream_id(),
                    new SessionSecurity.Identity(
                            identity.tenant(),
                            identity.user(),
                            Set.of("runs:read"),
                            Map.of(),
                            identity.expiresAt()));
            assertEquals("CANCELLED", f.store.run(run.id()).status());
            assertFalse(f.store.active(run));
            assertEquals(
                    "UNKNOWN", ledger.calls(c.session_id(), run.id()).getFirst().get("status"));
            assertTrue(
                    f.store.events(c.session_id(), 0, 100).stream()
                            .anyMatch(
                                    e ->
                                            e.getType().equals("generation.cancelled")
                                                    && e.getGenerationId().equals(run.id())));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void admissionDeduplicationAndUserRevocation(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var tx =
                    new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource()));
            var gov = new TenantGovernance(f.db, tx, true, 1, 1000, 2000);
            ReflectionTestUtils.setField(gov, "store", f.store);
            var security =
                    new SessionSecurity(
                            f.db,
                            new ObjectMapper(),
                            true,
                            SessionSecurityTest.SECRET,
                            "test-issuer",
                            "test-app");
            ReflectionTestUtils.setField(f.store, "security", security);
            ReflectionTestUtils.setField(f.store, "governance", gov);
            var alice =
                    new SessionSecurity.Identity(
                            "tenant-a",
                            "alice",
                            Set.of("runs:read", "runs:execute"),
                            Map.of(),
                            System.currentTimeMillis() + 60000);
            var a = f.store.create("stream_a", alice);
            var b = f.store.create("stream_b", alice);
            var c =
                    f.store.create(
                            "stream_c",
                            new SessionSecurity.Identity(
                                    "tenant-b",
                                    "bob",
                                    alice.permissions(),
                                    Map.of(),
                                    alice.expiresAt()));
            var ba = f.store.attach(a.session_id(), a.resume_token(), a.client_stream_id(), 0);
            var bb = f.store.attach(b.session_id(), b.resume_token(), b.client_stream_id(), 0);
            var bc = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            var command = DurableStoreTest.command(1, "first");
            var first = f.store.accept(ba, command);
            assertTrue(f.store.accept(ba, command).duplicate());
            assertThrows(
                    TenantGovernance.Limited.class,
                    () -> f.store.accept(bb, DurableStoreTest.command(1, "blocked")));
            assertNotNull(f.store.accept(bc, DurableStoreTest.command(1, "other tenant")));
            f.store.revoke(a.session_id());
            assertNotNull(f.store.accept(bb, DurableStoreTest.command(1, "released slot")));
            gov.block("tenant-a", "alice", true);
            assertFalse(f.store.owns(bb));
            assertEquals("CANCELLED", f.store.run(first.runId()).status());
            assertThrows(
                    org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class,
                    () -> f.store.create("blocked_user", alice));
            gov.block("tenant-a", "alice", false);
            assertThrows(
                    org.streamagent.infrastructure.persistence.DurableStore.ProtocolException.class,
                    () -> security.identity(b.session_id()));
            assertNotNull(f.store.create("new_login", alice));
            assertEquals(
                    2,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_admin_audit WHERE action_name LIKE"
                                    + " 'identity_%'",
                            Integer.class));
        }
    }
}
