package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;

import org.streamagent.domain.tools.SandboxPolicy;
import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.util.*;

/**
 * Published tool contracts. A declaration does not replace Worker-side registry or live
 * authorization checks.
 */
public record AgentTaskPolicy(List<ToolContract> tools) {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> CONTEXT_TOOLS =
            Set.of("knowledge_search", "memory_search", "memory_put");

    public AgentTaskPolicy {
        if (tools == null
                || tools.isEmpty()
                || tools.size() > 16
                || tools.stream().anyMatch(Objects::isNull))
            throw new IllegalArgumentException("agent task policy requires 1 to 16 tools");
        var names = new HashSet<String>();
        for (var tool : tools)
            if (!names.add(tool.name()) || CONTEXT_TOOLS.contains(tool.name()))
                throw new IllegalArgumentException("duplicate or context-dependent agent tool");
        tools = tools.stream().sorted(Comparator.comparing(ToolContract::name)).toList();
        if (tools.stream()
                        .mapToInt(
                                tool ->
                                        tool.inputSchema().toString().length()
                                                + tool.resultSchema().toString().length())
                        .sum()
                > 32000) throw new IllegalArgumentException("agent tool contract budget exceeded");
    }

    public record ToolContract(
            String name,
            String version,
            JsonNode inputSchema,
            JsonNode resultSchema,
            String contractHash,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    SandboxPolicy sandboxPolicy) {
        public ToolContract(
                String name, String version, JsonNode inputSchema, JsonNode resultSchema) {
            this(name, version, inputSchema, resultSchema, null, null);
        }

        public ToolContract(
                String name,
                String version,
                JsonNode inputSchema,
                JsonNode resultSchema,
                String contractHash) {
            this(name, version, inputSchema, resultSchema, contractHash, null);
        }

        public ToolContract {
            if (name == null
                    || !name.matches("[A-Za-z0-9_-]{1,64}")
                    || version == null
                    || !version.matches("[A-Za-z0-9_.-]{1,32}"))
                throw new IllegalArgumentException("invalid agent tool identity");
            if (sandboxPolicy != null && (!"sandbox_execute".equals(name) || !"1".equals(version))
                    || sandboxPolicy == null && name.startsWith("sandbox_"))
                throw new IllegalArgumentException(
                        "sandbox tool requires its isolated execution contract");
            new BoundedJsonSchema(inputSchema);
            if (resultSchema == null
                    || !resultSchema.isObject()
                    || resultSchema.toString().length() > 15000)
                throw new IllegalArgumentException("bounded tool result schema required");
            // Tool results may be arrays/scalars. Validate their schema through an
            // object wrapper using the same bounded, local-only meta validator.
            var wrapper = JSON.createObjectNode().put("type", "object");
            wrapper.set("properties", JSON.createObjectNode().set("value", resultSchema));
            new BoundedJsonSchema(wrapper);
            inputSchema = inputSchema.deepCopy();
            resultSchema = resultSchema.deepCopy();
            if (sandboxPolicy != null
                    && (!SandboxPolicy.inputSchema().equals(inputSchema)
                            || !SandboxPolicy.resultSchema(sandboxPolicy.maxOutputBytes())
                                    .equals(resultSchema)))
                throw new IllegalArgumentException(
                        "sandbox tool schemas must match its execution policy");
            String calculated =
                    AgentTaskPolicy.contractHash(
                            name, version, inputSchema, resultSchema, sandboxPolicy);
            if (contractHash != null && !contractHash.equals(calculated))
                throw new IllegalArgumentException("agent tool contract hash mismatch");
            contractHash = calculated;
        }

        @Override
        public JsonNode inputSchema() {
            return inputSchema.deepCopy();
        }

        @Override
        public JsonNode resultSchema() {
            return resultSchema.deepCopy();
        }
    }

    public List<String> toolNames() {
        return tools.stream().map(ToolContract::name).toList();
    }

    public Set<String> features() {
        var supported = new HashSet<String>();
        supported.add("tool_progress");
        for (var tool : tools)
            supported.add(tool.sandboxPolicy() == null ? "read_only_tools" : "sandbox_execution");
        return Set.copyOf(supported);
    }

    public String fingerprint() {
        return ApiAccess.hash(canonical(JSON.valueToTree(this)).toString());
    }

    /**
     * Shared by publication and actual Worker registrations; object key order is irrelevant, array
     * order is preserved.
     */
    public static String contractHash(
            String name, String version, JsonNode inputSchema, JsonNode resultSchema) {
        return contractHash(name, version, inputSchema, resultSchema, null);
    }

    public static String contractHash(
            String name,
            String version,
            JsonNode inputSchema,
            JsonNode resultSchema,
            SandboxPolicy sandboxPolicy) {
        var value =
                JSON.createObjectNode()
                        .put("name", name)
                        .put("version", version)
                        .put("effect", sandboxPolicy == null ? "READ_ONLY" : "SANDBOX");
        value.set("input_schema", inputSchema);
        value.set("result_schema", resultSchema);
        if (sandboxPolicy != null) {
            value.set("sandbox_policy", JSON.valueToTree(sandboxPolicy));
            value.set("isolation", SandboxPolicy.isolation());
        }
        return ApiAccess.hash(canonical(value).toString());
    }

    private static JsonNode canonical(JsonNode value) {
        if (value == null) throw new IllegalArgumentException("missing tool contract value");
        if (value.isObject()) {
            var result = JSON.createObjectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) result.set(name, canonical(value.get(name)));
            return result;
        }
        if (value.isArray()) {
            var result = JSON.createArrayNode();
            for (var child : value) result.add(canonical(child));
            return result;
        }
        return value;
    }
}
