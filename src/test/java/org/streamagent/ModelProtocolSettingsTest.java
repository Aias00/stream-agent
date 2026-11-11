package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.springframework.boot.context.properties.bind.Bindable;
import org.springframework.boot.context.properties.bind.Binder;
import org.springframework.boot.context.properties.source.MapConfigurationPropertySource;
import org.streamagent.domain.model.ExecutionSelection;
import org.streamagent.domain.model.ModelSettings;

import java.util.Map;

class ModelProtocolSettingsTest {
    @Test
    void defaultsKeepChatAndProviderLabelsDoNotSelectProtocols() {
        var settings = new ModelSettings();
        settings.setProvider("anthropic-observability-label");
        settings.validateBudgets();
        assertEquals("openai-chat", settings.getProtocol());
        assertEquals("none", settings.getProviderProfile());
        assertEquals(4194304, settings.getMaxStreamBytes());
        assertEquals(8192, settings.getMaxStreamEvents());
        for (var protocol :
                new String[] {"openai-chat", "openai-responses", "anthropic", "gemini"}) {
            settings.setProtocol(protocol);
            assertDoesNotThrow(settings::validateBudgets);
        }
    }

    @Test
    void cumulativeBudgetsHaveIndependentInclusiveBounds() {
        var settings = new ModelSettings();
        for (int bytes : new int[] {16384, 67108864}) {
            settings.setMaxStreamBytes(bytes);
            assertDoesNotThrow(settings::validateStreaming);
        }
        for (int bytes : new int[] {16383, 67108865}) {
            settings.setMaxStreamBytes(bytes);
            assertThrows(IllegalArgumentException.class, settings::validateStreaming);
        }
        settings.setMaxStreamBytes(16384);
        assertTrue(
                settings.getMaxStreamBytes() < settings.getMaxSseEventBytes(),
                "a smaller total stream budget is valid");
        for (int events : new int[] {16, 65536}) {
            settings.setMaxStreamEvents(events);
            assertDoesNotThrow(settings::validateStreaming);
        }
        for (int events : new int[] {15, 65537}) {
            settings.setMaxStreamEvents(events);
            assertThrows(IllegalArgumentException.class, settings::validateStreaming);
        }
    }

    @Test
    void unknownProtocolsProfilesAndUnsupportedDeepSeekPairsAreRejected() {
        var settings = new ModelSettings();
        for (var protocol : new String[] {"unknown", "OPENAI-CHAT", "", null}) {
            settings.setProtocol(protocol);
            assertThrows(IllegalArgumentException.class, settings::validateBudgets);
        }
        settings.setProtocol("openai-chat");
        for (var profile : new String[] {"unknown", "DEEPSEEK-CHAT", "", null}) {
            settings.setProviderProfile(profile);
            assertThrows(IllegalArgumentException.class, settings::validateBudgets);
        }
        settings.setProviderProfile("deepseek-chat");
        assertDoesNotThrow(settings::validateBudgets);
        for (var protocol : new String[] {"openai-responses", "anthropic", "gemini"}) {
            settings.setProtocol(protocol);
            assertThrows(IllegalArgumentException.class, settings::validateBudgets);
        }
        settings.setProtocol("openai-chat");
        var route = new ModelSettings.Route();
        route.setProtocol("gemini");
        route.setProviderProfile("deepseek-chat");
        settings.getRoutes().put("native", route);
        assertThrows(IllegalArgumentException.class, settings::validateBudgets);
    }

    @Test
    void springBindingAndExecutionSelectionPreserveRouteProtocolAndGlobalBudgets() {
        var source =
                new MapConfigurationPropertySource(
                        Map.ofEntries(
                                Map.entry("agent.models.mode", "compatible"),
                                Map.entry("agent.models.protocol", "openai-chat"),
                                Map.entry("agent.models.provider-profile", "deepseek-chat"),
                                Map.entry("agent.models.max-sse-event-bytes", "131072"),
                                Map.entry("agent.models.max-stream-bytes", "16384"),
                                Map.entry("agent.models.max-stream-events", "16"),
                                Map.entry("agent.models.routes.native.protocol", "anthropic"),
                                Map.entry("agent.models.routes.native.provider-profile", "none"),
                                Map.entry("agent.models.routes.native.provider", "label-only"),
                                Map.entry("agent.models.routes.native.enabled", "true")));
        var settings =
                new Binder(source).bind("agent.models", Bindable.of(ModelSettings.class)).get();
        assertDoesNotThrow(
                settings::validateBudgets, "Gateway route metadata need not contain an endpoint");
        assertTrue(settings.routeNames().contains("native"));
        var named =
                new ExecutionSelection.ModelBinding(
                        "binding", 1, "Native", true, "native", "model");
        assertThrows(
                IllegalStateException.class,
                () -> settings.forBinding(named),
                "execution requires the named route endpoint");
        settings.getRoutes().get("native").setBaseUrl("https://provider.example/v1");
        var selected = settings.forBinding(named);
        assertEquals("anthropic", selected.getProtocol());
        assertEquals("none", selected.getProviderProfile());
        assertEquals("label-only", selected.getProvider());
        assertEquals(131072, selected.getMaxSseEventBytes());
        assertEquals(16384, selected.getMaxStreamBytes());
        assertEquals(16, selected.getMaxStreamEvents());
        var fallback =
                settings.forBinding(
                        new ExecutionSelection.ModelBinding(
                                "default-binding", 1, "Default", true, "default", "model"));
        assertEquals("openai-chat", fallback.getProtocol());
        assertEquals("deepseek-chat", fallback.getProviderProfile());
        assertEquals(16384, fallback.getMaxStreamBytes());
        assertEquals(16, fallback.getMaxStreamEvents());
    }
}
