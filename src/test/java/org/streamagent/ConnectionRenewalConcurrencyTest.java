package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.Function;

class ConnectionRenewalConcurrencyTest {
    @Test
    void overlappingTenantBatchesRenewDifferentSessionsWithoutWaitingForEachOther()
            throws Exception {
        String backend = System.getenv("MYSQL_TEST_URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                backend != null, "shared row locks require isolated MySQL");
        try (var n = new TenantResourcesTest.Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = n.session("tenant-a");
            var b = n.session("tenant-a");
            var first = n.attach(n.first, a);
            var second = n.attach(n.second, b);
            assertTrue(
                    n.first.connectionCheckpoints(List.of(first), List.of()).containsKey(first),
                    "fixture must start with a valid identity and lease");
            assertTrue(
                    n.second.connectionCheckpoints(List.of(second), List.of()).containsKey(second));
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var original = (TenantGovernance) ReflectionTestUtils.getField(n.first, "governance");
            var gate = spy(original);
            doAnswer(
                            call -> {
                                Collection<String> tenants = call.getArgument(0);
                                Function<Set<String>, Object> work = call.getArgument(1);
                                return original.withRenewableTenants(
                                        tenants,
                                        lockedTenants -> {
                                            entered.countDown();
                                            try {
                                                assertTrue(release.await(5, TimeUnit.SECONDS));
                                            } catch (InterruptedException error) {
                                                Thread.currentThread().interrupt();
                                                throw new IllegalStateException(error);
                                            }
                                            return work.apply(lockedTenants);
                                        });
                            })
                    .when(gate)
                    .withRenewableTenants(anyCollection(), any());
            ReflectionTestUtils.setField(n.first, "governance", gate);
            var held =
                    pool.submit(
                            () -> n.first.connectionCheckpoints(List.of(first), List.of(first)));
            try {
                assertTrue(entered.await(3, TimeUnit.SECONDS));
                var independent =
                        pool.submit(
                                () ->
                                        n.second.connectionCheckpoints(
                                                List.of(second), List.of(second)));
                assertTrue(
                        independent.get(1, TimeUnit.SECONDS).containsKey(second),
                        "unrelated session renewal should not wait on another renewal's tenant"
                                + " lock");
            } finally {
                release.countDown();
            }
            assertTrue(held.get(3, TimeUnit.SECONDS).containsKey(first));
        }
    }

    @Test
    void busyTenantDoesNotPreventOtherTenantsRenewingInTheSameBatch() throws Exception {
        String backend = System.getenv("MYSQL_TEST_URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                backend != null, "SKIP LOCKED requires isolated MySQL");
        try (var n = new TenantResourcesTest.Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var credentials = n.session("busy-tenant");
            var binding = n.attach(n.first, credentials);
            var freeCredentials = n.session("free-tenant");
            var free = n.attach(n.second, freeCredentials);
            long freeBefore =
                    n.fixture.db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            free.sessionId());
            long before =
                    n.fixture.db.queryForObject(
                            "SELECT connection_lease_until FROM agent_session WHERE session_id=?",
                            Long.class,
                            binding.sessionId());
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var admission =
                    pool.submit(
                            () ->
                                    n.governance.tenant(
                                            "busy-tenant",
                                            () -> {
                                                locked.countDown();
                                                try {
                                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException error) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(error);
                                                }
                                                return null;
                                            }));
            try {
                assertTrue(locked.await(3, TimeUnit.SECONDS));
                var read =
                        pool.submit(
                                () ->
                                        n.first.connectionCheckpoints(
                                                List.of(binding, free), List.of(binding, free)));
                var checkpoints = read.get(1, TimeUnit.SECONDS);
                var checkpoint = checkpoints.get(binding);
                assertTrue(checkpoints.get(free).renewed());
                assertTrue(
                        n.fixture.db.queryForObject(
                                        "SELECT connection_lease_until FROM agent_session WHERE"
                                                + " session_id=?",
                                        Long.class,
                                        free.sessionId())
                                > freeBefore);
                assertNotNull(checkpoint);
                assertFalse(checkpoint.renewed());
                assertEquals(
                        before,
                        n.fixture.db.queryForObject(
                                "SELECT connection_lease_until FROM agent_session WHERE"
                                        + " session_id=?",
                                Long.class,
                                binding.sessionId()));
            } finally {
                release.countDown();
            }
            admission.get(3, TimeUnit.SECONDS);
            assertTrue(
                    n.first
                            .connectionCheckpoints(List.of(binding), List.of(binding))
                            .get(binding)
                            .renewed());
            n.fixture.db.update(
                    "UPDATE agent_session SET connection_lease_until=1 WHERE session_id=?",
                    binding.sessionId());
            assertTrue(n.first.connectionCheckpoints(List.of(binding), List.of(binding)).isEmpty());
        }
    }

    @Test
    void skippedTenantRevocationIsVisibleAfterAnotherTenantGateWasAcquired() throws Exception {
        String backend = System.getenv("MYSQL_TEST_URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                backend != null, "SKIP LOCKED requires isolated MySQL");
        try (var n = new TenantResourcesTest.Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var busyCredentials = n.session("busy-tenant");
            var busy = n.attach(n.first, busyCredentials);
            var freeCredentials = n.session("free-tenant");
            var free = n.attach(n.second, freeCredentials);
            var writerLocked = new CountDownLatch(1);
            var revoke = new CountDownLatch(1);
            var readerLocked = new CountDownLatch(1);
            var read = new CountDownLatch(1);
            var original = (TenantGovernance) ReflectionTestUtils.getField(n.first, "governance");
            var gate = spy(original);
            doAnswer(
                            call -> {
                                Collection<String> tenants = call.getArgument(0);
                                Function<Set<String>, Object> action = call.getArgument(1);
                                return original.withRenewableTenants(
                                        tenants,
                                        lockedTenants -> {
                                            assertFalse(lockedTenants.contains("busy-tenant"));
                                            assertTrue(lockedTenants.contains("free-tenant"));
                                            readerLocked.countDown();
                                            try {
                                                assertTrue(read.await(5, TimeUnit.SECONDS));
                                            } catch (InterruptedException error) {
                                                Thread.currentThread().interrupt();
                                                throw new IllegalStateException(error);
                                            }
                                            return action.apply(lockedTenants);
                                        });
                            })
                    .when(gate)
                    .withRenewableTenants(anyCollection(), any());
            ReflectionTestUtils.setField(n.first, "governance", gate);
            var writer =
                    pool.submit(
                            () ->
                                    n.governance.tenant(
                                            "busy-tenant",
                                            () -> {
                                                writerLocked.countDown();
                                                try {
                                                    assertTrue(revoke.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException error) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(error);
                                                }
                                                n.fixture.db.update(
                                                        "UPDATE agent_session SET"
                                                            + " connection_epoch=connection_epoch+1,connection_lease_until=0"
                                                            + " WHERE session_id=?",
                                                        busy.sessionId());
                                                return null;
                                            }));
            try {
                assertTrue(writerLocked.await(3, TimeUnit.SECONDS));
                var reader =
                        pool.submit(
                                () ->
                                        n.first.connectionCheckpoints(
                                                List.of(busy, free), List.of(busy, free)));
                assertTrue(readerLocked.await(3, TimeUnit.SECONDS));
                revoke.countDown();
                writer.get(3, TimeUnit.SECONDS);
                read.countDown();
                var result = reader.get(3, TimeUnit.SECONDS);
                assertFalse(result.containsKey(busy));
                assertTrue(result.get(free).renewed());
            } finally {
                revoke.countDown();
                read.countDown();
            }
        }
    }

    @Test
    void exclusiveRevocationGateStillWaitsForSharedRenewal() throws Exception {
        String backend = System.getenv("MYSQL_TEST_URL");
        org.junit.jupiter.api.Assumptions.assumeTrue(
                backend != null, "shared row locks require isolated MySQL");
        try (var n = new TenantResourcesTest.Nodes(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            n.governance.tenant("tenant-a", () -> null);
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var renewal =
                    pool.submit(
                            () ->
                                    n.governance.withRenewableTenants(
                                            Set.of("tenant-a"),
                                            tenants -> {
                                                assertEquals(Set.of("tenant-a"), tenants);
                                                locked.countDown();
                                                try {
                                                    assertTrue(release.await(5, TimeUnit.SECONDS));
                                                } catch (InterruptedException error) {
                                                    Thread.currentThread().interrupt();
                                                    throw new IllegalStateException(error);
                                                }
                                                return null;
                                            }));
            try {
                assertTrue(locked.await(3, TimeUnit.SECONDS));
                var revoke =
                        pool.submit(
                                () ->
                                        n.governance.connectionRenewals(
                                                Set.of("tenant-a"), () -> true));
                assertThrows(TimeoutException.class, () -> revoke.get(100, TimeUnit.MILLISECONDS));
                release.countDown();
                assertTrue(revoke.get(3, TimeUnit.SECONDS));
                renewal.get(3, TimeUnit.SECONDS);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void renewableTenantGateRejectsAnExistingRepeatableReadSnapshot() {
        try (var n = new TenantResourcesTest.Nodes("h2")) {
            n.governance.tenant(
                    "tenant-a",
                    () -> {
                        assertThrows(
                                IllegalStateException.class,
                                () ->
                                        n.governance.withRenewableTenants(
                                                Set.of("tenant-a"), tenants -> null));
                        return null;
                    });
        }
    }
}
