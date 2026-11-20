package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.streamagent.GenericContextRetentionTest.*;
import static org.streamagent.domain.access.ContextResourceUsage.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.worker.execution.ContextResourceMaintenance;

import java.util.*;
import java.util.concurrent.*;

class GenericContextConcurrencyTest {
    static void await(CountDownLatch l) {
        try {
            assertTrue(l.await(5, TimeUnit.SECONDS));
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(e);
        }
    }

    @Test
    void actualReadTransactionAndCleanupSerializeWithoutReturningAnEmptyOrPartialBody()
            throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var r = f.upload("read");
            f.age();
            var read = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var reader =
                    pool.submit(
                            () ->
                                    f.tx.execute(
                                            s -> {
                                                var content =
                                                        f.resources.content(
                                                                f.caller, r.resource_id());
                                                read.countDown();
                                                await(release);
                                                return content;
                                            }));
            try {
                await(read);
                var result = f.cleaner(false, 32).cleanup();
                assertEquals(1, result.skipped());
                assertEquals(0, result.purged());
                release.countDown();
                assertEquals("private read", reader.get(5, TimeUnit.SECONDS).get("text"));
                assertEquals(1, f.clean().purged());
                assertEquals(
                        410,
                        assertThrows(
                                        ApiProblem.class,
                                        () -> f.resources.content(f.caller, r.resource_id()))
                                .status);
            } finally {
                release.countDown();
                reader.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @Test
    void referenceAdmissionCommitsBeforeCleanupAndRollbackNeverCreatesAHiddenOwner()
            throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var r = f.upload("bind");
            var owner = f.provider.create(f.caller, Kind.ARTIFACT, "active", f.base.store.now());
            f.age();
            var bound = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var binder =
                    pool.submit(
                            () ->
                                    f.tx.execute(
                                            s -> {
                                                f.references().bind(f.caller, r, owner);
                                                bound.countDown();
                                                await(release);
                                                return null;
                                            }));
            try {
                await(bound);
                assertEquals(1, f.cleaner(false, 32).cleanup().skipped());
                release.countDown();
                binder.get(5, TimeUnit.SECONDS);
                assertEquals(0, f.clean().purged());
                assertNotNull(f.body(r));
            } finally {
                release.countDown();
                binder.get(5, TimeUnit.SECONDS);
            }
            var orphan = f.upload("rolled-back");
            var ref = f.provider.create(f.caller, Kind.ARTIFACT, "rollback", f.base.store.now());
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.tx.execute(
                                    s -> {
                                        f.references().bind(f.caller, orphan, ref);
                                        throw new IllegalStateException("fixture rollback");
                                    }));
            assertEquals(1, f.count("agent_context_reference"));
            assertEquals(1, f.clean().purged());
            assertNull(f.body(orphan));
            assertNotNull(f.body(r));
        }
    }

    @Test
    void twoCleanupProcessesCommitExactlyOneRetirementAndReceiptThenAllowQuotaReuse()
            throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            ReflectionTestUtils.setField(
                    f.resources, "storagePolicy", new ContextStoragePolicy(1, 1024, 1, 1024));
            var r = f.upload("race");
            f.age();
            var start = new CountDownLatch(1);
            var a = f.cleaner(false, 32);
            var b = f.cleaner(false, 32);
            var one =
                    pool.submit(
                            () -> {
                                await(start);
                                return a.cleanup();
                            });
            var two =
                    pool.submit(
                            () -> {
                                await(start);
                                return b.cleanup();
                            });
            start.countDown();
            var x = one.get(5, TimeUnit.SECONDS);
            var y = two.get(5, TimeUnit.SECONDS);
            assertEquals(1, x.purged() + y.purged());
            assertEquals(0, x.failed() + y.failed());
            assertEquals(1, f.count("agent_context_retirement"));
            assertNull(f.body(r));
            assertDoesNotThrow(() -> f.upload("next"));
        }
    }

    @Test
    void independentTenantScopesPreserveForeignAndCorruptedReferencesWhileEligibleTenantReclaims()
            throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            f.enable();
            dropReview(f.base.db);
            var resources = ContextResourcesTest.resources(f);
            var a = f.caller("a", "one");
            var b = f.caller("b", "two");
            var c = f.caller("a", "three");
            var one = ContextResourceRetentionTest.upload(resources, a, "same");
            var two = ContextResourceRetentionTest.upload(resources, b, "same");
            var three = ContextResourceRetentionTest.upload(resources, c, "same");
            String task = ContextResourceRetentionTest.task(f, a, "task", one);
            f.base.store.complete(
                    f.base.store.claim(ContextResourceRetentionTest.run(f, task), "fixture", 60000),
                    "{\"answer\":\"ok\"}");
            // Same app, different tenant/subject is still not the resource owner.
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET"
                        + " business_tenant='b',business_subject='two',tenant_hash=?,subject_hash=?"
                        + " WHERE resource_id=?",
                    ApiAccess.hash("b"),
                    ApiAccess.hash("two"),
                    one.resource_id());
            String live = ContextResourceRetentionTest.task(f, c, "live", three);
            var timed = org.mockito.Mockito.spy(f.base.store);
            org.mockito.Mockito.doReturn(f.base.store.now() + 120000).when(timed).now();
            var gc =
                    new ContextResourceRetention(
                            f.base.db,
                            ContextResourceRetentionTest.tx(f),
                            timed,
                            1000,
                            1000,
                            false,
                            32,
                            1000);
            var p = registry(List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of())));
            ReflectionTestUtils.setField(gc, "policies", p);
            assertEquals(1, gc.cleanup().purged());
            assertNull(ContextResourceRetentionTest.body(f, two));
            assertNotNull(ContextResourceRetentionTest.body(f, one));
            assertNotNull(ContextResourceRetentionTest.body(f, three));
            assertEquals(
                    404,
                    assertThrows(ApiProblem.class, () -> resources.content(a, two.resource_id()))
                            .status);
            assertEquals(
                    "CREATED",
                    f.base.store.run(ContextResourceRetentionTest.run(f, live)).status());
        }
    }

    @Test
    void unknownDanglingAndVersionMismatchedBindingsPinWhileRunReadsRejectMissingAttachments()
            throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("dangling");
            String task = f.submit(r, "task");
            var run = f.claim(task);
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            f.base.db.execute("SET REFERENTIAL_INTEGRITY FALSE");
            f.base.db.update(
                    "UPDATE agent_api_task_context SET task_id=? WHERE task_id=?",
                    UUID.randomUUID().toString(),
                    task);
            assertEquals(0, f.clean().purged());
            f.base.db.update(
                    "UPDATE agent_api_task_context SET task_id=?,revision=2 WHERE resource_id=?",
                    task,
                    r.resource_id());
            assertEquals(0, f.clean().purged());
            assertThrows(
                    IllegalStateException.class,
                    () -> f.resources.forRun(f.base.store.run(run.id())));
            f.base.db.update(
                    "UPDATE agent_api_task_context SET resource_id=? WHERE task_id=?",
                    UUID.randomUUID().toString(),
                    task);
            assertThrows(
                    IllegalStateException.class,
                    () -> f.resources.forRun(f.base.store.run(run.id())));
            f.base.db.execute("SET REFERENTIAL_INTEGRITY TRUE");
        }
    }

    @Test
    void configuredWorkerMaintenanceUsesActualRegistryAndCountsProviderFailuresWithoutLeakingIds()
            throws Exception {
        var meters = new SimpleMeterRegistry();
        try (var f = new Fixture()) {
            var bad = f.upload("bad");
            var good = f.upload("good");
            f.provider.failures.add(bad.resource_id());
            f.age();
            var maintenance = new ContextResourceMaintenance(f.cleaner(false, 32), meters);
            maintenance.cleanup();
            assertEquals(1, meters.get("agent.api.context.cleanup.failed").counter().count());
            assertEquals(1, meters.get("agent.api.context.cleanup.purged").counter().count());
            assertEquals(
                    1,
                    meters.get("agent.api.context.cleanup.purged.bytes").counter().count()
                            / "private good"
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8)
                                    .length);
            assertNotNull(f.body(bad));
            assertNull(f.body(good));
            assertTrue(meters.getMeters().stream().allMatch(m -> m.getId().getTags().size() == 1));
        }
    }

    @Test
    void logicalDeleteCannotBypassAdditionalOwnersOrUnavailableProofProviders() throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("owned-delete");
            var owner = f.provider.create(f.caller, Kind.ARTIFACT, "owner", f.base.store.now());
            f.references().bind(f.caller, r, owner);
            assertEquals(true, f.resources.delete(f.caller, r.resource_id()).get("body_retained"));
            assertNotNull(f.body(r));
            f.provider.finish(owner, "COMPLETED", f.base.store.now());
            assertEquals(1, f.clean().purged());
            var outage = f.upload("outage-delete");
            f.provider.failures.add(outage.resource_id());
            assertEquals(
                    true, f.resources.delete(f.caller, outage.resource_id()).get("body_retained"));
            assertNotNull(f.body(outage));
            assertEquals(1, f.clean().failed());
            assertNotNull(f.body(outage));
        }
    }

    @Test
    void genuineCancellationFenceCanRetireButInventedFencingEpochWithoutJournalCannot()
            throws Exception {
        try (var f = new Fixture()) {
            var one = f.upload("genuine");
            String task = f.submit(one, "task");
            f.finish(task, "CANCELLED");
            assertEquals(1, f.clean().purged());
            var two = f.upload("forged");
            String t = f.submit(two, "forged-task");
            f.finish(t, "CANCELLED");
            f.base.db.update(
                    "DELETE FROM agent_run_transition WHERE run_id=?",
                    ContextResourceRetentionTest.run(f, t));
            assertEquals(0, f.clean().purged());
            assertNotNull(f.body(two));
        }
    }
}
