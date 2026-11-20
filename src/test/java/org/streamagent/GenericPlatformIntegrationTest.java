package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.domain.security.TenantGovernance;
import org.streamagent.infrastructure.persistence.DurableStore;

import reactor.core.publisher.Flux;

import java.time.Duration;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

/** Cross-phase contracts on one migrated ledger, with no review schema and no network calls. */
class GenericPlatformIntegrationTest {
    static final class Fixture extends GenericDispatchTest.Fixture {
        final ContextResources resources;
        final GenericContextRetentionTest.OwnerProvider owners;
        final ContextRetentionPolicies policies;
        final ContextResourceReferences references;
        final ContextResourceRetention cleanup;

        Fixture() throws Exception {
            dropReviewSchema();
            resources = ContextResourcesTest.resources(this);
            owners = new GenericContextRetentionTest.OwnerProvider(base.db);
            policies = GenericContextRetentionTest.registry(List.of(
                    GenericContextRetentionTest.policy("alpha", 1000, 1000, 1000, 1000,
                            Set.of(GenericContextRetentionTest.PROVIDER))), owners);
            ReflectionTestUtils.setField(resources, "retentionPolicies", policies);
            references = new ContextResourceReferences(base.db, resources, access,
                    (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance"),
                    policies, base.store);
            var clock = spy(base.store);
            doAnswer(a -> base.store.now() + 120000).when(clock).now();
            cleanup = new ContextResourceRetention(base.db, tx, clock, 0, 0, false, 32, 1000);
            ReflectionTestUtils.setField(cleanup, "policies", policies);
        }

        ContextResources.Ref upload(String key) {
            return ContextResourceRetentionTest.upload(resources, caller, key);
        }

        ApiTasks.Request external(ContextResources.Ref ref) {
            return new ApiTasks.Request("external.text", "1", input(), request().businessReference(), Set.of(), null,
                    List.of(ref));
        }

        void publishExternal(ExecutionEngine engine) {
            var engines = new ExecutionEngines(List.of(engine), true, "fixture@1");
            ReflectionTestUtils.setField(access, "executionEngines", engines);
            access.register(ExecutionEnginePublicationTest.capability(
                    access.definition("generate.text", "1", true).capability()), "fixture");
            var c = access.client("alpha");
            access.save(new ApiAccess.Client(c.id(), c.name(), c.environment(), true, c.revision(),
                    Set.of("generate.text@1", "fixture.review@1", "external.text@1"), c.scopes(),
                    16, 4, 1000, 1000000, 120), "fixture");
            add("capability:integrated", "external.text", "1", "", "",
                    () -> access.authenticateControlPlane(credential.apiKey(), "schedules:execute", "", ""));
            wire();
        }

        ContextResourceUsage.Reference bindRun(ContextResources.Ref ref, String run) {
            var owner = owners.create(caller, ContextResourceUsage.Kind.RUN, run, base.store.now());
            references.bind(caller, ref, owner);
            // The provider's terminal claim is insufficient until the shared Run actually settles.
            owners.finish(owner, "COMPLETED", base.store.now());
            return owner;
        }

        int clean() {
            ContextResourceRetentionTest.due(this);
            return cleanup.cleanup().purged();
        }
    }

    @Test
    void apiWorkAndScheduleExecuteInOneLedgerAndRetirementWaitsForEveryRealOwner() throws Exception {
        try (var f = new Fixture()) {
            var invocations = new AtomicInteger();
            var withBody = new AtomicInteger();
            var engine = new ExecutionEngine() {
                public AgentRuntime.Descriptor descriptor() {
                    return new AgentRuntime.Descriptor("fixture", "1", Set.of("streaming", "cancellation", "structured_result"));
                }
                public void validate(com.fasterxml.jackson.databind.JsonNode config) {}
                public EngineRun start(StartSpec spec, ExecutionContext ctx) {
                    ctx.checkActive();
                    invocations.incrementAndGet();
                    if (spec.inputs().stream().anyMatch(m -> m.content().contains("private shared")))
                        withBody.incrementAndGet();
                    assertEquals(0, f.clean());
                    return new ExternalEngineExecutorTest.Engine(Flux.just(
                            new EngineEvent.ModelStarted(1, "chat"),
                            new EngineEvent.ModelCompleted(1, "chat", 2L, 1L, 0L, 0L),
                            new EngineEvent.AssistantCompleted("{\"answer\":\"integrated\"}"),
                            new EngineEvent.Settled(false))).start(spec, ctx);
                }
            };
            f.publishExternal(engine);
            var ref = f.upload("shared");
            String api = (String) f.tasks.submit(f.caller, "api", f.external(ref)).get("id");
            String work = f.create("synthetic integration"), input = f.append(work);
            String workTask = f.task(f.work.dispatch(f.caller, work, input, f.revision(work), f.external(ref)));
            f.enabled("integrated", "capability:integrated");
            f.executor.executeReady();
            String scheduled = f.task(), scheduledRun = f.scheduledRun();
            f.bindRun(ref, scheduledRun);
            assertEquals(3, f.count("agent_api_task"));
            assertEquals(3, f.count("agent_run"));
            assertEquals(1, f.count("agent_schedule_task"));
            assertEquals(0, f.clean());
            var runtime = mock(AgentRuntime.class);
            try (var w = new GenericRecoveryEngineTest.Worker(f, runtime,
                    new ExecutionEngines(List.of(engine), true, "fixture@1"))) {
                var context = (ContextService) ReflectionTestUtils.getField(w.worker, "context");
                ReflectionTestUtils.setField(context, "contextResources", f.resources);
                w.worker.poll();
                org.awaitility.Awaitility.await().atMost(Duration.ofSeconds(10)).until(() ->
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run WHERE status='COMPLETED'",
                                Integer.class) == 3);
                for (String task : List.of(api, workTask, scheduled))
                    assertEquals("integrated", ((com.fasterxml.jackson.databind.JsonNode)
                            f.tasks.result(f.caller, task).get("data")).path("answer").asText());
                verifyNoInteractions(runtime);
            }
            assertEquals(3, invocations.get());
            assertEquals(2, withBody.get());
            assertEquals(3, f.count("agent_run_attempt"));
            assertEquals(0, f.clean(), "an unreported WorkItem attempt still owns its input");
            String attempt = f.base.db.queryForObject(
                    "SELECT attempt_id FROM agent_work_attempt WHERE task_id=?", String.class, workTask);
            f.work.report(f.caller, work, "ready", f.revision(work), attempt, "READY", "offline verified result");
            var journal = f.base.db.queryForList("SELECT * FROM agent_run_attempt ORDER BY run_id");
            var receipts = f.base.db.queryForList("SELECT * FROM agent_api_task ORDER BY task_id");
            assertEquals(1, f.clean());
            assertNull(ContextResourceRetentionTest.body(f, ref));
            assertEquals(1, f.count("agent_context_retirement"));
            assertEquals(journal, f.base.db.queryForList("SELECT * FROM agent_run_attempt ORDER BY run_id"));
            assertEquals(receipts, f.base.db.queryForList("SELECT * FROM agent_api_task ORDER BY task_id"));
            assertEquals(0, f.clean());
            assertEquals(api, f.tasks.submit(f.caller, "api", f.external(ref)).get("id"));
            assertEquals(3, f.count("agent_run"));
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void revokedScheduledAuthorityAndCancellationSurviveRestartWithoutReplayingOrLosingBodies()
            throws Exception {
        try (var f = new Fixture()) {
            var ref = f.upload("revoked");
            f.enabled("fixture", "capability:fixture");
            f.executor.executeReady();
            String task = f.task(), run = f.scheduledRun();
            f.bindRun(ref, run);
            assertEquals(0, f.clean());
            f.registration.enabled(false);
            var restarted = GenericRecoveryTest.reopen(f.base);
            assertNull(restarted.claim(run, "restarted", 60000));
            assertEquals(0, f.count("agent_run_attempt"));
            assertEquals(0, f.clean(), "unsettled revoked authority cannot become a false orphan");
            assertFalse(GenericRecoveryTest.decisions(f.base, run).isEmpty());
            f.tasks.cancel(f.caller, task);
            assertEquals("CANCELLED", restarted.run(run).status());
            assertNull(restarted.claim(run, "late", 60000));
            assertEquals(0, f.clean(), "unresolved authority ATTENTION remains an explicit retention pin even after cancel");
            assertEquals(1, f.count("agent_schedule_task"));
            assertEquals(1, f.count("agent_context_reference"));
            assertEquals(0, f.count("agent_context_retirement"));
            assertNotNull(ContextResourceRetentionTest.body(f, ref));
            assertEquals(task, f.task());
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void concurrentScheduledClaimAndCleanupCannotReplaceOwnerOrRetireAnExecutingInput()
            throws Exception {
        try (var f = new Fixture()) {
            var ref = f.upload("concurrent");
            f.enabled("fixture", "capability:fixture");
            f.executor.executeReady();
            String run = f.scheduledRun();
            f.bindRun(ref, run);
            var pool = Executors.newFixedThreadPool(3);
            try {
                var gate = new CountDownLatch(1);
                var first = pool.submit(() -> { gate.await(); return f.base.store.claim(run, "one", 60000); });
                var second = pool.submit(() -> { gate.await(); return GenericRecoveryTest.reopen(f.base).claim(run, "two", 60000); });
                var cleaner = pool.submit(() -> { gate.await(); return f.clean(); });
                gate.countDown();
                var a = first.get(10, TimeUnit.SECONDS);
                var b = second.get(10, TimeUnit.SECONDS);
                assertTrue((a == null) != (b == null));
                assertEquals(0, cleaner.get(10, TimeUnit.SECONDS));
                assertEquals(1, f.count("agent_run_attempt"));
                var owner = a == null ? b : a;
                f.base.store.fail(owner, org.streamagent.domain.model.ModelFailure.http(503));
                assertEquals("MODEL_UPSTREAM_UNAVAILABLE", f.tasks.view(f.caller, f.task()).get("error"));
                assertEquals(1, f.clean());
                assertEquals(1, f.count("agent_context_retirement"));
                f.base.store.complete(owner, "{\"answer\":\"late\"}");
                assertEquals("FAILED", f.base.store.run(run).status());
                assertEquals(1, f.count("agent_run_attempt"));
            } finally { pool.shutdownNow(); }
        }
    }

    @Test
    void springLinksAllGenericRegistriesAndMaintenanceToOneStoreWithReviewAbsent() throws Exception {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var f = new Fixture();
                var context = new org.springframework.context.annotation.AnnotationConfigApplicationContext()) {
            context.getEnvironment().getPropertySources().addFirst(
                    new org.springframework.core.env.MapPropertySource("fixture", Map.of(
                            "agent.api.enabled", "true", "agent.api.review-business-enabled", "false",
                            "agent.local-execution.enabled", "true", "agent.local-execution.admit-after", "1",
                            "agent.deployment.role", "worker", "agent.schedules.wheel.enabled", "false")));
            var beans = context.getBeanFactory();
            beans.registerSingleton("fixtureDb", f.base.db);
            beans.registerSingleton("fixtureJson", ApiPlatformTest.JSON);
            beans.registerSingleton("fixtureTransactions", f.tx);
            beans.registerSingleton("fixtureStore", f.base.store);
            beans.registerSingleton("fixtureAccess", f.access);
            beans.registerSingleton("fixtureTasks", f.tasks);
            beans.registerSingleton("fixtureResources", f.resources);
            beans.registerSingleton("fixtureGovernance", ReflectionTestUtils.getField(f.tasks, "governance"));
            beans.registerSingleton("fixtureAudit", new org.streamagent.domain.admin.AdminAudit(f.base.db, ApiPlatformTest.JSON));
            beans.registerSingleton("fixtureMeters", meters);
            beans.registerSingleton("fixtureRegistration", f.registration);
            context.register(ApplicationSchedules.class, ApplicationScheduleJobs.class,
                    CapabilityScheduleJobs.class, ScheduleExecutionAdmission.class,
                    ExecutionAdmissions.class, RegisteredScheduleExecutor.class,
                    ApplicationScheduleMaintenance.class, ContextRetentionPolicies.class,
                    ContextResourceReferences.class, ContextResourceRetention.class,
                    org.streamagent.worker.execution.ContextResourceMaintenance.class,
                    org.streamagent.domain.review.ReviewScheduleJobs.class);
            context.refresh();
            var admission = context.getBean(ExecutionAdmissions.class);
            ReflectionTestUtils.setField(f.base.store, "businessAdmissions", admission);
            assertTrue(context.getBeansOfType(org.streamagent.domain.review.ReviewScheduleJobs.class).isEmpty());
            assertTrue(context.getBeansOfType(org.streamagent.domain.review.ReviewContextRetentionUsage.class).isEmpty());
            assertEquals(1, context.getBeansOfType(ApplicationScheduleExecutor.class).size());
            assertFalse(context.getBean(ContextRetentionPolicies.class).enabled());
            assertFalse(context.getBean(ContextResourceRetention.class).enabled());
            assertSame(context.getBean(ContextResourceRetention.class), ReflectionTestUtils.getField(
                    context.getBean(org.streamagent.worker.execution.ContextResourceMaintenance.class), "retention"));
            var schedules = context.getBean(ApplicationSchedules.class);
            schedules.configure("alpha", "spring-integrated", f.config("capability:fixture", 0, false, f.input()), "fixture");
            schedules.configure("alpha", "spring-integrated", f.config("capability:fixture", 1, true, f.input()), "fixture");
            var row = schedules.view("alpha", "spring-integrated");
            long revision = ((Number) row.get("revision")).longValue();
            long due = 1;
            f.base.db.update("UPDATE agent_application_schedule SET next_run_at=1 WHERE schedule_id='spring-integrated'");
            ReflectionTestUtils.invokeMethod(schedules, "markReady",
                    new ApplicationSchedules.Due("alpha", "spring-integrated", revision, due));
            context.getBean(RegisteredScheduleExecutor.class).executeReady();
            assertEquals(1, f.count("agent_run"));
            assertNotNull(f.base.store.claim(f.scheduledRun(), "spring-integrated", 60000));
            assertEquals(1, f.count("agent_run_attempt"));
            assertEquals(1, f.count("agent_run_admission"));
            verifyNoInteractions(f.collector);
        } finally { meters.close(); }
    }

}
