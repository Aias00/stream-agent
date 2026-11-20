package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfEnvironmentVariable;
import org.junit.jupiter.api.io.TempDir;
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

    @Test
    void actualPiRequestsOnlyFrozenResourceToolAndWorkerReturnsEvidence() throws Exception {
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
                                                                if (round == 1)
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
                                                                                    "mcp__streamagent__resource_read")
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
                                                                                round == 1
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
            var resource =
                    helper.ref(
                            snapshots.create(
                                    caller,
                                    "pi-source",
                                    new org.streamagent.domain.resources.ResourceSnapshots.Request(
                                            "code", cache.before(), List.of("sample.txt"))));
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
                                        System.getenv("PI_TEST_WORKING_ROOT") == null
                                                ? root
                                                : Path.of(System.getenv("PI_TEST_WORKING_ROOT")),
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
                                                        List.of(resource)),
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
                var contextService =
                        org.mockito.Mockito.mock(
                                org.streamagent.domain.context.ContextService.class);
                org.mockito.Mockito.when(
                                contextService.prepare(
                                        org.mockito.ArgumentMatchers.any(),
                                        org.mockito.ArgumentMatchers.anyString(),
                                        org.mockito.ArgumentMatchers.anyString()))
                        .thenReturn(
                                List.of(
                                        new Models.Message(
                                                "user", "Read source with the authorized tool.")));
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
                    worker.start();
                    worker.poll();
                    org.awaitility.Awaitility.await()
                            .atMost(java.time.Duration.ofSeconds(30))
                            .until(
                                    () ->
                                            Set.of("COMPLETED", "FAILED")
                                                    .contains(f.base.store.run(run.id()).status()));
                    assertEquals(
                            "COMPLETED", f.base.store.run(run.id()).status(),
                            "PI_QUAL_ERROR=" + f.tasks.view(caller, task, 2).get("error"));
                    assertEquals(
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
                assertEquals(2, count.get());
                assertTrue(seen.getLast().contains("first version"));
                assertFalse(seen.getLast().contains("second version"));
                assertEquals(
                        "COMPLETED",
                        f.base.db.queryForObject(
                                "SELECT status FROM agent_tool_call WHERE run_id=?",
                                String.class,
                                run.id()));
                assertEquals(
                        1,
                        f.base.db.queryForObject(
                                "SELECT COUNT(*) FROM agent_tool_call WHERE run_id=?",
                                Integer.class,
                                run.id()));
                var definitions = json.readTree(seen.getFirst()).path("tools");
                assertEquals(1, definitions.size());
                assertEquals(
                        "mcp__streamagent__resource_read",
                        definitions.get(0).path("function").path("name").asText());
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
