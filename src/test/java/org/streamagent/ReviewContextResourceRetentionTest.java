package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.review.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.worker.execution.ContextResourceMaintenance;

import java.util.*;
import java.util.concurrent.*;

class ReviewContextResourceRetentionTest extends ContextResourceRetentionTest {
    static final String CLIENT = "repo-triage-development";
    static final long HOUR = 3600000, DAY = 24 * HOUR;

    static long floor() {
        return System.currentTimeMillis() - 7 * DAY;
    }

    static ContextResourceRetention local(ApiPlatformTest.Fixture f, boolean dry) {
        var clock =
                new DurableStore(f.base.db, tx(f), ApiPlatformTest.JSON) {
                    @Override
                    public long executionFloor() {
                        return ReviewContextResourceRetentionTest.floor();
                    }
                };
        var gc = new ContextResourceRetention(f.base.db, tx(f), clock, DAY, HOUR, dry, 256, 1000);
        ReflectionTestUtils.setField(gc, "localExecution", true);
        ReflectionTestUtils.setField(gc, "policies", reviewPolicies(f, clock, CLIENT));
        return gc;
    }

    static ContextRetentionPolicies reviewPolicies(
            ApiPlatformTest.Fixture f, DurableStore clock, String client) {
        return new ContextRetentionPolicies(
                List.of(new ReviewContextRetentionPolicy(clock, true, client, DAY, HOUR)),
                List.of(new ReviewContextRetentionUsage(f.base.db)));
    }

    static void aged(ApiPlatformTest.Fixture f, ContextResources.Ref ref, long age) {
        f.base.db.update(
                "UPDATE agent_api_context_resource SET created_at=?,next_cleanup_at=0 WHERE"
                        + " resource_id=?",
                System.currentTimeMillis() - age,
                ref.resource_id());
    }

    static void finished(ApiPlatformTest.Fixture f, String task, String status) {
        terminal(f, task, status);
        f.base.db.update(
                "UPDATE agent_run SET finished_at=? WHERE run_id=?",
                System.currentTimeMillis() - 2 * HOUR,
                run(f, task));
    }

    @Test
    void scopedTerminalOrphanGraceAndDefaults() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            var a = upload(r, p, "terminal");
            var b = upload(r, p, "orphan");
            var c = upload(r, p, "grace");
            var d = upload(r, caller(f, "interview"), "other");
            for (var ref : List.of(a, b, d)) aged(f, ref, 2 * DAY);
            aged(f, c, 2 * HOUR);
            var t = task(f, p, "done", a);
            finished(f, t, "COMPLETED");
            var gc = local(f, false);
            var configured = ReflectionTestUtils.getField(gc, "policies");
            ReflectionTestUtils.setField(
                    gc, "policies", new ContextRetentionPolicies(List.of(), List.of()));
            assertFalse(gc.enabled());
            assertEquals(0, gc.cleanup().scanned());
            ReflectionTestUtils.setField(gc, "policies", configured);
            var result = gc.cleanup();
            assertEquals(2, result.purged());
            assertEquals(0, result.failed());
            assertNull(body(f, a));
            assertNull(body(f, b));
            assertNotNull(body(f, c));
            assertNotNull(body(f, d));
            assertEquals(0, gc.cleanup().purged());
            var absentFloor = new DurableStore(f.base.db, tx(f), ApiPlatformTest.JSON);
            var off =
                    new ContextResourceRetention(
                            f.base.db, tx(f), absentFloor, DAY, HOUR, false, 32, 1000);
            ReflectionTestUtils.setField(off, "localExecution", true);
            ReflectionTestUtils.setField(off, "policies", reviewPolicies(f, absentFloor, CLIENT));
            assertFalse(off.enabled());
        }
    }

    @Test
    void tasksLeasesMissingDependenciesScopeOldOwnersAndSharedRunPin() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            var ref = upload(r, p, "shared-native");
            aged(f, ref, 2 * DAY);
            String a = task(f, p, "one", ref), b = task(f, p, "two", ref);
            finished(f, a, "COMPLETED");
            for (var state :
                    List.of("CREATED", "RUNNING", "RECOVERY_REQUIRED", "UNKNOWN", "FUTURE")) {
                finished(f, b, state);
                due(f);
                assertEquals(0, local(f, false).cleanup().purged(), state);
            }
            finished(f, b, "CANCELLED");
            String run = run(f, b);
            f.base.db.update(
                    "UPDATE agent_run SET lease_until=? WHERE run_id=?",
                    System.currentTimeMillis() + HOUR,
                    run);
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
            f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", run);
            f.base.db.update("UPDATE agent_api_task SET run_id=NULL WHERE task_id=?", b);
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
            f.base.db.update("UPDATE agent_api_task SET run_id=? WHERE task_id=?", run, b);
            String missing = UUID.randomUUID().toString();
            f.base.db.execute("SET REFERENTIAL_INTEGRITY FALSE");
            f.base.db.update(
                    "UPDATE agent_api_task_context SET task_id=? WHERE task_id=?", missing, b);
            due(f);
            assertEquals(0, local(f, false).cleanup().purged(), "dangling task binding pins body");
            f.base.db.update(
                    "UPDATE agent_api_task_context SET task_id=? WHERE task_id=?", b, missing);
            f.base.db.execute("SET REFERENTIAL_INTEGRITY TRUE");
            f.base.db.update("UPDATE agent_api_task SET created_at=1 WHERE task_id=?", b);
            due(f);
            assertEquals(0, local(f, false).cleanup().purged(), "old owner pins new resource");
            f.base.db.update(
                    "UPDATE agent_api_task SET created_at=? WHERE task_id=?",
                    System.currentTimeMillis(),
                    b);
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET"
                            + " business_subject='foreign',subject_hash=? WHERE resource_id=?",
                    ApiAccess.hash("foreign"),
                    ref.resource_id());
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET business_subject='',subject_hash=? WHERE"
                            + " resource_id=?",
                    ApiAccess.hash(""),
                    ref.resource_id());
            due(f);
            assertEquals(1, local(f, false).cleanup().purged());
        }
    }

    static void repository(ApiPlatformTest.Fixture f) {
        f.base.db.update(
                "INSERT INTO"
                    + " agent_review_repository(scope_key,repository,client_id,business_tenant,business_subject,capability_id,capability_version,policy_hash,publication,enabled)"
                    + " VALUES('scope','example/repo',?,'','','generate.text','1',?,'advice_only',TRUE)",
                CLIENT,
                ApiAccess.hash("policy"));
    }

    static void event(ApiPlatformTest.Fixture f, String id, String state) {
        f.base.db.update(
                "INSERT INTO"
                    + " agent_review_event(event_id,scope_key,repository,item_number,kind,head_sha,base_sha,policy_hash,dedup_hash,event_key,source,snapshot_json,state,diagnostic,lease_until,lease_epoch,created_at,updated_at,protocol_version)"
                    + " VALUES(?,'scope','example/repo',1,'PR','','',?,?,?,'GITHUB','{}',?,'NONE',0,0,?,?,1)",
                id,
                ApiAccess.hash("policy"),
                ApiAccess.hash(id),
                id,
                state,
                System.currentTimeMillis() - 2 * DAY,
                System.currentTimeMillis() - 2 * HOUR);
    }

    @Test
    void partialPreparationSnapshotAndHeldLedgerPreserved() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            repository(f);
            for (String state : List.of("PENDING", "PREPARING", "PREPARATION_HELD")) {
                String e = UUID.randomUUID().toString();
                event(f, e, state);
                var ref =
                        upload(
                                r,
                                p,
                                "resource.snapshot."
                                        + ApiAccess.hash("review-resource:" + e + ":base_sha"));
                aged(f, ref, 2 * DAY);
                f.base.db.update(
                        "INSERT INTO agent_resource_snapshot VALUES(?,?,?,'git',?,?,?,?)",
                        ref.resource_id(),
                        CLIENT,
                        "source",
                        ApiAccess.hash("source"),
                        "a".repeat(40),
                        ApiAccess.hash(e),
                        ApiAccess.hash("request"));
                assertEquals(0, local(f, false).cleanup().purged());
                assertNotNull(body(f, ref));
            }
            String e = UUID.randomUUID().toString();
            event(f, e, "DONE");
            var ref = upload(r, p, "review-evidence:" + e);
            aged(f, ref, 2 * DAY);
            f.base.db.update(
                    "INSERT INTO agent_review_preparation_failure"
                        + " VALUES(?,'scope','HELD',4,0,'CONTEXT_STORAGE_LIMITED','private audited"
                        + " reason',?,'lease',?)",
                    e,
                    ApiAccess.hash("{}"),
                    System.currentTimeMillis());
            assertEquals(0, local(f, false).cleanup().purged());
            assertNotNull(body(f, ref));
        }
    }

    @Test
    void terminalReviewRefsRetireWithoutChangingImmutableLedgers() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            repository(f);
            String e = UUID.randomUUID().toString();
            event(f, e, "DONE");
            var ref = upload(r, p, "review-evidence:" + e);
            aged(f, ref, 2 * DAY);
            String t = task(f, p, "review-bound", ref);
            finished(f, t, "COMPLETED");
            f.base.db.update("UPDATE agent_review_event SET task_id=? WHERE event_id=?", t, e);
            var refs = ApiPlatformTest.JSON.writeValueAsString(List.of(ref));
            f.base.db.update(
                    "INSERT INTO agent_review_evidence VALUES(?,?,'{}',?)",
                    e,
                    refs,
                    System.currentTimeMillis() - 2 * HOUR);
            f.base.db.update(
                    "INSERT INTO agent_review_followup(event_id,state,due_at,checked_at)"
                            + " VALUES(?,'NOT_NEEDED',0,?)",
                    e,
                    System.currentTimeMillis() - 2 * HOUR);
            var before =
                    f.base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", e);
            assertEquals(1, local(f, true).cleanup().eligible());
            assertNotNull(body(f, ref));
            assertEquals(1, local(f, false).cleanup().purged());
            assertEquals(
                    before,
                    f.base.db.queryForMap("SELECT * FROM agent_review_event WHERE event_id=?", e));
            assertEquals(
                    refs,
                    f.base.db.queryForObject(
                            "SELECT refs_json FROM agent_review_evidence WHERE event_id=?",
                            String.class,
                            e));
        }
    }

    @Test
    void unboundVersionedReceiptUnknownOrMalformedLedgerFailClosed() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            repository(f);
            var ref = upload(r, p, "unbound-snapshot");
            aged(f, ref, 2 * DAY);
            f.base.db.update(
                    "INSERT INTO agent_resource_snapshot VALUES(?,?,?,'git',?,?,?,?)",
                    ref.resource_id(),
                    CLIENT,
                    "source",
                    ApiAccess.hash("source"),
                    "a".repeat(40),
                    ApiAccess.hash("idem"),
                    ApiAccess.hash("request"));
            assertEquals(0, local(f, false).cleanup().purged());
            var other = upload(r, p, "unbound-plain");
            aged(f, other, 2 * DAY);
            String e = UUID.randomUUID().toString();
            event(f, e, "DONE");
            f.base.db.update(
                    "INSERT INTO agent_review_evidence VALUES(?,'malformed','{}',?)",
                    e,
                    System.currentTimeMillis());
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
            assertNotNull(body(f, other));
        }
    }

    @Test
    void floorUnrelatedClientAndMetadataFingerprintQuotaIdempotency() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            ContextResources.Ref ref = null;
            for (int i = 0; i < ContextResources.SCOPE_BODIES; i++) {
                var x = upload(r, p, "full" + i);
                if (i == 0) ref = x;
            }
            var first = ref;
            assertThrows(ApiProblem.class, () -> upload(r, p, "overflow"));
            aged(f, first, 2 * DAY);
            var before =
                    new LinkedHashMap<>(
                            f.base.db.queryForMap(
                                    "SELECT * FROM agent_api_context_resource WHERE resource_id=?",
                                    first.resource_id()));
            var historical = upload(r, caller(f, "interview"), "old");
            aged(f, historical, 8 * DAY);
            assertEquals(1, local(f, false).cleanup().purged());
            assertNotNull(body(f, historical));
            var after =
                    new LinkedHashMap<>(
                            f.base.db.queryForMap(
                                    "SELECT * FROM agent_api_context_resource WHERE resource_id=?",
                                    first.resource_id()));
            for (String key :
                    List.of(
                            "BODY",
                            "ONLINE_RETAINED",
                            "PURGED_AT",
                            "NEXT_CLEANUP_AT",
                            "DELETED_AT")) {
                before.remove(key);
                after.remove(key);
            }
            assertEquals(before, after);
            assertEquals(
                    first.resource_id(),
                    r.upload(p, "full0", ContextResourcesTest.text("private full0"))
                            .get("resource_id"));
            assertDoesNotThrow(() -> upload(r, p, "space"));
            assertEquals(0, local(f, false).cleanup().purged());
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET created_at=1,next_cleanup_at=0 WHERE"
                            + " idempotency_hash=? AND client_id=?",
                    ApiAccess.hash("context.upload\nfull1"),
                    CLIENT);
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
            var old = upload(r, caller(f, "unrelated"), "imported");
            aged(f, old, 8 * DAY);
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
        }
    }

    @Test
    void concurrentBindingAndCleanupUseExistingTenantGate() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2");
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            var ref = upload(r, p, "racing");
            aged(f, ref, 2 * DAY);
            var locked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            var binding =
                    pool.submit(
                            () ->
                                    tx(f).execute(
                                                    s -> {
                                                        f.base.db.queryForList(
                                                                "SELECT tenant_id FROM"
                                                                    + " agent_tenant_policy WHERE"
                                                                    + " tenant_id=? FOR UPDATE",
                                                                ApiAccess.tenant(CLIENT));
                                                        task(f, p, "binding", ref);
                                                        locked.countDown();
                                                        try {
                                                            assertTrue(
                                                                    release.await(
                                                                            5, TimeUnit.SECONDS));
                                                        } catch (InterruptedException x) {
                                                            throw new RuntimeException(x);
                                                        }
                                                        return null;
                                                    }));
            try {
                assertTrue(locked.await(5, TimeUnit.SECONDS));
                assertEquals(1, local(f, false).cleanup().skipped());
            } finally {
                release.countDown();
                binding.get(5, TimeUnit.SECONDS);
            }
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
            assertNotNull(body(f, ref));
        }
    }

    @Test
    void maintenanceLocalOptInActuallyRunsAndDefaultPreserves() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            var ref = upload(r, p, "scheduled");
            aged(f, ref, 2 * DAY);
            var gc = local(f, false);
            var meters = new SimpleMeterRegistry();
            var m = new ContextResourceMaintenance(gc, meters);
            var configured = ReflectionTestUtils.getField(gc, "policies");
            ReflectionTestUtils.setField(
                    gc, "policies", new ContextRetentionPolicies(List.of(), List.of()));
            m.cleanup();
            assertNotNull(body(f, ref));
            ReflectionTestUtils.setField(gc, "policies", configured);
            m.cleanup();
            assertNull(body(f, ref));
            assertEquals(1, meters.get("agent.api.context.cleanup.purged").counter().count());
        }
    }

    @Test
    void nativeOpenWorkflowPinsCompletedLeaf() throws Exception {
        try (var f = new ExecutionTasksTest.Fixture()) {
            var r = ContextResourcesTest.resources(f);
            ReflectionTestUtils.setField(f.executions, "contextResources", r);
            f.publish(f.workflow());
            var ref = upload(r, f.caller, "local-workflow");
            aged(f, ref, 2 * DAY);
            var request =
                    new ExecutionTasks.Request(
                            "chain",
                            "1",
                            ApiPlatformTest.JSON.valueToTree(Map.of("text", "hello")),
                            null,
                            null,
                            null,
                            List.of(ref));
            String w =
                    (String) f.executions.submit(f.caller, "local-parent", request, "").get("id");
            f.flows.scan();
            f.complete(w, "first", "{\"answer\":\"next\"}");
            finished(f, f.child(w, "first"), "COMPLETED");
            var gc = local(f, false);
            ReflectionTestUtils.setField(
                    gc,
                    "policies",
                    reviewPolicies(
                            f,
                            (DurableStore) ReflectionTestUtils.getField(gc, "store"),
                            f.caller.clientId()));
            assertEquals(0, gc.cleanup().purged());
            assertNotNull(body(f, ref));
        }
    }

    @Test
    void nativeWorkInputAndUnknownActionPinTerminalResource() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            var ref = upload(r, p, "work-ref");
            aged(f, ref, 2 * DAY);
            String t = task(f, p, "work-task", ref);
            finished(f, t, "COMPLETED");
            String w = UUID.randomUUID().toString(),
                    i = UUID.randomUUID().toString(),
                    a = UUID.randomUUID().toString();
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_work_item(work_id,client_id,business_tenant,business_subject,tenant_hash,subject_hash,goal,status,created_at,deadline,idempotency_hash,request_hash)"
                        + " VALUES(?,?,'','',?,?,'fixture','OPEN',?,?,?,?)",
                    w,
                    CLIENT,
                    ApiAccess.hash(""),
                    ApiAccess.hash(""),
                    System.currentTimeMillis(),
                    System.currentTimeMillis() + DAY,
                    ApiAccess.hash(w),
                    ApiAccess.hash(w));
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_work_input(input_id,origin_work_id,work_id,event_hash,request_hash,body,state,task_id,created_at)"
                        + " VALUES(?,?,?,?,?,'fixture','DISPATCHED',?,?)",
                    i,
                    w,
                    w,
                    ApiAccess.hash(i),
                    ApiAccess.hash(i),
                    t,
                    System.currentTimeMillis());
            f.base.db.update(
                    "INSERT INTO agent_work_attempt VALUES(?,1,?,?,?,?,?)",
                    a,
                    w,
                    i,
                    t,
                    ApiAccess.hash(a),
                    System.currentTimeMillis());
            assertEquals(0, local(f, false).cleanup().purged());
            f.base.db.update("UPDATE agent_work_input SET state='PROCESSED' WHERE input_id=?", i);
            f.base.db.update(
                    "INSERT INTO agent_work_report VALUES(?,?,?,'READY','fixture',?)",
                    UUID.randomUUID().toString(),
                    w,
                    a,
                    System.currentTimeMillis());
            String operation = UUID.randomUUID().toString();
            f.base.db.update(
                    "INSERT INTO agent_delivery_tool_call VALUES(?,?,?,?,?,'UNKNOWN',NULL,?,?)",
                    operation,
                    t,
                    ApiAccess.hash(operation),
                    ApiAccess.hash("{}"),
                    "{}",
                    System.currentTimeMillis(),
                    System.currentTimeMillis());
            due(f);
            assertEquals(0, local(f, false).cleanup().purged());
            f.base.db.update(
                    "UPDATE agent_delivery_tool_call SET"
                        + " status='COMPLETED',receipt_json='{\"external_id\":\"fixture-receipt\"}',updated_at=?"
                        + " WHERE operation_id=?",
                    System.currentTimeMillis() - 2 * HOUR,
                    operation);
            due(f);
            assertEquals(1, local(f, false).cleanup().purged());
        }
    }

    @Test
    void completeVersionedSnapshotRequiresExplicitTerminalLedger() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var p = caller(f, CLIENT);
            var r = ContextResourcesTest.resources(f);
            repository(f);
            String e = UUID.randomUUID().toString();
            event(f, e, "DONE");
            var ref = upload(r, p, "versioned");
            aged(f, ref, 2 * DAY);
            f.base.db.update(
                    "INSERT INTO agent_resource_snapshot VALUES(?,?,?,'git',?,?,?,?)",
                    ref.resource_id(),
                    CLIENT,
                    "source",
                    ApiAccess.hash("source"),
                    "b".repeat(40),
                    ApiAccess.hash(e),
                    ApiAccess.hash("request"));
            f.base.db.update(
                    "INSERT INTO agent_review_evidence VALUES(?,?,'{}',?)",
                    e,
                    ApiPlatformTest.JSON.writeValueAsString(List.of(ref)),
                    System.currentTimeMillis() - 2 * HOUR);
            String t = task(f, p, "versioned-bound", ref);
            finished(f, t, "COMPLETED");
            f.base.db.update("UPDATE agent_review_event SET task_id=? WHERE event_id=?", t, e);
            var receipt =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_resource_snapshot WHERE resource_id=?",
                            ref.resource_id());
            assertEquals(1, local(f, false).cleanup().purged());
            assertEquals(
                    receipt,
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_resource_snapshot WHERE resource_id=?",
                            ref.resource_id()));
        }
    }
}
