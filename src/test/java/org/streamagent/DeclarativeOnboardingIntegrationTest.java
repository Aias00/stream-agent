package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.JsonNode;

import io.micrometer.core.instrument.simple.SimpleMeterRegistry;
import io.micrometer.tracing.Tracer;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.context.annotation.AnnotationConfigApplicationContext;
import org.springframework.core.env.MapPropertySource;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.LocalExecutionGuard;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AdminAudit;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.ToolLedger;
import org.streamagent.worker.engine.WorkerEngineTools;
import org.streamagent.worker.tools.*;

import reactor.core.publisher.Flux;
import reactor.core.publisher.Mono;

import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * File-only retention/schedule onboarding on real migrated H2, Spring core registries, Task/Run,
 * RunWorker and ToolEngine. Only the external model/engine is synthetic; no business Beans.
 */
class DeclarativeOnboardingIntegrationTest {
    @TempDir Path directory;

    private static final String JOB = "capability:declared", CAPABILITY = "declared.read";

    /** Deterministic external engine that must get its answer from the real registered tool. */
    private static final class ReadEngine implements ExecutionEngine {
        final AtomicInteger executions = new AtomicInteger(), attachments = new AtomicInteger();
        Runnable whileExecuting = () -> {};

        public AgentRuntime.Descriptor descriptor() {
            return new AgentRuntime.Descriptor(
                    "fixture",
                    "1",
                    Set.of("streaming", "cancellation", "structured_result", "tool_calling"));
        }

        public void validate(JsonNode config) {
            if (config == null || !config.isObject() || !config.isEmpty())
                throw new IllegalArgumentException();
        }

        public void validateTools(Set<String> names) {
            if (!names.equals(Set.of("math_calculate")))
                throw new ExecutionCapabilities.Unavailable();
        }

        public EngineRun start(StartSpec spec, ExecutionContext context) {
            context.checkActive();
            assertEquals(Set.of("math_calculate"), spec.allowedTools());
            assertNotNull(spec.tools());
            executions.incrementAndGet();
            if (spec.inputs().stream()
                    .anyMatch(m -> m.content().contains("private declared-context"))) {
                attachments.incrementAndGet();
                whileExecuting.run();
            }
            return new EngineRun() {
                public Flux<EngineEvent> events() {
                    // Defer the request until merge has subscribed to the tool event channel.
                    return Mono.delay(Duration.ofMillis(10))
                            .flatMap(
                                    ignored ->
                                            Mono.fromFuture(
                                                    spec.tools()
                                                            .request(
                                                                    "calculation",
                                                                    "math_calculate",
                                                                    "{\"expression\":\"6 * 7\"}")))
                            .flatMapMany(
                                    result -> {
                                        try {
                                            var value = ApiPlatformTest.JSON.readTree(result);
                                            assertTrue(value.path("ok").asBoolean());
                                            assertEquals(
                                                    "42",
                                                    value.path("value").path("value").asText());
                                            return Flux.just(
                                                    new EngineEvent.AssistantCompleted(
                                                            "{\"answer\":\""
                                                                    + value.path("value")
                                                                            .path("value")
                                                                            .asText()
                                                                    + "\"}"),
                                                    new EngineEvent.Settled(false));
                                        } catch (Exception failure) {
                                            return Flux.error(failure);
                                        }
                                    });
                }

                public Mono<Boolean> stop(CancelReason reason, CancelStage stage) {
                    return Mono.just(true);
                }
            };
        }
    }

    /** Existing generic configuration APIs publish data, never executable business Java. */
    private static final class Fixture extends ApiPlatformTest.Fixture {
        final SimpleMeterRegistry meters = new SimpleMeterRegistry();
        final ReadEngine engine = new ReadEngine();
        final ExecutionEngines engines = new ExecutionEngines(List.of(engine), true, "fixture@1");
        final ToolRegistry registry;
        final ToolEngine tools;
        final ApiAccess.Issued credential;
        final ApiAccess.Principal caller;

        Fixture() throws Exception {
            super("h2");
            GenericContextRetentionTest.dropReview(base.db);
            client("alpha");
            credential = key("alpha");
            caller = access.authenticate(credential.apiKey(), "tasks:create");
            var settings =
                    new ToolSettings(
                            true, false, List.of("math_calculate"), 4, 2, 20000, 8000, 24000, "");
            registry = new ToolRegistry(settings, base.store, null, null, ApiPlatformTest.JSON);
            ReflectionTestUtils.setField(registry, "apiAccess", access);
            ReflectionTestUtils.setField(
                    registry, "security", ReflectionTestUtils.getField(base.store, "security"));
            var telemetry = new ExecutionTelemetry(Tracer.NOOP, meters);
            tools =
                    new ToolEngine(
                            new ToolLedger(base.db, base.store),
                            base.store,
                            settings,
                            telemetry,
                            new ToolConcurrency(
                                    base.db, base.store, new ToolConcurrencySettings(), telemetry));
            ReflectionTestUtils.setField(tools, "registry", registry);
            ReflectionTestUtils.setField(
                    tools, "security", ReflectionTestUtils.getField(base.store, "security"));
            ReflectionTestUtils.setField(agents, "tools", settings);
            ReflectionTestUtils.setField(access, "toolSettings", settings);
            ReflectionTestUtils.setField(access, "agentTasksEnabled", true);
            ReflectionTestUtils.setField(access, "executionEngines", engines);
            agents.create(
                    ApiPlatformTest.JSON.readValue(
                            """
                            {"id":"declared-agent","revision":0,"name":"Declared read-only agent",
                             "systemPrompt":"Return the registered calculation as JSON.","enabled":true,
                             "contextMaxCharacters":16000,"historyTurns":0,"ragTopK":1,
                             "maxInputTokens":16000,"maxOutputTokens":2048,"maxRunTokens":64000,
                             "allowedTools":["math_calculate"],"maxToolCalls":4,"maxToolRetries":0}
                            """,
                            AgentConfiguration.Configuration.class),
                    "fixture");
            var tool =
                    registry.catalog().stream()
                            .filter(d -> d.name().equals("math_calculate"))
                            .findFirst()
                            .orElseThrow();
            var original = access.definition("generate.text", "1", true).capability();
            access.registerAgentTask(
                    new ApiAccess.Capability(
                            CAPABILITY,
                            "1",
                            "declared-agent",
                            original.inputSchema(),
                            original.resultSchema(),
                            120,
                            null,
                            null,
                            null,
                            new ExecutionEngineSelection("fixture", "1", null)),
                    new AgentTaskPolicy(
                            List.of(
                                    new AgentTaskPolicy.ToolContract(
                                            tool.name(),
                                            tool.version(),
                                            tool.parameters(),
                                            tool.resultValidator().definition()))),
                    "fixture");
            var c = access.client("alpha");
            access.save(
                    new ApiAccess.Client(
                            c.id(),
                            c.name(),
                            c.environment(),
                            true,
                            c.revision(),
                            Set.of("generate.text@1", CAPABILITY + "@1"),
                            c.scopes(),
                            16,
                            4,
                            1000,
                            1000000,
                            120),
                    "fixture");
            ReflectionTestUtils.setField(
                    base.store,
                    "localExecutionGuard",
                    new LocalExecutionGuard(base.db, ApiPlatformTest.JSON, "", 1));
        }

        AnnotationConfigApplicationContext start(Path retention, Path registrations) {
            var context = new AnnotationConfigApplicationContext();
            context.getEnvironment()
                    .getPropertySources()
                    .addFirst(
                            new MapPropertySource(
                                    "fixture",
                                    Map.ofEntries(
                                            Map.entry("agent.api.enabled", "true"),
                                            Map.entry("agent.api.review-business-enabled", "false"),
                                            Map.entry("agent.local-execution.enabled", "true"),
                                            Map.entry("agent.local-execution.admit-after", "1"),
                                            Map.entry("agent.deployment.role", "worker"),
                                            Map.entry("agent.schedules.wheel.enabled", "false"),
                                            Map.entry(
                                                    "agent.api.context.retention-policies-file",
                                                    retention.toString()),
                                            Map.entry(
                                                    "agent.schedules.capability-registrations-file",
                                                    registrations.toString()),
                                            Map.entry("agent.api.context.cleanup-dry-run", "false"),
                                            Map.entry("agent.api.context.cleanup-delay-ms", "1000"),
                                            Map.entry(
                                                    "agent.execution.engines.tool-mode",
                                                    "read-only-registered"))));
            var beans = context.getBeanFactory();
            beans.registerSingleton("db", base.db);
            beans.registerSingleton("json", ApiPlatformTest.JSON);
            beans.registerSingleton("transactions", ContextResourceRetentionTest.tx(this));
            beans.registerSingleton("store", base.store);
            beans.registerSingleton("access", access);
            beans.registerSingleton("tasks", tasks);
            beans.registerSingleton(
                    "governance", ReflectionTestUtils.getField(tasks, "governance"));
            beans.registerSingleton("audit", new AdminAudit(base.db, ApiPlatformTest.JSON));
            beans.registerSingleton("toolRegistry", registry);
            beans.registerSingleton("toolEngine", tools);
            // This is the product loader, with its supported test env seam, not a business SPI.
            context.registerBean(
                    DeclarativeCapabilityScheduleRegistrations.class,
                    () ->
                            new DeclarativeCapabilityScheduleRegistrations(
                                    context.getEnvironment()
                                            .getRequiredProperty(
                                                    "agent.schedules.capability-registrations-file"),
                                    access,
                                    name ->
                                            name.equals("PHASE4_TEST_KEY")
                                                    ? credential.apiKey()
                                                    : null));
            context.register(
                    DeclarativeContextRetentionPolicyProvider.class,
                    ContextRetentionPolicies.class,
                    ContextResources.class,
                    ContextResourceRetention.class,
                    ApplicationSchedules.class,
                    CapabilityScheduleJobs.class,
                    ApplicationScheduleJobs.class,
                    ScheduleExecutionAdmission.class,
                    ExecutionAdmissions.class,
                    RegisteredScheduleExecutor.class,
                    EngineToolPolicy.class,
                    WorkerEngineTools.class);
            context.refresh();
            ReflectionTestUtils.setField(
                    tasks, "contextResources", context.getBean(ContextResources.class));
            ReflectionTestUtils.setField(
                    base.store, "businessAdmissions", context.getBean(ExecutionAdmissions.class));
            assertTrue(context.getBeansOfType(CapabilityScheduleRegistration.class).isEmpty());
            assertEquals(
                    Set.of("declarativeContextRetentionPolicyProvider"),
                    context.getBeansOfType(ContextRetentionPolicy.Provider.class).keySet());
            assertTrue(context.getBeansOfType(ContextResourceUsage.class).isEmpty());
            assertTrue(
                    Arrays.stream(context.getBeanDefinitionNames())
                            .map(context::getType)
                            .filter(Objects::nonNull)
                            .noneMatch(type -> type.getName().contains(".domain.review.")));
            assertEquals(
                    EngineToolPolicy.Mode.READ_ONLY_REGISTERED,
                    context.getBean(EngineToolPolicy.class).mode());
            return context;
        }

        JsonNode input() {
            return ApiPlatformTest.JSON.valueToTree(Map.of("text", "calculate 6 * 7"));
        }

        ApiTasks.Request request(ContextResources.Ref ref) {
            return new ApiTasks.Request(
                    CAPABILITY,
                    "1",
                    input(),
                    ApiPlatformTest.JSON.createObjectNode(),
                    Set.of("read_only_tools"),
                    120,
                    List.of(ref));
        }

        JsonNode schedule(AnnotationConfigApplicationContext context, String id) throws Exception {
            var schedules = context.getBean(ApplicationSchedules.class);
            for (int revision = 0; revision < 2; revision++)
                schedules.configure(
                        "alpha",
                        id,
                        new ApplicationSchedules.Editable(
                                revision,
                                JOB,
                                "",
                                "",
                                revision == 1,
                                "FIXED_INTERVAL",
                                30,
                                null,
                                "UTC",
                                "BLOCK",
                                "capability.call",
                                1,
                                input()),
                        "fixture");
            return enqueue(context, id);
        }

        JsonNode enqueue(AnnotationConfigApplicationContext context, String id) throws Exception {
            var schedules = context.getBean(ApplicationSchedules.class);
            var row = schedules.view("alpha", id);
            var authority = ApiPlatformTest.JSON.readTree((String) row.get("job_authority_json"));
            assertTrue(context.getBean(CapabilityScheduleJobs.class).current(authority));
            // Advance the existing due index deterministically, without adding a timer.
            long due = base.store.now() - 1000;
            base.db.update(
                    "UPDATE agent_application_schedule SET next_run_at=? WHERE schedule_id=?",
                    due,
                    id);
            ReflectionTestUtils.invokeMethod(
                    schedules,
                    "markReady",
                    new ApplicationSchedules.Due(
                            "alpha", id, ((Number) row.get("revision")).longValue(), due));
            context.getBean(RegisteredScheduleExecutor.class).executeReady();
            context.getBean(RegisteredScheduleExecutor.class).executeReady();
            return authority;
        }

        String scheduledTask(String id) {
            return base.db.queryForObject(
                    "SELECT task_id FROM agent_schedule_task WHERE schedule_id=? ORDER BY"
                            + " scheduled_at DESC LIMIT 1",
                    String.class,
                    id);
        }

        long count(String table) {
            return base.db.queryForObject("SELECT COUNT(*) FROM " + table, Long.class);
        }

        public void close() {
            meters.close();
            super.close();
        }
    }

    @Test
    void filesAloneEnableReadOnlyExecutionReclaimAndPersistedFrozenScheduleRevocation()
            throws Exception {
        var retention =
                Files.writeString(
                        directory.resolve("retention.json"),
                        """
                        {"schema_version":1,"policies":[{"client":"alpha","created_after":1,
                         "orphan_ms":0,"success_ms":1000,"failure_ms":1000,"cancel_ms":1000,"usage_providers":[]}]}
                        """);
        var registrations =
                Files.writeString(
                        directory.resolve("schedules.json"),
                        """
                        {"schema_version":1,"registrations":[{"job_key":"capability:declared","client_id":"alpha",
                         "business_tenant":"","business_subject":"","label":"Declared read-only job",
                         "capability_id":"declared.read","capability_version":"1","registration_revision":1,
                         "enabled":true,"required_features":["read_only_tools"],"deadline_seconds":120,"api_key_env":"PHASE4_TEST_KEY"}]}
                        """);
        try (var f = new Fixture()) {
            JsonNode frozen;
            String queued;
            try (var context = f.start(retention, registrations)) {
                var resources = context.getBean(ContextResources.class);
                var cleanup = context.getBean(ContextResourceRetention.class);
                assertTrue(cleanup.localNativeEnabled());
                assertFalse(cleanup.dryRun());
                var ref =
                        ContextResourceRetentionTest.upload(
                                resources, f.caller, "declared-context");
                var request = f.request(ref);
                String direct =
                        (String) f.tasks.submit(f.caller, "direct-once", request, 2).get("id");
                assertEquals(direct, f.tasks.submit(f.caller, "direct-once", request, 2).get("id"));
                assertEquals(
                        1, context.getBean(ApplicationScheduleJobs.class).jobs("alpha").size());
                assertTrue(context.getBean(ApplicationScheduleJobs.class).jobs("beta").isEmpty());
                f.schedule(context, "executed");
                String scheduled = f.scheduledTask("executed");
                assertEquals(2, f.count("agent_api_task"));
                assertEquals(2, f.count("agent_run"));
                assertEquals(0, cleanup.cleanup().purged(), "queued tasks pin their context");
                f.engine.whileExecuting =
                        () -> {
                            ContextResourceRetentionTest.due(f);
                            var active = cleanup.cleanup();
                            assertEquals(1, active.scanned());
                            assertEquals(0, active.purged(), "active lease pins its context");
                        };
                var nativeRuntime = mock(AgentRuntime.class);
                try (var worker =
                        new GenericRecoveryEngineTest.Worker(f, nativeRuntime, f.engines)) {
                    ReflectionTestUtils.setField(
                            worker.worker, "engineTools", context.getBean(WorkerEngineTools.class));
                    ReflectionTestUtils.setField(
                            ReflectionTestUtils.getField(worker.worker, "context"),
                            "contextResources",
                            resources);
                    worker.worker.poll();
                    org.awaitility.Awaitility.await()
                            .atMost(Duration.ofSeconds(10))
                            .until(
                                    () ->
                                            List.of(direct, scheduled).stream()
                                                    .allMatch(
                                                            task ->
                                                                    "COMPLETED"
                                                                            .equals(
                                                                                    f.tasks
                                                                                            .view(
                                                                                                    f.caller,
                                                                                                    task,
                                                                                                    2)
                                                                                            .get(
                                                                                                    "status"))));
                    verifyNoInteractions(nativeRuntime);
                }
                assertEquals(2, f.engine.executions.get());
                assertEquals(1, f.engine.attachments.get());
                assertEquals(2, f.count("agent_run_attempt"));
                assertEquals(2, f.count("agent_tool_call"));
                assertEquals(
                        2,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tool_call WHERE"
                                        + " tool_name='math_calculate' AND status='COMPLETED'",
                                Integer.class));
                assertEquals(0, f.count("agent_tool_permit"));
                for (String task : List.of(direct, scheduled))
                    assertEquals(
                            "42",
                            ((JsonNode) f.tasks.result(f.caller, task, 2).get("data"))
                                    .path("answer")
                                    .asText());
                var taskRows =
                        f.base.db.queryForList("SELECT * FROM agent_api_task ORDER BY task_id");
                var attempts =
                        f.base.db.queryForList("SELECT * FROM agent_run_attempt ORDER BY run_id");
                var bindings = f.base.db.queryForList("SELECT * FROM agent_api_task_context");
                var toolRows =
                        f.base.db.queryForList("SELECT * FROM agent_tool_call ORDER BY run_id");
                // Completion retains the last worker lease. Wait for that lease AND the grace;
                // never edit terminal receipts or shorten the product's protection to force purge.
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(20))
                        .until(() -> cleanup.cleanup().purged() == 1);
                assertNull(ContextResourceRetentionTest.body(f, ref));
                assertEquals(
                        ref.sha256(),
                        resources.metadata(f.caller, ref.resource_id()).get("sha256"));
                assertEquals(
                        "CONTEXT_RESOURCE_BODY_PURGED",
                        assertThrows(
                                        ApiProblem.class,
                                        () -> resources.content(f.caller, ref.resource_id()))
                                .code);
                assertEquals(
                        taskRows,
                        f.base.db.queryForList("SELECT * FROM agent_api_task ORDER BY task_id"));
                assertEquals(
                        attempts,
                        f.base.db.queryForList("SELECT * FROM agent_run_attempt ORDER BY run_id"));
                assertEquals(
                        bindings, f.base.db.queryForList("SELECT * FROM agent_api_task_context"));
                assertEquals(
                        toolRows,
                        f.base.db.queryForList("SELECT * FROM agent_tool_call ORDER BY run_id"));
                assertEquals(1, f.count("agent_context_retirement"));
                assertEquals(0, cleanup.cleanup().purged());
                assertEquals(direct, f.tasks.submit(f.caller, "direct-once", request, 2).get("id"));
                assertEquals(
                        "42",
                        ((JsonNode) f.tasks.result(f.caller, direct, 2).get("data"))
                                .path("answer")
                                .asText());
                frozen = f.enqueue(context, "executed");
                queued = ContextResourceRetentionTest.run(f, f.scheduledTask("executed"));
                assertFalse(frozen.toString().contains(f.credential.apiKey()));
                assertFalse(frozen.toString().contains("PHASE4_TEST_KEY"));
            }
            // Reload identical files against the same ledger, then change only the JSON revision.
            try (var reloaded = f.start(retention, registrations)) {
                assertTrue(reloaded.getBean(CapabilityScheduleJobs.class).current(frozen));
                assertTrue(reloaded.getBean(ExecutionAdmissions.class).active(queued));
            }
            Files.writeString(
                    registrations,
                    Files.readString(registrations)
                            .replace("\"registration_revision\":1", "\"registration_revision\":2"));
            try (var reloaded = f.start(retention, registrations)) {
                assertFalse(reloaded.getBean(CapabilityScheduleJobs.class).current(frozen));
                assertFalse(reloaded.getBean(ExecutionAdmissions.class).active(queued));
                assertNull(f.base.store.claim(queued, "stale-worker", 60000));
                assertEquals(0, f.base.store.run(queued).epoch());
                assertEquals(3, f.count("agent_api_task"));
                assertEquals(2, f.count("agent_run_attempt"));
                assertEquals(2, f.engine.executions.get());
                assertTrue(
                        f.base.db
                                .queryForList(
                                        "SELECT table_name FROM information_schema.tables WHERE"
                                                + " table_schema='PUBLIC' AND table_name LIKE"
                                                + " 'AGENT_REVIEW_%'")
                                .isEmpty());
            }
        }
    }
}
