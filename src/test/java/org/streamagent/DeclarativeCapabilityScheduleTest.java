package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.execution.ExecutionAdmissions;
import org.streamagent.domain.security.TenantGovernance;

import java.nio.file.*;
import java.util.*;
import java.util.function.Function;

/**
 * File declarations exercise the existing H2 schedule/Task admission, not an alternate executor.
 */
class DeclarativeCapabilityScheduleTest {
    @TempDir Path directory;

    static ObjectNode registration() throws Exception {
        return (ObjectNode)
                ApiPlatformTest.JSON.readTree(
                        """
                        {"job_key":"capability:fixture","client_id":"alpha","business_tenant":"",
                         "business_subject":"","label":"Declared fixture","capability_id":"generate.text",
                         "capability_version":"1","registration_revision":1,"enabled":true,
                         "required_features":[],"api_key_env":"PHASE4_FIXTURE_KEY"}
                        """);
    }

    Path file(String content) throws Exception {
        return Files.writeString(Files.createTempFile(directory, "schedules-", ".json"), content);
    }

    Path configuration(JsonNode... values) throws Exception {
        var root = ApiPlatformTest.JSON.createObjectNode().put("schema_version", 1);
        var array = root.putArray("registrations");
        for (var value : values) array.add(value);
        return file(root.toString());
    }

    DeclarativeCapabilityScheduleRegistrations load(Path path) {
        return load(path, mock(ApiAccess.class), name -> "synthetic-secret");
    }

    DeclarativeCapabilityScheduleRegistrations load(
            Path path, ApiAccess access, Function<String, String> env) {
        return new DeclarativeCapabilityScheduleRegistrations(path.toString(), access, env);
    }

    CapabilityScheduleJobs handler(
            GenericDispatchTest.Fixture f,
            List<CapabilityScheduleRegistration> beans,
            CapabilityScheduleRegistration.Provider... providers) {
        return new CapabilityScheduleJobs(
                f.base.db,
                f.access,
                f.tasks,
                ApiPlatformTest.JSON,
                (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance"),
                f.beans.getBeanProvider(ApplicationSchedules.class),
                f.beans.getBeanProvider(ExecutionAdmissions.class),
                beans,
                List.of(providers));
    }

    void install(
            GenericDispatchTest.Fixture f, DeclarativeCapabilityScheduleRegistrations provider) {
        f.handler = handler(f, List.of(), provider);
        f.registrations.clear();
        f.registrations.addAll(provider.registrations());
        f.registry = new ApplicationScheduleJobs(List.of(f.handler));
        f.beans.addBean("registry", f.registry);
        f.scheduleAdmission =
                new ScheduleExecutionAdmission(
                        f.base.db,
                        ApiPlatformTest.JSON,
                        f.beans.getBeanProvider(ApplicationScheduleJobs.class),
                        f.access);
        f.admissions = new ExecutionAdmissions(f.base.db, List.of(f.scheduleAdmission));
        f.beans.addBean("admissions", f.admissions);
        ReflectionTestUtils.setField(f.base.store, "businessAdmissions", f.admissions);
        ReflectionTestUtils.setField(f.schedules, "jobs", f.registry);
        f.executor = new RegisteredScheduleExecutor(f.base.db, f.registry);
    }

    JsonNode freeze(GenericDispatchTest.Fixture f, ApplicationScheduleJobs.Descriptor descriptor) {
        // The handler contract requires the same outer tenant/admission transaction as configure.
        var governance = (TenantGovernance) ReflectionTestUtils.getField(f.tasks, "governance");
        return governance.tenant(
                ApiAccess.tenant("alpha"), () -> f.handler.freeze(descriptor, f.input()));
    }

    @Test
    void emptyFilePropertyAndApiDisabledDoNotRequireEnvironmentOrBusinessBeans() {
        assertTrue(
                new DeclarativeCapabilityScheduleRegistrations(
                                "",
                                mock(ApiAccess.class),
                                name -> {
                                    fail("empty configuration must not resolve credentials");
                                    return null;
                                })
                        .registrations()
                        .isEmpty());
        new ApplicationContextRunner()
                .withUserConfiguration(
                        DeclarativeCapabilityScheduleRegistrations.class,
                        CapabilityScheduleJobs.class)
                .withPropertyValues(
                        "agent.api.enabled=false",
                        "agent.schedules.capability-registrations-file=relative")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertTrue(
                                    context.getBeansOfType(
                                                    DeclarativeCapabilityScheduleRegistrations
                                                            .class)
                                            .isEmpty());
                            assertTrue(
                                    context.getBeansOfType(CapabilityScheduleJobs.class).isEmpty());
                        });
        new ApplicationContextRunner()
                .withUserConfiguration(DeclarativeCapabilityScheduleRegistrations.class)
                .withBean(ApiAccess.class, () -> mock(ApiAccess.class))
                .withPropertyValues("agent.api.enabled=true")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertTrue(
                                    context.getBean(
                                                    DeclarativeCapabilityScheduleRegistrations
                                                            .class)
                                            .registrations()
                                            .isEmpty());
                        });
    }

    @Test
    void validDeclarationListsResolvesFreezesAndDispatchesThroughExistingDurableTasks()
            throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            f.dropReviewSchema();
            var provider =
                    load(configuration(registration()), f.access, name -> f.credential.apiKey());
            install(f, provider);
            var jobs = f.registry.jobs("alpha");
            assertEquals(1, jobs.size());
            assertTrue(f.registry.jobs("beta").isEmpty());
            var descriptor = f.handler.resolve("alpha", "capability:fixture", "", "");
            assertEquals(jobs.getFirst(), descriptor);
            assertEquals("Declared fixture", descriptor.label());
            var frozen = freeze(f, descriptor);
            assertTrue(f.handler.current(frozen));
            assertEquals(f.caller.keyId(), frozen.path("key").asText());
            assertFalse(frozen.toString().contains(f.credential.apiKey()));
            assertFalse(frozen.toString().contains("PHASE4_FIXTURE_KEY"));
            assertThrows(
                    UnsupportedOperationException.class, () -> provider.registrations().clear());
            f.enabled("declared", "capability:fixture");
            f.executor.executeReady();
            f.executor.executeReady();
            assertEquals(1, f.count("agent_api_task"));
            assertEquals(1, f.count("agent_run"));
            assertEquals(1, f.count("agent_schedule_task"));
            assertEquals(
                    "TASK_ACCEPTED",
                    f.base.db.queryForObject(
                            "SELECT code FROM agent_application_schedule_run", String.class));
            var run = f.base.store.claim(f.scheduledRun(), "declared-worker", 60000);
            assertNotNull(run);
            f.base.store.complete(run, "{\"answer\":\"declared\"}");
            assertEquals(
                    "declared",
                    ((JsonNode) f.tasks.result(f.caller, f.task()).get("data"))
                            .path("answer")
                            .asText());
            verifyNoInteractions(f.collector);
        }
    }

    @Test
    void springCombinesProvidersAndExistingBeanRegistrationsWithoutChangingOldConstructor()
            throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            var provider =
                    load(
                            configuration(registration().put("job_key", "capability:declared")),
                            f.access,
                            name -> f.credential.apiKey());
            new ApplicationContextRunner()
                    .withUserConfiguration(CapabilityScheduleJobs.class)
                    .withInitializer(
                            context -> {
                                var factory = context.getBeanFactory();
                                factory.registerSingleton("db", f.base.db);
                                factory.registerSingleton("access", f.access);
                                factory.registerSingleton("tasks", f.tasks);
                                factory.registerSingleton("json", ApiPlatformTest.JSON);
                                factory.registerSingleton(
                                        "governance",
                                        ReflectionTestUtils.getField(f.tasks, "governance"));
                                factory.registerSingleton("existingBean", f.registration);
                                factory.registerSingleton("declaredProvider", provider);
                            })
                    .withPropertyValues("agent.api.enabled=true")
                    .run(
                            context -> {
                                assertNull(context.getStartupFailure());
                                assertEquals(
                                        2,
                                        context.getBean(CapabilityScheduleJobs.class)
                                                .jobs("alpha")
                                                .size());
                            });
            assertEquals(
                    1,
                    f.handler.jobs("alpha").size(),
                    "existing eight-argument constructor still works");
        }
    }

    @Test
    void revisionChangeInvalidatesPersistedAuthorityAndQueuedAdmissionAfterReload()
            throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            var path = configuration(registration());
            install(f, load(path, f.access, name -> f.credential.apiKey()));
            f.enabled("declared", "capability:fixture");
            var frozen =
                    ApiPlatformTest.JSON.readTree(
                            (String)
                                    f.schedules
                                            .view("alpha", "declared")
                                            .get("job_authority_json"));
            assertTrue(f.handler.current(frozen));
            f.invoke("declared");
            var run = f.scheduledRun();
            install(f, load(path, f.access, name -> f.credential.apiKey()));
            assertTrue(
                    f.handler.current(frozen), "unchanged reload preserves existing fingerprint");
            Files.writeString(
                    path,
                    Files.readString(path)
                            .replace("\"registration_revision\":1", "\"registration_revision\":2"));
            install(f, load(path, f.access, name -> f.credential.apiKey()));
            assertFalse(f.handler.current(frozen));
            assertFalse(f.admissions.active(run));
            assertNull(f.base.store.claim(run, "stale-worker", 60000));
            assertEquals(0, f.base.store.run(run).epoch());
            var denied = assertThrows(ApiProblem.class, () -> f.invoke("declared"));
            assertEquals("SCHEDULE_AUTHORITY_REVOKED", denied.code);
            assertEquals(1, f.count("agent_api_task"));
        }
    }

    @Test
    void authenticationUsesRealKeyMethodAndExactBusinessBindingWithoutRetainingRawSecret()
            throws Exception {
        var access = mock(ApiAccess.class);
        var env = new HashMap<String, String>();
        env.put("PHASE4_FIXTURE_KEY", "first-secret");
        var value =
                registration()
                        .put("business_tenant", "team:one")
                        .put("business_subject", "user/alice");
        var r = load(configuration(value), access, env::get).registrations().getFirst();
        r.authenticate();
        verify(access).authenticate("first-secret", "schedules:execute", "team:one", "user/alice");
        env.put("PHASE4_FIXTURE_KEY", "rotated-secret");
        r.authenticate();
        verify(access)
                .authenticate("rotated-secret", "schedules:execute", "team:one", "user/alice");
        assertFalse(r.toString().contains("secret"));
        env.clear();
        assertThrows(IllegalArgumentException.class, r::authenticate);
    }

    @ParameterizedTest
    @ValueSource(strings = {"key-scope", "client-scope", "grant", "revoke", "quota", "identity"})
    void environmentReferenceCannotBypassExistingScopesGrantsQuotasOrIdentity(String kind)
            throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            var value = registration();
            if (kind.equals("identity")) value.put("client_id", "beta");
            install(f, load(configuration(value), f.access, name -> f.credential.apiKey()));
            if (kind.equals("key-scope"))
                f.base.db.update(
                        "UPDATE agent_api_key SET"
                                + " scopes_json='[\"schedules:execute\",\"tasks:read\"]'");
            if (kind.equals("client-scope"))
                f.base.db.update(
                        "UPDATE agent_api_client SET"
                                + " scopes_json='[\"schedules:execute\",\"tasks:read\"]'");
            if (kind.equals("grant"))
                f.base.db.update("UPDATE agent_api_client SET grants_json='[]'");
            if (kind.equals("revoke")) f.access.revoke("alpha", f.caller.keyId(), "fixture");
            if (kind.equals("quota"))
                f.base.db.update(
                        "UPDATE agent_api_client SET requests_per_minute=1,rate_count=0 WHERE"
                                + " client_id='alpha'");
            String client = value.path("client_id").asText();
            var d = f.handler.resolve(client, "capability:fixture", "", "");
            if (kind.equals("quota")) freeze(f, d);
            assertThrows(ApiProblem.class, () -> freeze(f, d));
            assertEquals(0, f.count("agent_api_task"));
        }
    }

    @Test
    void rejectsDuplicateCompositeAcrossFileAndBeansIncludingDisabledDeclarations()
            throws Exception {
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(registration(), registration().put("enabled", false))));
        try (var f = new GenericDispatchTest.Fixture()) {
            var provider =
                    load(configuration(registration()), f.access, name -> f.credential.apiKey());
            assertThrows(
                    IllegalArgumentException.class,
                    () -> handler(f, List.of(f.registration), provider));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> handler(f, List.of(), provider, provider));
            var scoped =
                    registration()
                            .put("business_tenant", "team:one")
                            .put("business_subject", "alice");
            var other =
                    registration()
                            .put("business_tenant", "team:one")
                            .put("business_subject", "bob");
            var distinct =
                    load(
                            configuration(registration(), scoped, other),
                            f.access,
                            name -> f.credential.apiKey());
            assertNotNull(handler(f, List.of(), distinct));
        }
    }

    @Test
    void unavailableCapabilityIsAStartupConfigurationErrorAndCombinedRegistryStaysBounded()
            throws Exception {
        try (var f = new GenericDispatchTest.Fixture()) {
            var invalid =
                    load(
                            configuration(registration().put("capability_id", "not.installed")),
                            f.access,
                            name -> f.credential.apiKey());
            assertThrows(IllegalArgumentException.class, () -> handler(f, List.of(), invalid));
            var first = new ArrayList<JsonNode>();
            var second = new ArrayList<JsonNode>();
            for (int i = 0; i < 128; i++) {
                first.add(registration().put("job_key", "first-" + i));
                second.add(registration().put("job_key", "second-" + i));
            }
            var a = load(configuration(first.toArray(JsonNode[]::new)));
            var b = load(configuration(second.toArray(JsonNode[]::new)));
            assertNotNull(handler(f, List.of(), a, b));
            assertThrows(
                    IllegalArgumentException.class,
                    () -> handler(f, List.of(f.registration), a, b));
        }
    }

    @ParameterizedTest
    @ValueSource(strings = {"api_key", "secret", "token", "apiKey", "api_key_file", "unknown"})
    void plaintextCredentialsAndEveryUnknownFieldAreRejectedWithoutLeakingValues(String field)
            throws Exception {
        var value = registration().put(field, "DO_NOT_LOG_THIS_SECRET");
        var failure =
                assertThrows(IllegalArgumentException.class, () -> load(configuration(value)));
        assertFalse(failure.toString().contains("DO_NOT_LOG_THIS_SECRET"));
        assertNull(failure.getCause());
        var malformed =
                file(
                        "{\"schema_version\":1,\"registrations\":[{\"token\":DO_NOT_LOG_THIS_SECRET}]}");
        failure = assertThrows(IllegalArgumentException.class, () -> load(malformed));
        assertFalse(failure.toString().contains("DO_NOT_LOG_THIS_SECRET"));
        assertNull(failure.getCause());
    }

    @Test
    void missingEmptyOrPropertyOnlyEnvironmentReferencesFailAtStartupEvenWhenDisabled()
            throws Exception {
        var path = configuration(registration().put("enabled", false));
        var access = mock(ApiAccess.class);
        for (var empty : Arrays.asList(null, "", " "))
            assertThrows(IllegalArgumentException.class, () -> load(path, access, name -> empty));
        for (var variable : List.of("", "A", "lowercase", "A-DASH", "A".repeat(65), "${SECRET}"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> load(configuration(registration().put("api_key_env", variable))));
        assertEquals(
                1,
                load(configuration(registration().put("api_key_env", "A_")))
                        .registrations()
                        .size());
        assertEquals(
                1,
                load(configuration(registration().put("api_key_env", "A".repeat(64))))
                        .registrations()
                        .size());
        // A Spring property with the env var's name is deliberately not a credential source.
        var absentVariable = "PHASE4_ABSENT_PROCESS_ENV_7C8FBDF4";
        assertNull(System.getenv(absentVariable));
        var springFile = configuration(registration().put("api_key_env", absentVariable));
        new ApplicationContextRunner()
                .withUserConfiguration(DeclarativeCapabilityScheduleRegistrations.class)
                .withBean(ApiAccess.class, () -> access)
                .withPropertyValues(
                        "agent.api.enabled=true",
                        absentVariable + "=not-an-environment-secret",
                        "agent.schedules.capability-registrations-file=" + springFile)
                .run(
                        context ->
                                assertInstanceOf(
                                        IllegalArgumentException.class,
                                        DeclarativeContextRetentionPolicyTest.rootCause(
                                                context.getStartupFailure())));
        verifyNoInteractions(access);
    }

    @Test
    void allRequiredFieldsRejectMissingNullAndWrongTypes() throws Exception {
        var original = registration();
        for (var field :
                List.of(
                        "job_key",
                        "client_id",
                        "business_tenant",
                        "business_subject",
                        "label",
                        "capability_id",
                        "capability_version",
                        "registration_revision",
                        "enabled",
                        "required_features",
                        "api_key_env")) {
            var missing = original.deepCopy();
            missing.remove(field);
            assertThrows(IllegalArgumentException.class, () -> load(configuration(missing)), field);
            assertThrows(
                    IllegalArgumentException.class,
                    () -> load(configuration(original.deepCopy().putNull(field))),
                    field);
            var wrong = original.deepCopy();
            wrong.set(field, ApiPlatformTest.JSON.createObjectNode());
            assertThrows(IllegalArgumentException.class, () -> load(configuration(wrong)), field);
        }
        for (var field : List.of("registration_revision", "enabled", "deadline_seconds"))
            assertThrows(
                    IllegalArgumentException.class,
                    () -> load(configuration(original.deepCopy().put(field, "1"))));
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(original.deepCopy().put("registration_revision", 1.0))));
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(original.deepCopy().put("enabled", 1))));
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(original.deepCopy().put("deadline_seconds", 1.0))));
    }

    @Test
    void validatesIdentityLabelCapabilityRevisionFeatureAndDeadlineBoundaries() throws Exception {
        var invalid =
                Map.of(
                        "job_key", List.of("", "bad key", "a".repeat(129)),
                        "client_id", List.of("", "bad.client", "a".repeat(65)),
                        "label", List.of("", " ", "a".repeat(257)),
                        "capability_id", List.of("", "bad/id", "a".repeat(101)),
                        "capability_version", List.of("", "bad/version", "a".repeat(33)),
                        "business_tenant",
                                List.of("team:without-subject", "bad\nvalue", "a".repeat(129)),
                        "business_subject",
                                List.of("subject-without-tenant", "bad value", "a".repeat(129)));
        for (var entry : invalid.entrySet())
            for (var value : entry.getValue())
                assertThrows(
                        IllegalArgumentException.class,
                        () -> load(configuration(registration().put(entry.getKey(), value))),
                        entry.getKey());
        for (long revision : new long[] {0, -1})
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            load(
                                    configuration(
                                            registration()
                                                    .put("registration_revision", revision))));
        assertEquals(
                Long.MAX_VALUE,
                load(configuration(registration().put("registration_revision", Long.MAX_VALUE)))
                        .registrations()
                        .getFirst()
                        .contract()
                        .revision());
        for (long deadline : new long[] {-1, 0, 3601, Long.MAX_VALUE})
            assertThrows(
                    IllegalArgumentException.class,
                    () -> load(configuration(registration().put("deadline_seconds", deadline))));
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(registration().putNull("deadline_seconds"))));
        for (int deadline : new int[] {1, 3600})
            assertEquals(
                    deadline,
                    load(configuration(registration().put("deadline_seconds", deadline)))
                            .registrations()
                            .getFirst()
                            .contract()
                            .deadlineSeconds());
        for (var features :
                List.of(
                        "null",
                        "{}",
                        "[1]",
                        "[null]",
                        "[\"\"]",
                        "[\"unknown\"]",
                        "[\"read_only_tools\",\"read_only_tools\"]")) {
            var value = registration();
            value.set("required_features", ApiPlatformTest.JSON.readTree(features));
            assertThrows(IllegalArgumentException.class, () -> load(configuration(value)));
        }
        var maximums =
                registration()
                        .put("job_key", "a".repeat(128))
                        .put("client_id", "a".repeat(64))
                        .put("label", "a".repeat(256))
                        .put("capability_id", "a".repeat(100))
                        .put("capability_version", "a".repeat(32))
                        .put("business_tenant", "a".repeat(128))
                        .put("business_subject", "a".repeat(128));
        maximums.putArray("required_features")
                .add("read_only_tools")
                .add("sandbox_execution")
                .add("tool_progress");
        assertEquals(
                3,
                load(configuration(maximums))
                        .registrations()
                        .getFirst()
                        .contract()
                        .requiredFeatures()
                        .size());
    }

    @Test
    void strictFileSchemaSizeRecordLimitsAndJsonSyntaxAreEnforced() throws Exception {
        var content = Files.readString(configuration(registration()));
        for (var invalid :
                List.of(
                        "",
                        "null",
                        "[]",
                        "{}",
                        content + " {}",
                        content + " null",
                        content + " trailing",
                        content.replace("\"schema_version\":1", "\"schema_version\":2"),
                        content.replace("\"schema_version\":1", "\"schema_version\":\"1\""),
                        content.replace("\"schema_version\":1", "\"schema_version\":1.0"),
                        content.replace(
                                "\"schema_version\":1", "\"schema_version\":1,\"extra\":true"),
                        content.replace(
                                "\"schema_version\":1",
                                "\"schema_version\":1,\"schema_version\":1"),
                        content.replace(
                                "\"job_key\":\"capability:fixture\"",
                                "\"job_key\":\"capability:fixture\",\"job_key\":\"capability:fixture\""),
                        content.replace(
                                "\"registration_revision\":1",
                                "\"registration_revision\":9223372036854775808"),
                        "{\"schema_version\":1,\"registrations\":null}",
                        "{\"schema_version\":1,\"registrations\":[]}",
                        "{\"schema_version\":1,\"registrations\":{}}",
                        "{\"schema_version\":1,\"registrations\":[null]}")) {
            var path = file(invalid);
            assertThrows(IllegalArgumentException.class, () -> load(path));
        }
        for (var path :
                List.of(
                        Path.of("relative.json"),
                        directory.resolve("missing"),
                        directory,
                        Path.of(" ")))
            assertThrows(IllegalArgumentException.class, () -> load(path));
        var exact = file(content + " ".repeat(262144 - content.length()));
        assertEquals(1, load(exact).registrations().size());
        Files.writeString(exact, " ", StandardOpenOption.APPEND);
        assertThrows(IllegalArgumentException.class, () -> load(exact));
        var values = new ArrayList<JsonNode>();
        for (int i = 0; i < 128; i++) values.add(registration().put("job_key", "job-" + i));
        assertEquals(
                128, load(configuration(values.toArray(JsonNode[]::new))).registrations().size());
        values.add(registration().put("job_key", "job-128"));
        assertThrows(
                IllegalArgumentException.class,
                () -> load(configuration(values.toArray(JsonNode[]::new))));
    }
}
