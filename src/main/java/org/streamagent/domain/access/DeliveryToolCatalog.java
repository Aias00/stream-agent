package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.file.*;
import java.util.*;

/** Deployment-installed external tool contracts; requests cannot install or alter tools. */
@Component
public final class DeliveryToolCatalog {
    public record Authorization(
            String resourceField,
            String resourcePrefix,
            String operationField,
            Map<String, String> actions) {
        public Authorization {
            if (resourceField == null
                    || !resourceField.matches("[A-Za-z][A-Za-z0-9_]{0,63}")
                    || resourcePrefix == null
                    || resourcePrefix.length() > 128
                    || !resourcePrefix.matches("[A-Za-z0-9_.:/@-]*")
                    || operationField == null
                    || !operationField.matches("[A-Za-z0-9_]{0,64}")
                    || actions == null
                    || actions.isEmpty()
                    || actions.size() > 16
                    || actions.values().stream()
                            .anyMatch(a -> !a.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")))
                throw new IllegalArgumentException("invalid tool authorization mapping");
            actions = Collections.unmodifiableMap(new TreeMap<>(actions));
        }
    }

    public record Tool(
            String name,
            String version,
            Set<String> operations,
            JsonNode inputSchema,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    Authorization authorization) {
        public Tool(String name, String version, Set<String> operations, JsonNode inputSchema) {
            this(name, version, operations, inputSchema, null);
        }

        public Tool {
            if (name == null
                    || !name.matches("[a-z][a-z0-9_]{0,63}")
                    || version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}")
                    || operations == null
                    || operations.isEmpty()
                    || operations.size() > 16
                    || operations.stream().anyMatch(v -> !v.matches("[A-Za-z0-9_.-]{1,64}")))
                throw new IllegalArgumentException("invalid tool catalog");
            operations = Collections.unmodifiableSet(new TreeSet<>(operations));
            if (authorization != null
                    && (operations.size() > 1 && authorization.operationField().isEmpty()
                            || !authorization.actions().keySet().equals(operations)))
                throw new IllegalArgumentException("operation permission mapping incomplete");
            new BoundedJsonSchema(inputSchema);
            inputSchema = inputSchema.deepCopy();
        }

        @Override
        public JsonNode inputSchema() {
            return inputSchema.deepCopy();
        }
    }

    private record Configuration(List<Tool> tools) {}

    private final Map<String, Tool> installed;
    private final String hash;

    @org.springframework.beans.factory.annotation.Autowired
    public DeliveryToolCatalog(ObjectMapper json, Environment environment) {
        this(json, load(json, environment));
    }

    public DeliveryToolCatalog(ObjectMapper json, List<Tool> tools) {
        if (tools == null || tools.size() > 64)
            throw new IllegalArgumentException("invalid tool catalog");
        var values = new TreeMap<String, Tool>();
        for (var tool : tools)
            if (values.putIfAbsent(tool.name() + "@" + tool.version(), tool) != null)
                throw new IllegalArgumentException("duplicate tool");
        installed = Map.copyOf(values);
        try {
            hash = ApiAccess.hash(json.writeValueAsString(values));
        } catch (Exception invalid) {
            throw new IllegalArgumentException("invalid tool catalog");
        }
    }

    private static List<Tool> load(ObjectMapper json, Environment environment) {
        String file = environment.getProperty("agent.api.delivery-tool-catalog", "");
        if (file.isBlank()) return List.of();
        try (var input = Files.newInputStream(Path.of(file))) {
            byte[] bytes = input.readNBytes(131073);
            if (bytes.length > 131072) throw new IllegalArgumentException("tool catalog too large");
            var mapper =
                    json.copy()
                            .enable(
                                    DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES,
                                    DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
            mapper.getFactory()
                    .enable(
                            com.fasterxml.jackson.core.JsonParser.Feature
                                    .STRICT_DUPLICATE_DETECTION);
            return mapper.readValue(bytes, Configuration.class).tools();
        } catch (Exception invalid) {
            throw new IllegalArgumentException("invalid delivery tool catalog");
        }
    }

    public String hash() {
        return hash;
    }

    public List<Tool> list() {
        return installed.values().stream()
                .sorted(Comparator.comparing(Tool::name).thenComparing(Tool::version))
                .toList();
    }

    public Tool require(String name, String version) {
        var tool = installed.get(name + "@" + version);
        if (tool == null) throw new ApiProblem(403, "DELIVERY_TOOL_UNREGISTERED");
        return tool;
    }
}
