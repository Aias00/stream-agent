package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.ArgumentMatchers.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.review.*;

import java.nio.file.*;
import java.util.*;

class GenericDispatchContractTest {
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void springWiresTypedRegistryOnExistingTimerAndDefaultsToNoBusinessRegistration(
            boolean register) throws Exception {
        try (var f = new GenericDispatchTest.Fixture();
                var context = new AnnotationConfigApplicationContext()) {
            f.dropReviewSchema();
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new MapPropertySource(
                                    "fixture",
                                    Map.of(
                                            "agent.api.enabled",
                                            "true",
                                            "agent.api.review-business-enabled",
                                            "false",
                                            "agent.deployment.role",
                                            "worker",
                                            "agent.schedules.wheel.enabled",
                                            "false")));
            context.registerBean(JdbcTemplate.class, () -> f.base.db);
            context.registerBean(
                    com.fasterxml.jackson.databind.ObjectMapper.class, () -> ApiPlatformTest.JSON);
            context.registerBean(TransactionTemplate.class, () -> f.tx);
            context.getBeanFactory().registerSingleton("fixtureAccess", f.access);
            context.getBeanFactory().registerSingleton("fixtureTasks", f.tasks);
            context.registerBean(
                    AdminAudit.class, () -> new AdminAudit(f.base.db, ApiPlatformTest.JSON));
            context.getBeanFactory()
                    .registerSingleton(
                            "fixtureGovernance",
                            ReflectionTestUtils.getField(f.tasks, "governance"));
            if (register)
                context.registerBean(CapabilityScheduleRegistration.class, () -> f.registration);
            context.register(
                    ApplicationSchedules.class,
                    ApplicationScheduleJobs.class,
                    CapabilityScheduleJobs.class,
                    ScheduleExecutionAdmission.class,
                    ExecutionAdmissions.class,
                    RegisteredScheduleExecutor.class,
                    ApplicationScheduleMaintenance.class,
                    ReviewScheduleJobs.class);
            context.refresh();
            assertEquals(1, context.getBeansOfType(ApplicationScheduleExecutor.class).size());
            assertTrue(context.getBeansOfType(ReviewScheduleJobs.class).isEmpty());
            var schedules = context.getBean(ApplicationSchedules.class);
            assertSame(
                    context.getBean(ApplicationScheduleJobs.class),
                    ReflectionTestUtils.getField(schedules, "jobs"));
            assertEquals(
                    register ? 1 : 0,
                    ((List<?>) schedules.supportedJobs("alpha").get("items")).size());
            if (register) {
                ReflectionTestUtils.setField(
                        f.base.store,
                        "businessAdmissions",
                        context.getBean(ExecutionAdmissions.class));
                schedules.configure(
                        "alpha",
                        "spring",
                        f.config("capability:fixture", 0, false, f.input()),
                        "fixture");
                schedules.configure(
                        "alpha",
                        "spring",
                        f.config("capability:fixture", 1, true, f.input()),
                        "fixture");
                f.base.db.update(
                        "UPDATE agent_application_schedule SET next_run_at=1 WHERE"
                                + " schedule_id='spring'");
                ReflectionTestUtils.invokeMethod(
                        schedules,
                        "markReady",
                        new ApplicationSchedules.Due("alpha", "spring", 2, 1));
                context.getBean(RegisteredScheduleExecutor.class).executeReady();
                assertEquals(1, f.count("agent_api_task"));
                assertNotNull(f.base.store.claim(f.scheduledRun(), "spring-worker", 60000));
            }
        }
    }

    @Test
    void additiveMigrationPreservesLegacyDisabledUnknownAndCronRowsWithoutEnablingOrReplaying()
            throws Exception {
        var source =
                new org.springframework.jdbc.datasource.DriverManagerDataSource(
                        "jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1",
                        "sa",
                        "");
        try {
            org.flywaydb.core.Flyway.configure().dataSource(source).target("123").load().migrate();
            var db = new JdbcTemplate(source);
            db.update(
                    "INSERT INTO"
                        + " agent_application_schedule(client_id,schedule_id,revision,job_key,business_tenant,business_subject,enabled,interval_seconds,next_run_at,on_unknown,schedule_type,cron_expression,timezone,active_run)"
                        + " VALUES('alpha','disabled',8,'reviews:aias00/stream-agent','','',FALSE,3600,123,'BLOCK','CRON','0"
                        + " 0 * * * *','UTC','held')");
            db.update(
                    "INSERT INTO"
                        + " agent_application_schedule_run(run_id,client_id,schedule_id,business_tenant,business_subject,job_key,lease_hash,lease_until,status,created_at)"
                        + " VALUES('held','alpha','disabled','','','reviews:aias00/stream-agent','hash',42,'UNKNOWN',1)");
            db.update(
                    "INSERT INTO"
                        + " agent_application_schedule(client_id,schedule_id,revision,job_key,business_tenant,business_subject,enabled,interval_seconds,next_run_at)"
                        + " VALUES('alpha','external',3,'process','','',TRUE,30,321)");
            var schedules =
                    db.queryForList(
                            "SELECT * FROM agent_application_schedule ORDER BY schedule_id");
            var runs =
                    db.queryForList("SELECT * FROM agent_application_schedule_run ORDER BY run_id");
            org.flywaydb.core.Flyway.configure().dataSource(source).load().migrate();
            var after =
                    db.queryForList(
                            "SELECT * FROM agent_application_schedule ORDER BY schedule_id");
            for (int i = 0; i < schedules.size(); i++)
                for (var e : schedules.get(i).entrySet())
                    assertEquals(e.getValue(), after.get(i).get(e.getKey()));
            var afterRuns =
                    db.queryForList("SELECT * FROM agent_application_schedule_run ORDER BY run_id");
            for (int i = 0; i < runs.size(); i++)
                for (var e : runs.get(i).entrySet())
                    assertEquals(e.getValue(), afterRuns.get(i).get(e.getKey()));
            assertEquals("review.native", after.getFirst().get("job_type"));
            assertEquals(false, after.getFirst().get("enabled"));
            assertEquals("legacy.external", after.getLast().get("job_type"));
            assertEquals(
                    0,
                    db.queryForObject("SELECT COUNT(*) FROM agent_schedule_task", Integer.class));
            assertEquals(0, db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
        } finally {
            new JdbcTemplate(source).execute("DROP ALL OBJECTS");
        }
    }

    @Test
    void originalPrNativeAdapterRunsViaRegistryWithSameScheduleLeaseAndNoPublication()
            throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            var directory = Path.of("target/generic-agent-platform/dispatch/fixture-keys");
            Files.createDirectories(directory);
            var key = Files.createTempFile(directory, "native-", ".fixture");
            try {
                Files.writeString(key, f.credential.apiKey());
                var admission =
                        mock(
                                ReviewAdmission
                                        .class); // Default false/empty: isolated maintenance tick
                // with no intake.
                var publisher = mock(ReviewPublisher.class);
                var followups = mock(ReviewFollowups.class);
                var lifecycle = mock(ReviewLifecycle.class);
                var retention = mock(ReviewRetention.class);
                var problems = mock(ReviewProblems.class);
                var bridge =
                        new ReviewScheduleBridge(
                                f.schedules,
                                f.reviews,
                                f.collector,
                                f.business,
                                publisher,
                                followups,
                                lifecycle,
                                admission,
                                retention,
                                problems);
                var nativeExecution =
                        new ReviewNativeExecution(
                                f.reviews,
                                f.business,
                                bridge,
                                f.guard,
                                key.toString(),
                                key.toString());
                ReflectionTestUtils.setField(nativeExecution, "role", "worker");
                f.beans.addBean("native", nativeExecution);
                var nativeBeans =
                        new org.springframework.beans.factory.support.DefaultListableBeanFactory();
                nativeBeans.registerSingleton("native", nativeExecution);
                ReflectionTestUtils.setField(
                        f.reviews,
                        "nativeExecution",
                        nativeBeans.getBeanProvider(ReviewNativeExecution.class));
                var disabled =
                        new ApplicationSchedules.Editable(
                                0,
                                "reviews:" + GenericAdmissionTest.REPO,
                                "",
                                "",
                                false,
                                "FIXED_INTERVAL",
                                30,
                                null,
                                "UTC");
                f.schedules.configure("alpha", "pr", disabled, "fixture");
                f.schedules.configure(
                        "alpha",
                        "pr",
                        new ApplicationSchedules.Editable(
                                1,
                                disabled.jobKey(),
                                "",
                                "",
                                true,
                                "FIXED_INTERVAL",
                                30,
                                null,
                                "UTC"),
                        "fixture");
                f.ready("pr");
                f.registry.execute(f.selection("pr"));
                assertEquals(1, f.count("agent_application_schedule_run"));
                assertEquals(
                        "COMPLETED",
                        f.base.db.queryForObject(
                                "SELECT status FROM agent_application_schedule_run", String.class));
                assertEquals(0, f.count("agent_api_task"));
                assertNull(f.schedules.view("alpha", "pr").get("active_run"));
                verifyNoInteractions(f.collector, publisher);
                f.damage("PYTHON");
                f.ready("pr");
                f.executor.executeReady();
                assertEquals(1, f.count("agent_application_schedule_run"));
                verifyNoInteractions(f.collector, publisher);
            } finally {
                Files.deleteIfExists(key);
            }
        }
    }

    @Test
    void revokedUnrelatedRegistrationCannotPoisonAuthorizedConfigurationTransaction()
            throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            var bad = f.key("alpha");
            f.add(
                    "capability:revoked",
                    "generate.text",
                    "1",
                    "",
                    "",
                    () ->
                            f.access.authenticateControlPlane(
                                    bad.apiKey(), "schedules:execute", "", ""));
            f.wire();
            f.access.revoke("alpha", bad.credential().id(), "fixture");
            f.enabled("good", "capability:fixture");
            f.invoke("good");
            assertEquals(1, f.count("agent_api_task"));
            var descriptors =
                    (List<Map<String, Object>>) f.schedules.supportedJobs("alpha").get("items");
            assertFalse(
                    descriptors.stream()
                            .anyMatch(d -> d.get("job_key").equals("capability:revoked")));
        }
    }

    @Test
    void scopedDescriptorsAndQueuedTaskFollowExistingTenantPolicyRevocation() throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            var p =
                    f.access.authenticate(
                            f.credential.apiKey(), "tasks:create", "team:scoped", "alice");
            f.add(
                    "capability:scoped",
                    "generate.text",
                    "1",
                    "team:scoped",
                    "alice",
                    () ->
                            f.access.authenticateControlPlane(
                                    f.credential.apiKey(),
                                    "schedules:execute",
                                    "team:scoped",
                                    "alice"));
            f.wire();
            f.reviews.configure(
                    p,
                    "fixture/scoped",
                    new ReviewStore.Repository(
                            "fixture.review", "1", "a".repeat(64), "advice_only", true));
            f.base.db.update(
                    "UPDATE agent_review_consumer SET owner='JAVA',scope_key=?,epoch=1 WHERE"
                        + " repository='fixture/scoped'",
                    ReviewStore.scope(p));
            f.enabled("scoped", "capability:scoped");
            f.invoke("scoped");
            String run = f.scheduledRun();
            var policy = f.tenants.get("alpha");
            f.tenants.save(
                    new ApplicationTenants.Policy(
                            "alpha",
                            false,
                            false,
                            policy.revision(),
                            policy.tenant(),
                            policy.subject(),
                            policy.maxTenants(),
                            policy.maxSubjectsPerTenant()),
                    "fixture");
            var descriptors =
                    (List<Map<String, Object>>) f.schedules.supportedJobs("alpha").get("items");
            assertFalse(
                    descriptors.stream()
                            .anyMatch(
                                    d ->
                                            d.get("job_key").equals("capability:scoped")
                                                    || d.get("job_key")
                                                            .equals("reviews:fixture/scoped")));
            assertTrue(
                    descriptors.stream()
                            .anyMatch(d -> d.get("job_key").equals("capability:fixture")));
            assertFalse(f.base.store.candidates().contains(run));
            assertNull(f.reopened().claim(run, "revoked-tenant", 60000));
            assertEquals(0, f.base.store.run(run).epoch());
        }
    }
}
