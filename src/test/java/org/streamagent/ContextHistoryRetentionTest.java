package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;

class ContextHistoryRetentionTest {
    static ContextHistoryRetention cleaner(ApiPlatformTest.Fixture f, String clients) {
        return new ContextHistoryRetention(
                f.base.db,
                new TransactionTemplate(
                        new DataSourceTransactionManager(f.base.db.getDataSource())),
                f.base.store,
                clients,
                1000,
                8);
    }

    static void age(ApiPlatformTest.Fixture f, String resource, String task) {
        long old = f.base.store.now() - 60000;
        f.base.db.update(
                "UPDATE agent_api_context_resource SET created_at=?,purged_at=? WHERE"
                        + " resource_id=?",
                old,
                old,
                resource);
        f.base.db.update(
                "UPDATE agent_run SET finished_at=?,lease_until=0 WHERE run_id=(SELECT run_id FROM"
                        + " agent_api_task WHERE task_id=?)",
                old,
                task);
    }

    @Test
    void unaccountedVersionedReceiptPinsHistoryAndPreservesBindingsResultsAndUsage()
            throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            var caller = f.caller("", "");
            var resources = ContextResourcesTest.resources(f);
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    caller,
                                    "original",
                                    ContextResourcesTest.text("historical evidence")));
            String task =
                    (String)
                            f.tasks
                                    .submit(caller, "task", ContextResourcesTest.request(f, ref))
                                    .get("id");
            var run = f.base.store.claim(f.run(task), "worker", 60000);
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
            resources.release(caller, ref.resource_id());
            age(f, ref.resource_id(), task);
            f.base.db.update(
                    "INSERT INTO agent_resource_snapshot VALUES(?,?,?,?,?,?,?,?)",
                    ref.resource_id(),
                    "alpha",
                    "source",
                    "git",
                    "a".repeat(64),
                    "b".repeat(40),
                    "c".repeat(64),
                    "d".repeat(64));
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_run_context(run_id,session_id,provenance,context_characters,created_at)"
                        + " VALUES(?,?,?,?,?)",
                    run.id(),
                    run.sessionId(),
                    "{\"context_resources\":[{\"resource_id\":\""
                            + ref.resource_id()
                            + "\",\"sha256\":\""
                            + ref.sha256()
                            + "\"}],\"model_mode\":\"compatible\"}",
                    1,
                    1);
            assertEquals(0, cleaner(f, "alpha").cleanup().deleted());
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_context WHERE task_id=?",
                            Integer.class,
                            task));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_resource_snapshot", Integer.class));
            assertNotNull(resources.metadata(caller, ref.resource_id()));
            assertEquals("VALIDATED", f.tasks.result(caller, task).get("validation"));
            assertNotNull(f.tasks.taskUsage(caller, task, 1));
            assertEquals(
                    ref.resource_id(),
                    resources
                            .upload(
                                    caller,
                                    "original",
                                    ContextResourcesTest.text("historical evidence"))
                            .get("resource_id"));
            assertEquals(
                    task,
                    f.tasks.submit(caller, "task", ContextResourcesTest.request(f, ref)).get("id"));
        }
    }

    @Test
    void pendingWorkReportAndHumanQuestionProtectCompletedTaskEvidence() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            var resources = ContextResourcesTest.resources(f);
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller, "source", ContextResourcesTest.text("evidence")));
            String work = f.create("review"), input = f.append(work);
            var receipt =
                    f.work.dispatch(
                            f.caller,
                            work,
                            input,
                            f.revision(work),
                            ContextResourcesTest.request(f, ref));
            String task = f.task(receipt);
            f.complete(task);
            String run =
                    f.base.db.queryForObject(
                            "SELECT run_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            task);
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run);
            assertEquals(
                    "CONTEXT_RESOURCE_IN_USE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.release(f.caller, ref.resource_id()))
                            .code);
            assertEquals(0, cleaner(f, "alpha").cleanup().deleted());
            f.work.report(
                    f.caller,
                    work,
                    "report",
                    f.revision(work),
                    (String) receipt.get("attempt_id"),
                    "WAITING_INPUT",
                    "Need confirmation");
            assertEquals(0, cleaner(f, "alpha").cleanup().deleted());
            assertEquals(
                    "CONTEXT_RESOURCE_IN_USE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.release(f.caller, ref.resource_id()))
                            .code);
            f.base.db.update(
                    "UPDATE agent_work_attention SET state='RESOLVED' WHERE work_id=?", work);
            resources.release(f.caller, ref.resource_id());
            age(f, ref.resource_id(), task);
            var clock = org.mockito.Mockito.spy(f.base.store);
            org.mockito.Mockito.doReturn(f.base.store.now() + 120000).when(clock).now();
            var history =
                    new ContextHistoryRetention(
                            f.base.db, ContextResourceRetentionTest.tx(f), clock, "alpha", 1000, 8);
            assertEquals(1, history.cleanup().deleted());
        }
    }

    @Test
    void ownerCanEndHistoryEarlyAfterBusinessCompletionButNotWhileBodyIsRetained()
            throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            var caller = f.caller("", "");
            var resources = ContextResourcesTest.resources(f);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    resources, "historyRetention", cleaner(f, "alpha"));
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    caller, "source", ContextResourcesTest.text("evidence")));
            assertEquals(
                    "CONTEXT_RESOURCE_BODY_RETAINED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.forget(caller, ref.resource_id()))
                            .code);
            String task =
                    (String)
                            f.tasks
                                    .submit(caller, "task", ContextResourcesTest.request(f, ref))
                                    .get("id");
            var run = f.base.store.claim(f.run(task), "worker", 60000);
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run.id());
            resources.release(caller, ref.resource_id());
            assertEquals(
                    0, cleaner(f, "alpha").cleanup().deleted(), "ordinary TTL has not elapsed");
            assertEquals(true, resources.forget(caller, ref.resource_id()).get("history_expired"));
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.metadata(caller, ref.resource_id()))
                            .status);
            assertEquals("VALIDATED", f.tasks.result(caller, task).get("validation"));
        }
    }

    @Test
    void stoppedBusinessWorkWithoutReportDoesNotManufactureRetirementProof() throws Exception {
        try (var f = new WorkItemsTest.Fixture("h2")) {
            var resources = ContextResourcesTest.resources(f);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    resources, "historyRetention", cleaner(f, "alpha"));
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    f.caller, "source", ContextResourcesTest.text("evidence")));
            String work = f.create("review"), input = f.append(work);
            var receipt =
                    f.work.dispatch(
                            f.caller,
                            work,
                            input,
                            f.revision(work),
                            ContextResourcesTest.request(f, ref));
            String task = f.task(receipt);
            f.complete(task);
            f.base.db.update(
                    "UPDATE agent_run SET lease_until=0 WHERE run_id=(SELECT run_id FROM"
                            + " agent_api_task WHERE task_id=?)",
                    task);
            assertEquals(
                    "CONTEXT_RESOURCE_IN_USE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.release(f.caller, ref.resource_id()))
                            .code);
            assertEquals(
                    "CONTEXT_RESOURCE_BODY_RETAINED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.forget(f.caller, ref.resource_id()))
                            .code);
            f.work.transition(
                    f.caller,
                    work,
                    "stop",
                    f.revision(work),
                    "STOP",
                    "Business completed externally");
            assertEquals(
                    "CONTEXT_RESOURCE_IN_USE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.release(f.caller, ref.resource_id()))
                            .code);
            assertEquals(
                    "CONTEXT_RESOURCE_BODY_RETAINED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.forget(f.caller, ref.resource_id()))
                            .code);
            assertNotNull(resources.content(f.caller, ref.resource_id()).get("text"));
        }
    }

    @Test
    void unexpiredEvidenceAndOtherApplicationsAreNotTouched() throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            var caller = f.caller("", "");
            var resources = ContextResourcesTest.resources(f);
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    caller, "original", ContextResourcesTest.text("evidence")));
            resources.release(caller, ref.resource_id());
            assertEquals(0, cleaner(f, "alpha").cleanup().deleted());
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET created_at=1,purged_at=1 WHERE"
                            + " resource_id=?",
                    ref.resource_id());
            assertEquals(0, cleaner(f, "other").cleanup().deleted());
            assertNotNull(resources.metadata(caller, ref.resource_id()));
        }
    }

    @Test
    void activeOrLeasedReferencesBlockExpiryEvenIfBodyWasAlreadyRetired() throws Exception {
        try (var f = new ApplicationTenantsTest.Fixture()) {
            var caller = f.caller("", "");
            var resources = ContextResourcesTest.resources(f);
            var ref =
                    ContextResourcesTest.ref(
                            resources.upload(
                                    caller, "original", ContextResourcesTest.text("evidence")));
            String task =
                    (String)
                            f.tasks
                                    .submit(caller, "task", ContextResourcesTest.request(f, ref))
                                    .get("id");
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET"
                            + " body=NULL,online_retained=FALSE,purged_at=1,created_at=1 WHERE"
                            + " resource_id=?",
                    ref.resource_id());
            assertEquals(0, cleaner(f, "alpha").cleanup().deleted());
            f.base.db.update(
                    "UPDATE agent_run SET status='COMPLETED',finished_at=1,lease_until=? WHERE"
                            + " run_id=?",
                    f.base.store.now() + 60000,
                    f.run(task));
            assertEquals(0, cleaner(f, "alpha").cleanup().deleted());
            assertNotNull(resources.metadata(caller, ref.resource_id()));
        }
    }
}
