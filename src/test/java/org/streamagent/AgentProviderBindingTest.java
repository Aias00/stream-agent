package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.domain.access.*;
import org.streamagent.domain.admin.*;
import org.streamagent.domain.model.*;

import java.util.*;

class AgentProviderBindingTest {
    static AgentConfiguration.Configuration withProvider(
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
                null,
                ref);
    }

    static ModelSettings settings(ApiPlatformTest.Fixture f) {
        var settings = new ModelSettings();
        settings.setMode("compatible");
        settings.setChatModel("default-model");
        ReflectionTestUtils.setField(f.catalog, "models", settings);
        ReflectionTestUtils.setField(f.agents, "modelCatalog", f.catalog);
        return settings;
    }

    @Test
    void providerMetadataIsSafeAndBindingsResolveTheProvidersOwnDefaultModel() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var settings = settings(f);
            var provider = new ModelSettings.Route();
            provider.setBaseUrl("https://provider.invalid/v1");
            provider.setApiKey("PRIVATE_PROVIDER_SECRET");
            provider.setProvider("provider-vendor");
            provider.setModel("provider-default");
            settings.getRoutes().put("dedicated", provider);
            String metadata = ApiPlatformTest.JSON.writeValueAsString(f.catalog.providers());
            assertTrue(metadata.contains("dedicated"));
            assertTrue(metadata.contains("provider-default"));
            assertFalse(metadata.contains("provider.invalid"));
            assertFalse(metadata.contains("PRIVATE_PROVIDER_SECRET"));
            var binding =
                    f.catalog.save(
                            new ExecutionCatalog.ProviderBinding(
                                    "fast", 0, "Fast", true, "dedicated", null),
                            "fixture");
            assertEquals("provider-default", binding.model());
            assertEquals("dedicated", f.catalog.model("fast").route());
            assertEquals(
                    "dedicated",
                    f.catalog.providerBindings(100, null).items().getFirst().providerId());
            provider.setModel("next-default");
            assertEquals("provider-default", f.catalog.model("fast").model());
            f.agents.update(withProvider(f.agents.get("generate"), "fast"), "fixture");
            try (var scope = f.agents.open("generate")) {
                assertEquals("dedicated", ExecutionSelection.current().model().route());
                assertEquals("provider-default", ExecutionSelection.current().model().model());
            }
            provider.setEnabled(false);
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.catalog.save(
                                    new ExecutionCatalog.ProviderBinding(
                                            "bad", 0, "Bad", true, "dedicated", "model"),
                                    "fixture"));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            f.catalog.providerBindingRequest(
                                    "{\"id\":\"x\",\"revision\":0,\"name\":\"X\",\"enabled\":true,\"providerId\":\"default\",\"baseUrl\":\"https://arbitrary.invalid\"}"));
        }
    }

    @Test
    void providerBindingIsFrozenAtPublicationAndLegacyJsonIsNotRewritten() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var settings = settings(f);
            var provider = new ModelSettings.Route();
            provider.setModel("same-model");
            settings.getRoutes().put("dedicated", provider);
            var binding =
                    f.catalog.save(
                            new ExecutionCatalog.ProviderBinding(
                                    "choice", 0, "Choice", true, "dedicated", null),
                            "fixture");
            var source =
                    f.agents.update(withProvider(f.agents.get("generate"), "choice"), "fixture");
            var leaf = f.access.definition("generate.text", "1", true).capability();
            var frozen =
                    f.access.register(
                            new ApiAccess.Capability(
                                    "provider-task",
                                    "1",
                                    "generate",
                                    leaf.inputSchema(),
                                    leaf.resultSchema(),
                                    120),
                            "fixture");
            assertEquals("dedicated", frozen.modelBinding().route());
            assertEquals("choice", frozen.agent().providerBindingId());
            assertNull(frozen.agent().modelBindingId());
            f.catalog.save(
                    new ExecutionCatalog.ProviderBinding(
                            binding.id(),
                            binding.revision(),
                            binding.name(),
                            true,
                            "default",
                            "same-model"),
                    "fixture");
            assertEquals(
                    "dedicated",
                    f.access.definition("provider-task", "1", true).modelBinding().route());
            var legacy = AgentModelSelectionTest.withModel(withProvider(source, null), "choice");
            var tree = ApiPlatformTest.JSON.valueToTree(legacy);
            assertTrue(tree.has("modelBindingId"));
            assertFalse(tree.has("providerBindingId"));
            assertEquals(
                    tree,
                    ApiPlatformTest.JSON.valueToTree(
                            ApiPlatformTest.JSON.treeToValue(
                                    tree, AgentConfiguration.Configuration.class)));
            assertThrows(
                    IllegalArgumentException.class,
                    () ->
                            new AgentConfiguration.Configuration(
                                    source.id(),
                                    source.revision(),
                                    source.name(),
                                    source.systemPrompt(),
                                    source.enabled(),
                                    source.contextMaxCharacters(),
                                    source.historyTurns(),
                                    source.ragTopK(),
                                    source.maxInputTokens(),
                                    source.maxOutputTokens(),
                                    source.maxRunTokens(),
                                    source.allowedTools(),
                                    source.maxToolCalls(),
                                    source.maxToolRetries(),
                                    source.updatedAt(),
                                    source.processors(),
                                    source.tools(),
                                    "choice",
                                    "choice"));
        }
    }

    static com.sun.net.httpserver.HttpServer server(String name, List<String> calls)
            throws Exception {
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    String model =
                            ApiPlatformTest.JSON
                                    .readTree(exchange.getRequestBody())
                                    .path("model")
                                    .asText();
                    calls.add(
                            name
                                    + ":"
                                    + model
                                    + ":"
                                    + exchange.getRequestHeaders().getFirst("Authorization"));
                    byte[] reply =
                            ("data: {\"choices\":[{\"delta\":{\"content\":\""
                                            + name
                                            + "\"}}]}\n\ndata: [DONE]\n\n")
                                    .getBytes();
                    exchange.getResponseHeaders().set("Content-Type", "text/event-stream");
                    exchange.sendResponseHeaders(200, reply.length);
                    exchange.getResponseBody().write(reply);
                    exchange.close();
                });
        server.start();
        return server;
    }

    @Test
    void sameModelNameUsesTheSelectedProvidersEndpointAndCredentialsAndClearingRestoresDefault()
            throws Exception {
        var calls = new java.util.concurrent.CopyOnWriteArrayList<String>();
        var a = server("default", calls);
        var b = server("dedicated", calls);
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var settings = settings(f);
            settings.setBaseUrl("http://127.0.0.1:" + a.getAddress().getPort() + "/v1");
            settings.setApiKey("fixture-a");
            settings.setChatModel("same-model");
            var provider = new ModelSettings.Route();
            provider.setBaseUrl("http://127.0.0.1:" + b.getAddress().getPort() + "/v1");
            provider.setApiKey("fixture-b");
            provider.setModel("same-model");
            settings.getRoutes().put("second", provider);
            f.catalog.save(
                    new ExecutionCatalog.ProviderBinding(
                            "choice", 0, "Choice", true, "second", null),
                    "fixture");
            var configured =
                    f.agents.update(withProvider(f.agents.get("generate"), "choice"), "fixture");
            var models =
                    new org.streamagent.worker.model.RoutingModels(
                            new org.streamagent.worker.model.CompatibleModels(
                                    settings, ApiPlatformTest.JSON),
                            settings,
                            ApiPlatformTest.JSON,
                            null);
            var input = List.of(new Models.Message("user", "Hello"));
            try (var scope = f.agents.open("generate")) {
                assertEquals(
                        List.of("dedicated"),
                        models.chat(input).collectList().block(java.time.Duration.ofSeconds(5)));
            }
            f.agents.update(withProvider(configured, null), "fixture");
            try (var scope = f.agents.open("generate")) {
                assertEquals(
                        List.of("default"),
                        models.chat(input).collectList().block(java.time.Duration.ofSeconds(5)));
            }
            assertEquals(
                    List.of(
                            "dedicated:same-model:Bearer fixture-b",
                            "default:same-model:Bearer fixture-a"),
                    calls);
            assertNull(ExecutionSelection.current());
        } finally {
            a.stop(0);
            b.stop(0);
        }
    }
}
