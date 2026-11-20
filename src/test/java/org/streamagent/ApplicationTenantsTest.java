package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;

class ApplicationTenantsTest {
    static final class Fixture extends ApiPlatformTest.Fixture {
        final TenantGovernance governance;
        final ApplicationTenants tenants;
        final ApiAccess.Issued credential;

        Fixture() throws Exception {
            this("h2");
        }

        Fixture(String backend) throws Exception {
            super(backend);
            client("alpha");
            credential = key("alpha");
            governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            tenants =
                    new ApplicationTenants(
                            base.db, governance, new AdminAudit(base.db, ApiPlatformTest.JSON));
            var beans = new StaticListableBeanFactory();
            beans.addBean("tenants", tenants);
            ReflectionTestUtils.setField(
                    access, "applicationTenants", beans.getBeanProvider(ApplicationTenants.class));
            ReflectionTestUtils.setField(
                    governance,
                    "applicationTenants",
                    beans.getBeanProvider(ApplicationTenants.class));
        }

        ApplicationTenants.Policy policy(
                boolean enabled,
                boolean required,
                ApplicationTenants.Limits tenant,
                ApplicationTenants.Limits subject,
                int maxTenants,
                int maxSubjects) {
            return tenants.save(
                    "alpha",
                    new ApplicationTenants.Policy(
                            "alpha",
                            enabled,
                            required,
                            tenants.get("alpha").revision(),
                            tenant,
                            subject,
                            maxTenants,
                            maxSubjects),
                    "admin");
        }

        ApplicationTenants.Policy enable() {
            var defaults = tenants.get("alpha");
            return policy(true, false, defaults.tenant(), defaults.subject(), 1024, 1024);
        }

        ApiAccess.Principal caller(String tenant, String subject) {
            return access.authenticate(credential.apiKey(), "tasks:create", tenant, subject);
        }

        String task(ApiAccess.Principal caller) {
            return (String) tasks.submit(caller, UUID.randomUUID().toString(), request()).get("id");
        }

        String session(String task) {
            return base.db.queryForObject(
                    "SELECT session_id FROM agent_api_task WHERE task_id=?", String.class, task);
        }

        String run(String task) {
            return base.db.queryForObject(
                    "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
        }

        DurableStore secondNode() {
            var second =
                    new DurableStore(
                            base.db,
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(base.db.getDataSource())),
                            ApiPlatformTest.JSON);
            for (String field :
                    List.of("security", "governance", "agents", "apiTasks", "apiEvents"))
                ReflectionTestUtils.setField(
                        second, field, ReflectionTestUtils.getField(base.store, field));
            return second;
        }

        void reserve(String session, long tokens, long at) {
            governance.session(
                    session,
                    () -> {
                        governance.reserve(session, tokens, at);
                        return null;
                    });
        }
    }

    private static ApplicationTenants.Limits limits(
            int pending, int running, int rpm, long daily, long monthly) {
        return new ApplicationTenants.Limits(pending, running, rpm, daily, monthly);
    }

    @Test
    void defaultIsLegacyAndRequiredDoesNotRetroactivelyHideExistingTasks() throws Exception {
        try (var f = new Fixture()) {
            assertFalse(f.tenants.get("alpha").enabled());
            var legacy = f.caller("", "");
            String old = f.task(legacy);
            assertNull(f.tenants.sessionPrincipal(f.session(old)));
            assertEquals(
                    "BUSINESS_TENANCY_DISABLED",
                    assertThrows(ApiProblem.class, () -> f.caller("household:A", "user:Alice"))
                            .code);
            var policy = f.enable();
            var alice = f.caller("household:A", "user:Alice");
            String own = f.task(alice);
            var snapshot = f.tenants.sessionPrincipal(f.session(own));
            assertEquals("household:A", snapshot.businessTenant());
            assertEquals("user:Alice", snapshot.businessSubject());
            assertEquals(
                    "api:alpha",
                    f.base.db.queryForObject(
                            "SELECT tenant_id FROM agent_session WHERE session_id=?",
                            String.class,
                            f.session(own)));
            f.policy(true, true, policy.tenant(), policy.subject(), 1024, 1024);
            assertEquals(
                    "BUSINESS_SCOPE_REQUIRED",
                    assertThrows(ApiProblem.class, () -> f.task(legacy)).code);
            assertEquals(old, f.tasks.view(legacy, old).get("id"));
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.tasks.view(legacy, own)).status);
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.tasks.view(alice, old)).status);
            assertEquals(
                    "REVISION_CONFLICT",
                    assertThrows(ApiProblem.class, () -> f.tenants.save(policy, "admin")).code);
            f.policy(false, true, policy.tenant(), policy.subject(), 1024, 1024);
            var existing = f.caller("household:A", "user:Alice");
            assertEquals(own, f.tasks.view(existing, own).get("id"));
            assertEquals(
                    "BUSINESS_TENANCY_DISABLED",
                    assertThrows(ApiProblem.class, () -> f.task(existing)).code);
            assertDoesNotThrow(
                    () ->
                            f.governance.tenant(
                                    "api:alpha",
                                    () -> {
                                        f.tenants.admitDerived(existing);
                                        return null;
                                    }));
            assertDoesNotThrow(
                    () ->
                            f.governance.tenant(
                                    "api:alpha",
                                    () -> {
                                        f.tenants.admitDerived(legacy);
                                        return null;
                                    }));
            assertEquals(
                    "BUSINESS_TENANCY_DISABLED",
                    assertThrows(ApiProblem.class, () -> f.caller("household:B", "user:Alice"))
                            .code);
        }
    }

    @Test
    void scopeIsCaseSensitiveAndBindingIsImmutable() throws Exception {
        try (var f = new Fixture()) {
            f.enable();
            var upper = f.caller("household:FamilyA", "user:Alice");
            var lower = f.caller("household:familya", "user:alice");
            String first = f.task(upper), second = f.task(lower);
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_business_tenant", Integer.class));
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.tasks.view(lower, first)).status);
            assertEquals(
                    404, assertThrows(ApiProblem.class, () -> f.tasks.view(upper, second)).status);
            f.governance.session(
                    f.session(first),
                    () -> {
                        f.tenants.bindSession(upper, f.session(first));
                        return null;
                    });
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.governance.session(
                                    f.session(first),
                                    () -> {
                                        f.tenants.bindSession(lower, f.session(first));
                                        return null;
                                    }));
            assertEquals(
                    "household:FamilyA",
                    f.tenants.sessionPrincipal(f.session(first)).businessTenant());
            assertThrows(ApiProblem.class, () -> f.caller("household:FamilyA", ""));
            assertThrows(ApiProblem.class, () -> f.caller("household:FamilyA ", "user:Alice"));
        }
    }

    @Test
    void concurrentAdmissionCannotOverbookTenantOrSubjectPendingWork() throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            f.policy(
                    true,
                    true,
                    limits(4, 2, 100, 100000, 3100000),
                    limits(2, 1, 100, 100000, 3100000),
                    1024,
                    1024);
            var callers =
                    List.of(
                            f.caller("family:A", "alice"),
                            f.caller("family:A", "bob"),
                            f.caller("family:A", "carol"));
            var start = new CountDownLatch(1);
            var attempts = new ArrayList<Future<String>>();
            for (int i = 0; i < 12; i++) {
                var caller = callers.get(i % 3);
                attempts.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    try {
                                        return f.task(caller);
                                    } catch (ApiProblem ex) {
                                        assertTrue(
                                                Set.of(
                                                                "BUSINESS_TENANT_QUEUE_LIMITED",
                                                                "BUSINESS_SUBJECT_QUEUE_LIMITED")
                                                        .contains(ex.code));
                                        return null;
                                    }
                                }));
            }
            start.countDown();
            int accepted = 0;
            for (var attempt : attempts) if (attempt.get(15, TimeUnit.SECONDS) != null) accepted++;
            assertEquals(4, accepted);
            assertEquals(
                    4,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_session_scope", Integer.class));
            for (var caller : callers)
                assertTrue(
                        f.base.db.queryForObject(
                                        "SELECT COUNT(*) FROM agent_api_session_scope WHERE"
                                                + " subject_hash=?",
                                        Integer.class,
                                        ApiAccess.hash(caller.businessSubject()))
                                <= 2);
            assertNotNull(f.task(f.caller("family:B", "alice")));
            assertEquals(
                    5, f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        }
    }

    @Test
    void workerNodesShareNestedRunningSlotsAndReleaseThemOnCompletion() throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            f.policy(
                    true,
                    true,
                    limits(8, 2, 100, 100000, 3100000),
                    limits(4, 1, 100, 100000, 3100000),
                    1024,
                    1024);
            var callers =
                    List.of(
                            f.caller("family:A", "alice"),
                            f.caller("family:A", "bob"),
                            f.caller("family:B", "alice"),
                            f.caller("family:B", "bob"),
                            f.caller("family:C", "alice"),
                            f.caller("family:C", "bob"));
            var runs = new ArrayList<String>();
            for (var caller : callers) for (int i = 0; i < 2; i++) runs.add(f.run(f.task(caller)));
            var second = f.secondNode();
            var start = new CountDownLatch(1);
            var attempts = new ArrayList<Future<DurableStore.Run>>();
            for (int i = 0; i < runs.size(); i++) {
                var node = i % 2 == 0 ? f.base.store : second;
                String run = runs.get(i);
                attempts.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    return node.claim(run, UUID.randomUUID().toString(), 60000);
                                }));
            }
            start.countDown();
            var running = new ArrayList<DurableStore.Run>();
            for (var attempt : attempts) {
                var run = attempt.get(15, TimeUnit.SECONDS);
                if (run != null) running.add(run);
            }
            assertEquals(4, running.size());
            var counts =
                    f.base.db.queryForList(
                            "SELECT s.tenant_hash,s.subject_hash,COUNT(*) AS total FROM agent_run r"
                                    + " JOIN agent_api_session_scope s ON s.session_id=r.session_id"
                                    + " WHERE r.status='RUNNING' GROUP BY"
                                    + " s.tenant_hash,s.subject_hash");
            assertEquals(4, counts.size());
            for (var row : counts) assertEquals(1, ((Number) row.get("total")).intValue());
            var finished = running.getFirst();
            f.base.store.complete(finished, "{\"answer\":\"done\"}");
            String hash =
                    f.base.db.queryForObject(
                            "SELECT tenant_hash FROM agent_api_session_scope WHERE session_id=?",
                            String.class,
                            finished.sessionId());
            String subject =
                    f.base.db.queryForObject(
                            "SELECT subject_hash FROM agent_api_session_scope WHERE session_id=?",
                            String.class,
                            finished.sessionId());
            String next =
                    f.base.db.queryForObject(
                            "SELECT r.run_id FROM agent_run r JOIN agent_api_session_scope s ON"
                                    + " s.session_id=r.session_id WHERE r.status='CREATED' AND"
                                    + " s.tenant_hash=? AND s.subject_hash=?",
                            String.class,
                            hash,
                            subject);
            // All scopes share the app's four slots; the released subject can be claimed again.
            assertTrue(
                    f.tenants.canExecute(f.base.store.run(next).sessionId(), f.base.store.now()));
            // Durable capacity deferral deliberately retains its not-before time across nodes.
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .until(
                            () -> second.claim(next, "replacement", 60000),
                            java.util.Objects::nonNull);
        }
    }

    @Test
    void nestedRateLimitsShareKeysAndRejectedRequestsRollbackAllCounters() throws Exception {
        try (var f = new Fixture()) {
            f.policy(
                    true,
                    false,
                    limits(8, 2, 3, 100000, 3100000),
                    limits(4, 1, 2, 100000, 3100000),
                    1024,
                    1024);
            f.caller("family:A", "alice");
            var rotated = f.key("alpha");
            f.access.authenticate(rotated.apiKey(), "tasks:read", "family:A", "alice");
            long before =
                    f.base.db.queryForObject(
                            "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                            Long.class);
            assertEquals(
                    "BUSINESS_SUBJECT_RATE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.caller("family:A", "alice")).code);
            assertEquals(
                    before,
                    f.base.db.queryForObject(
                            "SELECT rate_count FROM agent_api_client WHERE client_id='alpha'",
                            Long.class));
            f.caller("family:A", "bob");
            assertEquals(
                    "BUSINESS_TENANT_RATE_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.caller("family:A", "bob")).code);
            assertNotNull(f.caller("family:B", "alice"));
            assertEquals(
                    3,
                    f.base.db.queryForObject(
                            "SELECT rate_count FROM agent_api_business_tenant WHERE tenant_hash=?",
                            Integer.class,
                            ApiAccess.hash("family:A")));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT rate_count FROM agent_api_business_subject WHERE tenant_hash=?"
                                    + " AND subject_hash=?",
                            Integer.class,
                            ApiAccess.hash("family:A"),
                            ApiAccess.hash("bob")));
        }
    }

    @Test
    void aFullSubjectCannotHideAnotherSubjectFromTheWorkerCandidateBatch() throws Exception {
        try (var f = new Fixture()) {
            f.enable();
            var alice = f.caller("family:A", "alice");
            var bob = f.caller("family:A", "bob");
            String running = f.run(f.task(alice)),
                    blocked = f.run(f.task(alice)),
                    available = f.run(f.task(bob));
            f.base.db.update("UPDATE agent_run SET created_at=1 WHERE run_id=?", blocked);
            f.base.db.update("UPDATE agent_run SET created_at=2 WHERE run_id=?", available);
            assertNotNull(f.base.store.claim(running, "worker", 60000));
            assertNull(f.base.store.claim(blocked, "worker", 60000));
            assertEquals(List.of(available), f.base.store.candidates());
        }
    }

    @Test
    void batchedCandidateChecksKeepLegacyAndPreviouslyAcceptedDisabledScopes() throws Exception {
        try (var f = new Fixture()) {
            var legacy = f.caller("", "");
            String legacySession = f.session(f.task(legacy));
            var policy = f.enable();
            var alice = f.caller("family:A", "alice");
            var bob = f.caller("family:A", "bob");
            var other = f.caller("family:B", "alice");
            String first = f.task(alice),
                    blocked = f.session(f.task(alice)),
                    free = f.task(bob),
                    otherSession = f.session(f.task(other));
            assertNotNull(f.base.store.claim(f.run(first), "alice-worker", 60000));
            var candidates = List.of(blocked, f.session(free), otherSession, legacySession);
            assertEquals(
                    Set.of(f.session(free), otherSession, legacySession),
                    f.tenants.executableSessions(candidates, f.base.store.now()));
            assertNotNull(f.base.store.claim(f.run(free), "bob-worker", 60000));
            assertEquals(
                    Set.of(otherSession, legacySession),
                    f.tenants.executableSessions(candidates, f.base.store.now()));
            f.policy(false, true, policy.tenant(), policy.subject(), 1024, 1024);
            assertEquals(
                    Set.of(otherSession, legacySession),
                    f.tenants.executableSessions(candidates, f.base.store.now()));
            assertEquals(Set.of(), f.tenants.executableSessions(List.of(), f.base.store.now()));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.tenants.executableSessions(
                                    Collections.nCopies(65, legacySession), f.base.store.now()));
        }
    }

    @Test
    void tokenFailureRollsBackApplicationTenantAndSubjectReservationsTogether() throws Exception {
        try (var f = new Fixture()) {
            f.policy(
                    true,
                    false,
                    limits(8, 2, 100, 100, 120),
                    limits(4, 1, 100, 60, 100),
                    1024,
                    1024);
            String alice = f.session(f.task(f.caller("family:A", "alice"))),
                    bob = f.session(f.task(f.caller("family:A", "bob")));
            long now = java.time.Instant.parse("2026-10-15T12:00:00Z").toEpochMilli();
            f.reserve(alice, 50, now);
            assertThrows(TenantGovernance.Limited.class, () -> f.reserve(alice, 20, now));
            assertEquals(
                    100,
                    f.base.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_tenant_usage", Long.class));
            assertEquals(
                    200,
                    f.base.db.queryForObject(
                            "SELECT SUM(reserved_tokens) FROM agent_api_business_usage",
                            Long.class));
            f.reserve(bob, 50, now);
            assertThrows(TenantGovernance.Limited.class, () -> f.reserve(bob, 1, now));
            long nextDay =
                    java.time.Instant.ofEpochMilli(now)
                            .atZone(java.time.ZoneOffset.UTC)
                            .toLocalDate()
                            .plusDays(1)
                            .atStartOfDay(java.time.ZoneOffset.UTC)
                            .toInstant()
                            .toEpochMilli();
            f.reserve(bob, 20, nextDay);
            assertThrows(TenantGovernance.Limited.class, () -> f.reserve(alice, 1, nextDay));
            assertEquals(
                    120,
                    f.base.db.queryForObject(
                            "SELECT reserved_tokens FROM agent_api_business_usage WHERE"
                                + " tenant_hash=? AND subject_hash='' AND period_key LIKE 'm:%'",
                            Long.class, ApiAccess.hash("family:A")));
        }
    }

    @Test
    void concurrentRegistrationIsBoundedWithoutMergingCaseVariants() throws Exception {
        try (var f = new Fixture();
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var limits = limits(8, 2, 100, 100000, 3100000);
            f.policy(true, false, limits, limits, 2, 2);
            var start = new CountDownLatch(1);
            var attempts = new ArrayList<Future<Boolean>>();
            for (int i = 0; i < 8; i++) {
                String name = "family:" + i;
                attempts.add(
                        pool.submit(
                                () -> {
                                    start.await();
                                    try {
                                        f.caller(name, "alice");
                                        return true;
                                    } catch (ApiProblem ex) {
                                        assertEquals("BUSINESS_TENANT_LIMITED", ex.code);
                                        return false;
                                    }
                                }));
            }
            start.countDown();
            int accepted = 0;
            for (var attempt : attempts) if (attempt.get(15, TimeUnit.SECONDS)) accepted++;
            assertEquals(2, accepted);
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_business_tenant", Integer.class));
            String tenant =
                    f.base.db
                            .queryForList(
                                    "SELECT business_tenant FROM agent_api_business_tenant",
                                    String.class)
                            .getFirst();
            f.caller(tenant, "Alice");
            assertEquals(
                    "BUSINESS_SUBJECT_LIMITED",
                    assertThrows(ApiProblem.class, () -> f.caller(tenant, "ALICE")).code);
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_api_business_subject WHERE tenant_hash=?",
                            Integer.class,
                            ApiAccess.hash(tenant)));
        }
    }

    @Test
    @EnabledIfEnvironmentVariable(named = "MYSQL_TEST_URL", matches = ".+")
    void authenticationUsesCurrentScopedCountersAfterAnOlderRepeatableReadSnapshot()
            throws Exception {
        try (var f = new Fixture(System.getenv("MYSQL_TEST_URL"));
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            f.policy(
                    true,
                    false,
                    limits(8, 2, 2, 100000, 3100000),
                    limits(4, 1, 2, 100000, 3100000),
                    1024,
                    1024);
            f.caller("family:A", "alice");
            var observed = new CountDownLatch(1);
            var committed = new CountDownLatch(1);
            var attempt =
                    pool.submit(
                            () -> {
                                var transaction =
                                        new TransactionTemplate(
                                                new DataSourceTransactionManager(
                                                        f.base.db.getDataSource()));
                                transaction.setIsolationLevel(
                                        org.springframework.transaction.TransactionDefinition
                                                .ISOLATION_REPEATABLE_READ);
                                return assertThrows(
                                                ApiProblem.class,
                                                () ->
                                                        transaction.execute(
                                                                status -> {
                                                                    // Mirrors credential lookup
                                                                    // before the serialized client
                                                                    // rate gate.
                                                                    f.base.db.queryForObject(
                                                                            "SELECT secret_hash"
                                                                                + " FROM"
                                                                                + " agent_api_key"
                                                                                + " WHERE key_id=?",
                                                                            String.class,
                                                                            f.credential
                                                                                    .credential()
                                                                                    .id());
                                                                    observed.countDown();
                                                                    try {
                                                                        assertTrue(
                                                                                committed.await(
                                                                                        10,
                                                                                        TimeUnit
                                                                                                .SECONDS));
                                                                    } catch (
                                                                            InterruptedException
                                                                                    interrupted) {
                                                                        Thread.currentThread()
                                                                                .interrupt();
                                                                        throw new AssertionError(
                                                                                interrupted);
                                                                    }
                                                                    return f.caller(
                                                                            "family:A", "alice");
                                                                }))
                                        .code;
                            });
            assertTrue(observed.await(10, TimeUnit.SECONDS));
            f.caller("family:A", "alice");
            committed.countDown();
            assertEquals("BUSINESS_TENANT_RATE_LIMITED", attempt.get(15, TimeUnit.SECONDS));
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT rate_count FROM agent_api_business_tenant WHERE tenant_hash=?",
                            Integer.class,
                            ApiAccess.hash("family:A")));
        }
    }
}
