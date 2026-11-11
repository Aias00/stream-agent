package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.OrganizationAccess;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.domain.security.UserLogins;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;
import java.util.stream.Stream;

class ConnectionCheckpointTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void hundredsOfIdleConnectionsShareOneMetadataSelectAndOneDatabaseClockRead(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var bindings = new ArrayList<DurableStore.Binding>();
            for (int i = 0; i < 200; i++) bindings.add(DurableStoreTest.bind(f.store));
            var first = bindings.getFirst();
            f.store.accept(first, DurableStoreTest.command(1, "checkpoint high water"));
            var counted = spy(f.db);
            ReflectionTestUtils.setField(f.store, "db", counted);
            long beforeRead = System.nanoTime();
            var checkpoints = f.store.connectionCheckpoints(bindings, List.of());
            long afterRead = System.nanoTime();
            assertTrue(
                    checkpoints.get(first).readStartedAtNanos() >= beforeRead
                            && checkpoints.get(first).readStartedAtNanos() <= afterRead);
            assertEquals(200, checkpoints.size());
            assertEquals(1, checkpoints.get(first).highWater());
            verify(counted, times(1)).queryForList(anyString(), any(Object[].class));
            // DatabaseClock now uses a connection callback for timezone-safe epoch reads;
            // the shared batch must still perform only one clock read, not one per binding.
            verify(counted, times(1))
                    .execute(any(org.springframework.jdbc.core.ConnectionCallback.class));
            assertEquals(Long.MAX_VALUE, checkpoints.get(first).validUntil());
            var replaced =
                    new DurableStore.Binding(
                            first.sessionId(),
                            first.epoch() + 1,
                            first.expected(),
                            first.highWater(),
                            first.floor());
            f.db.update(
                    "UPDATE agent_session SET connection_epoch=connection_epoch+1 WHERE"
                            + " session_id=?",
                    first.sessionId());
            var pair = f.store.connectionCheckpoints(List.of(first, replaced), List.of());
            assertFalse(pair.containsKey(first));
            assertTrue(pair.containsKey(replaced));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.store.connectionCheckpoints(
                                    Collections.nCopies(513, first), List.of()));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> f.store.connectionCheckpoints(List.of(first), List.of(replaced)));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void everyManagedRevocationFencesTimedReplayWithoutRepeatingPerConnectionPolicyQueries(
            String backend) {
        for (String change :
                List.of(
                        "permission",
                        "member",
                        "role",
                        "organization",
                        "logout",
                        "password",
                        "disabled",
                        "blocked",
                        "session")) {
            try (var f = new DurableStoreTest.Fixture(backend)) {
                var s = new UserLoginsTest.Setup(f);
                var account = s.create("alice", false);
                var issued = s.login("alice");
                var identity = s.identity(issued);
                var c = f.store.create("fencing_" + change, identity);
                var binding =
                        f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
                assertTrue(
                        f.store
                                .connectionCheckpoints(List.of(binding), List.of())
                                .containsKey(binding));
                switch (change) {
                    case "permission" ->
                            s.organization.base.policy.update(
                                    "team",
                                    account.userId(),
                                    Set.of("runs:execute"),
                                    Set.of("default"),
                                    0,
                                    "admin");
                    case "member" -> {
                        var member = s.organization.org.member("team", account.userId());
                        s.organization.org.updateMember(
                                "team",
                                new OrganizationAccess.Member(
                                        member.userId(),
                                        member.revision(),
                                        member.displayName(),
                                        false,
                                        member.roleIds(),
                                        0),
                                "admin");
                    }
                    case "role" -> {
                        var role = s.organization.org.role("team", "member");
                        s.organization.org.updateRole(
                                "team",
                                new OrganizationAccess.Role(
                                        role.id(),
                                        role.revision(),
                                        role.name(),
                                        true,
                                        Set.of("runs:execute"),
                                        null,
                                        0),
                                "admin");
                    }
                    case "organization" -> {
                        var org = s.organization.org.organization("team");
                        s.organization.org.update(
                                new OrganizationAccess.Organization(
                                        "team", org.revision(), org.name(), true, false, 0),
                                "admin");
                    }
                    case "logout" ->
                            s.logins.logout(
                                    issued.cookie(), "Bearer " + s.token(issued), s.csrf(issued));
                    case "password" ->
                            s.logins.resetPassword(
                                    "team",
                                    account.userId(),
                                    new UserLogins.Password(
                                            UserLoginsTest.CHANGED, true, account.revision()),
                                    "admin");
                    case "disabled" ->
                            s.logins.update(
                                    "team",
                                    account.userId(),
                                    account.revision(),
                                    "disabled",
                                    false,
                                    "admin");
                    case "blocked" ->
                            s.organization.base.governance.block(
                                    "team", account.userId(), true, "admin");
                    case "session" -> f.store.revoke(c.session_id());
                }
                assertFalse(
                        f.store
                                .connectionCheckpoints(List.of(binding), List.of(binding))
                                .containsKey(binding),
                        change);
                assertFalse(f.store.owns(binding), change);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void batchRenewalExtendsOnlyLiveEpochsAndDoesNotResurrectExpiredLeasesOrIdentities(
            String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new UserLoginsTest.Setup(f);
            s.create("alice", false);
            var identity = s.identity(s.login("alice"));
            var bindings = new ArrayList<DurableStore.Binding>();
            for (int i = 0; i < 5; i++) {
                var c = f.store.create("renew_" + i, identity);
                bindings.add(
                        f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0));
            }
            long at = f.store.now();
            for (var b : bindings)
                f.db.update(
                        "UPDATE agent_session SET connection_lease_until=? WHERE session_id=?",
                        at + 1000,
                        b.sessionId());
            f.db.update(
                    "UPDATE agent_session SET connection_lease_until=1 WHERE session_id=?",
                    bindings.get(1).sessionId());
            f.db.update(
                    "UPDATE agent_session SET connection_epoch=connection_epoch+1 WHERE"
                            + " session_id=?",
                    bindings.get(2).sessionId());
            f.db.update(
                    "UPDATE agent_session SET identity_expires_at=1 WHERE session_id=?",
                    bindings.get(3).sessionId());
            f.db.update(
                    "DELETE FROM agent_session WHERE session_id=?", bindings.get(4).sessionId());
            var checkpoints = f.store.connectionCheckpoints(bindings, bindings);
            assertEquals(Set.of(bindings.getFirst()), checkpoints.keySet());
            assertTrue(checkpoints.get(bindings.getFirst()).renewed());
            assertTrue(checkpoints.get(bindings.getFirst()).validUntil() > at + 2000);
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            bindings.get(1).sessionId()));
            assertEquals(
                    at + 1000,
                    f.db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            bindings.get(2).sessionId()));
            assertEquals(
                    at + 1000,
                    f.db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            bindings.get(3).sessionId()));
        }
    }

    @SuppressWarnings("unchecked")
    @ParameterizedTest
    @MethodSource("databases")
    void metadataReadTimestampExcludesTimeSpentWaitingInRenewal(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var s = new UserLoginsTest.Setup(f);
            s.create("alice", false);
            var identity = s.identity(s.login("alice"));
            var credentials = f.store.create("delayed_renewal", identity);
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var original = s.organization.base.governance;
            var governance = spy(original);
            var afterWait = new java.util.concurrent.atomic.AtomicLong();
            doAnswer(
                            call -> {
                                Collection<String> tenants = call.getArgument(0);
                                Function<Set<String>, Object> action = call.getArgument(1);
                                return original.withRenewableTenants(
                                        tenants,
                                        lockedTenants -> {
                                            try {
                                                Thread.sleep(1100);
                                            } catch (InterruptedException ex) {
                                                Thread.currentThread().interrupt();
                                                throw new IllegalStateException(ex);
                                            }
                                            afterWait.set(System.nanoTime());
                                            return action.apply(lockedTenants);
                                        });
                            })
                    .when(governance)
                    .withRenewableTenants(anyCollection(), any());
            ReflectionTestUtils.setField(f.store, "governance", governance);
            var checkpoint =
                    f.store.connectionCheckpoints(List.of(binding), List.of(binding)).get(binding);
            assertNotNull(checkpoint);
            assertTrue(checkpoint.readStartedAtNanos() >= afterWait.get());
            assertTrue(checkpoint.readStartedAtNanos() <= System.nanoTime());
        }
    }

    @SuppressWarnings("unchecked")
    @ParameterizedTest
    @MethodSource("databases")
    void batchRenewalHoldsTenantAdmissionLockAndChecksExpiryAfterWaitingForThatLock(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var s = new UserLoginsTest.Setup(f);
            s.create("alice", false);
            var identity = s.identity(s.login("alice"));
            var first = f.store.create("renew_before_admit", identity);
            var old =
                    f.store.attach(
                            first.session_id(), first.resume_token(), first.client_stream_id(), 0);
            var next = f.store.create("new_admission", identity);
            s.organization.base.governance.updateResources(
                    "team", new TenantGovernance.Resources(1, 1), "admin");
            var original = s.organization.base.governance;
            var governance = spy(original);
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            doAnswer(
                            call -> {
                                Collection<String> tenants = call.getArgument(0);
                                Function<Set<String>, Object> action = call.getArgument(1);
                                return original.withRenewableTenants(
                                        tenants,
                                        lockedTenants -> {
                                            locked.countDown();
                                            try {
                                                if (!release.await(5, TimeUnit.SECONDS))
                                                    throw new IllegalStateException(
                                                            "test latch timed out");
                                            } catch (InterruptedException ex) {
                                                throw new IllegalStateException(ex);
                                            }
                                            return action.apply(lockedTenants);
                                        });
                            })
                    .when(governance)
                    .withRenewableTenants(anyCollection(), any());
            ReflectionTestUtils.setField(f.store, "governance", governance);
            var renewed =
                    pool.submit(() -> f.store.connectionCheckpoints(List.of(old), List.of(old)));
            assertTrue(locked.await(5, TimeUnit.SECONDS));
            var started = new CountDownLatch(1);
            var admitted =
                    pool.submit(
                            () -> {
                                started.countDown();
                                return f.store.attach(
                                        next.session_id(),
                                        next.resume_token(),
                                        next.client_stream_id(),
                                        0);
                            });
            try {
                assertTrue(started.await(3, TimeUnit.SECONDS));
                assertThrows(
                        TimeoutException.class, () -> admitted.get(100, TimeUnit.MILLISECONDS));
                f.db.update(
                        "UPDATE agent_session SET connection_lease_until=1 WHERE session_id=?",
                        old.sessionId());
            } finally {
                release.countDown();
            }
            assertTrue(renewed.get(5, TimeUnit.SECONDS).isEmpty());
            var binding = admitted.get(5, TimeUnit.SECONDS);
            assertTrue(f.store.owns(binding));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_session WHERE tenant_id='team' AND"
                                    + " connection_lease_until>?",
                            Integer.class,
                            f.store.now()));
        }
    }
}
