package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.mock;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.init.ScriptUtils;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.bootstrap.deployment.LocalExecutionGuard;
import org.streamagent.domain.access.ApiProblem;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.review.ReviewExecutionAdmission;
import org.streamagent.domain.review.ReviewStore;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

class AdmissionLifecycleContractTest {
    @Test
    void concurrentIdenticalBindingsAreIdempotentAndCannotReplaceAuthority() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            BusinessExecutionAdmission synthetic =
                    new BusinessExecutionAdmission() {
                        public String id() {
                            return "fixture";
                        }

                        public void requireClaim(ExecutionAdmissions.Binding b) {}

                        public void requireActive(ExecutionAdmissions.Binding b) {}
                    };
            var admissions = new ExecutionAdmissions(f.db, List.of(synthetic));
            String run =
                    f.store
                            .accept(
                                    DurableStoreTest.bind(f.store),
                                    DurableStoreTest.command(1, "fixture"))
                            .runId();
            var authority =
                    new ExecutionAdmissions.Binding(
                            run, "fixture", "fixture-subject", "a".repeat(64), 1);
            var start = new java.util.concurrent.CountDownLatch(1);
            var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
            try {
                var calls = new ArrayList<java.util.concurrent.Future<Boolean>>();
                for (int i = 0; i < 4; i++)
                    calls.add(
                            pool.submit(
                                    () -> {
                                        start.await();
                                        return f.store.transaction(
                                                () -> {
                                                    admissions.bind(authority);
                                                    return true;
                                                });
                                    }));
                start.countDown();
                for (var call : calls)
                    assertTrue(call.get(10, java.util.concurrent.TimeUnit.SECONDS));
                assertEquals(
                        1,
                        f.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_run_admission", Integer.class));
                var replacement =
                        new ExecutionAdmissions.Binding(
                                run, "fixture", "another-subject", "a".repeat(64), 1);
                assertEquals(
                        "EXECUTION_ADMISSION_BINDING_CONFLICT",
                        assertThrows(
                                        ApiProblem.class,
                                        () ->
                                                f.store.transaction(
                                                        () -> {
                                                            admissions.bind(replacement);
                                                            return null;
                                                        }))
                                .code);
                assertEquals(
                        "fixture-subject",
                        f.db.queryForObject(
                                "SELECT subject_id FROM agent_run_admission WHERE run_id=?",
                                String.class,
                                run));
            } finally {
                pool.shutdownNow();
            }
        }
    }

    @Test
    void springWiresTrustedRegistryAndGenericStoreWithNoReviewSchema() {
        try (var f = new DurableStoreTest.Fixture("h2");
                var context = new AnnotationConfigApplicationContext()) {
            for (String table :
                    f.db.queryForList(
                            "SELECT table_name FROM information_schema.tables WHERE"
                                    + " table_schema='PUBLIC' AND table_name LIKE 'AGENT_REVIEW_%'",
                            String.class)) f.db.execute("DROP TABLE " + table + " CASCADE");
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new MapPropertySource(
                                    "fixture",
                                    Map.of(
                                            "agent.local-execution.enabled",
                                            "true",
                                            "agent.local-execution.admit-after",
                                            "1",
                                            "agent.api.review-business-enabled",
                                            "false",
                                            "agent.local-execution.recovery.source-enabled",
                                            "true")));
            context.registerBean(JdbcTemplate.class, () -> f.db);
            context.registerBean(ObjectMapper.class, () -> new ObjectMapper());
            context.registerBean(
                    TransactionTemplate.class,
                    () ->
                            new TransactionTemplate(
                                    new DataSourceTransactionManager(f.db.getDataSource())));
            context.getBeanFactory()
                    .registerSingleton(
                            "fixtureAgentAcl",
                            mock(org.streamagent.domain.security.AgentAcl.class));
            context.register(
                    LocalExecutionGuard.class,
                    ReviewExecutionAdmission.class,
                    ExecutionAdmissions.class,
                    DurableStore.class);
            context.register(
                    org.streamagent.domain.review.ReviewNativeExecution.class,
                    org.streamagent.domain.review.ReviewNativePublication.class,
                    org.streamagent.domain.review.ReviewSourcePreparation.class);
            context.refresh();
            assertTrue(
                    context.getBeansOfType(
                                    org.streamagent.domain.review.ReviewNativeExecution.class)
                            .isEmpty());
            assertTrue(
                    context.getBeansOfType(
                                    org.streamagent.domain.review.ReviewNativePublication.class)
                            .isEmpty());
            assertTrue(
                    context.getBeansOfType(
                                    org.streamagent.domain.review.ReviewSourcePreparation.class)
                            .isEmpty());
            var store = context.getBean(DurableStore.class);
            assertSame(
                    context.getBean(ExecutionAdmissions.class),
                    ReflectionTestUtils.getField(store, "businessAdmissions"));
            assertSame(
                    context.getBean(LocalExecutionGuard.class),
                    ReflectionTestUtils.getField(store, "localExecutionGuard"));
            var binding = DurableStoreTest.bind(store);
            String run = store.accept(binding, DurableStoreTest.command(1, "fixture")).runId();
            assertNotNull(store.claim(run, "spring-offline", 60000));
            assertEquals(
                    org.springframework.boot.actuate.health.Status.UP,
                    context.getBean(LocalExecutionGuard.class).health().getStatus());
        }
    }

    @Test
    void boundSessionCannotEscapeAdapterByGenericTextOrRetryButDedupAndCancelRemainAvailable() {
        try (var f = new DurableStoreTest.Fixture("h2")) {
            BusinessExecutionAdmission synthetic =
                    new BusinessExecutionAdmission() {
                        public String id() {
                            return "fixture";
                        }

                        public void requireClaim(ExecutionAdmissions.Binding b) {}

                        public void requireActive(ExecutionAdmissions.Binding b) {}
                    };
            var admissions = new ExecutionAdmissions(f.db, List.of(synthetic));
            ReflectionTestUtils.setField(f.store, "businessAdmissions", admissions);
            ReflectionTestUtils.setField(
                    f.store,
                    "localExecutionGuard",
                    new LocalExecutionGuard(f.db, new ObjectMapper(), "", 1));
            var session = DurableStoreTest.bind(f.store);
            var first = DurableStoreTest.command(1, "fixture");
            String run = f.store.accept(session, first).runId();
            var authority =
                    new ExecutionAdmissions.Binding(
                            run, "fixture", "synthetic-test", "a".repeat(64), 1);
            f.store.transaction(
                    () -> {
                        admissions.bind(authority);
                        return null;
                    });
            assertTrue(f.store.accept(session, first).duplicate());
            assertEquals(
                    "BUSINESS_ADAPTER_CONTINUATION_REQUIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.store.accept(
                                                    session,
                                                    DurableStoreTest.command(
                                                            2, "unguarded continuation")))
                            .code);
            f.store.accept(
                    session,
                    new DurableStore.Command(
                            UUID.randomUUID().toString(), 2, "interrupt", "", run, null));
            assertEquals("CANCELLED", f.store.run(run).status());
            assertEquals(
                    "BUSINESS_ADAPTER_CONTINUATION_REQUIRED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.store.accept(
                                                    session,
                                                    new DurableStore.Command(
                                                            UUID.randomUUID().toString(),
                                                            3,
                                                            "run.retry",
                                                            "",
                                                            run,
                                                            null)))
                            .code);
            assertEquals(1, f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(
                    2, f.db.queryForObject("SELECT COUNT(*) FROM agent_command", Integer.class));
        }
    }

    @Test
    void additiveMigrationBackfillsActualAcceptedPrLedgerWithoutReplayingOrChangingExecutionState()
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(1),
                    task = f.dispatchReview(event),
                    reviewRun = f.run(task),
                    generic = f.genericRun();
            f.base.db.update("UPDATE agent_run SET created_at=1 WHERE run_id=?", generic);
            // Exercise the exact migration resources against real accepted fixture data,
            // representing
            // the pre-V122 schema. No Flyway checksum/history repair, Run reset, or execution
            // replay.
            f.base.db.execute("DROP TABLE agent_run_admission");
            var before =
                    f.base.db.queryForList(
                            "SELECT run_id,status,execution_epoch,lease_until,created_at FROM"
                                    + " agent_run ORDER BY run_id");
            f.tx.execute(
                    status -> {
                        f.base.db.execute(
                                (org.springframework.jdbc.core.ConnectionCallback<Void>)
                                        connection -> {
                                            ScriptUtils.executeSqlScript(
                                                    connection,
                                                    new ClassPathResource(
                                                            "db/migration/V122__business_execution_admission.sql"));
                                            ScriptUtils.executeSqlScript(
                                                    connection,
                                                    new ClassPathResource(
                                                            "db/migration/V123__review_execution_admission.sql"));
                                            return null;
                                        });
                        return null;
                    });
            assertEquals(
                    before,
                    f.base.db.queryForList(
                            "SELECT run_id,status,execution_epoch,lease_until,created_at FROM"
                                    + " agent_run ORDER BY run_id"));
            assertEquals(1, f.count("agent_run_admission"));
            var binding =
                    f.base.db.queryForMap(
                            "SELECT * FROM agent_run_admission WHERE run_id=?", reviewRun);
            assertEquals(event, binding.get("subject_id"));
            assertEquals(ReviewStore.scope(f.caller), binding.get("scope_key"));
            assertEquals(1L, binding.get("authority_epoch"));
            f.damage("NONE");
            assertNull(f.reopened().claim(reviewRun, "migration-pr-fence", 60000));
            assertNull(f.reopened().claim(generic, "migration-floor", 60000));
            assertNotNull(f.reopened().claim(f.genericRun(), "generic", 60000));
            assertEquals(1, f.count("agent_work_attempt"));
            assertEquals(1, f.count("agent_review_execution"));
        }
    }

    @Test
    void missingBindingServiceRollsBackReviewDispatchInsteadOfAcceptingUnguardedRun()
            throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            String event = f.event(1);
            ReflectionTestUtils.setField(f.reviews, "executionAdmissions", null);
            assertEquals(
                    "REVIEW_EXECUTION_ADMISSION_UNAVAILABLE",
                    assertThrows(ApiProblem.class, () -> f.business.advance(f.caller, event)).code);
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_run"));
            assertEquals(0, f.count("agent_work_attempt"));
            assertEquals(0, f.count("agent_run_admission"));
        }
    }

    @Test
    void unavailableApiProjectorAndTenantRunningBudgetDoNotConsumeRunLease() throws Exception {
        try (var f = new GenericAdmissionTest.Fixture()) {
            f.dropReviewSchema();
            String run = f.genericRun();
            var events = ReflectionTestUtils.getField(f.base.store, "apiEvents");
            ReflectionTestUtils.setField(f.base.store, "apiEvents", null);
            assertNull(f.base.store.claim(run, "unavailable-worker", 60000));
            assertEquals(0, f.base.store.run(run).epoch());
            ReflectionTestUtils.setField(f.base.store, "apiEvents", events);
            var c = f.access.client("alpha");
            f.access.save(
                    new org.streamagent.domain.access.ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            c.grants(),
                            c.scopes(),
                            16,
                            1,
                            1000,
                            1000000,
                            120),
                    "fixture");
            var first =
                    org.awaitility.Awaitility.await()
                            .atMost(java.time.Duration.ofSeconds(3))
                            .until(
                                    () -> f.base.store.claim(run, "first", 60000),
                                    java.util.Objects::nonNull);
            String waiting = f.genericRun();
            assertNull(f.base.store.claim(waiting, "over-budget", 60000));
            assertEquals(0, f.base.store.run(waiting).epoch());
            f.base.store.complete(first, "{\"answer\":\"done\"}");
            org.awaitility.Awaitility.await()
                    .atMost(java.time.Duration.ofSeconds(3))
                    .until(
                            () -> f.base.store.claim(waiting, "capacity-freed", 60000),
                            java.util.Objects::nonNull);
        }
    }
}
