package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class TenantResourcesTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static final class Nodes implements AutoCloseable {
        final DurableStoreTest.Fixture fixture;
        final TenantGovernance governance;
        final DurableStore first, second;

        Nodes(String backend) {
            fixture = new DurableStoreTest.Fixture(backend);
            var tx =
                    new TransactionTemplate(
                            new DataSourceTransactionManager(fixture.db.getDataSource()));
            governance = new TenantGovernance(fixture.db, tx, true, 64, 1000000, 20000000);
            first = fixture.store;
            ReflectionTestUtils.setField(governance, "store", first);
            second = new DurableStore(fixture.db, tx, new ObjectMapper());
            for (var node : List.of(first, second)) {
                ReflectionTestUtils.setField(
                        node,
                        "security",
                        new SessionSecurity(
                                fixture.db,
                                new ObjectMapper(),
                                true,
                                SessionSecurityTest.SECRET,
                                "test-issuer",
                                "test-app"));
                ReflectionTestUtils.setField(
                        node,
                        "governance",
                        new TenantGovernance(fixture.db, tx, true, 64, 1000000, 20000000));
            }
        }

        DurableStore.Credentials session(String tenant) {
            return first.create(
                    UUID.randomUUID().toString(),
                    new SessionSecurity.Identity(
                            tenant,
                            "alice",
                            Set.of("runs:read", "runs:execute"),
                            Map.of(),
                            System.currentTimeMillis() + 120000));
        }

        DurableStore.Binding attach(DurableStore node, DurableStore.Credentials c) {
            return node.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
        }

        String queued(String tenant, String text) {
            var c = session(tenant);
            return first.accept(attach(first, c), DurableStoreTest.command(1, text)).runId();
        }

        public void close() {
            fixture.close();
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void leasesSurviveNodeChangesAndStaleReleaseCannotDeleteAReconnectedLease(String backend) {
        try (var n = new Nodes(backend)) {
            n.governance.updateResources("tenant-a", new TenantGovernance.Resources(1, 1), "test");
            var a = n.session("tenant-a");
            var b = n.session("tenant-a");
            var other = n.session("tenant-A");
            var old = n.attach(n.first, a);
            assertThrows(TenantGovernance.Limited.class, () -> n.attach(n.second, b));
            assertNotNull(n.attach(n.second, other));
            var replacement = n.attach(n.second, a);
            assertFalse(n.first.owns(old));
            n.first.detach(old);
            assertFalse(n.first.renewConnection(old));
            assertTrue(n.second.owns(replacement));
            assertTrue(n.second.renewConnection(replacement));
            n.second.detach(replacement);
            assertFalse(n.second.owns(replacement));
            var current = n.attach(n.first, b);
            n.fixture.db.update(
                    "UPDATE agent_session SET connection_lease_until=1 WHERE session_id=?",
                    b.session_id());
            assertFalse(n.second.renewConnection(current));
            assertFalse(n.first.owns(current));
            assertEquals(
                    "stale_connection",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () ->
                                            n.first.accept(
                                                    current,
                                                    DurableStoreTest.command(1, "expired writer")))
                            .code);
            assertThrows(
                    DurableStore.ProtocolException.class, () -> n.first.acknowledge(current, 0, 0));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> n.first.discarded(current, "missing-run"));
            assertNotNull(n.attach(n.second, a));
            n.governance.block("tenant-a", "alice", true);
            assertEquals(
                    0,
                    n.fixture.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE tenant_id='tenant-a' AND"
                                    + " connection_lease_until>0",
                            Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentNodesCannotOverbookTenantConnectionsAndRejectedAttachDoesNotFenceOwner(
            String backend) throws Exception {
        try (var n = new Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            n.governance.updateResources(
                    "connections", new TenantGovernance.Resources(3, 2), "test");
            var sessions = new ArrayList<DurableStore.Credentials>();
            for (int i = 0; i < 12; i++) sessions.add(n.session("connections"));
            var gate = new CountDownLatch(1);
            var results = new ArrayList<Future<DurableStore.Binding>>();
            for (int i = 0; i < sessions.size(); i++) {
                var c = sessions.get(i);
                var node = i % 2 == 0 ? n.first : n.second;
                results.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    try {
                                        return n.attach(node, c);
                                    } catch (TenantGovernance.Limited ex) {
                                        return null;
                                    }
                                }));
            }
            gate.countDown();
            var accepted = new ArrayList<DurableStore.Binding>();
            for (var task : results) {
                var binding = task.get(15, TimeUnit.SECONDS);
                if (binding != null) accepted.add(binding);
            }
            assertEquals(3, accepted.size());
            for (var binding : accepted) assertTrue(n.second.owns(binding));
            assertEquals(
                    3,
                    n.fixture.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE tenant_id='connections' AND"
                                    + " connection_epoch=1",
                            Integer.class));
            assertEquals(
                    9,
                    n.fixture.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE tenant_id='connections' AND"
                                    + " connection_epoch=0 AND connection_lease_until=0",
                            Integer.class));
            n.governance.updateResources(
                    "connections", new TenantGovernance.Resources(1, 2), "test");
            for (var binding : accepted) assertTrue(n.first.renewConnection(binding));
            var ids = new HashSet<String>();
            accepted.forEach(binding -> ids.add(binding.sessionId()));
            var waiting =
                    sessions.stream()
                            .filter(c -> !ids.contains(c.session_id()))
                            .findFirst()
                            .orElseThrow();
            assertThrows(TenantGovernance.Limited.class, () -> n.attach(n.second, waiting));
            accepted.forEach(n.first::detach);
            assertNotNull(n.attach(n.second, waiting));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void executionSlotsAreSharedAcrossWorkersAndReleasedByTerminalState(String backend)
            throws Exception {
        try (var n = new Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            n.governance.updateResources("busy", new TenantGovernance.Resources(32, 3), "test");
            var queued = new ArrayList<String>();
            for (int i = 0; i < 12; i++) queued.add(n.queued("busy", "task" + i));
            String other = n.queued("quiet", "other tenant");
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<DurableStore.Run>>();
            for (int i = 0; i < queued.size(); i++) {
                String id = queued.get(i);
                var node = i % 2 == 0 ? n.first : n.second;
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return node.claim(id, UUID.randomUUID().toString(), 30000);
                                }));
            }
            gate.countDown();
            var running = new ArrayList<DurableStore.Run>();
            for (var attempt : attempts) {
                var run = attempt.get(15, TimeUnit.SECONDS);
                if (run != null) running.add(run);
            }
            assertEquals(3, running.size());
            assertEquals(List.of(other), n.second.candidates());
            assertNotNull(n.second.claim(other, "quiet-worker", 30000));
            n.first.complete(running.getFirst(), "done");
            var available = n.second.candidates();
            assertEquals(1, available.size());
            assertNotNull(n.second.claim(available.getFirst(), "replacement-worker", 30000));
            assertNull(
                    n.first.claim(
                            n.first.candidates().stream().findFirst().orElse(queued.getLast()),
                            "overbook",
                            30000));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void loweredExecutionLimitPreservesOwnersAndBlocksStaleCandidatesUntilOccupancyFalls(
            String backend) throws Exception {
        try (var n = new Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            n.governance.updateResources("resize", new TenantGovernance.Resources(32, 3), "test");
            var ids = new ArrayList<String>();
            for (int i = 0; i < 6; i++) ids.add(n.queued("resize", "task " + i));
            var running = new ArrayList<DurableStore.Run>();
            for (int i = 0; i < 3; i++)
                running.add(
                        Objects.requireNonNull(n.first.claim(ids.get(i), "original-" + i, 30000)));
            // A worker can retain a candidate after the administrator changes the policy.
            n.governance.updateResources("resize", new TenantGovernance.Resources(32, 4), "test");
            String staleCandidate = n.second.candidates().getFirst();
            n.governance.updateResources("resize", new TenantGovernance.Resources(32, 1), "test");
            for (var run : running) {
                assertTrue(n.second.active(run));
                assertTrue(n.first.renew(run, 30000));
            }
            for (int completed = 0; completed < 3; completed++) {
                assertTrue(n.second.candidates().isEmpty());
                assertNull(n.second.claim(staleCandidate, "stale-candidate", 30000));
                n.first.complete(running.get(completed), "done");
            }
            assertEquals(1, n.second.candidates().size());
            var gate = new CountDownLatch(1);
            var attempts = new ArrayList<Future<DurableStore.Run>>();
            for (int i = 3; i < 6; i++) {
                String id = ids.get(i);
                var node = i % 2 == 0 ? n.first : n.second;
                attempts.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return node.claim(id, UUID.randomUUID().toString(), 30000);
                                }));
            }
            gate.countDown();
            var accepted = new ArrayList<DurableStore.Run>();
            for (var attempt : attempts) {
                var run = attempt.get(15, TimeUnit.SECONDS);
                if (run != null) accepted.add(run);
            }
            assertEquals(
                    1,
                    accepted.size(),
                    "both nodes must use the new shared limit after existing work drains");
            assertTrue(n.first.renew(accepted.getFirst(), 30000));
            assertTrue(n.first.candidates().isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void candidatesOfferOneOldestRunPerTenantAndRotateAfterDispatch(String backend) {
        try (var n = new Nodes(backend)) {
            String a = n.queued("a", "oldest"),
                    a2 = n.queued("a", "next"),
                    b = n.queued("b", "new tenant");
            n.fixture.db.update("UPDATE agent_run SET created_at=10 WHERE run_id=?", a);
            n.fixture.db.update("UPDATE agent_run SET created_at=20 WHERE run_id=?", a2);
            n.fixture.db.update("UPDATE agent_run SET created_at=30 WHERE run_id=?", b);
            assertEquals(List.of(a, b), n.first.candidates());
            assertNotNull(n.first.claim(a, "first-worker", 30000));
            assertEquals(List.of(b, a2), n.second.candidates());
            n.governance.updateResources("a", new TenantGovernance.Resources(256, 1), "test");
            assertEquals(List.of(b), n.first.candidates());
            assertNull(n.second.claim(a2, "bypass-candidate-filter", 30000));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void saturatedTenantsCannotHideEligibleWorkBehindTheCandidatePage(String backend) {
        try (var n = new Nodes(backend)) {
            for (int i = 0; i < 33; i++) {
                String tenant = "saturated-" + i;
                n.governance.updateResources(tenant, new TenantGovernance.Resources(4, 1), "test");
                String running = n.queued(tenant, "running");
                assertNotNull(n.first.claim(running, "worker", 30000));
                n.queued(tenant, "waiting");
            }
            String eligible = n.queued("eligible", "must not starve");
            assertEquals(List.of(eligible), n.second.candidates());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void hotBacklogYieldsToQuietTenantsAcrossPagesAndCompetingNodeSnapshots(String backend)
            throws Exception {
        try (var n = new Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            n.governance.updateResources("hot", new TenantGovernance.Resources(256, 2), "test");
            var hot = new HashSet<String>();
            for (int i = 0; i < 48; i++) hot.add(n.queued("hot", "backlog " + i));
            // Make hot work older so fairness cannot accidentally come from creation order.
            n.fixture.db.update("UPDATE agent_run SET created_at=1");
            var quiet = new HashSet<String>();
            for (int i = 0; i < 40; i++) quiet.add(n.queued("quiet-" + i, "one request"));
            var served = new HashSet<String>();
            for (int round = 0; round < 2; round++) {
                var firstPage = n.first.candidates();
                var secondPage = n.second.candidates();
                assertFalse(firstPage.isEmpty());
                assertTrue(firstPage.size() <= 32);
                assertEquals(firstPage, secondPage);
                if (round == 0) assertEquals(32, firstPage.size());
                var gate = new CountDownLatch(1);
                var attempts = new ArrayList<Future<List<DurableStore.Run>>>();
                for (var node : List.of(n.first, n.second)) {
                    var page = node == n.first ? firstPage : secondPage;
                    attempts.add(
                            pool.submit(
                                    () -> {
                                        gate.await();
                                        var claimed = new ArrayList<DurableStore.Run>();
                                        for (String id : page) {
                                            var run =
                                                    node.claim(
                                                            id,
                                                            UUID.randomUUID().toString(),
                                                            30000);
                                            if (run != null) claimed.add(run);
                                        }
                                        return claimed;
                                    }));
                }
                gate.countDown();
                var claimed = new ArrayList<DurableStore.Run>();
                for (var attempt : attempts) claimed.addAll(attempt.get(30, TimeUnit.SECONDS));
                assertEquals(
                        new HashSet<>(firstPage),
                        claimed.stream()
                                .map(DurableStore.Run::id)
                                .collect(java.util.stream.Collectors.toSet()));
                assertEquals(
                        firstPage.size(),
                        claimed.size(),
                        "a stale candidate snapshot must not execute a run twice");
                for (var run : claimed) {
                    if (quiet.contains(run.id())) assertTrue(served.add(run.id()));
                    n.first.complete(run, "done");
                }
                // Replenishment is unnecessary: the old hot backlog still exceeds a candidate page.
                long remaining =
                        n.fixture.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run r JOIN agent_session s ON"
                                        + " s.session_id=r.session_id WHERE s.tenant_id='hot' AND"
                                        + " r.status='CREATED'",
                                Long.class);
                assertTrue(remaining > 32);
                if (served.containsAll(quiet)) break;
            }
            assertEquals(
                    quiet,
                    served,
                    "all initially quiet tenants must be offered work before draining the hot"
                            + " backlog");
            assertEquals(1, n.second.candidates().size());
            assertTrue(
                    hot.contains(n.second.candidates().getFirst()),
                    "the hot tenant must resume after quiet tenants finish");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void resourceChangeRollsBackWhenAuditCannotBePersisted(String backend) {
        try (var n = new Nodes(backend)) {
            var original = new TenantGovernance.Resources(7, 2);
            n.governance.updateResources("audited", original, "test");
            n.fixture.db.execute("DROP TABLE agent_admin_audit");
            assertThrows(
                    org.springframework.dao.DataAccessException.class,
                    () ->
                            n.governance.updateResources(
                                    "audited", new TenantGovernance.Resources(9, 3), "test"));
            assertEquals(original, n.governance.resources("audited"));
        }
    }
}
