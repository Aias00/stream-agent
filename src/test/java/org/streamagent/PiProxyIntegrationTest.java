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
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.*;

/** Opt-in actual Pi process; the only model endpoint is a local fake, no provider credentials. */
@EnabledIfEnvironmentVariable(named = "PI_TEST_CLI", matches = ".+")
class PiProxyIntegrationTest {
    @TempDir Path root;

    @Test
    void actualPiUsesRunProxyAndDoesNotReceiveProviderCredential() throws Exception {
        var json = new ObjectMapper();
        var calls = new AtomicInteger();
        var auth = new AtomicReference<String>();
        String answer = "{\"answer\":\"proxy result\"}";
        var first =
                json.createObjectNode()
                        .put("id", "fixture")
                        .put("object", "chat.completion.chunk")
                        .put("model", "test-model");
        first.putArray("choices")
                .addObject()
                .put("index", 0)
                .putObject("delta")
                .put("role", "assistant")
                .put("content", answer);
        var last =
                json.createObjectNode()
                        .put("id", "fixture")
                        .put("object", "chat.completion.chunk")
                        .put("model", "test-model");
        var choice =
                last.putArray("choices").addObject().put("index", 0).put("finish_reason", "stop");
        choice.putObject("delta");
        last.putObject("usage")
                .put("prompt_tokens", 7)
                .put("completion_tokens", 4)
                .put("total_tokens", 11)
                .putObject("prompt_tokens_details")
                .put("cached_tokens", 0);
        String stream =
                "data: "
                        + json.writeValueAsString(first)
                        + "\n\ndata: "
                        + json.writeValueAsString(last)
                        + "\n\ndata: [DONE]\n\n";
        var upstream =
                HttpServer.create()
                        .host("127.0.0.1")
                        .port(0)
                        .handle(
                                (request, response) -> {
                                    calls.incrementAndGet();
                                    auth.set(request.requestHeaders().get("Authorization"));
                                    return request.receive()
                                            .aggregate()
                                            .asString()
                                            .flatMap(
                                                    body ->
                                                            response.header(
                                                                            "Content-Type",
                                                                            "text/event-stream")
                                                                    .sendString(Mono.just(stream))
                                                                    .then());
                                })
                        .bindNow();
        try (var proxy = new RunModelProxy(json)) {
            String node =
                    Objects.requireNonNull(System.getenv("PI_TEST_NODE"), "PI_TEST_NODE required");
            var engine =
                    new PiProcessEngine(
                                    List.of(node, System.getenv("PI_TEST_CLI")),
                                    root,
                                    Map.of(
                                            "OPENAI_API_KEY",
                                            "must-not-reach-child",
                                            "ANTHROPIC_API_KEY",
                                            "must-not-reach-child"),
                                    json,
                                    1024 * 1024)
                            .withModelProxy(
                                    proxy,
                                    binding ->
                                            new RunModelProxy.Target(
                                                    URI.create(
                                                            "http://127.0.0.1:"
                                                                    + upstream.port()
                                                                    + "/v1/chat/completions"),
                                                    "private-fixture-secret",
                                                    binding.model()));
            var binding =
                    new ExecutionSelection.ModelBinding(
                            "test", 1, "test", true, "default", "test-model");
            var context =
                    new ExecutionContext(
                            "run",
                            "session",
                            1,
                            "",
                            new ExecutionCancellation(),
                            System.nanoTime() + TimeUnit.SECONDS.toNanos(15),
                            () -> {});
            var accounting = new ArrayList<EngineEvent>();
            String result =
                    new ExternalEngineExecutor(64, 1000)
                            .execute(
                                    engine,
                                    new ExecutionEngine.StartSpec(
                                            new ExecutionEngineSelection("pi", "1.5.2", null),
                                            binding,
                                            List.of(
                                                    new Models.Message(
                                                            "system", "Return JSON only."),
                                                    new Models.Message("user", "hello")),
                                            Set.of()),
                                    context,
                                    ignored -> {},
                                    accounting::add);
            assertEquals(answer, result);
            assertEquals(1, calls.get());
            assertEquals("Bearer private-fixture-secret", auth.get());
            var usage =
                    accounting.stream()
                            .filter(EngineEvent.ModelCompleted.class::isInstance)
                            .map(EngineEvent.ModelCompleted.class::cast)
                            .toList();
            assertEquals(1, usage.size());
            assertEquals(4L, usage.getFirst().output());
            var defaults = new ModelSettings();
            defaults.setMode("compatible");
            defaults.setBaseUrl("http://127.0.0.1:" + upstream.port() + "/v1");
            defaults.setApiKey("private-fixture-secret");
            defaults.setChatModel("test-model");
            String inherited =
                    new ExternalEngineExecutor(64, 1000)
                            .execute(
                                    engine.withModelProxy(proxy, defaults),
                                    new ExecutionEngine.StartSpec(
                                            new ExecutionEngineSelection("pi", "1.5.2", null),
                                            null,
                                            List.of(new Models.Message("user", "hello")),
                                            Set.of()),
                                    context,
                                    ignored -> {});
            assertEquals(answer, inherited);
            verifyWorker(
                    engine,
                    URI.create("http://127.0.0.1:" + upstream.port() + "/v1/chat/completions"));
            assertEquals(3, calls.get());
            try (var paths = Files.walk(root)) {
                assertTrue(paths.noneMatch(p -> p.getFileName().toString().equals("models.json")));
            }
        } finally {
            upstream.disposeNow();
        }
    }

    private void verifyWorker(PiProcessEngine original, URI endpoint) throws Exception {
        var meters = new io.micrometer.core.instrument.simple.SimpleMeterRegistry();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var modelSettings = new ModelSettings();
            modelSettings.setMode("compatible");
            var capacitySettings = new org.streamagent.worker.model.ModelCapacitySettings();
            capacitySettings.setEnabled(true);
            var capacity =
                    new org.streamagent.worker.model.ModelCapacity(
                            f.base.db,
                            f.base.store,
                            capacitySettings,
                            modelSettings,
                            new org.streamagent.infrastructure.observability.ExecutionTelemetry(
                                    io.micrometer.tracing.Tracer.NOOP, meters));
            var retries =
                    new org.streamagent.infrastructure.persistence.ModelUsageRetries(
                            f.base.db, meters);
            var accounting =
                    new ProxyModelAccounting(
                            f.base.db,
                            f.base.store,
                            capacity,
                            new org.streamagent.domain.security.TokenBudgetPolicy(
                                    f.base.db, "", "", "observe-only"),
                            retries);
            try (var meteredProxy = new RunModelProxy(ApiPlatformTest.JSON, accounting);
                    retries) {
                var engine =
                        original.withModelProxy(
                                meteredProxy,
                                b ->
                                        new RunModelProxy.Target(
                                                endpoint, "private-fixture-secret", b.model()));
                var engines = new ExecutionEngines(List.of(engine), true, "pi@1.5.2");
                org.springframework.test.util.ReflectionTestUtils.setField(
                        f.access, "executionEngines", engines);
                f.catalog.save(
                        new ExecutionSelection.ModelBinding(
                                "pi-model", 0, "Pi model", true, "default", "test-model"),
                        "fixture");
                var old = f.access.definition("generate.text", "1", true).capability();
                f.access.register(
                        new org.streamagent.domain.access.ApiAccess.Capability(
                                "pi.text",
                                "1",
                                old.agentId(),
                                old.inputSchema(),
                                old.resultSchema(),
                                120,
                                "pi-model",
                                null,
                                null,
                                new ExecutionEngineSelection("pi", "1.5.2", null)),
                        "fixture");
                f.access.save(
                        new org.streamagent.domain.access.ApiAccess.Client(
                                "pi-client",
                                "Pi",
                                "test",
                                true,
                                0,
                                Set.of("pi.text@1"),
                                org.streamagent.domain.access.ApiAccess.SCOPES,
                                16,
                                4,
                                1000,
                                1000000,
                                120),
                        "fixture");
                var caller = f.access.authenticate(f.key("pi-client").apiKey(), "tasks:create");
                var request =
                        f.tasks.request(
                                ApiPlatformTest.JSON.valueToTree(
                                        Map.of(
                                                "capability_id",
                                                "pi.text",
                                                "capability_version",
                                                "1",
                                                "input",
                                                Map.of("text", "hello"))));
                String task = (String) f.tasks.submit(caller, "pi-proxy-worker", request).get("id");
                String run =
                        f.base.db.queryForObject(
                                "SELECT run_id FROM agent_api_task WHERE task_id=?",
                                String.class,
                                task);
                var nativeRuntime = org.mockito.Mockito.mock(AgentRuntime.class);
                var models = org.mockito.Mockito.mock(Models.class);
                var context =
                        org.mockito.Mockito.mock(
                                org.streamagent.domain.context.ContextService.class);
                org.mockito.Mockito.when(
                                context.prepare(
                                        org.mockito.ArgumentMatchers.any(),
                                        org.mockito.ArgumentMatchers.anyString(),
                                        org.mockito.ArgumentMatchers.anyString()))
                        .thenReturn(List.of(new Models.Message("user", "hello")));
                var budget =
                        new org.streamagent.worker.model.ModelBudget(
                                f.base.db, f.base.store, new ModelSettings());
                org.springframework.test.util.ReflectionTestUtils.setField(
                        budget, "configuration", f.agents);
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
                var worker =
                        new org.streamagent.worker.execution.RunWorker(
                                f.base.store,
                                models,
                                audio,
                                10000,
                                new org.streamagent.infrastructure.observability.ExecutionTelemetry(
                                        io.micrometer.tracing.Tracer.NOOP, meters),
                                "pi-worker",
                                0,
                                1,
                                context,
                                nativeRuntime,
                                budget);
                try {
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker, "publishedCapabilities", f.access);
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker, "executionEngines", engines);
                    org.springframework.test.util.ReflectionTestUtils.setField(
                            worker, "externalEngineExecutor", new ExternalEngineExecutor(64, 1000));
                    worker.start();
                    worker.poll();
                    org.awaitility.Awaitility.await()
                            .atMost(java.time.Duration.ofSeconds(10))
                            .until(
                                    () ->
                                            Set.of("COMPLETED", "FAILED")
                                                    .contains(f.base.store.run(run).status()));
                    assertEquals("COMPLETED", f.base.store.run(run).status());
                    assertEquals(
                            "proxy result",
                            ((com.fasterxml.jackson.databind.JsonNode)
                                            f.tasks.result(caller, task).get("data"))
                                    .path("answer")
                                    .asText());
                    assertEquals(
                            4L,
                            f.base.db.queryForObject(
                                    "SELECT actual_output_tokens FROM agent_model_usage WHERE"
                                            + " run_id=? AND kind='PROXY_CHAT'",
                                    Long.class,
                                    run));
                    assertEquals(
                            1,
                            f.base.db.queryForObject(
                                    "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                                    Integer.class,
                                    run));
                    org.mockito.Mockito.verifyNoInteractions(nativeRuntime, models);
                } finally {
                    worker.close();
                }
            }
        } finally {
            meters.close();
        }
    }
}
