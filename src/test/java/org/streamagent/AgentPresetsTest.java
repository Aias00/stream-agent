package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.fasterxml.jackson.databind.node.ObjectNode;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.admin.*;

import java.util.*;

class AgentPresetsTest {
    @Test
    void presetsAreReadOnlyAndNeverInheritToolsOrProviderOverrides() throws Exception {
        try (var f = new ApiPlatformTest.Fixture("h2")) {
            var tools = mock(AgentToolManagement.class);
            var baseline = ApiPlatformTest.JSON.<ObjectNode>valueToTree(f.agents.get());
            baseline.put("providerBindingId", "private-provider");
            baseline.putObject("processors").put("untrusted", "not inherited");
            when(tools.view(any())).thenReturn(baseline);
            when(tools.catalog())
                    .thenReturn(
                            List.of(
                                    Map.of(
                                            "name",
                                            "clock_now",
                                            "version",
                                            "1",
                                            "executor",
                                            "MODEL",
                                            "available",
                                            true,
                                            "effect",
                                            "READ"),
                                    Map.of(
                                            "name",
                                            "resource_read",
                                            "version",
                                            "1",
                                            "executor",
                                            "MODEL",
                                            "available",
                                            true,
                                            "effect",
                                            "WRITE"),
                                    Map.of(
                                            "name",
                                            "resource_search",
                                            "version",
                                            "1",
                                            "executor",
                                            "MODEL",
                                            "available",
                                            true,
                                            "effect",
                                            "UNKNOWN"),
                                    Map.of(
                                            "name",
                                            "github_review_submit",
                                            "version",
                                            "1",
                                            "executor",
                                            "ADAPTER",
                                            "available",
                                            true,
                                            "effect",
                                            "EXTERNAL")));
            var presets = new AgentPresets(ApiPlatformTest.JSON, f.agents, tools);
            var before = f.agents.list();
            @SuppressWarnings("unchecked")
            var items = (List<ObjectNode>) presets.catalog().get("items");
            assertEquals(10, items.size());
            var ids = new HashSet<String>();
            for (var item : items) {
                var draft = item.path("configuration");
                assertTrue(ids.add(draft.path("id").asText()));
                assertEquals(0, draft.path("revision").asInt());
                assertFalse(draft.has("providerBindingId"));
                assertFalse(draft.has("modelBindingId"));
                assertFalse(draft.has("processors"));
                assertFalse(draft.has("allowedTools"));
                for (var ref : draft.path("tools"))
                    assertEquals("clock_now@1", ref.path("ref").asText());
                assertFalse(draft.path("systemPrompt").asText().isBlank());
            }
            assertEquals(before, f.agents.list());
            assertEquals("private-provider", baseline.path("providerBindingId").asText());
            when(tools.catalog()).thenReturn(List.of());
            @SuppressWarnings("unchecked")
            var unavailable = (List<ObjectNode>) presets.catalog().get("items");
            for (var item : unavailable) {
                assertEquals(0, item.path("configuration").path("tools").size());
                assertTrue(item.path("unavailableTools").size() > 0);
            }
        }
    }
}
