package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ContextResourceRetentionTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static TransactionTemplate tx(ApiPlatformTest.Fixture f) {
        return new TransactionTemplate(new DataSourceTransactionManager(f.base.db.getDataSource()));
    }

    static ContextResourceRetention cleaner(
            ApiPlatformTest.Fixture f, long unused, long terminal, boolean dry, int batch) {
        return new ContextResourceRetention(
                f.base.db, tx(f), f.base.store, unused, terminal, dry, batch, 1000);
    }

    static ApiAccess.Principal caller(ApiPlatformTest.Fixture f, String client) {
        f.client(client);
        return f.access.authenticate(f.key(client).apiKey(), "tasks:create");
    }

    static ContextResources.Ref upload(
            ContextResources resources, ApiAccess.Principal caller, String key) {
        return ContextResourcesTest.ref(
                resources.upload(caller, key, ContextResourcesTest.text("private " + key)));
    }

    static void old(ApiPlatformTest.Fixture f, ContextResources.Ref ref) {
        f.base.db.update(
                "UPDATE agent_api_context_resource SET created_at=?,next_cleanup_at=0 WHERE"
                        + " resource_id=?",
                f.base.store.now() - 60000,
                ref.resource_id());
    }

    static void due(ApiPlatformTest.Fixture f) {
        f.base.db.update(
                "UPDATE agent_api_context_resource SET next_cleanup_at=0 WHERE body IS NOT NULL");
    }

    static String body(ApiPlatformTest.Fixture f, ContextResources.Ref ref) {
        return f.base.db.queryForObject(
                "SELECT body FROM agent_api_context_resource WHERE resource_id=?",
                String.class,
                ref.resource_id());
    }

    static String task(
            ApiPlatformTest.Fixture f,
            ApiAccess.Principal caller,
            String key,
            ContextResources.Ref ref) {
        return (String) f.tasks.submit(caller, key, ContextResourcesTest.request(f, ref)).get("id");
    }

    static String run(ApiPlatformTest.Fixture f, String task) {
        return f.base.db.queryForObject(
                "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
    }

    static void terminal(ApiPlatformTest.Fixture f, String task, String status) {
        f.base.db.update(
                "UPDATE agent_run SET status=?,finished_at=?,lease_until=0 WHERE run_id=?",
                status,
                f.base.store.now() - 30000,
                run(f, task));
    }

    @Test
    void invalidRetentionConfigurationFailsBeforeAnyCleanup() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            for (long value : new long[] {-1, 1, 999, 31536000001L}) {
                assertThrows(IllegalArgumentException.class, () -> cleaner(f, value, 0, true, 32));
                assertThrows(IllegalArgumentException.class, () -> cleaner(f, 0, value, true, 32));
            }
            for (int batch : new int[] {0, 257})
                assertThrows(
                        IllegalArgumentException.class, () -> cleaner(f, 1000, 1000, true, batch));
            for (long delay : new long[] {999, 3600001})
                assertThrows(
                        IllegalArgumentException.class,
                        () ->
                                new ContextResourceRetention(
                                        f.base.db,
                                        tx(f),
                                        f.base.store,
                                        1000,
                                        1000,
                                        true,
                                        32,
                                        delay));
            assertFalse(cleaner(f, 0, 0, true, 32).enabled());
            assertTrue(cleaner(f, 31536000000L, 1000, true, 256).enabled());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void disabledAndDryRunPreserveContentWhilePurgeKeepsReceiptAndScope(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f, "alpha");
            var resources = ContextResourcesTest.resources(f);
            var ref = upload(resources, caller, "unused");
            old(f, ref);
            var before =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_api_context_resource WHERE resource_id=?",
                            ref.resource_id());
            assertEquals(0, cleaner(f, 0, 0, false, 32).cleanup().scanned());
            assertEquals(
                    before,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_api_context_resource WHERE resource_id=?",
                            ref.resource_id()));
            var dry = cleaner(f, 1000, 0, true, 32).cleanup();
            assertEquals(1, dry.eligible());
            assertEquals(0, dry.purged());
            assertNotNull(body(f, ref));
            assertEquals(false, resources.metadata(caller, ref.resource_id()).get("deleted"));
            assertEquals(true, resources.metadata(caller, ref.resource_id()).get("body_retained"));
            assertNull(resources.metadata(caller, ref.resource_id()).get("purged_at"));
            due(f);
            long at = f.base.store.now();
            var purged = cleaner(f, 1000, 0, false, 32).cleanup();
            long end = f.base.store.now();
            assertEquals(1, purged.purged());
            assertEquals(
                    "private unused".getBytes(java.nio.charset.StandardCharsets.UTF_8).length,
                    purged.purgedBytes());
            assertNull(body(f, ref));
            var receipt = resources.metadata(caller, ref.resource_id());
            long purgedAt = ((Number) receipt.get("purged_at")).longValue();
            assertTrue(purgedAt >= at && purgedAt <= end);
            assertEquals(true, receipt.get("deleted"));
            assertEquals(false, receipt.get("body_retained"));
            assertEquals(
                    receipt,
                    resources.upload(
                            caller, "unused", ContextResourcesTest.text("private unused")));
            assertEquals(
                    "IDEMPOTENCY_CONFLICT",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            resources.upload(
                                                    caller,
                                                    "unused",
                                                    ContextResourcesTest.text("changed")))
                            .code);
            assertEquals(
                    410, assertThrows(ApiProblem.class, () -> task(f, caller, "new", ref)).status);
            assertEquals(0, cleaner(f, 1000, 0, false, 32).cleanup().purged());
            var other = caller(f, "beta");
            assertEquals(
                    404,
                    assertThrows(
                                    ApiProblem.class,
                                    () -> resources.metadata(other, ref.resource_id()))
                            .status);
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_context_resource", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void allReferencesMustFinishAndRecoveryUnknownMissingOrLiveLeasePinBody(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f, "alpha");
            var resources = ContextResourcesTest.resources(f);
            var ref = upload(resources, caller, "shared");
            old(f, ref);
            String first = task(f, caller, "first", ref), second = task(f, caller, "second", ref);
            terminal(f, first, "COMPLETED");
            for (String status :
                    List.of("CREATED", "RUNNING", "RECOVERY_REQUIRED", "FUTURE_STATE")) {
                terminal(f, second, status);
                due(f);
                assertEquals(0, cleaner(f, 1000, 1000, false, 32).cleanup().purged(), status);
                assertNotNull(body(f, ref));
            }
            String secondRun = run(f, second);
            f.base.db.update("UPDATE agent_api_task SET run_id=NULL WHERE task_id=?", second);
            due(f);
            assertEquals(
                    0,
                    cleaner(f, 1000, 1000, false, 32).cleanup().purged(),
                    "missing run cannot prove terminal safety");
            f.base.db.update(
                    "UPDATE agent_api_task SET run_id=? WHERE task_id=?", secondRun, second);
            terminal(f, second, "CANCELLED");
            f.base.db.update(
                    "UPDATE agent_run SET lease_until=? WHERE run_id=?",
                    f.base.store.now() + 60000,
                    secondRun);
            due(f);
            assertEquals(
                    0,
                    cleaner(f, 1000, 1000, false, 32).cleanup().purged(),
                    "cancelled but outstanding worker lease pins body");
            f.base.db.update(
                    "UPDATE agent_run SET lease_until=0,finished_at=0 WHERE run_id=?", secondRun);
            due(f);
            assertEquals(
                    0,
                    cleaner(f, 1000, 1000, false, 32).cleanup().purged(),
                    "unknown finish time pins body");
            terminal(f, second, "CANCELLED");
            due(f);
            assertEquals(1, cleaner(f, 1000, 1000, false, 32).cleanup().purged());
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_task_context", Integer.class));
            assertEquals(
                    first,
                    task(f, caller, "first", ref),
                    "accepted task idempotency does not need the reclaimed body");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void terminalWindowStartsAtLatestReferenceNotUploadAndFutureTimesDoNotExpire(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f, "alpha");
            var resources = ContextResourcesTest.resources(f);
            var ref = upload(resources, caller, "recent");
            old(f, ref);
            String first = task(f, caller, "old", ref), second = task(f, caller, "new", ref);
            terminal(f, first, "FAILED");
            terminal(f, second, "FAILED");
            f.base.db.update(
                    "UPDATE agent_run SET finished_at=? WHERE run_id=?",
                    f.base.store.now(),
                    run(f, second));
            assertEquals(0, cleaner(f, 1000, 10000, false, 32).cleanup().purged());
            f.base.db.update(
                    "UPDATE agent_run SET finished_at=? WHERE run_id=?",
                    f.base.store.now() + 60000,
                    run(f, second));
            due(f);
            assertEquals(0, cleaner(f, 1000, 1000, false, 32).cleanup().purged());
            terminal(f, second, "FAILED");
            due(f);
            assertEquals(1, cleaner(f, 0, 1000, false, 32).cleanup().purged());
            var unused = upload(resources, caller, "future");
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET created_at=? WHERE resource_id=?",
                    f.base.store.now() + 60000,
                    unused.resource_id());
            assertEquals(0, cleaner(f, 1000, 1000, false, 32).cleanup().purged());
        }
    }

    @Test
    void humanWaitPinsUnboundParentAndAnswerCanStillDispatchItsOriginalReference()
            throws Exception {
        try (var f = new ExecutionInteractionsTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            ReflectionTestUtils.setField(f.executions, "contextResources", resources);
            f.publish(f.publication(false, false));
            var ref = upload(resources, f.caller, "human");
            old(f, ref);
            var request =
                    new ExecutionTasks.Request(
                            "interactive",
                            "1",
                            ApiPlatformTest.JSON.valueToTree(Map.of("text", "hello")),
                            null,
                            null,
                            null,
                            List.of(ref));
            String workflow = (String) f.executions.submit(f.caller, "wait", request, "").get("id");
            f.flows.scan();
            assertEquals(0, f.count("agent_run"));
            assertTrue(((Number) f.parent(workflow).get("waiting_since")).longValue() > 0);
            resources.delete(f.caller, ref.resource_id());
            assertEquals(0, cleaner(f, 1000, 1000, false, 32).cleanup().purged());
            assertNotNull(body(f, ref));
            f.answer(workflow, "approved", "reply");
            f.flows.scan();
            String child = f.child(workflow, "result");
            assertNotNull(child);
            assertEquals(
                    "private human",
                    resources.forRun(f.base.store.run(f.run(child))).getFirst().text());
            f.complete(workflow, "result", "{\"answer\":\"done\"}");
            f.flows.scan();
            f.base.db.update(
                    "UPDATE agent_run SET finished_at=?,lease_until=0 WHERE run_id=?",
                    f.base.store.now() - 30000,
                    f.run(child));
            f.base.db.update(
                    "UPDATE agent_api_workflow SET finished_at=? WHERE workflow_id=?",
                    f.base.store.now() - 30000,
                    workflow);
            due(f);
            assertEquals(1, agedCleaner(f).cleanup().purged());
            assertEquals(
                    "done",
                    ((com.fasterxml.jackson.databind.JsonNode)
                                    f.executions.result(f.caller, workflow).get("data"))
                            .path("answer")
                            .asText());
        }
    }

    @Test
    void expiredWorkflowIsReclaimableButCompletedLeafCannotOutrunActiveParent() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            var resources = ContextResourcesTest.resources(f);
            ReflectionTestUtils.setField(f.executions, "contextResources", resources);
            f.publish(f.workflow());
            var ref = upload(resources, f.caller, "parent");
            old(f, ref);
            var request =
                    new ExecutionTasks.Request(
                            "chain",
                            "1",
                            ApiPlatformTest.JSON.valueToTree(Map.of("text", "hello")),
                            null,
                            null,
                            null,
                            List.of(ref));
            String workflow =
                    (String) f.executions.submit(f.caller, "parent", request, "").get("id");
            f.flows.scan();
            f.complete(workflow, "first", "{\"answer\":\"next\"}");
            terminal(f, f.child(workflow, "first"), "COMPLETED");
            assertEquals(
                    0,
                    cleaner(f, 1000, 1000, false, 32).cleanup().purged(),
                    "next child has not been dispatched yet");
            assertNotNull(body(f, ref));
            f.base.db.update(
                    "UPDATE agent_api_workflow SET deadline=1 WHERE workflow_id=?", workflow);
            f.flows.scan();
            assertEquals("EXPIRED", f.executions.view(f.caller, workflow).get("status"));
            f.base.db.update(
                    "UPDATE agent_api_workflow SET finished_at=? WHERE workflow_id=?",
                    f.base.store.now() - 30000,
                    workflow);
            due(f);
            assertEquals(1, agedCleaner(f).cleanup().purged());
            assertEquals(1, f.count("agent_api_workflow_context"));
        }
    }

    private static ContextResourceRetention agedCleaner(ApiPlatformTest.Fixture f) {
        var clock = org.mockito.Mockito.spy(f.base.store);
        org.mockito.Mockito.doReturn(f.base.store.now() + 120000).when(clock).now();
        return new ContextResourceRetention(f.base.db, tx(f), clock, 1000, 1000, false, 32, 1000);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void boundedRotationAdvancesPastPinnedAndLockedPrefixes(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = caller(f, "alpha");
            var b = caller(f, "beta");
            var resources = ContextResourcesTest.resources(f);
            var one = upload(resources, a, "one");
            var two = upload(resources, b, "two");
            old(f, one);
            old(f, two);
            var ordered =
                    f.base.db.queryForList(
                            "SELECT resource_id,client_id FROM agent_api_context_resource ORDER BY"
                                    + " resource_id");
            String first = (String) ordered.getFirst().get("resource_id"),
                    client = (String) ordered.getFirst().get("client_id");
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var blocker =
                    pool.submit(
                            () ->
                                    tx(f).execute(
                                                    status -> {
                                                        f.base.db.queryForList(
                                                                "SELECT tenant_id FROM"
                                                                    + " agent_tenant_policy WHERE"
                                                                    + " tenant_id=? FOR UPDATE",
                                                                ApiAccess.tenant(client));
                                                        locked.countDown();
                                                        await(release);
                                                        return null;
                                                    }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                var gc = cleaner(f, 1000, 0, false, 1);
                var skipped = gc.cleanup();
                assertEquals(1, skipped.scanned());
                assertEquals(1, skipped.skipped());
                assertEquals(
                        1,
                        gc.cleanup().purged(),
                        "locked first row cannot starve other application");
                assertNotNull(
                        f.base.db.queryForObject(
                                "SELECT body FROM agent_api_context_resource WHERE resource_id=?",
                                String.class,
                                first));
                release.countDown();
                blocker.get(5, TimeUnit.SECONDS);
                assertEquals(1, gc.cleanup().purged(), "cursor wraps to the earlier unlocked row");
            } finally {
                release.countDown();
                blocker.get(5, TimeUnit.SECONDS);
            }
            var pinned = upload(resources, a, "pinned");
            var eligible = upload(resources, a, "eligible");
            old(f, pinned);
            old(f, eligible);
            task(f, a, "pin", pinned);
            var gc = cleaner(f, 1000, 1000, false, 1);
            int purged = gc.cleanup().purged() + gc.cleanup().purged();
            assertEquals(1, purged);
            assertNotNull(body(f, pinned));
            assertNull(body(f, eligible));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentAdmissionAndCleanersCannotLoseCommittedReferenceOrDoubleCountPurge(
            String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var caller = caller(f, "alpha");
            var resources = ContextResourcesTest.resources(f);
            var ref = upload(resources, caller, "admission");
            old(f, ref);
            var bound = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var submit =
                    pool.submit(
                            () ->
                                    tx(f).execute(
                                                    status -> {
                                                        String id =
                                                                task(f, caller, "accepted", ref);
                                                        bound.countDown();
                                                        await(release);
                                                        return id;
                                                    }));
            try {
                assertTrue(bound.await(5, TimeUnit.SECONDS));
                assertEquals(0, cleaner(f, 1000, 1000, false, 32).cleanup().purged());
                release.countDown();
                String accepted = submit.get(5, TimeUnit.SECONDS);
                due(f);
                assertEquals(0, cleaner(f, 1000, 1000, false, 32).cleanup().purged());
                assertEquals(
                        "private admission",
                        resources.forRun(f.base.store.run(run(f, accepted))).getFirst().text());
            } finally {
                release.countDown();
                submit.get(5, TimeUnit.SECONDS);
            }
            var unused = upload(resources, caller, "race");
            old(f, unused);
            var gate = new CountDownLatch(1);
            var c1 = cleaner(f, 1000, 1000, false, 32);
            var c2 = cleaner(f, 1000, 1000, false, 32);
            var r1 =
                    pool.submit(
                            () -> {
                                gate.await();
                                return c1.cleanup();
                            });
            var r2 =
                    pool.submit(
                            () -> {
                                gate.await();
                                return c2.cleanup();
                            });
            gate.countDown();
            assertEquals(
                    1, r1.get(5, TimeUnit.SECONDS).purged() + r2.get(5, TimeUnit.SECONDS).purged());
            assertNull(body(f, unused));
            assertThrows(
                    IllegalStateException.class,
                    () -> tx(f).execute(status -> c1.cleanup()),
                    "cleanup cannot inherit an outer repeatable-read snapshot");
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void freshSweepRevisitsUnlockedPrefixDespiteRepeatedlyDuePinnedSuffix(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var a = caller(f, "alpha");
            var b = caller(f, "beta");
            var resources = ContextResourcesTest.resources(f);
            var one = upload(resources, a, "first");
            var two = upload(resources, b, "last");
            old(f, one);
            old(f, two);
            var rows =
                    f.base.db.queryForList(
                            "SELECT resource_id,client_id FROM agent_api_context_resource ORDER BY"
                                    + " resource_id");
            String lockedClient = (String) rows.getFirst().get("client_id");
            var last = rows.getLast();
            var pinned = last.get("resource_id").equals(one.resource_id()) ? one : two;
            task(f, last.get("client_id").equals("alpha") ? a : b, "pinned-suffix", pinned);
            var clock = new java.util.concurrent.atomic.AtomicLong(f.base.store.now());
            var timed = org.mockito.Mockito.spy(f.base.store);
            org.mockito.Mockito.doAnswer(ignored -> clock.get()).when(timed).now();
            var gc =
                    new ContextResourceRetention(
                            f.base.db, tx(f), timed, 1000, 1000, false, 1, 1000);
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var holder =
                    pool.submit(
                            () ->
                                    tx(f).execute(
                                                    status -> {
                                                        f.base.db.queryForList(
                                                                "SELECT tenant_id FROM"
                                                                    + " agent_tenant_policy WHERE"
                                                                    + " tenant_id=? FOR UPDATE",
                                                                ApiAccess.tenant(lockedClient));
                                                        locked.countDown();
                                                        await(release);
                                                        return null;
                                                    }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                assertEquals(1, gc.cleanup().skipped());
                assertEquals(
                        0, gc.cleanup().purged(), "later resource is pinned by its CREATED task");
                clock.addAndGet(2000);
                release.countDown();
                holder.get(5, TimeUnit.SECONDS);
                assertEquals(
                        1,
                        gc.cleanup().purged(),
                        "the old sweep must end even when its retained suffix becomes due again");
                assertNotNull(body(f, pinned));
            } finally {
                release.countDown();
                holder.get(5, TimeUnit.SECONDS);
            }
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void bodyQuotaIsReleasedAndHistoricalReceiptsDoNotExhaustFutureCapacity(String backend)
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var caller = caller(f, "alpha");
            var resources = ContextResourcesTest.resources(f);
            ContextResources.Ref first = null;
            for (int i = 0; i < ContextResources.SCOPE_BODIES; i++) {
                var ref = upload(resources, caller, "quota" + i);
                if (i == 0) first = ref;
            }
            assertEquals(
                    "CONTEXT_STORAGE_LIMITED",
                    assertThrows(ApiProblem.class, () -> upload(resources, caller, "full")).code);
            old(f, first);
            var result = cleaner(f, 10000, 0, false, 256).cleanup();
            assertEquals(1, result.purged());
            assertDoesNotThrow(() -> upload(resources, caller, "space"));
            var seed =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_api_context_resource WHERE resource_id=?",
                            first.resource_id());
            var rows = new ArrayList<Object[]>();
            for (int i = ContextResources.SCOPE_BODIES + 1; i < ContextResources.SCOPE_RECORDS; i++)
                rows.add(
                        new Object[] {
                            UUID.randomUUID().toString(),
                            ApiAccess.hash("receipt" + i),
                            seed.get("resource_id")
                        });
            f.base.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_api_context_resource(resource_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,revision,sha256,resource_name,media_type,body,character_count,byte_count,created_key_id,created_at,deleted_at,idempotency_hash,request_hash,purged_at,next_cleanup_at)"
                        + " SELECT"
                        + " ?,client_id,business_tenant,business_subject,tenant_hash,subject_hash,revision,sha256,resource_name,media_type,NULL,character_count,byte_count,created_key_id,created_at,deleted_at,?,request_hash,purged_at,next_cleanup_at"
                        + " FROM agent_api_context_resource WHERE resource_id=?",
                    rows);
            // Free every body to isolate the metadata ceiling from the body/byte ceilings.
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET body=NULL WHERE client_id='alpha'");
            assertEquals(
                    ContextResources.SCOPE_RECORDS,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_context_resource", Integer.class));
            assertDoesNotThrow(() -> upload(resources, caller, "metadata-no-longer-blocks"));
            assertEquals(
                    first.resource_id(),
                    resources
                            .upload(caller, "quota0", ContextResourcesTest.text("private quota0"))
                            .get("resource_id"));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void v58MigrationPreservesBodyReferencesAndIdempotencyColumns(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var old =
                    Flyway.configure()
                            .dataSource(f.db.getDataSource())
                            .cleanDisabled(false)
                            .target("58")
                            .load();
            old.clean();
            old.migrate();
            f.db.update(
                    "INSERT INTO"
                        + " agent_api_client(client_id,name,environment,enabled,revision,grants_json,scopes_json,max_pending,max_running,requests_per_minute,daily_tokens,max_task_seconds,created_at,updated_at)"
                        + " VALUES('legacy','legacy','test',TRUE,1,'[]','[]',16,4,1000,1000000,120,1,1)");
            String retained = UUID.randomUUID().toString(), removed = UUID.randomUUID().toString();
            for (String id : List.of(retained, removed))
                f.db.update(
                        "INSERT INTO"
                            + " agent_api_context_resource(resource_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,revision,sha256,resource_name,media_type,body,character_count,byte_count,created_key_id,created_at,deleted_at,idempotency_hash,request_hash)"
                            + " VALUES(?,'legacy','','',?,?,1,?,'legacy.txt','text/plain',?,4,4,?,1,?,"
                            + " ?,?)",
                        id,
                        ApiAccess.hash(""),
                        ApiAccess.hash(""),
                        ApiAccess.hash("body"),
                        id.equals(retained) ? "body" : null,
                        UUID.randomUUID().toString(),
                        id.equals(retained) ? 0 : 123,
                        ApiAccess.hash(id),
                        ApiAccess.hash("request"));
            var before =
                    f.db.queryForList(
                            "SELECT * FROM agent_api_context_resource ORDER BY resource_id");
            var upgrade = Flyway.configure().dataSource(f.db.getDataSource()).target("59").load();
            assertEquals(1, upgrade.migrate().migrationsExecuted);
            upgrade.validate();
            assertEquals(0, upgrade.migrate().migrationsExecuted);
            var after =
                    f.db.queryForList(
                            "SELECT * FROM agent_api_context_resource ORDER BY resource_id");
            for (var row : after) {
                boolean gone = row.get("resource_id").equals(removed);
                assertEquals(gone ? 123L : null, row.remove("purged_at"));
                assertEquals(
                        gone ? Long.MAX_VALUE : 0L,
                        ((Number) row.remove("next_cleanup_at")).longValue());
            }
            assertEquals(before, after);
        }
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS))
                throw new IllegalStateException("fixture latch timeout");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException(interrupted);
        }
    }
}
