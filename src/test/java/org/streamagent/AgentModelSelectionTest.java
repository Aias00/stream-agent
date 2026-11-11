package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.Models;
import org.streamagent.worker.model.ModelPipeline;

import reactor.core.publisher.*;

import java.util.*;
import java.util.concurrent.atomic.AtomicInteger;

class AgentModelSelectionTest {
    static AgentConfiguration.Configuration withModel(
            AgentConfiguration.Configuration c, String ref) {
        return new AgentConfiguration.Configuration(
                c.id(),
                c.revision(),
                c.name(),
                c.systemPrompt(),
                c.enabled(),
                c.contextMaxCharacters(),
                c.historyTurns(),
                c.ragTopK(),
                c.maxInputTokens(),
                c.maxOutputTokens(),
                c.maxRunTokens(),
                c.allowedTools(),
                c.maxToolCalls(),
                c.maxToolRetries(),
                c.updatedAt(),
                c.processors(),
                c.tools(),
                ref);
    }

    @Test
    void nativeAgentSelectsOwnModelAndClearingItRestoresDefaultWithoutScopeLeak() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            ReflectionTestUtils.setField(f.agents, "modelCatalog", f.catalog);
            f.catalog.save(
                    new ExecutionSelection.ModelBinding(
                            "fast", 0, "Fast", true, "default", "fast-model"),
                    "fixture");
            var initial = f.agents.get();
            assertNull(initial.modelBindingId());
            try (var scope = f.agents.open()) {
                assertNull(ExecutionSelection.current());
            }
            var configured = f.agents.update(withModel(initial, "fast"), "fixture");
            assertEquals("fast", configured.modelBindingId());
            try (var scope = f.agents.open()) {
                assertEquals("fast-model", ExecutionSelection.current().model().model());
                assertTrue(ExecutionSelection.current().nativeChat());
                assertNull(ExecutionSelection.current().profile());
            }
            assertNull(ExecutionSelection.current());
            assertNull(AgentConfiguration.current());
            var updated = f.agents.update(withModel(configured, null), "fixture");
            assertNull(updated.modelBindingId());
            try (var scope = f.agents.open()) {
                assertNull(ExecutionSelection.current());
            }
        }
    }

    @Test
    void nativeRequestsActuallyUseTheDedicatedModelAndUnsetRequestsUseTheDefault()
            throws Exception {
        var seen = new java.util.concurrent.atomic.AtomicReference<String>();
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    seen.set(
                            ApiPlatformTest.JSON
                                    .readTree(exchange.getRequestBody())
                                    .path("model")
                                    .asText());
                    byte[] reply =
                            ("data: {\"choices\":[{\"delta\":{\"content\":\"dedicated"
                                            + " answer\"}}]}\n\n"
                                            + "data: [DONE]\n\n")
                                    .getBytes(java.nio.charset.StandardCharsets.UTF_8);
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, reply.length);
                    exchange.getResponseBody().write(reply);
                    exchange.close();
                });
        server.start();
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var settings = new org.streamagent.domain.model.ModelSettings();
            var route = new org.streamagent.domain.model.ModelSettings.Route();
            route.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            route.setApiKey("fixture");
            settings.getRoutes().put("private", route);
            ReflectionTestUtils.setField(f.catalog, "models", settings);
            ReflectionTestUtils.setField(f.agents, "modelCatalog", f.catalog);
            f.catalog.save(
                    new ExecutionSelection.ModelBinding(
                            "own", 0, "Own", true, "private", "dedicated-model"),
                    "fixture");
            var configured = f.agents.update(withModel(f.agents.get("generate"), "own"), "fixture");
            var fallbackCalls = new AtomicInteger();
            Models fallback =
                    new Models() {
                        public Flux<String> chat(List<Message> messages) {
                            fallbackCalls.incrementAndGet();
                            return Flux.just("default answer");
                        }

                        public Mono<String> transcribe(byte[] bytes) {
                            return Mono.empty();
                        }

                        public Flux<byte[]> synthesize(String text) {
                            return Flux.empty();
                        }

                        public String mode() {
                            return "fake";
                        }
                    };
            var models =
                    new org.streamagent.worker.model.RoutingModels(
                            fallback, settings, ApiPlatformTest.JSON, null);
            try (var scope = f.agents.open("generate")) {
                assertEquals(
                        "dedicated answer",
                        String.join(
                                "",
                                models.chat(List.of(new Models.Message("user", "Hello")))
                                        .collectList()
                                        .block(java.time.Duration.ofSeconds(5))));
            }
            assertEquals("dedicated-model", seen.get());
            assertEquals(0, fallbackCalls.get());
            f.agents.update(withModel(configured, null), "fixture");
            try (var scope = f.agents.open("generate")) {
                assertEquals(
                        List.of("default answer"),
                        models.chat(List.of(new Models.Message("user", "Hello")))
                                .collectList()
                                .block());
            }
            assertEquals(1, fallbackCalls.get());
        } finally {
            server.stop(0);
        }
    }

    @Test
    void publicationOverrideThenAgentThenDefaultAndHistoricalSnapshotsRemainFrozen()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            ReflectionTestUtils.setField(f.agents, "modelCatalog", f.catalog);
            f.catalog.save(
                    new ExecutionSelection.ModelBinding(
                            "fast", 0, "Fast", true, "default", "small"),
                    "fixture");
            f.catalog.save(
                    new ExecutionSelection.ModelBinding(
                            "strong", 0, "Strong", true, "default", "large"),
                    "fixture");
            var leaf = f.access.definition("generate.text", "1", true).capability();
            assertNull(f.access.definition("generate.text", "1", true).modelBinding());
            var configured =
                    f.agents.update(withModel(f.agents.get(leaf.agentId()), "fast"), "fixture");
            var inherited =
                    f.access.register(
                            new ApiAccess.Capability(
                                    "inherited",
                                    "1",
                                    leaf.agentId(),
                                    leaf.inputSchema(),
                                    leaf.resultSchema(),
                                    120),
                            "fixture");
            assertEquals("small", inherited.modelBinding().model());
            assertEquals("fast", inherited.agent().modelBindingId());
            var override =
                    f.access.register(
                            new ApiAccess.Capability(
                                    "override",
                                    "1",
                                    leaf.agentId(),
                                    leaf.inputSchema(),
                                    leaf.resultSchema(),
                                    120,
                                    "strong",
                                    null),
                            "fixture");
            assertEquals("large", override.modelBinding().model());
            f.agents.update(withModel(configured, "strong"), "fixture");
            assertEquals(
                    "small", f.access.definition("inherited", "1", true).modelBinding().model());
            assertNull(f.access.definition("generate.text", "1", true).modelBinding());
            var next =
                    f.access.register(
                            new ApiAccess.Capability(
                                    "inherited",
                                    "2",
                                    leaf.agentId(),
                                    leaf.inputSchema(),
                                    leaf.resultSchema(),
                                    120),
                            "fixture");
            assertEquals("large", next.modelBinding().model());
        }
    }

    @Test
    void invalidExplicitModelFailsInsteadOfSilentlyUsingDefaultAndDisabledAgentCanStillBePaused()
            throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            ReflectionTestUtils.setField(f.agents, "modelCatalog", f.catalog);
            var initial = f.agents.get();
            assertThrows(
                    ApiProblem.class,
                    () -> f.agents.update(withModel(initial, "missing"), "fixture"));
            var binding =
                    f.catalog.save(
                            new ExecutionSelection.ModelBinding(
                                    "fast", 0, "Fast", true, "default", "small"),
                            "fixture");
            var configured = f.agents.update(withModel(initial, "fast"), "fixture");
            f.catalog.save(
                    new ExecutionSelection.ModelBinding(
                            binding.id(),
                            binding.revision(),
                            binding.name(),
                            false,
                            binding.route(),
                            binding.model()),
                    "fixture");
            assertThrows(ApiProblem.class, () -> f.agents.open());
            assertNull(AgentConfiguration.current());
            assertNull(ExecutionSelection.current());
            var paused =
                    new AgentConfiguration.Configuration(
                            configured.id(),
                            configured.revision(),
                            configured.name(),
                            configured.systemPrompt(),
                            false,
                            configured.contextMaxCharacters(),
                            configured.historyTurns(),
                            configured.ragTopK(),
                            configured.maxInputTokens(),
                            configured.maxOutputTokens(),
                            configured.maxRunTokens(),
                            configured.allowedTools(),
                            configured.maxToolCalls(),
                            configured.maxToolRetries(),
                            configured.updatedAt(),
                            configured.processors(),
                            configured.tools(),
                            configured.modelBindingId());
            assertFalse(f.agents.update(paused, "fixture").enabled());
        }
    }

    @Test
    void persistentConversationInheritsAgentModelAtPublicationAndFreezesIt() throws Exception {
        try (var f = new ApplicationConversationsTest.Fixture()) {
            ReflectionTestUtils.setField(f.agents, "modelCatalog", f.catalog);
            f.catalog.save(
                    new ExecutionSelection.ModelBinding(
                            "fast", 0, "Fast", true, "default", "small"),
                    "fixture");
            var configured =
                    f.agents.update(withModel(f.agents.get("conversation"), "fast"), "fixture");
            // This fixture deploys fake as the default, so use a named compatible route for an
            // explicit binding.
            var settings = new org.streamagent.domain.model.ModelSettings();
            settings.setMode("compatible");
            ReflectionTestUtils.setField(f.conversations, "models", settings);
            var publication =
                    new org.streamagent.domain.conversation.Conversations.Publication(
                            "chat", "2", "conversation", null, null, null, null, 3600);
            var definition = f.conversations.publish(publication, configured.revision(), "fixture");
            assertEquals("small", definition.model().model());
            f.agents.update(withModel(configured, null), "fixture");
            f.conversations.grant("alpha", "chat", "2", true, "fixture");
            String id =
                    (String) f.conversations.create(f.caller, "inherited", "chat", "2").get("id");
            try (var scope = f.agents.openForSession(f.session(id))) {
                assertEquals("small", ExecutionSelection.current().model().model());
                assertFalse(ExecutionSelection.current().nativeChat());
            }
            var latest = f.agents.get("conversation");
            var defaults =
                    f.conversations.publish(
                            new org.streamagent.domain.conversation.Conversations.Publication(
                                    "chat", "3", "conversation", null, null, null, null, 3600),
                            latest.revision(),
                            "fixture");
            assertNull(defaults.model());
        }
    }

    @Test
    void selectingANativeModelPreservesVoiceAndOldConfigurationJson() throws Exception {
        var speech = new AtomicInteger();
        Models models =
                new Models() {
                    public Flux<String> chat(List<Message> messages) {
                        return Flux.just("ok");
                    }

                    public Mono<String> transcribe(byte[] bytes) {
                        return Mono.just("text");
                    }

                    public Flux<byte[]> synthesize(String text) {
                        speech.incrementAndGet();
                        return Flux.empty();
                    }

                    public String mode() {
                        return "fake";
                    }
                };
        ModelPipeline pipeline;
        ExecutionSelection.enter(
                ExecutionSelection.nativeChat(
                        new ExecutionSelection.ModelBinding(
                                "fast", 1, "Fast", true, "default", "small")));
        try {
            pipeline = new ModelPipeline(models);
        } finally {
            ExecutionSelection.clear();
        }
        pipeline.output(Flux.just("Hello."), (step, state) -> {}).collectList().block();
        assertEquals(1, speech.get());
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var original = f.agents.get();
            assertFalse(ApiPlatformTest.JSON.valueToTree(original).has("modelBindingId"));
            var legacy =
                    ApiPlatformTest.JSON.readValue(
                            ApiPlatformTest.JSON.writeValueAsString(original),
                            AgentConfiguration.Configuration.class);
            assertNull(legacy.modelBindingId());
        }
    }
}
