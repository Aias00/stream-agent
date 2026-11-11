package org.streamagent.gateway.admin;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.admin.AgentConfiguration;
import org.streamagent.domain.model.ModelSettings;

import java.util.List;

class AgentAssistantTest {
    String form(AgentConfiguration.Configuration c) throws Exception {
        var node =
                new ObjectMapper().<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(c);
        for (String key : List.of("revision", "enabled", "updatedAt", "processors"))
            node.remove(key);
        return node.toString();
    }

    @Test
    void fillsCreationIdAndBudgetsButRejectsDeploymentEscalation() throws Exception {
        var assistant = new AgentAssistant(new ModelSettings(), new ObjectMapper(), true);
        var node =
                (com.fasterxml.jackson.databind.node.ObjectNode)
                        new ObjectMapper().readTree(form(config()));
        node.put("id", "support-helper")
                .put("name", "客服助手")
                .put("maxToolCalls", 2)
                .put("maxOutputTokens", 500);
        var draft =
                assistant
                        .parseForm(
                                config(),
                                node.toString(),
                                true,
                                List.of("clock_now"),
                                java.util.Map.of("maxToolCalls", 3, "maxOutputTokens", 1000))
                        .configuration();
        assertEquals("support-helper", draft.id());
        assertEquals(2, draft.maxToolCalls());
        assertEquals(500, draft.maxOutputTokens());
        assertFalse(draft.enabled());
        assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () ->
                        assistant.parseForm(
                                config(),
                                node.toString(),
                                false,
                                List.of("clock_now"),
                                java.util.Map.of()));
        node.put("maxToolCalls", 4);
        assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () ->
                        assistant.parseForm(
                                config(),
                                node.toString(),
                                true,
                                List.of("clock_now"),
                                java.util.Map.of("maxToolCalls", 3)));
        node.put("maxToolCalls", 2);
        node.putArray("allowedTools").add("refund");
        assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () ->
                        assistant.parseForm(
                                config(),
                                node.toString(),
                                true,
                                List.of("clock_now"),
                                java.util.Map.of()));
    }

    @Test
    void emptyCreationFormIsAcceptedWithoutWeakeningEditValidation() throws Exception {
        var assistant = new AgentAssistant(new ModelSettings(), new ObjectMapper(), true);
        var node =
                new ObjectMapper()
                        .<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(config());
        node.put("id", "").put("name", "").put("revision", 0);
        assertEquals(
                0, assistant.baseline(new AgentAssistant.Request("Create", node, true)).revision());
        assertThrows(
                IllegalArgumentException.class,
                () -> assistant.baseline(new AgentAssistant.Request("Edit", node, false)));
    }

    AgentConfiguration.Configuration config() {
        return new AgentConfiguration.Configuration(
                "fixture",
                3,
                "Original",
                "Original prompt",
                false,
                16000,
                2,
                4,
                8000,
                1000,
                16000,
                List.of("clock_now"),
                3,
                1,
                1);
    }

    @Test
    void rejectsDuplicateUnknownAndTrailingJson() throws Exception {
        var assistant = new AgentAssistant(new ModelSettings(), new ObjectMapper(), true);
        String body = form(config());
        for (String invalid :
                List.of(
                        body + " {}",
                        body.substring(0, body.length() - 1) + ",\"enabled\":true}",
                        body.replace("\"name\":", "\"name\":\"Duplicate\",\"name\":")))
            assertThrows(
                    org.springframework.web.server.ResponseStatusException.class,
                    () ->
                            assistant.parseForm(
                                    config(),
                                    invalid,
                                    false,
                                    List.of("clock_now"),
                                    java.util.Map.of()));
    }

    @Test
    void disabledAndFakeModesNeverInvokeProvider() {
        var assistant = new AgentAssistant(new ModelSettings(), new ObjectMapper(), false);
        assertThrows(
                org.springframework.web.server.ResponseStatusException.class,
                () -> assistant.suggest(new AgentAssistant.Request("Help", config())).block());
    }

    @Test
    void realHttpRequestIsBoundedAndReceivesNoCredentialsOrTools() throws Exception {
        var server =
                com.sun.net.httpserver.HttpServer.create(
                        new java.net.InetSocketAddress("127.0.0.1", 0), 0);
        var requestBody = new java.util.concurrent.atomic.AtomicReference<String>();
        server.createContext(
                "/v1/chat/completions",
                exchange -> {
                    requestBody.set(
                            new String(
                                    exchange.getRequestBody().readAllBytes(),
                                    java.nio.charset.StandardCharsets.UTF_8));
                    var fields =
                            new ObjectMapper()
                                    .<com.fasterxml.jackson.databind.node.ObjectNode>valueToTree(
                                            config());
                    for (String key : List.of("revision", "enabled", "updatedAt", "processors"))
                        fields.remove(key);
                    fields.put("name", "Helper").put("systemPrompt", "Read only");
                    String draft = fields.toString();
                    byte[] response =
                            new ObjectMapper()
                                    .writeValueAsBytes(
                                            java.util.Map.of(
                                                    "choices",
                                                    List.of(
                                                            java.util.Map.of(
                                                                    "message",
                                                                    java.util.Map.of(
                                                                            "content", draft)))));
                    exchange.getResponseHeaders().set("Content-Type", "application/json");
                    exchange.sendResponseHeaders(200, response.length);
                    try (var out = exchange.getResponseBody()) {
                        out.write(response);
                    } finally {
                        exchange.close();
                    }
                });
        server.start();
        try {
            var models = new ModelSettings();
            models.setMode("compatible");
            models.setChatModel("fixture");
            models.setBaseUrl("http://127.0.0.1:" + server.getAddress().getPort() + "/v1");
            models.setApiKey("PRIVATE_CREDENTIAL");
            var assistant = new AgentAssistant(models, new ObjectMapper(), true);
            var draft =
                    assistant
                            .suggest(new AgentAssistant.Request("Create helper", config()))
                            .block(java.time.Duration.ofSeconds(5));
            assertEquals("Helper", draft.configuration().name());
            var request = new ObjectMapper().readTree(requestBody.get());
            assertFalse(request.path("stream").asBoolean());
            assertEquals(2048, request.path("max_completion_tokens").asInt());
            assertFalse(request.has("tools"));
            assertFalse(requestBody.get().contains("PRIVATE_CREDENTIAL"));
            assertEquals(config().revision(), draft.configuration().revision());
        } finally {
            server.stop(0);
        }
    }
}
