package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;

import org.junit.jupiter.api.*;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.beans.factory.support.StaticListableBeanFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.review.*;
import org.streamagent.domain.security.TenantGovernance;

import java.util.*;
import java.util.concurrent.*;

/** Synthetic trusted registrations, real H2 transactions, actual shared task admission/claim. */
class GenericDispatchTest {
    static class Registration implements CapabilityScheduleRegistration {
        Contract value;
        java.util.function.Supplier<ApiAccess.Principal> identity;

        Registration(Contract value, java.util.function.Supplier<ApiAccess.Principal> identity) {
            this.value = value;
            this.identity = identity;
        }

        public Contract contract() {
            return value;
        }

        public ApiAccess.Principal authenticate() {
            return identity.get();
        }

        void enabled(boolean enabled) {
            var c = value;
            value =
                    new Contract(
                            c.jobKey(),
                            c.clientId(),
                            c.businessTenant(),
                            c.businessSubject(),
                            c.label(),
                            c.capabilityId(),
                            c.capabilityVersion(),
                            c.revision(),
                            enabled,
                            c.requiredFeatures(),
                            c.deadlineSeconds());
        }
    }

    static class Fixture extends GenericAdmissionTest.Fixture {
        final ApplicationSchedules schedules;
        ApplicationScheduleJobs registry;
        CapabilityScheduleJobs handler;
        ScheduleExecutionAdmission scheduleAdmission;
        final StaticListableBeanFactory beans = new StaticListableBeanFactory();
        final List<CapabilityScheduleRegistration> registrations = new ArrayList<>();
        Registration registration;
        RegisteredScheduleExecutor executor;

        Fixture() throws Exception {
            super();
            schedules = ApplicationSchedulesTest.service(this);
            registration =
                    add(
                            "capability:fixture",
                            "generate.text",
                            "1",
                            "",
                            "",
                            () ->
                                    access.authenticateControlPlane(
                                            credential.apiKey(), "schedules:execute", "", ""));
            wire();
        }

        Registration add(
                String key,
                String capability,
                String version,
                String tenant,
                String subject,
                java.util.function.Supplier<ApiAccess.Principal> identity) {
            var r =
                    new Registration(
                            new CapabilityScheduleRegistration.Contract(
                                    key,
                                    "alpha",
                                    tenant,
                                    subject,
                                    "Synthetic fixture",
                                    capability,
                                    version,
                                    1,
                                    true,
                                    Set.of(),
                                    null),
                            identity);
            registrations.add(r);
            return r;
        }

        void wire() {
            beans.addBean("schedules", schedules);
            var governance = (TenantGovernance) ReflectionTestUtils.getField(tasks, "governance");
            handler =
                    new CapabilityScheduleJobs(
                            base.db,
                            access,
                            tasks,
                            ApiPlatformTest.JSON,
                            governance,
                            beans.getBeanProvider(ApplicationSchedules.class),
                            beans.getBeanProvider(ExecutionAdmissions.class),
                            registrations);
            var review =
                    new ReviewScheduleJobs(
                            base.db,
                            access,
                            ApiPlatformTest.JSON,
                            beans.getBeanProvider(ReviewNativeExecution.class));
            registry = new ApplicationScheduleJobs(List.of(handler, review));
            beans.addBean("registry", registry);
            scheduleAdmission =
                    new ScheduleExecutionAdmission(
                            base.db,
                            ApiPlatformTest.JSON,
                            beans.getBeanProvider(ApplicationScheduleJobs.class),
                            access);
            admissions =
                    new ExecutionAdmissions(base.db, List.of(reviewAdmission, scheduleAdmission));
            beans.addBean("admissions", admissions);
            ReflectionTestUtils.setField(base.store, "businessAdmissions", admissions);
            ReflectionTestUtils.setField(schedules, "jobs", registry);
            executor = new RegisteredScheduleExecutor(base.db, registry);
        }

        ApplicationSchedules.Editable config(
                String id, long revision, boolean enabled, JsonNode input) {
            var c =
                    registrations.stream()
                            .filter(r -> r.contract().jobKey().equals(id))
                            .findFirst()
                            .orElseThrow()
                            .contract();
            return new ApplicationSchedules.Editable(
                    revision,
                    id,
                    c.businessTenant(),
                    c.businessSubject(),
                    enabled,
                    "FIXED_INTERVAL",
                    30,
                    null,
                    "UTC",
                    "BLOCK",
                    "capability.call",
                    1,
                    input);
        }

        JsonNode input() {
            return ApiPlatformTest.JSON.valueToTree(Map.of("text", "offline fixture"));
        }

        Map<String, Object> configure(String id, String key, long revision, boolean enabled) {
            return schedules.configure(
                    "alpha", id, config(key, revision, enabled, input()), "fixture");
        }

        void enabled(String id, String key) {
            configure(id, key, 0, false);
            configure(id, key, 1, true);
            ready(id);
        }

        void ready(String id) {
            base.db.update(
                    "UPDATE agent_application_schedule SET next_run_at=? WHERE client_id='alpha'"
                            + " AND schedule_id=?",
                    base.store.now() - 1000,
                    id);
            var row = schedules.view("alpha", id);
            ReflectionTestUtils.invokeMethod(
                    schedules,
                    "markReady",
                    new ApplicationSchedules.Due(
                            "alpha",
                            id,
                            ((Number) row.get("revision")).longValue(),
                            ((Number) row.get("next_run_at")).longValue()));
        }

        ApplicationScheduleJobs.Selection selection(String id) {
            var s = schedules.view("alpha", id);
            return new ApplicationScheduleJobs.Selection(
                    "alpha",
                    id,
                    ((Number) s.get("revision")).longValue(),
                    ((Number) s.get("next_run_at")).longValue(),
                    (String) s.get("job_key"),
                    (String) s.get("job_type"),
                    (String) s.get("business_tenant"),
                    (String) s.get("business_subject"));
        }

        String task() {
            return base.db.queryForObject(
                    "SELECT task_id FROM agent_schedule_task ORDER BY scheduled_at DESC LIMIT 1",
                    String.class);
        }

        String scheduledRun() {
            return run(task());
        }

        void invoke(String id) {
            registry.execute(selection(id));
        }
    }

    @Test
    void typedCapabilityAdmissionUsesExistingTaskRunWithoutAnyReviewSchema() throws Exception {
        try (var f = new Fixture()) {
            f.dropReviewSchema();
            var descriptors = (List<?>) f.schedules.supportedJobs("alpha").get("items");
            assertEquals(1, descriptors.size());
            var d = (Map<?, ?>) descriptors.getFirst();
            assertEquals("capability.call", d.get("job_type"));
            assertEquals("generate.text", d.get("capability_id"));
            var config = f.config("capability:fixture", 0, false, f.input());
            var saved = f.schedules.configure("alpha", "job", config, "fixture");
            assertEquals(false, saved.get("enabled"));
            assertEquals(0, f.count("agent_api_task"));
            f.configure("job", "capability:fixture", 1, true);
            f.ready("job");
            f.executor.executeReady();
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_run"));
            assertEquals(1, f.count("agent_schedule_task"));
            assertEquals(1, f.count("agent_run_admission"));
            assertEquals("CREATED", f.base.store.run(f.scheduledRun()).status());
            var receipt = f.base.db.queryForMap("SELECT * FROM agent_application_schedule_run");
            assertEquals("COMPLETED", receipt.get("status"));
            assertEquals("TASK_ACCEPTED", receipt.get("code"));
            assertEquals(2L, ((Number) receipt.get("schedule_revision")).longValue());
            assertNull(f.schedules.view("alpha", "job").get("active_run"));
            var frozen = ApiPlatformTest.JSON.readTree((String) receipt.get("job_authority_json"));
            assertFalse(frozen.has("input"));
            assertEquals(ApiAccess.hash(f.input().toString()), frozen.path("input_hash").asText());
            assertEquals(
                    f.input(),
                    ApiPlatformTest.JSON.readTree(f.base.store.run(f.scheduledRun()).text()));
            assertEquals(f.caller.keyId(), frozen.path("key").asText());
            var claimed = f.base.store.claim(f.scheduledRun(), "fixture", 60000);
            assertNotNull(claimed);
            f.base.store.complete(claimed, "{\"answer\":\"ok\"}");
            assertEquals(
                    "ok",
                    ((JsonNode) f.tasks.result(f.caller, f.task()).get("data"))
                            .path("answer")
                            .asText());
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void duplicateTickConcurrentNodesAndRestartProduceOneStableSlot() throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            var selection = f.selection("job");
            var pool = Executors.newFixedThreadPool(4);
            try {
                var start = new CountDownLatch(1);
                var futures = new ArrayList<Future<?>>();
                for (int i = 0; i < 4; i++)
                    futures.add(
                            pool.submit(
                                    () -> {
                                        start.await();
                                        f.registry.execute(selection);
                                        return null;
                                    }));
                start.countDown();
                for (var future : futures) future.get(15, TimeUnit.SECONDS);
            } finally {
                pool.shutdownNow();
            }
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_application_schedule_run"));
            String task = f.task();
            f.wire();
            f.registry.execute(selection);
            f.executor.executeReady();
            assertEquals(task, f.task());
            assertEquals(1, f.count("agent_run"));
            assertNotNull(f.reopened().claim(f.scheduledRun(), "restarted", 60000));
        }
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "pause",
                "delete",
                "registration",
                "registration-revision",
                "key",
                "client",
                "grant",
                "capability",
                "agent",
                "key-scope"
            })
    void queuedAuthorityRevocationCannotConsumeLeaseOrEpoch(String kind) throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            f.invoke("job");
            String run = f.scheduledRun();
            switch (kind) {
                case "pause" -> f.configure("job", "capability:fixture", 2, false);
                case "delete" -> f.schedules.delete("alpha", "job", 2, "fixture");
                case "registration" -> f.registration.enabled(false);
                case "registration-revision" -> {
                    var c = f.registration.value;
                    f.registration.value =
                            new CapabilityScheduleRegistration.Contract(
                                    c.jobKey(),
                                    c.clientId(),
                                    c.businessTenant(),
                                    c.businessSubject(),
                                    c.label(),
                                    c.capabilityId(),
                                    c.capabilityVersion(),
                                    2,
                                    true,
                                    c.requiredFeatures(),
                                    c.deadlineSeconds());
                }
                case "key" -> f.access.revoke("alpha", f.caller.keyId(), "fixture");
                case "client" ->
                        f.base.db.update(
                                "UPDATE agent_api_client SET enabled=FALSE WHERE"
                                        + " client_id='alpha'");
                case "grant" ->
                        f.base.db.update(
                                "UPDATE agent_api_client SET grants_json='[]' WHERE"
                                        + " client_id='alpha'");
                case "capability" ->
                        f.base.db.update(
                                "UPDATE agent_api_capability SET enabled=FALSE WHERE"
                                        + " capability_id='generate.text'");
                case "agent" -> {
                    var configuration = ApiPlatformTest.JSON.valueToTree(f.agents.get("generate"));
                    ((com.fasterxml.jackson.databind.node.ObjectNode) configuration)
                            .put("enabled", false);
                    f.agents.update(
                            ApiPlatformTest.JSON.treeToValue(
                                    configuration,
                                    org.streamagent.domain.admin.AgentConfiguration.Configuration
                                            .class),
                            "fixture");
                }
                case "key-scope" ->
                        f.base.db.update(
                                "UPDATE agent_api_key SET"
                                        + " scopes_json='[\"tasks:create\",\"tasks:read\"]' WHERE"
                                        + " key_id=?",
                                f.caller.keyId());
            }
            assertFalse(f.admissions.active(run));
            assertFalse(f.base.store.candidates().contains(run));
            assertNull(f.reopened().claim(run, "denied", 60000));
            assertEquals(0, f.base.store.run(run).epoch());
            assertEquals("CREATED", f.base.store.run(run).status());
        }
    }

    @Test
    void activeRunCannotCompleteAfterConfigurationRevocation() throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            f.invoke("job");
            String run = f.scheduledRun();
            var claimed = f.base.store.claim(run, "fixture", 60000);
            assertNotNull(claimed);
            f.configure("job", "capability:fixture", 2, false);
            assertFalse(f.base.store.active(claimed));
            f.base.store.complete(claimed, "{\"answer\":\"stale\"}");
            assertNotEquals("COMPLETED", f.base.store.run(run).status());
        }
    }

    @Test
    void failedBindingOrCapacityRollsBackScheduleLeaseTaskAndReceiptTogether() throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            var fake = mock(ExecutionAdmissions.class);
            doThrow(new ApiProblem(503, "FIXTURE_UNAVAILABLE")).when(fake).bind(any());
            f.beans.addBean("admissions", fake);
            assertThrows(ApiProblem.class, () -> f.invoke("job"));
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_application_schedule_run"));
            assertNull(f.schedules.view("alpha", "job").get("active_run"));
            f.beans.addBean("admissions", f.admissions);
            f.invoke("job");
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void disabledStaleAndExternalClaimsCannotDispatchTypedJob() throws Exception {
        try (var f = new Fixture()) {
            f.configure("job", "capability:fixture", 0, false);
            f.ready("job");
            var old = f.selection("job");
            f.executor.executeReady();
            f.registry.execute(old);
            assertEquals(0, f.count("agent_api_task"));
            f.configure("job", "capability:fixture", 1, true);
            f.ready("job");
            f.registry.execute(old);
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(
                    true, f.schedules.claim(f.caller, List.of("capability:fixture")).get("empty"));
            f.invoke("job");
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void rejectsUnsupportedHandlerSchemaInputsAndCrossScope() throws Exception {
        try (var f = new Fixture()) {
            var c = f.config("capability:fixture", 0, false, f.input());
            assertEquals(
                    "UNSUPPORTED_SCHEDULE_JOB",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.schedules.configure(
                                                    "alpha",
                                                    "x",
                                                    new ApplicationSchedules.Editable(
                                                            0,
                                                            c.jobKey(),
                                                            "",
                                                            "",
                                                            false,
                                                            "FIXED_INTERVAL",
                                                            30,
                                                            null,
                                                            "UTC",
                                                            "BLOCK",
                                                            "shell.run",
                                                            1,
                                                            f.input()),
                                                    "fixture"))
                            .code);
            assertEquals(
                    "UNSUPPORTED_SCHEDULE_SCHEMA",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.schedules.configure(
                                                    "alpha",
                                                    "x",
                                                    new ApplicationSchedules.Editable(
                                                            0,
                                                            c.jobKey(),
                                                            "",
                                                            "",
                                                            false,
                                                            "FIXED_INTERVAL",
                                                            30,
                                                            null,
                                                            "UTC",
                                                            "BLOCK",
                                                            "capability.call",
                                                            9,
                                                            f.input()),
                                                    "fixture"))
                            .code);
            assertEquals(
                    "SCHEDULE_INPUT_INVALID",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.schedules.configure(
                                                    "alpha",
                                                    "x",
                                                    f.config(
                                                            "capability:fixture",
                                                            0,
                                                            false,
                                                            ApiPlatformTest.JSON.valueToTree(
                                                                    Map.of("script", "bad"))),
                                                    "fixture"))
                            .code);
            assertEquals(
                    "SCHEDULE_JOB_NOT_AUTHORIZED",
                    assertThrows(
                                    ApiProblem.class,
                                    () ->
                                            f.schedules.configure(
                                                    "alpha",
                                                    "x",
                                                    new ApplicationSchedules.Editable(
                                                            0,
                                                            c.jobKey(),
                                                            "other",
                                                            "person",
                                                            false,
                                                            "FIXED_INTERVAL",
                                                            30,
                                                            null,
                                                            "UTC",
                                                            "BLOCK",
                                                            "capability.call",
                                                            1,
                                                            f.input()),
                                                    "fixture"))
                            .code);
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.schedules.configure(
                                    "alpha",
                                    "x",
                                    f.config("capability:fixture", 0, true, f.input()),
                                    "fixture"));
            assertEquals(0, f.count("agent_application_schedule"));
        }
    }

    @Test
    void unknownAndQueuedPreviousInvocationNeverGenerateNewSlot() throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            f.invoke("job");
            f.ready("job");
            f.invoke("job");
            assertEquals(1, f.count("agent_api_task"));
            f.base.db.update(
                    "UPDATE agent_run SET status='RECOVERY_REQUIRED' WHERE run_id=?",
                    f.scheduledRun());
            f.wire();
            f.invoke("job");
            assertEquals(1, f.count("agent_application_schedule_run"));
        }
    }

    @Test
    void completedSlotPermitsNextSlotWithoutReusingTaskIdentity() throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            f.invoke("job");
            String old = f.task();
            var claimed = f.base.store.claim(f.scheduledRun(), "fixture", 60000);
            f.base.store.complete(claimed, "{\"answer\":\"ok\"}");
            f.ready("job");
            f.invoke("job");
            assertEquals(2, f.count("agent_schedule_task"));
            assertNotEquals(old, f.task());
        }
    }

    @Test
    void sharedRegistryIsBoundedAndFairPastUnavailableHandlers() throws Exception {
        try (var f = new Fixture()) {
            for (int i = 0; i < 20; i++)
                f.schedules.save(
                        "alpha",
                        "bad" + i,
                        new ApplicationSchedules.Configuration(
                                0, "unsupported:" + i, "", "", true, 30, 1),
                        "fixture");
            // Persisted malformed rows for a registered type must not monopolize later valid work.
            f.base.db.update(
                    "UPDATE agent_application_schedule SET job_type='capability.call' WHERE"
                        + " schedule_id LIKE 'bad%'");
            f.enabled("zz", "capability:fixture");
            for (int i = 0; i < 20; i++) f.ready("bad" + i);
            // Move valid work after all failing candidates while still due.
            f.base.db.update(
                    "UPDATE agent_application_schedule SET next_run_at=? WHERE schedule_id='zz'",
                    f.base.store.now() - 10);
            var row = f.schedules.view("alpha", "zz");
            ReflectionTestUtils.invokeMethod(
                    f.schedules,
                    "markReady",
                    new ApplicationSchedules.Due(
                            "alpha", "zz", 2, ((Number) row.get("next_run_at")).longValue()));
            f.executor.executeReady();
            assertEquals(0, f.count("agent_api_task"));
            f.executor.executeReady();
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_application_schedule_run"));
        }
    }

    @Test
    void prDescriptorsAndOriginalAliasesRemainScopedGrantCheckedAndDisabledFailsClosed()
            throws Exception {
        try (var f = new Fixture()) {
            var jobs = (List<Map<String, Object>>) f.schedules.supportedJobs("alpha").get("items");
            assertEquals(2, jobs.size());
            var pr =
                    jobs.stream()
                            .filter(d -> d.get("job_type").equals("review.native"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(GenericAdmissionTest.REPO, pr.get("repository"));
            var c =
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
            f.schedules.configure("alpha", "pr", c, "fixture");
            f.damage("PYTHON");
            assertThrows(
                    ApiProblem.class,
                    () ->
                            f.schedules.configure(
                                    "alpha",
                                    "pr",
                                    new ApplicationSchedules.Editable(
                                            1,
                                            c.jobKey(),
                                            "",
                                            "",
                                            true,
                                            "FIXED_INTERVAL",
                                            30,
                                            null,
                                            "UTC"),
                                    "fixture"));
            assertEquals(false, f.schedules.view("alpha", "pr").get("enabled"));
            f.enabled("generic", "capability:fixture");
            f.executor.executeReady();
            assertEquals(1, f.count("agent_api_task"));
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void protocolTwoCapabilityVersionAndFeaturesRemainFrozenOnTheSameApiEngine() throws Exception {
        try (var f = new Fixture()) {
            f.add(
                    "capability:v2",
                    "fixture.review",
                    "1",
                    "",
                    "",
                    () ->
                            f.access.authenticateControlPlane(
                                    f.credential.apiKey(), "schedules:execute", "", ""));
            f.wire();
            f.enabled("v2", "capability:v2");
            f.invoke("v2");
            assertEquals(
                    2,
                    f.base.db.queryForObject(
                            "SELECT protocol_version FROM agent_api_task WHERE task_id=?",
                            Integer.class,
                            f.task()));
            assertEquals(
                    "fixture.review",
                    f.base.db.queryForObject(
                            "SELECT capability_id FROM agent_api_task WHERE task_id=?",
                            String.class,
                            f.task()));
            assertNotNull(f.reopened().claim(f.scheduledRun(), "v2-worker", 60000));
        }
    }

    @Test
    void scopedRegistrationNeverChangesTenantSubjectOrAcceptsAnotherClientsPrincipal()
            throws Exception {
        try (var f = new Fixture()) {
            var scoped =
                    f.access.authenticate(f.credential.apiKey(), "tasks:create", "team:A", "alice");
            f.add(
                    "capability:scoped",
                    "generate.text",
                    "1",
                    "team:A",
                    "alice",
                    () ->
                            f.access.authenticateControlPlane(
                                    f.credential.apiKey(), "schedules:execute", "team:A", "alice"));
            f.wire();
            f.enabled("scoped", "capability:scoped");
            f.invoke("scoped");
            var scope =
                    f.base.db.queryForMap(
                            "SELECT sc.* FROM agent_api_session_scope sc JOIN agent_api_task t ON"
                                    + " t.session_id=sc.session_id WHERE t.task_id=?",
                            f.task());
            assertEquals("team:A", scope.get("business_tenant"));
            assertEquals("alice", scope.get("business_subject"));
            assertEquals("alpha", scope.get("client_id"));
            assertThrows(ApiProblem.class, () -> f.tasks.view(f.caller, f.task()));
            assertEquals(f.task(), f.tasks.view(scoped, f.task()).get("id"));
            f.client("bravo");
            String wrongKey = f.key("bravo").apiKey();
            f.registration.identity =
                    () -> f.access.authenticateControlPlane(wrongKey, "schedules:execute", "", "");
            assertEquals(
                    "SCHEDULE_IDENTITY_DENIED",
                    assertThrows(
                                    ApiProblem.class,
                                    () -> f.configure("wrong", "capability:fixture", 0, false))
                            .code);
            assertEquals(1, f.count("agent_schedule_task"));
        }
    }

    @Test
    void nativeAdmissionCannotBypassClientRequestOrPendingBudgets() throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            f.base.db.update(
                    "UPDATE agent_api_client SET rate_window=?,rate_count=requests_per_minute WHERE"
                            + " client_id='alpha'",
                    f.base.store.now() / 60000);
            assertEquals(
                    "RATE_LIMITED", assertThrows(ApiProblem.class, () -> f.invoke("job")).code);
            assertEquals(0, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_application_schedule_run"));
            assertEquals(
                    "FAILED",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_application_schedule_run", String.class));
            assertEquals(1, ((Number) f.schedules.view("alpha", "job").get("failures")).intValue());
            assertTrue(
                    ((Number) f.schedules.view("alpha", "job").get("next_run_at")).longValue()
                            > f.base.store.now());
            f.base.db.update(
                    "UPDATE agent_api_client SET rate_count=0,max_pending=1,max_running=1 WHERE"
                            + " client_id='alpha'");
            f.genericRun();
            f.ready("job");
            assertEquals(
                    "QUEUE_LIMITED", assertThrows(ApiProblem.class, () -> f.invoke("job")).code);
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(0, f.count("agent_schedule_task"));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"FAILED", "CANCELLED"})
    void uncertainPriorWriteCannotBeRepeatedByAnotherScheduleSlot(String terminal)
            throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            f.invoke("job");
            String run = f.scheduledRun();
            var claimed = f.base.store.claim(run, "fixture", 60000);
            assertNotNull(claimed);
            f.base.db.update(
                    "INSERT INTO"
                        + " agent_tool_call(call_id,run_id,session_id,execution_epoch,ordinal,provider_call_id,tool_name,arguments_hash,schema_hash,is_write,status,result_json,created_at)"
                        + " VALUES(?,?,?,?,1,'fixture','fixture_write','hash','schema',1,'UNKNOWN','{}',?)",
                    UUID.randomUUID().toString(),
                    run,
                    claimed.sessionId(),
                    claimed.epoch(),
                    f.base.store.now());
            if (terminal.equals("FAILED"))
                f.base.store.fail(claimed, "fixture failure with uncertain effect");
            else f.tasks.cancel(f.caller, f.task());
            f.ready("job");
            f.wire();
            f.invoke("job");
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_application_schedule_run"));
            assertEquals(
                    "UNKNOWN",
                    f.base.db.queryForObject(
                            "SELECT status FROM agent_tool_call WHERE run_id=?",
                            String.class,
                            run));
        }
    }

    @Test
    void duplicateHandlerRegistrationAndMutableInputCannotCreateExecutableCode() throws Exception {
        try (var f = new Fixture()) {
            assertThrows(
                    IllegalArgumentException.class,
                    () -> new ApplicationScheduleJobs(List.of(f.handler, f.handler)));
            f.registrations.add(f.registration);
            assertThrows(IllegalArgumentException.class, f::wire);
            f.registrations.removeLast();
            f.wire();
            var input = f.input();
            f.schedules.configure(
                    "alpha", "job", f.config("capability:fixture", 0, false, input), "fixture");
            ((com.fasterxml.jackson.databind.node.ObjectNode) input)
                    .put("text", "changed after save");
            assertEquals(
                    "offline fixture",
                    ApiPlatformTest.JSON
                            .readTree(
                                    (String) f.schedules.view("alpha", "job").get("job_input_json"))
                            .path("text")
                            .asText());
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"input", "schema", "handler", "scope"})
    void persistedIdentityDriftCannotRunAQueuedScheduledTask(String damage) throws Exception {
        try (var f = new Fixture()) {
            f.enabled("job", "capability:fixture");
            f.invoke("job");
            String run = f.scheduledRun();
            switch (damage) {
                case "input" ->
                        f.base.db.update(
                                "UPDATE agent_application_schedule SET"
                                    + " job_input_json='{\"text\":\"tampered\"}' WHERE"
                                    + " schedule_id='job'");
                case "schema" ->
                        f.base.db.update(
                                "UPDATE agent_application_schedule SET job_schema_version=99 WHERE"
                                    + " schedule_id='job'");
                case "scope" ->
                        f.base.db.update(
                                "UPDATE agent_application_schedule SET"
                                    + " business_tenant='other',business_subject='person' WHERE"
                                    + " schedule_id='job'");
                case "handler" ->
                        f.beans.addBean("registry", new ApplicationScheduleJobs(List.of()));
            }
            assertNull(f.reopened().claim(run, "drift", 60000));
            assertEquals(0, f.base.store.run(run).epoch());
            assertFalse(f.base.store.candidates().contains(run));
        }
    }
}
