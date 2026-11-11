package org.streamagent.domain.admin;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.stereotype.Service;
import org.streamagent.bootstrap.deployment.EnabledRole;

import java.util.*;

/** Read-only role templates. Creating an Agent still uses the existing audited admin API. */
@Service
@EnabledRole("gateway")
public final class AgentPresets {
    private final ObjectMapper json;
    private final AgentConfiguration agents;
    private final AgentToolManagement tools;
    private final JsonNode catalog;

    public AgentPresets(ObjectMapper json, AgentConfiguration agents, AgentToolManagement tools)
            throws java.io.IOException {
        this.json = json;
        this.agents = agents;
        this.tools = tools;
        try (var input = AgentPresets.class.getResourceAsStream("/agent-presets/catalog.json")) {
            if (input == null) throw new IllegalStateException("agent preset catalog missing");
            catalog = json.readTree(input);
        }
        var ids = new HashSet<String>();
        for (var preset : catalog.path("items"))
            if (!ids.add(preset.path("id").asText())
                    || preset.path("systemPrompt").asText().isBlank())
                throw new IllegalStateException("invalid agent preset catalog");
    }

    public Map<String, Object> catalog() {
        var available = new HashMap<String, String>();
        for (var tool : tools.catalog())
            if (Boolean.TRUE.equals(tool.get("available"))
                    && "MODEL".equals(tool.get("executor"))
                    && "READ".equals(tool.get("effect")))
                available.put((String) tool.get("name"), (String) tool.get("version"));
        var baseline = tools.view(agents.get());
        var items = new ArrayList<ObjectNode>();
        for (var preset : catalog.path("items")) {
            var item = (ObjectNode) preset.deepCopy();
            var draft = baseline.deepCopy();
            draft.put("id", preset.path("id").asText())
                    .put("name", preset.path("name").asText())
                    .put("systemPrompt", preset.path("systemPrompt").asText())
                    .put("revision", 0)
                    .put("updatedAt", 0)
                    .put("enabled", true);
            draft.remove(
                    List.of("processors", "modelBindingId", "providerBindingId", "allowedTools"));
            var refs = draft.putArray("tools");
            var missing = item.putArray("unavailableTools");
            for (var name : preset.path("recommendedTools")) {
                String tool = name.asText();
                if (available.containsKey(tool))
                    refs.addObject().put("ref", tool + "@" + available.get(tool));
                else missing.add(tool);
            }
            item.set("configuration", draft);
            item.put(
                    "capabilityNote",
                    "仅绑定已安装且确认只读的工具；未授予 Shell、文件写入或外部交付权限。建议技能不是已安装能力，模型默认继承部署配置。");
            items.add(item);
        }
        return Map.of(
                "version",
                catalog.path("version").asInt(),
                "source",
                catalog.path("source").asText(),
                "items",
                List.copyOf(items));
    }
}
