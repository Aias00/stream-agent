package org.streamagent.domain.admin;

import com.fasterxml.jackson.databind.*;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.stereotype.Service;
import org.streamagent.domain.access.DeliveryToolCatalog;
import org.streamagent.domain.tools.ToolCatalog;
import org.streamagent.domain.tools.ToolSettings;

import java.util.*;

/** Public Agent representation: one tools list and one optimistic-lock revision. */
@Service
public final class AgentToolManagement {
    private final ObjectMapper json;
    private final AgentConfiguration agents;
    private final ToolSettings settings;
    private final DeliveryToolCatalog adapters;
    private final ObjectProvider<ToolCatalog> models;

    public AgentToolManagement(
            ObjectMapper json,
            AgentConfiguration agents,
            ToolSettings settings,
            DeliveryToolCatalog adapters,
            ObjectProvider<ToolCatalog> models) {
        this.json = json;
        this.agents = agents;
        this.settings = settings;
        this.adapters = adapters;
        this.models = models;
    }

    public ObjectNode view(AgentConfiguration.Configuration agent) {
        var value = json.<ObjectNode>valueToTree(agent);
        value.remove("allowedTools");
        var refs = value.putArray("tools");
        if (agent.tools() != null)
            agent.tools().stream()
                    .filter(t -> t.enabled())
                    .forEach(t -> refs.addObject().put("ref", t.name() + "@" + t.version()));
        else agent.allowedTools().forEach(name -> refs.addObject().put("ref", name + "@1"));
        return value;
    }

    public AgentConfiguration.Configuration configuration(JsonNode body) {
        if (body == null || !body.isObject())
            throw new IllegalArgumentException("Agent object required");
        var value = (ObjectNode) body.deepCopy();
        if (value.has("permissions"))
            throw new IllegalArgumentException(
                    "resource permissions must be saved through Agent ACL");
        if (value.has("tools")) {
            if (!value.get("tools").isArray() || value.get("tools").size() > 80)
                throw new IllegalArgumentException("invalid tool references");
            var refs = value.get("tools");
            var bindings = json.createArrayNode();
            for (var ref : refs) {
                if (ref.isObject() && !ref.has("ref") && ref.has("name")) {
                    var allowed =
                            Set.of(
                                    "name",
                                    "version",
                                    "enabled",
                                    "operations",
                                    "resources",
                                    "clients");
                    ref.fieldNames()
                            .forEachRemaining(
                                    field -> {
                                        if (!allowed.contains(field))
                                            throw new IllegalArgumentException(
                                                    "unknown legacy tool field");
                                    });
                    try {
                        bindings.add(
                                json.valueToTree(
                                        json.treeToValue(
                                                ref,
                                                org.streamagent.domain.tools.AgentToolBinding
                                                        .class)));
                    } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
                        throw new IllegalArgumentException("invalid legacy tool binding", invalid);
                    }
                    continue;
                }

                if (!ref.isObject() || ref.size() != 1 || !ref.path("ref").isTextual())
                    throw new IllegalArgumentException(
                            "tools accept ref only; permissions belong to Agent ACL");
                String text = ref.path("ref").asText();
                int at = text.lastIndexOf('@');
                if (at < 1) throw new IllegalArgumentException("versioned tool reference required");
                String name = text.substring(0, at), version = text.substring(at + 1);
                var adapter =
                        adapters.list().stream()
                                .filter(t -> t.name().equals(name) && t.version().equals(version))
                                .findFirst();
                org.streamagent.domain.tools.AgentToolBinding binding;
                if (adapter.isPresent())
                    binding =
                            new org.streamagent.domain.tools.AgentToolBinding(
                                    name, version, true, Set.of(), Set.of(), Set.of());
                else if (settings.allowed().contains(name) && "1".equals(version))
                    binding = org.streamagent.domain.tools.AgentToolBinding.model(name);
                else {
                    // Existing unavailable contracts may be retained solely to permit a verified
                    // Agent disable.
                    AgentConfiguration.Configuration existing;
                    try {
                        existing = agents.get(value.path("id").asText());
                    } catch (AgentConfiguration.Missing missing) {
                        throw new IllegalArgumentException("tool is not installed");
                    }
                    binding =
                            existing.tools().stream()
                                    .filter(
                                            t ->
                                                    t.name().equals(name)
                                                            && t.version().equals(version))
                                    .findFirst()
                                    .orElseThrow(
                                            () ->
                                                    new IllegalArgumentException(
                                                            "tool is not installed"));
                }
                bindings.add(json.valueToTree(binding));
            }
            value.set("tools", bindings);
        }
        try {
            return json.treeToValue(value, AgentConfiguration.Configuration.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException invalid) {
            throw new IllegalArgumentException("invalid Agent configuration", invalid);
        }
    }

    public List<ObjectNode> list() {
        return agents.list().stream().map(this::view).toList();
    }

    public ObjectNode get(String id) {
        return view(agents.get(id));
    }

    public List<Map<String, Object>> catalog() {
        var result = new ArrayList<Map<String, Object>>();
        var registry = models.getIfAvailable();
        var definitions = new TreeMap<String, ToolCatalog.Definition>();
        if (registry != null) registry.catalog().forEach(d -> definitions.put(d.name(), d));
        var names = new TreeSet<>(settings.allowed());
        names.addAll(definitions.keySet());
        for (var name : names) {
            var d = definitions.get(name);
            var item = new LinkedHashMap<String, Object>();
            item.put("name", name);
            item.put("version", d == null ? "1" : d.version());
            item.put("executor", "MODEL");
            item.put("operations", List.of("INVOKE"));
            item.put(
                    "available",
                    settings.enabled()
                            && settings.allowed().contains(name)
                            && (d == null || !d.writes() || settings.allowWrites()));
            item.put(
                    "description", d == null ? "Deployment-installed model tool" : d.description());
            item.put("inputSchema", d == null ? null : d.parameters());
            item.put(
                    "authorization",
                    d == null
                            ? Map.of("mode", "WORKER_CONTRACT_REQUIRED")
                            : Map.of(
                                    "requirements",
                                    d.access(),
                                    "mode",
                                    Set.of("knowledge_search", "memory_search").contains(name)
                                            ? "FILTERED_RESULTS"
                                            : d.access().isEmpty()
                                                    ? "BOUND_TOOL_ONLY"
                                                    : "RESOURCE_ACL"));
            item.put("effect", d == null ? "UNKNOWN" : d.writes() ? "WRITE" : "READ");
            result.add(item);
        }
        for (var tool : adapters.list()) {
            if (names.contains(tool.name()))
                throw new IllegalStateException("tool name registered by multiple executors");
            result.add(
                    Map.of(
                            "name",
                            tool.name(),
                            "version",
                            tool.version(),
                            "executor",
                            "ADAPTER",
                            "operations",
                            tool.operations(),
                            "available",
                            tool.authorization() != null,
                            "effect",
                            "EXTERNAL",
                            "inputSchema",
                            tool.inputSchema(),
                            "authorization",
                            tool.authorization() == null ? Map.of() : tool.authorization()));
        }
        return List.copyOf(result);
    }
}
