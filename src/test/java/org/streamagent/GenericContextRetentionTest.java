package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;
import static org.streamagent.domain.access.ContextResourceUsage.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.LocalExecutionGuard;
import org.streamagent.domain.access.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/**
 * Isolated migrated DB + product upload/admission/lease/reference/cleanup APIs. No new business.
 */
class GenericContextRetentionTest {
    static final String PROVIDER = "fixture.lifecycle";

    static void dropReview(JdbcTemplate db) {
        for (var table :
                db.queryForList(
                        "SELECT table_name FROM information_schema.tables WHERE"
                                + " table_schema='PUBLIC' AND table_name LIKE 'AGENT_REVIEW_%'",
                        String.class)) db.execute("DROP TABLE " + table + " CASCADE");
    }

    static ContextRetentionPolicy policy(
            String client,
            long orphan,
            long success,
            long failure,
            long cancel,
            Set<String> providers) {
        return new ContextRetentionPolicy(client, 1, orphan, success, failure, cancel, providers);
    }

    static ContextRetentionPolicies registry(
            List<ContextRetentionPolicy> policies, ContextResourceUsage... providers) {
        return new ContextRetentionPolicies(List.of(() -> policies), List.of(providers));
    }

    static final class OwnerProvider implements ContextResourceUsage {
        final JdbcTemplate db;
        final Set<String> failures = ConcurrentHashMap.newKeySet();

        OwnerProvider(JdbcTemplate db) {
            this.db = db;
            db.execute(
                    "CREATE TABLE IF NOT EXISTS fixture_context_owner(kind VARCHAR(32),id"
                        + " VARCHAR(128),client_id VARCHAR(64),business_tenant"
                        + " VARCHAR(128),business_subject VARCHAR(128),revision BIGINT,fingerprint"
                        + " VARCHAR(64),state VARCHAR(32),created_at BIGINT,finished_at"
                        + " BIGINT,lease_until BIGINT,PRIMARY KEY(kind,id))");
        }

        public String id() {
            return PROVIDER;
        }

        public Proof inspect(Resource r, long at, long floor) {
            if (failures.contains(r.id()))
                throw new IllegalStateException("synthetic provider outage");
            return Proof.EMPTY;
        }

        public Owner owner(Resource r, Reference ref, long at) {
            var rows =
                    db.queryForList(
                            "SELECT * FROM fixture_context_owner WHERE kind=? AND id=?",
                            ref.kind().name(),
                            ref.ownerId());
            if (rows.size() != 1) return Owner.unknown();
            var o = rows.getFirst();
            return new Owner(
                    (String) o.get("client_id"),
                    (String) o.get("business_tenant"),
                    (String) o.get("business_subject"),
                    ((Number) o.get("revision")).longValue(),
                    (String) o.get("fingerprint"),
                    State.valueOf((String) o.get("state")),
                    ((Number) o.get("created_at")).longValue(),
                    ((Number) o.get("finished_at")).longValue(),
                    ((Number) o.get("lease_until")).longValue());
        }

        Reference create(ApiAccess.Principal p, Kind kind, String id, long now) {
            var ref = new Reference(PROVIDER, kind, id, 1, ApiAccess.hash(kind + ":" + id));
            db.update(
                    "INSERT INTO fixture_context_owner VALUES(?,?,?,?,?,1,?,'ACTIVE',?,0,0)",
                    kind.name(),
                    id,
                    p.clientId(),
                    p.businessTenant(),
                    p.businessSubject(),
                    ref.ownerFingerprint(),
                    now);
            return ref;
        }

        void finish(Reference r, String state, long at) {
            db.update(
                    "UPDATE fixture_context_owner SET state=?,finished_at=? WHERE kind=? AND id=?",
                    state,
                    at,
                    r.kind().name(),
                    r.ownerId());
        }
    }

    static class Fixture extends ApiPlatformTest.Fixture {
        final ApiAccess.Principal caller;
        final ContextResources resources;
        final OwnerProvider provider;
        final AtomicLong time = new AtomicLong();
        ContextRetentionPolicies policies;
        final TransactionTemplate tx;
        final TenantGovernance governance;
        final DurableStore timed;

        Fixture() throws Exception {
            super("h2");
            dropReview(base.db);
            caller = ContextResourceRetentionTest.caller(this, "alpha");
            resources = ContextResourcesTest.resources(this);
            governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            tx = ContextResourceRetentionTest.tx(this);
            provider = new OwnerProvider(base.db);
            policies =
                    registry(
                            List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of(PROVIDER))),
                            provider);
            install(policies);
            timed = spy(base.store);
            doAnswer(a -> time.get()).when(timed).now();
            doReturn(1L).when(timed).executionFloor();
            time.set(base.store.now());
            ReflectionTestUtils.setField(
                    base.store,
                    "localExecutionGuard",
                    new LocalExecutionGuard(base.db, ApiPlatformTest.JSON, "", 1));
        }

        void install(ContextRetentionPolicies p) {
            policies = p;
            ReflectionTestUtils.setField(resources, "retentionPolicies", p);
        }

        ContextResources.Ref upload(String key) {
            return ContextResourceRetentionTest.upload(resources, caller, key);
        }

        String submit(ContextResources.Ref ref, String key) {
            return ContextResourceRetentionTest.task(this, caller, key, ref);
        }

        DurableStore.Run claim(String task) {
            return Objects.requireNonNull(
                    base.store.claim(
                            ContextResourceRetentionTest.run(this, task), "fixture", 60000));
        }

        void finish(String task, String status) {
            var run = claim(task);
            switch (status) {
                case "COMPLETED" -> base.store.complete(run, "{\"answer\":\"kept result\"}");
                case "FAILED" -> base.store.fail(run, new ApiProblem(422, "FIXTURE_INPUT_INVALID"));
                case "CANCELLED" -> base.store.cancelApiTask(run.sessionId(), run.id());
                default -> throw new IllegalArgumentException();
            }
        }

        ContextResourceReferences references() {
            return new ContextResourceReferences(
                    base.db, resources, access, governance, policies, base.store);
        }

        ContextResourceRetention cleaner(boolean dry, int batch) {
            var c = new ContextResourceRetention(base.db, tx, timed, 0, 0, dry, batch, 1000);
            ReflectionTestUtils.setField(c, "localExecution", true);
            ReflectionTestUtils.setField(c, "policies", policies);
            return c;
        }

        void age() {
            time.set(base.store.now() + 120000);
            ContextResourceRetentionTest.due(this);
        }

        ContextResourceRetention.Result clean() {
            age();
            return cleaner(false, 256).cleanup();
        }

        long count(String table) {
            return base.db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        }

        String body(ContextResources.Ref r) {
            return ContextResourceRetentionTest.body(this, r);
        }
    }

    @Test
    void genericUploadBindReadExecuteAndRetireWithoutAnyReviewSchemaOrProvider() throws Exception {
        try (var f = new Fixture()) {
            f.install(registry(List.of(policy("alpha", 1000, 1000, 1000, 1000, Set.of()))));
            var r = f.upload("body");
            String task = f.submit(r, "task");
            var owned = f.claim(task);
            assertEquals("private body", f.resources.forRun(owned).getFirst().text());
            assertEquals(
                    "private body", f.resources.content(f.caller, r.resource_id()).get("text"));
            assertEquals(0, f.clean().purged());
            f.base.store.complete(owned, "{\"answer\":\"kept result\"}");
            var frozen = f.base.db.queryForList("SELECT * FROM agent_api_task_context");
            var runs = f.base.db.queryForList("SELECT * FROM agent_run");
            assertEquals(1, f.clean().purged());
            assertNull(f.body(r));
            assertEquals(frozen, f.base.db.queryForList("SELECT * FROM agent_api_task_context"));
            assertEquals(runs, f.base.db.queryForList("SELECT * FROM agent_run"));
            assertEquals(r.sha256(), f.resources.metadata(f.caller, r.resource_id()).get("sha256"));
            assertEquals(1, f.count("agent_context_retirement"));
            assertEquals(0, f.clean().purged());
            assertEquals(task, f.submit(r, "task"));
            assertEquals(r.resource_id(), f.upload("body").resource_id());
            assertEquals(
                    "CONTEXT_RESOURCE_BODY_PURGED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.resources.content(f.caller, r.resource_id()))
                            .code);
            assertThrows(ApiProblem.class, () -> f.submit(r, "new"));
            assertEquals(
                    "kept result",
                    ((com.fasterxml.jackson.databind.JsonNode)
                                    f.tasks.result(f.caller, task).get("data"))
                            .path("answer")
                            .asText());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"COMPLETED", "FAILED", "CANCELLED"})
    void eachTerminalDispositionUsesIndependentGraceAndDisabledWindowPins(String status)
            throws Exception {
        try (var f = new Fixture()) {
            long success = status.equals("COMPLETED") ? 180000 : 1000,
                    failed = status.equals("FAILED") ? 180000 : 1000,
                    cancel = status.equals("CANCELLED") ? 180000 : 1000;
            f.install(registry(List.of(policy("alpha", 1000, success, failed, cancel, Set.of()))));
            var r = f.upload("terminal");
            var task = f.submit(r, "task");
            f.finish(task, status);
            assertEquals(0, f.clean().purged());
            f.time.addAndGet(180000);
            ContextResourceRetentionTest.due(f);
            assertEquals(1, f.cleaner(false, 32).cleanup().purged());
            var next = f.upload("disabled");
            var t = f.submit(next, "next");
            f.finish(t, status);
            f.install(
                    registry(
                            List.of(
                                    policy(
                                            "alpha",
                                            1000,
                                            status.equals("COMPLETED") ? 0 : 1000,
                                            status.equals("FAILED") ? 0 : 1000,
                                            status.equals("CANCELLED") ? 0 : 1000,
                                            Set.of()))));
            assertEquals(0, f.clean().purged());
            assertNotNull(f.body(next));
        }
    }

    @Test
    void orphanGraceIsSeparateAndSharedResourceWaitsForAllOwnersAndLongestDisposition()
            throws Exception {
        try (var f = new Fixture()) {
            f.install(registry(List.of(policy("alpha", 240000, 1000, 180000, 1000, Set.of()))));
            var orphan = f.upload("orphan");
            var shared = f.upload("shared");
            String one = f.submit(shared, "one"), two = f.submit(shared, "two");
            f.finish(one, "COMPLETED");
            assertEquals(0, f.clean().purged());
            f.finish(two, "FAILED");
            assertEquals(0, f.clean().purged());
            f.time.addAndGet(100000);
            ContextResourceRetentionTest.due(f);
            assertEquals(1, f.cleaner(false, 32).cleanup().purged());
            assertNull(f.body(shared));
            assertNotNull(f.body(orphan));
            f.time.addAndGet(100000);
            ContextResourceRetentionTest.due(f);
            assertEquals(1, f.cleaner(false, 32).cleanup().purged());
        }
    }

    @ParameterizedTest
    @EnumSource(
            value = Kind.class,
            names = {"ARTIFACT", "TOOL_INTENT", "ACTION_INTENT"})
    void trustedAdditionalOwnerLifecycleIsExecutionWiredAndImmutableReceiptSurvivesRetirement(
            Kind kind) throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("owned");
            var ref = f.provider.create(f.caller, kind, "owner", f.base.store.now());
            f.references().bind(f.caller, r, ref);
            assertEquals(1, f.count("agent_context_reference"));
            assertEquals(0, f.clean().purged());
            assertEquals(
                    "CONTEXT_RESOURCE_IN_USE",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.resources.release(f.caller, r.resource_id()))
                            .code);
            f.provider.finish(ref, "COMPLETED", f.base.store.now());
            assertEquals(1, f.clean().purged());
            assertNull(f.body(r));
            assertDoesNotThrow(() -> f.references().bind(f.caller, r, ref));
            assertEquals(1, f.count("agent_context_reference"));
            assertEquals(1, f.count("agent_context_retirement"));
            var changed = new Reference(PROVIDER, kind, "owner", 2, ApiAccess.hash("changed"));
            assertEquals(
                    "CONTEXT_OWNER_CONFLICT",
                    assertThrows(ApiProblem.class, () -> f.references().bind(f.caller, r, changed))
                            .code);
            var history =
                    new ContextHistoryRetention(f.base.db, f.tx, f.base.store, "alpha", 1000, 32);
            ReflectionTestUtils.setField(history, "retentionPolicies", f.policies);
            assertFalse(
                    Boolean.TRUE.equals(
                            f.tx.execute(s -> history.forget("alpha", r.resource_id()))));
            assertEquals(1, f.count("agent_api_context_resource"));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "scope",
                "client",
                "revision",
                "fingerprint",
                "missing",
                "unknown",
                "lease",
                "future"
            })
    void ownerScopeRevisionFingerprintMissingUnknownAndLeaseAlwaysFailClosed(String damage)
            throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("owned");
            var ref = f.provider.create(f.caller, Kind.ARTIFACT, "owner", f.base.store.now());
            f.references().bind(f.caller, r, ref);
            f.provider.finish(ref, "COMPLETED", f.base.store.now());
            switch (damage) {
                case "scope" ->
                        f.base.db.update(
                                "UPDATE fixture_context_owner SET business_subject='foreign'");
                case "client" ->
                        f.base.db.update("UPDATE fixture_context_owner SET client_id='foreign'");
                case "revision" -> f.base.db.update("UPDATE fixture_context_owner SET revision=2");
                case "fingerprint" ->
                        f.base.db.update(
                                "UPDATE fixture_context_owner SET fingerprint=?", "f".repeat(64));
                case "missing" -> f.base.db.update("DELETE FROM fixture_context_owner");
                case "unknown" ->
                        f.base.db.update("UPDATE fixture_context_owner SET state='UNKNOWN'");
                case "lease" ->
                        f.base.db.update(
                                "UPDATE fixture_context_owner SET lease_until=?",
                                f.base.store.now() + 600000);
                case "future" ->
                        f.base.db.update(
                                "UPDATE fixture_context_owner SET finished_at=?",
                                f.base.store.now() + 600000);
            }
            assertEquals(0, f.clean().purged());
            assertNotNull(f.body(r));
        }
    }

    @Test
    void providerFailurePinsOnlyAffectedResourceAndMissingProviderDoesNotDisableAnotherApplication()
            throws Exception {
        try (var f = new Fixture()) {
            var bad = f.upload("bad");
            var good = f.upload("good");
            f.provider.failures.add(bad.resource_id());
            var result = f.clean();
            assertEquals(1, result.failed());
            assertEquals(1, result.purged());
            assertNotNull(f.body(bad));
            assertNull(f.body(good));
            var beta = ContextResourceRetentionTest.caller(f, "beta");
            var b = ContextResourceRetentionTest.upload(f.resources, beta, "beta");
            f.install(
                    registry(
                            List.of(
                                    policy(
                                            "alpha",
                                            1000,
                                            1000,
                                            1000,
                                            1000,
                                            Set.of("missing.provider")),
                                    policy("beta", 1000, 1000, 1000, 1000, Set.of()))));
            var next = f.clean();
            assertEquals(1, next.failed());
            assertEquals(1, next.purged());
            assertNull(f.body(b));
            assertNotNull(f.body(bad));
        }
    }

    @Test
    void actualUnavailableReviewSchemaPinsOnlyItsRegisteredClientAndGenericPolicyStillCleans()
            throws Exception {
        try (var f = new Fixture()) {
            var review = ContextResourceRetentionTest.caller(f, "repo-triage-development");
            var pr = ContextResourceRetentionTest.upload(f.resources, review, "review");
            var generic = f.upload("generic");
            var reviewUsage =
                    new org.streamagent.domain.review.ReviewContextRetentionUsage(f.base.db);
            f.install(
                    registry(
                            List.of(
                                    policy("alpha", 1000, 1000, 1000, 1000, Set.of()),
                                    policy(
                                            review.clientId(),
                                            1000,
                                            1000,
                                            1000,
                                            1000,
                                            Set.of("review.context"))),
                            reviewUsage));
            var result = f.clean();
            assertEquals(1, result.failed());
            assertEquals(1, result.purged());
            assertNull(f.body(generic));
            assertNotNull(f.body(pr));
        }
    }

    @Test
    void proofOverflowPinsBodyAndCountsFailureWithoutAFalseRetirementReceipt() throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("overflow");
            var rows = new ArrayList<Object[]>();
            for (int i = 0; i < 4097; i++)
                rows.add(
                        new Object[] {
                            r.resource_id(),
                            "owner" + i,
                            ApiAccess.hash("owner" + i),
                            ApiAccess.hash(""),
                            ApiAccess.hash(""),
                            r.sha256(),
                            f.base.store.now()
                        });
            f.base.db.batchUpdate(
                    "INSERT INTO"
                        + " agent_context_reference(resource_id,provider_id,owner_kind,owner_id,owner_revision,owner_fingerprint,client_id,tenant_hash,subject_hash,revision,sha256,created_at)"
                        + " VALUES(?,'fixture.lifecycle','ARTIFACT',?,1,?,'alpha',?,?,1,?,?)",
                    rows);
            var result = f.clean();
            assertEquals(1, result.failed());
            assertEquals(0, result.purged());
            assertNotNull(f.body(r));
            assertEquals(0, f.count("agent_context_retirement"));
        }
    }

    @Test
    void defaultsImportedCohortsAndUnregisteredClientsRemainUntouchedEvenWithOtherPoliciesEnabled()
            throws Exception {
        try (var f = new Fixture()) {
            var old = f.upload("old");
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET created_at=1 WHERE resource_id=?",
                    old.resource_id());
            var beta = ContextResourceRetentionTest.caller(f, "beta");
            var unregistered = ContextResourceRetentionTest.upload(f.resources, beta, "beta");
            var next = f.upload("new");
            var result = f.clean();
            assertEquals(1, result.purged());
            assertNull(f.body(next));
            assertNotNull(f.body(old));
            assertNotNull(f.body(unregistered));
            f.install(registry(List.of()));
            assertFalse(f.cleaner(false, 32).enabled());
            assertEquals(0, f.clean().scanned());
        }
    }

    @Test
    void logicalDeleteAndLiveReferencesKeepQuotaUntilActualBodyRetirement() throws Exception {
        try (var f = new Fixture()) {
            ReflectionTestUtils.setField(
                    f.resources, "storagePolicy", new ContextStoragePolicy(1, 1024, 1, 1024));
            var r = f.upload("one");
            var task = f.submit(r, "task");
            f.resources.delete(f.caller, r.resource_id());
            assertNotNull(f.body(r));
            assertThrows(ApiProblem.class, () -> f.upload("two"));
            assertEquals(0, f.clean().purged());
            f.finish(task, "COMPLETED");
            assertEquals(1, f.clean().purged());
            assertDoesNotThrow(() -> f.upload("two"));
            assertEquals(2, f.count("agent_api_context_resource"));
            assertEquals(r.resource_id(), f.upload("one").resource_id());
        }
    }

    @Test
    void retainedBodyConsumesQuotaEvenIfAnAdvisoryRetentionFlagIsIncorrect() throws Exception {
        try (var f = new Fixture()) {
            ReflectionTestUtils.setField(
                    f.resources, "storagePolicy", new ContextStoragePolicy(1, 1024, 1, 1024));
            var r = f.upload("retained");
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET online_retained=FALSE WHERE"
                            + " resource_id=?",
                    r.resource_id());
            assertEquals(
                    "CONTEXT_STORAGE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.upload("blocked")).code);
            assertEquals(1, f.clean().purged());
            assertDoesNotThrow(() -> f.upload("space"));
        }
    }

    @Test
    void unknownExternalEffectAndUnfinishedReadToolPinEvenAfterRunFailure() throws Exception {
        try (var f = new Fixture()) {
            for (boolean write : List.of(false, true)) {
                var r = f.upload("tool-" + write);
                var task = f.submit(r, "task-" + write);
                var run = f.claim(task);
                var ledger = new ToolLedger(f.base.db, f.base.store);
                ledger.start(run, 1, "fixture", "lookup", "{}", ApiAccess.hash("{}"), write);
                f.base.store.fail(
                        run,
                        write
                                ? new ToolLedger.UncertainOutcome()
                                : new ApiProblem(422, "FIXTURE_INPUT_INVALID"));
                assertEquals(0, f.clean().purged());
                assertNotNull(f.body(r));
            }
            assertEquals(2, f.count("agent_tool_call"));
            assertEquals(0, f.count("agent_context_retirement"));
        }
    }

    @Test
    void operatorAttentionDecisionPinsFailedRunWhileOrdinaryFailureGraceRemainsIndependent()
            throws Exception {
        try (var f = new Fixture()) {
            var attention = f.upload("attention");
            var t = f.submit(attention, "attention-task");
            var run = f.claim(t);
            f.base.store.fail(
                    run,
                    new org.streamagent.domain.execution.EngineEvent.Failure(
                            org.streamagent.domain.execution.EngineEvent.Code.STOP_FAILED));
            var ordinary = f.upload("ordinary");
            var task = f.submit(ordinary, "ordinary-task");
            f.finish(task, "FAILED");
            var result = f.clean();
            assertEquals(1, result.purged());
            assertNull(f.body(ordinary));
            assertNotNull(f.body(attention));
            assertEquals(
                    "ATTENTION",
                    f.base.db.queryForObject(
                            "SELECT action FROM agent_run_recovery_decision WHERE run_id=?",
                            String.class,
                            run.id()));
        }
    }

    @Test
    void unknownDanglingProvenanceAndScopeHashMismatchCannotBecomeOrphans() throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("scope");
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET subject_hash=? WHERE resource_id=?",
                    ApiAccess.hash("wrong"),
                    r.resource_id());
            assertEquals(0, f.clean().purged());
            f.base.db.update(
                    "UPDATE agent_api_context_resource SET subject_hash=? WHERE resource_id=?",
                    ApiAccess.hash(""),
                    r.resource_id());
            var other = f.submit(r, "task");
            var run = f.claim(other);
            f.base.store.complete(run, "{\"answer\":\"ok\"}");
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_run_context(run_id,session_id,provenance,context_characters,created_at)"
                        + " VALUES(?,?,?,0,?)",
                    run.id(),
                    run.sessionId(),
                    "{\"context_resources\":[{\"resource_id\":\"" + r.resource_id() + "\"}]}",
                    f.base.store.now());
            f.base.db.update(
                    "DELETE FROM agent_api_task_context WHERE resource_id=?", r.resource_id());
            assertEquals(0, f.clean().purged());
            assertNotNull(f.body(r));
        }
    }

    @Test
    void retainedReceiptsCannotBeForgottenOrPartiallyCommittedWhenAuditInsertFails()
            throws Exception {
        try (var f = new Fixture()) {
            var r = f.upload("audit");
            f.base.db.update(
                    "INSERT INTO agent_context_retirement VALUES(?,1,?,?,?,1,1)",
                    r.resource_id(),
                    r.sha256(),
                    ApiAccess.hash("policy"),
                    ApiAccess.hash("proof"));
            var before = f.resources.metadata(f.caller, r.resource_id());
            var result = f.clean();
            assertEquals(1, result.failed());
            assertEquals(0, result.purged());
            assertEquals(before, f.resources.metadata(f.caller, r.resource_id()));
            assertNotNull(f.body(r));
        }
    }

    @Test
    void registryRejectsDuplicatePoliciesAndProvidersAndOwnerBindingRequiresExactAllowedScope()
            throws Exception {
        try (var f = new Fixture()) {
            var p = policy("alpha", 1000, 1000, 1000, 1000, Set.of(PROVIDER));
            assertThrows(IllegalArgumentException.class, () -> registry(List.of(p, p), f.provider));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> registry(List.of(p), f.provider, f.provider));
            var r = f.upload("ref");
            var foreign =
                    new ApiAccess.Principal(
                            "alpha", f.caller.keyId(), f.caller.scopes(), "foreign", "foreign");
            var owner = f.provider.create(f.caller, Kind.ARTIFACT, "owner", f.base.store.now());
            assertThrows(ApiProblem.class, () -> f.references().bind(foreign, r, owner));
            var denied =
                    new Reference(
                            "unregistered", Kind.ARTIFACT, "owner", 1, owner.ownerFingerprint());
            assertEquals(
                    "CONTEXT_OWNER_PROVIDER_DENIED",
                    assertThrows(ApiProblem.class, () -> f.references().bind(f.caller, r, denied))
                            .code);
            assertEquals(0, f.count("agent_context_reference"));
        }
    }
}
