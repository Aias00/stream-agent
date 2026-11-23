package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.streamagent.domain.access.ContextResources;
import org.streamagent.domain.context.ContextService;
import org.streamagent.domain.execution.*;
import org.streamagent.domain.model.*;
import org.streamagent.worker.engine.*;
import org.streamagent.worker.execution.ExternalEngineExecutor;

import reactor.core.publisher.Mono;
import reactor.netty.http.server.HttpServer;

import java.net.URI;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.atomic.*;

@EnabledIfEnvironmentVariable(named = "PI_TEST_CLI", matches = ".+")
class PiResourceBridgeIntegrationTest {
    @TempDir Path root;

    enum AttachmentKind { PINNED, INLINE, MIXED, UNGRANTED_AFTER_FAILURE }

    @ParameterizedTest
    @EnumSource(AttachmentKind.class)
    void actualPiUsesOnlyApplicableToolsAndBoundSnapshots(AttachmentKind kind) throws Exception {
        boolean rejectTool = kind == AttachmentKind.UNGRANTED_AFTER_FAILURE;
        Path workingRoot = System.getenv("PI_TEST_WORKING_ROOT") == null
                ? root.resolve("runs") : Path.of(System.getenv("PI_TEST_WORKING_ROOT"));
        var json = new ObjectMapper();
        var count = new AtomicInteger();
        var arguments = new AtomicReference<>("{\"resource_id\":\"fixture\"}");
        var seen = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .handle(
                                (request, response) ->
                                        request.receive()
                                                .aggregate()
                                                .asString()
                                                .flatMap(
                                                        body -> {
                                                            seen.add(body);
                                                            int round = count.incrementAndGet();
                                                            try {
                                                                boolean callTool = (round == 1 || rejectTool && round == 2)
                                                                        && !json.readTree(body).path("tools").isEmpty();
                                                                var first =
                                                                        json.createObjectNode()
                                                                                .put(
                                                                                        "id",
                                                                                        "fixture")
                                                                                .put(
                                                                                        "object",
                                                                                        "chat.completion.chunk")
                                                                                .put(
                                                                                        "model",
                                                                                        "test-model");
                                                                var choice =
                                                                        first.putArray("choices")
                                                                                .addObject()
                                                                                .put("index", 0);
                                                                var delta =
                                                                        choice.putObject("delta");
                                                                delta.put("role", "assistant");
                                                                if (callTool)
                                                                    delta.putArray("tool_calls")
                                                                            .addObject()
                                                                            .put("index", 0)
                                                                            .put(
                                                                                    "id",
                                                                                    "call_resource")
                                                                            .put("type", "function")
                                                                            .putObject("function")
                                                                            .put(
                                                                                    "name",
                                                                                    round == 2 ? "ungranted_fixture_tool" : "mcp__streamagent__resource_read")
                                                                            .put(
                                                                                    "arguments",
                                                                                    arguments
                                                                                            .get());
                                                                else
                                                                    delta.put(
                                                                            "content",
                                                                            "{\"answer\":\"read"
                                                                                    + " ok\"}");
                                                                var last =
                                                                        json.createObjectNode()
                                                                                .put(
                                                                                        "id",
                                                                                        "fixture")
                                                                                .put(
                                                                                        "object",
                                                                                        "chat.completion.chunk")
                                                                                .put(
                                                                                        "model",
                                                                                        "test-model");
                                                                last.putArray("choices")
                                                                        .addObject()
                                                                        .put("index", 0)
                                                                        .put(
                                                                                "finish_reason",
                                                                                        callTool
                                                                                        ? "tool_calls"
                                                                                        : "stop")
                                                                        .putObject("delta");
                                                                last.putObject("usage")
                                                                        .put("prompt_tokens", 10)
                                                                        .put("completion_tokens", 3)
                                                                        .put("total_tokens", 13);
                                                                return response.header(
                                                                                "Content-Type",
                                                                                "text/event-stream")
                                                                        .sendString(
                                                                                Mono.just(
                                                                                        "data: "
                                                                                                + json
                                                                                                        .writeValueAsString(
                                                                                                                first)
                                                                                                + "\n\n"
                                                                                                + "data:"
                                                                                                + " "
                                                                                                + json
                                                                                                        .writeValueAsString(
                                                                                                                last)
                                                                                                + "\n\n"
                                                                                                + "data:"
                                                                                                + " [DONE]\n\n"))
                                                                        .then();
                                                            } catch (Exception failure) {
                                                                return Mono.error(failure);
                                                            }
                                                        }))
                        .bindNow();
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var proxy = new RunModelProxy(json);
                var f =
                        new ApiPlatformTest.Fixture(
                                System.getenv("MYSQL_TEST_URL") == null
                                        ? "h2"
                                        : System.getenv("MYSQL_TEST_URL"));
                var containers =
                        Boolean.getBoolean("agent.execution.pi.container-execution-enabled")
                                ? new EngineContainerLifecycle(
                                        "docker",
                                        System.getenv("PI_TEST_CONTAINER"),
                                        f.base.store,
                                        new org.streamagent.domain.tools.SandboxExecutions(
                                                f.base.db, f.base.store))
                                : null) {
            var helper = new ResourceSnapshotsTest();
            helper.temporary = Files.createDirectory(root.resolve("source-fixture"));
            var cache = helper.cache();
            var initialClient = f.client("alpha");
            var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
            var snapshots = helper.service(f, helper.env(cache));
            var contexts = ContextResourcesTest.resources(f);
            var inline = ContextResourcesTest.ref(contexts.upload(caller, "pi-inline",
                    new ContextResources.Upload("Review evidence", "text/plain", "Inline fixture evidence")));
            var pinned = kind == AttachmentKind.INLINE ? null : helper.ref(
                            snapshots.create(
                                    caller,
                                    "pi-source",
                                    new org.streamagent.domain.resources.ResourceSnapshots.Request(
                                            "code", cache.before(), List.of("sample.txt"))));
            var resource = kind == AttachmentKind.PINNED ? pinned : inline;
            var attachments = kind == AttachmentKind.MIXED || rejectTool
                    ? List.of(pinned, inline) : List.of(resource);
            arguments.set(
                    json.writeValueAsString(
                            Map.of(
                                    "resource_id",
                                    resource.resource_id(),
                                    "path",
                                    "sample.txt",
                                    "start_line",
                                    1)));
            var settings =
                    new org.streamagent.domain.tools.ToolSettings(
                            true,
                            false,
                            List.of("resource_read"),
                            16,
                            16,
                            3000000,
                            16000,
                            64000,
                            "");
            var registry =
                    new org.streamagent.worker.tools.ToolRegistry(
                            settings,
                            f.base.store,
                            org.mockito.Mockito.mock(
                                    org.streamagent.domain.context.KnowledgeService.class),
                            org.mockito.Mockito.mock(
                                    org.streamagent.domain.context.MemoryService.class),
                            json);
            new org.streamagent.worker.tools.ResourceTools(registry, snapshots, json);
            var telemetry =
                    new org.streamagent.infrastructure.observability.ExecutionTelemetry(
                            io.micrometer.tracing.Tracer.NOOP, meters);
            var ledger =
                    new org.streamagent.infrastructure.persistence.ToolLedger(
                            f.base.db, f.base.store);
            var concurrency =
                    new org.streamagent.worker.tools.ToolConcurrency(
                            f.base.db,
                            f.base.store,
                            new org.streamagent.worker.tools.ToolConcurrencySettings(),
                            telemetry);
            var toolEngine =
                    new org.streamagent.worker.tools.ToolEngine(
                            ledger, f.base.store, settings, telemetry, concurrency);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    toolEngine, "registry", registry);
            var bridge = new WorkerEngineTools(registry, toolEngine, f.base.store);
            {
                var engine =
                        new PiProcessEngine(
                                        List.of(
                                                System.getenv("PI_TEST_NODE"),
                                                System.getenv("PI_TEST_CLI")),
                                        workingRoot,
                                        Map.of(),
                                        json,
                                        1024 * 1024)
                                .withModelProxy(
                                        proxy,
                                        b ->
                                                new RunModelProxy.Target(
                                                        URI.create(
                                                                "http://127.0.0.1:"
                                                                        + upstream.port()
                                                                        + "/v1/chat/completions"),
                                                        "fixture-key",
                                                        b.model()))
                                .withResourceTools();
                if (containers != null)
                    engine =
                            engine.withProcessTransport(
                                    new PiContainerRuntime(
                                            containers,
                                            f.base.store,
                                            new org.streamagent.domain.tools.SandboxExecutions(
                                                    f.base.db, f.base.store),
                                            json));
                org.springframework.test.util.ReflectionTestUtils.setField(
                        f.agents, "tools", settings);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        f.access, "toolSettings", settings);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        f.access, "agentTasksEnabled", true);
                f.agents.create(
                        ApiAgentTaskAccessTest.agent("pi-reader", List.of("resource_read"), 0),
                        "fixture");
                f.catalog.save(
                        new ExecutionSelection.ModelBinding(
                                "pi-model", 0, "Pi model", true, "default", "test-model"),
                        "fixture");
                var engines = new ExecutionEngines(List.of(engine), true, "pi@1.5.2");
                org.springframework.test.util.ReflectionTestUtils.setField(
                        f.access, "executionEngines", engines);
                var old = f.access.definition("generate.text", "1", true).capability();
                var definition = registry.snapshot().get("resource_read");
                var policy =
                        new org.streamagent.domain.access.AgentTaskPolicy(
                                List.of(
                                        new org.streamagent.domain.access.AgentTaskPolicy
                                                .ToolContract(
                                                "resource_read",
                                                definition.version(),
                                                definition.parameters(),
                                                definition.resultValidator().definition())));
                f.access.registerAgentTask(
                        new org.streamagent.domain.access.ApiAccess.Capability(
                                "pi.read",
                                "1",
                                "pi-reader",
                                old.inputSchema(),
                                old.resultSchema(),
                                120,
                                "pi-model",
                                null,
                                null,
                                new ExecutionEngineSelection("pi", "1.5.2", null)),
                        policy,
                        "fixture");
                f.access.save(
                        new org.streamagent.domain.access.ApiAccess.Client(
                                "alpha",
                                "Alpha",
                                "test",
                                true,
                                initialClient.revision(),
                                Set.of("pi.read@1"),
                                org.streamagent.domain.access.ApiAccess.SCOPES,
                                16,
                                4,
                                1000,
                                1000000,
                                120),
                        "fixture");
                caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
                String task =
                        (String)
                                f.tasks
                                        .submit(
                                                caller,
                                                "pi-resource-task",
                                                new org.streamagent.domain.access.ApiTasks.Request(
                                                        "pi.read",
                                                        "1",
                                                        json.valueToTree(
                                                                Map.of("text", "Read source")),
                                                        json.createObjectNode(),
                                                        Set.of(),
                                                        null,
                                                        attachments),
                                                2)
                                        .get("id");
                var run = ContextResourcesTest.run(f, task);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        registry, "apiAccess", f.access);
                var security =
                        org.springframework.test.util.ReflectionTestUtils.getField(
                                f.base.store, "security");
                org.springframework.test.util.ReflectionTestUtils.setField(
                        registry, "security", security);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        toolEngine, "security", security);
                var contextService = new ContextService(
                        null, null, f.base.store, f.base.db, telemetry, false, false, 16000, json);
                org.springframework.test.util.ReflectionTestUtils.setField(
                        contextService, "contextResources", contexts);
                var modelBudget =
                        new org.streamagent.worker.model.ModelBudget(
                                f.base.db, f.base.store, new ModelSettings());
                org.springframework.test.util.ReflectionTestUtils.setField(
                        modelBudget, "configuration", f.agents);
                var audio =
                        new org.streamagent.infrastructure.output.AudioStorage() {
                            public org.streamagent.proto.ServerEvent externalize(
                                    org.streamagent.proto.ServerEvent e) {
                                return e;
                            }

                            public org.streamagent.proto.ServerEvent hydrate(
                                    org.streamagent.proto.ServerEvent e) {
                                return e;
                            }
                        };
                var nativeRuntime = org.mockito.Mockito.mock(AgentRuntime.class);
                var models = org.mockito.Mockito.mock(Models.class);
                var worker =
                        new org.streamagent.worker.execution.RunWorker(
                                f.base.store,
                                models,
                                audio,
                                10000,
                                telemetry,
                                "pi-tool-worker",
                                0,
                                1,
                                contextService,
                                nativeRuntime,
                                modelBudget);
                try {
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker, "publishedCapabilities", f.access);
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker, "executionEngines", engines);
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker,
                            "externalEngineExecutor",
                            new ExternalEngineExecutor(64, containers == null ? 1000 : 3000));
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker, "engineTools", bridge);
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker, "resourceSnapshots", snapshots);
                    worker.start();
                    worker.poll();
                    org.awaitility.Awaitility.await()
                            .atMost(java.time.Duration.ofSeconds(30))
                            .until(
                                    () ->
                                            Set.of("COMPLETED", "FAILED")
                                                    .contains(f.base.store.run(run.id()).status()));
                    assertEquals(
                            rejectTool ? "FAILED" : "COMPLETED", f.base.store.run(run.id()).status(),
                            "PI_QUAL_ERROR=" + f.tasks.view(caller, task, 2).get("error"));
                    if (rejectTool) {
                        assertEquals("EXECUTION_ENGINE_PROTOCOL", f.tasks.view(caller, task, 2).get("error"));
                    } else assertEquals(
                            "read ok",
                            ((com.fasterxml.jackson.databind.JsonNode)
                                            f.tasks.result(caller, task, 2).get("data"))
                                    .path("answer")
                                    .asText());
                    org.mockito.Mockito.verifyNoInteractions(nativeRuntime, models);
                } finally {
                    System.out.println("PI_QUAL_RESOURCE_STATUS " + f.base.store.run(run.id()).status()
                            + " " + f.tasks.view(caller, task, 2).get("error"));
                    worker.close();
                }
                var calls = f.base.db.queryForList(
                        "SELECT status,error_code,result_json,is_write FROM agent_tool_call WHERE run_id=?", run.id());
                var definitions = json.readTree(seen.getFirst()).path("tools");
                if (kind == AttachmentKind.INLINE) {
                    assertTrue(definitions.isEmpty(), "Pi advertised resource_read for a plain context");
                    assertTrue(seen.getFirst().contains("This task has no attached versioned snapshots"));
                    assertTrue(seen.getFirst().contains("Inline fixture evidence"));
                    assertTrue(calls.isEmpty());
                    assertEquals(1, count.get());
                    return;
                }
                // Pi may send the next synthetic model request before the reader stops it.
                if (rejectTool) assertTrue(count.get() >= 2);
                else assertEquals(2, count.get());
                assertEquals(1, calls.size());
                assertEquals(1, definitions.size());
                assertEquals(
                        "mcp__streamagent__resource_read",
                        definitions.get(0).path("function").path("name").asText());
                if (kind == AttachmentKind.MIXED || rejectTool) {
                    var failed = calls.getFirst();
                    assertEquals("FAILED", failed.get("status"));
                    assertEquals("resource_snapshot_required", failed.get("error_code"));
                    assertEquals(0, ((Number) failed.get("is_write")).intValue());
                    var error = json.readTree((String) failed.get("result_json"));
                    assertFalse(error.path("outcome_uncertain").asBoolean(true));
                    assertTrue(error.path("next_action").asText().contains("inline evidence"));
                    assertTrue(seen.stream().anyMatch(body -> body.contains("resource_snapshot_required")));
                    assertFalse(error.toString().contains(inline.resource_id()));
                    if (rejectTool) {
                        Path diagnostics = workingRoot.resolveSibling(workingRoot.getFileName() + "-diagnostics");
                        try (var files = Files.list(diagnostics)) {
                            String body = null;
                            for (Path path : files.filter(p -> p.toString().endsWith("-terminal.json")).toList()) {
                                String candidate = Files.readString(path);
                                if (run.id().equals(json.readTree(candidate).path("runId").asText())) {
                                    assertNull(body, "one terminal record per run");
                                    body = candidate;
                                }
                            }
                            assertNotNull(body);
                            var diagnostic = json.readTree(body);
                            assertEquals("assistant_tool_not_allowed", diagnostic.path("branch").asText());
                            assertEquals("tool_policy_rejection", diagnostic.path("failureCategory").asText());
                            assertEquals("other_not_granted", diagnostic.path("toolRejection").asText());
                            assertEquals("PROTOCOL", diagnostic.path("outcome").asText());
                            assertFalse(body.contains("ungranted_fixture_tool"));
                            assertFalse(body.contains(inline.resource_id()));
                        }
                    }
                    return;
                }
                assertEquals("COMPLETED", calls.getFirst().get("status"));
                assertTrue(seen.getLast().contains("first version"));
                assertFalse(seen.getLast().contains("second version"));
                f.access.save(
                        new org.streamagent.domain.access.ApiAccess.Client(
                                "beta",
                                "Beta",
                                "test",
                                true,
                                0,
                                Set.of("pi.read@1"),
                                org.streamagent.domain.access.ApiAccess.SCOPES,
                                16,
                                4,
                                1000,
                                1000000,
                                120),
                        "fixture");
                var foreign = f.access.authenticate(f.key("beta").apiKey(), "tasks:create");
                var request =
                        new org.streamagent.domain.access.ApiTasks.Request(
                                "pi.read",
                                "1",
                                json.valueToTree(Map.of("text", "Read source")),
                                json.createObjectNode(),
                                Set.of(),
                                null,
                                List.of(resource));
                assertEquals(
                        404,
                        assertThrows(
                                        org.streamagent.domain.access.ApiProblem.class,
                                        () ->
                                                f.tasks.submit(
                                                        foreign, "foreign-resource", request, 2))
                                .status);
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_api_task", Integer.class));
            }
        } finally {
            upstream.disposeNow();
            meters.close();
        }
    }
}
