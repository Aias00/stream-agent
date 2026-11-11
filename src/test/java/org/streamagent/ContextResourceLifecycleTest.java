package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;

class ContextResourceLifecycleTest {
    @Test
    void releaseRejectsActiveReferencesAndPreservesReceiptAfterTerminalRetirement()
            throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            f.enable();
            var owner = f.caller("tenant-a", "subject-a");
            var other = f.caller("tenant-a", "subject-b");
            var resources = ContextResourcesTest.resources(f);
            ReflectionTestUtils.setField(
                    resources, "storagePolicy", new ContextStoragePolicy(2, 1024, 1, 1024));
            var uploaded =
                    resources.upload(owner, "one", ContextResourcesTest.text("original evidence"));
            var ref = ContextResourcesTest.ref(uploaded);
            assertEquals(
                    "original evidence", resources.content(owner, ref.resource_id()).get("text"));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.content(other, ref.resource_id()))
                            .status);
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.release(other, ref.resource_id()))
                            .status);
            String task =
                    (String)
                            f.tasks
                                    .submit(owner, "task", ContextResourcesTest.request(f, ref))
                                    .get("id");
            assertEquals(
                    "CONTEXT_RESOURCE_IN_USE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.release(owner, ref.resource_id()))
                            .code);
            assertEquals(
                    "CONTEXT_STORAGE_LIMITED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            resources.upload(
                                                    owner,
                                                    "blocked",
                                                    ContextResourcesTest.text("new")))
                            .code);
            var run = ContextResourcesTest.run(f, task);
            f.base.store.complete(
                    f.base.store.claim(run.id(), "worker", 60000), "{\"answer\":\"ok\"}");
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
            var released = resources.release(owner, ref.resource_id());
            assertEquals(false, released.get("body_retained"));
            assertEquals(released, resources.release(owner, ref.resource_id()));
            assertEquals(ref.sha256(), resources.metadata(owner, ref.resource_id()).get("sha256"));
            assertEquals(
                    410,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.content(owner, ref.resource_id()))
                            .status);
            assertEquals(
                    410,
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.tasks.submit(
                                                    owner,
                                                    "new-task-old-ref",
                                                    ContextResourcesTest.request(f, ref)))
                            .status);
            assertEquals(
                    task,
                    f.tasks.submit(owner, "task", ContextResourcesTest.request(f, ref)).get("id"));
            assertEquals(
                    ref.resource_id(),
                    resources
                            .upload(owner, "one", ContextResourcesTest.text("original evidence"))
                            .get("resource_id"));
            assertDoesNotThrow(
                    () -> resources.upload(owner, "next", ContextResourcesTest.text("new")));
            assertEquals(false, resources.usage(owner).get("historical_receipts_consume_capacity"));
        }
    }

    @Test
    void finishedStatusWithLiveLeaseStillPinsBody() throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            var owner = f.caller("", "");
            var resources = ContextResourcesTest.resources(f);
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(owner, "one", ContextResourcesTest.text("evidence")));
            String task =
                    (String)
                            f.tasks
                                    .submit(owner, "task", ContextResourcesTest.request(f, ref))
                                    .get("id");
            f.base.db.update(
                    "UPDATE agent_run SET status='COMPLETED',finished_at=?,lease_until=? WHERE"
                            + " run_id=?",
                    f.base.store.now(),
                    f.base.store.now() + 60000,
                    f.run(task));
            assertEquals(
                    "CONTEXT_RESOURCE_IN_USE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.release(owner, ref.resource_id()))
                            .code);
            assertNotNull(resources.content(owner, ref.resource_id()).get("text"));
        }
    }
}
