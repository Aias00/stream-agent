package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.model.*;
import org.streamagent.worker.model.*;

import java.util.*;

class ChatInputPreflightTest {
    @Test
    void utf8AndToolSchemaUseTheSameBoundAsTheActualRequestWithoutSending() {
        var settings = new ModelSettings();
        settings.setChatModel("fixture-model");
        settings.setBaseUrl("http://127.0.0.1:1");
        settings.setMaxInputTokens(4000);
        var json = new ObjectMapper();
        var model = new CompatibleModels(settings, json);
        var messages = List.of(new Models.Message("user", "中文".repeat(600)));
        assertTrue(model.inputFits(messages, List.of()));
        var schema = json.createObjectNode().put("description", "x".repeat(1500));
        var tools =
                List.of(
                        new Models.ToolSpec(
                                "function", new Models.FunctionSpec("read", "fixture", schema)));
        assertFalse(model.inputFits(messages, tools));
        assertFalse(new RoutingModels(model, settings, json, null).inputFits(messages, tools));
        assertThrows(ModelBudget.Exceeded.class, () -> model.chat(messages, tools));
    }
}
