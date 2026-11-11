package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.charset.StandardCharsets;
import java.util.*;

/**
 * A bounded, immutable plan. Nodes select published capabilities; model output never changes the
 * graph.
 */
public record WorkflowPlan(
        List<Node> nodes,
        String resultNode,
        int maxParallel,
        long maxTokens,
        int deadlineSeconds,
        JsonNode businessReference,
        @com.fasterxml.jackson.annotation.JsonInclude(
                        com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                WorkflowBatch.Policy batch) {
    public WorkflowPlan(
            List<Node> nodes,
            String resultNode,
            int maxParallel,
            long maxTokens,
            int deadlineSeconds,
            JsonNode businessReference) {
        this(nodes, resultNode, maxParallel, maxTokens, deadlineSeconds, businessReference, null);
    }

    private static final JsonNodeFactory JSON = JsonNodeFactory.instance;
    private static final Set<String> PLAN_FIELDS =
            Set.of(
                    "nodes",
                    "result_node",
                    "max_parallel",
                    "max_tokens",
                    "deadline_seconds",
                    "business_reference");
    private static final Set<String> NODE_FIELDS =
            Set.of("id", "capability_id", "capability_version", "input", "depends_on", "bindings");
    private static final Set<String> BINDING_FIELDS =
            Set.of("input_key", "from_node", "result_pointer");

    public record Binding(String inputKey, String fromNode, String resultPointer) {
        public Binding {
            if (inputKey == null || !inputKey.matches("[A-Za-z0-9_.-]{1,64}")) throw invalid();
            requireNodeId(fromNode);
            resultPointer = resultPointer == null ? "" : resultPointer;
            if (resultPointer.length() > 256
                    || !resultPointer.isEmpty() && !resultPointer.startsWith("/")) throw invalid();
            // RFC 6901 local pointer, not a URI fragment. Jackson also accepts invalid '~'
            // escapes, so check those explicitly before later JsonNode.at resolution.
            for (int i = 0; i < resultPointer.length(); i++)
                if (resultPointer.charAt(i) == '~') {
                    if (++i >= resultPointer.length()
                            || resultPointer.charAt(i) != '0' && resultPointer.charAt(i) != '1')
                        throw invalid();
                }
        }
    }

    public enum Operator {
        EQ,
        NE,
        EXISTS,
        NOT_EXISTS,
        GT,
        GTE,
        LT,
        LTE
    }

    public record Condition(String inputPointer, Operator operator, JsonNode value) {
        public Condition {
            inputPointer = new Binding("value", "source", inputPointer).resultPointer();
            if (operator == null) throw invalid();
            if (operator == Operator.EXISTS || operator == Operator.NOT_EXISTS) {
                if (value != null && !value.isNull()) throw invalid();
                value = null;
            } else {
                if (value == null) value = JSON.nullNode();
                if (!value.isValueNode()
                        || value.isBinary()
                        || value.isPojo()
                        || value.isMissingNode()
                        || bytes(value) > 4096) throw invalid();
                requireJson(value, 0, 24);
                if (Set.of(Operator.GT, Operator.GTE, Operator.LT, Operator.LTE).contains(operator)
                        && !value.isNumber()) throw invalid();
                value = value.deepCopy();
            }
        }

        @Override
        public JsonNode value() {
            return value == null ? null : value.deepCopy();
        }

        public boolean test(JsonNode input) {
            var actual = input.at(inputPointer);
            if (operator == Operator.EXISTS) return !actual.isMissingNode();
            if (operator == Operator.NOT_EXISTS) return actual.isMissingNode();
            if (actual.isMissingNode()) return false;
            boolean equal =
                    actual.isNumber() && value.isNumber()
                            ? actual.decimalValue().compareTo(value.decimalValue()) == 0
                            : actual.equals(value);
            if (operator == Operator.EQ) return equal;
            if (operator == Operator.NE) return !equal;
            if (!actual.isNumber()) return false;
            int order = actual.decimalValue().compareTo(value.decimalValue());
            return switch (operator) {
                case GT -> order > 0;
                case GTE -> order >= 0;
                case LT -> order < 0;
                case LTE -> order <= 0;
                default -> throw invalid();
            };
        }
    }

    public record HumanInput(String title, JsonNode responseSchema, int timeoutSeconds) {
        public HumanInput {
            if (title == null
                    || title.isBlank()
                    || title.length() > 256
                    || timeoutSeconds < 1
                    || timeoutSeconds > 86400) throw invalid();
            try {
                new BoundedJsonSchema(responseSchema);
            } catch (IllegalArgumentException failure) {
                throw invalid();
            }
            requireJson(responseSchema, 0, 24);
            responseSchema = responseSchema.deepCopy();
        }

        @Override
        public JsonNode responseSchema() {
            return responseSchema.deepCopy();
        }
    }

    public record Node(
            String id,
            String capabilityId,
            String capabilityVersion,
            JsonNode input,
            List<String> dependsOn,
            List<Binding> bindings,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    ExecutionDefinitions.CapabilityRef subflow,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    Condition when,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    JsonNode skippedResult,
            @com.fasterxml.jackson.annotation.JsonInclude(
                            com.fasterxml.jackson.annotation.JsonInclude.Include.NON_NULL)
                    HumanInput humanInput) {
        public Node(
                String id,
                String capabilityId,
                String capabilityVersion,
                JsonNode input,
                List<String> dependsOn,
                List<Binding> bindings) {
            this(id, capabilityId, capabilityVersion, input, dependsOn, bindings, null, null, null);
        }

        public Node(
                String id,
                String capabilityId,
                String capabilityVersion,
                JsonNode input,
                List<String> dependsOn,
                List<Binding> bindings,
                ExecutionDefinitions.CapabilityRef subflow,
                Condition when,
                JsonNode skippedResult) {
            this(
                    id,
                    capabilityId,
                    capabilityVersion,
                    input,
                    dependsOn,
                    bindings,
                    subflow,
                    when,
                    skippedResult,
                    null);
        }

        public Node {
            requireNodeId(id);
            if (skippedResult != null && skippedResult.isNull()) skippedResult = null;
            if (humanInput != null) {
                if (capabilityId != null
                        || capabilityVersion != null
                        || subflow != null
                        || when != null
                        || skippedResult != null) throw invalid();
            } else if (subflow == null) {
                if (capabilityId == null
                        || !capabilityId.matches("[A-Za-z0-9_.-]{1,100}")
                        || capabilityVersion == null
                        || !capabilityVersion.matches("[A-Za-z0-9_.-]{1,32}")) throw invalid();
            } else if (capabilityId != null || capabilityVersion != null || when != null)
                throw invalid();
            if ((when == null) != (skippedResult == null)) throw invalid();
            if (skippedResult != null) {
                requireObject(skippedResult);
                requireJson(skippedResult, 0, 24);
                if (bytes(skippedResult) > 65536) throw invalid();
                skippedResult = skippedResult.deepCopy();
            }
            requireObject(input);
            requireJson(input, 0, 24);
            if (input.toString().length() > 4000 || bytes(input) > 16000) throw invalid();
            input = input.deepCopy();
            dependsOn = dependsOn == null ? List.of() : new ArrayList<>(dependsOn);
            if (dependsOn.size() > 8) throw invalid();
            var dependencies = new HashSet<String>();
            for (String dependency : dependsOn) {
                requireNodeId(dependency);
                if (id.equals(dependency) || !dependencies.add(dependency)) throw invalid();
            }
            dependsOn = List.copyOf(dependsOn);
            bindings = bindings == null ? List.of() : new ArrayList<>(bindings);
            if (bindings.size() > 16) throw invalid();
            var targets = new HashSet<String>();
            for (var binding : bindings)
                if (binding == null
                        || binding.fromNode().equals(id)
                        || input.has(binding.inputKey())
                        || !targets.add(binding.inputKey())) throw invalid();
            bindings = List.copyOf(bindings);
        }

        @Override
        public JsonNode input() {
            return input.deepCopy();
        }

        @Override
        public JsonNode skippedResult() {
            return skippedResult == null ? null : skippedResult.deepCopy();
        }

        public boolean shouldRun(JsonNode assembledInput) {
            return when == null || when.test(assembledInput);
        }
    }

    public WorkflowPlan {
        if (nodes == null
                || nodes.isEmpty()
                || nodes.size() > (batch == null ? 8 : WorkflowBatch.MAX_NODES)
                || maxParallel < 1
                || maxParallel > 4
                || maxTokens < 1
                || maxTokens > (batch == null ? 10000000L : 1000000000L)
                || deadlineSeconds < 1
                || deadlineSeconds > (batch == null ? 300 : WorkflowBatch.MAX_SECONDS))
            throw invalid();
        requireNodeId(resultNode);
        var indexed = new HashMap<String, Node>();
        for (var node : nodes)
            if (node == null || indexed.putIfAbsent(node.id(), node) != null) throw invalid();
        nodes = List.copyOf(nodes);
        if (!indexed.containsKey(resultNode)) throw invalid();
        for (var node : nodes)
            for (String dependency : dependenciesOf(node))
                if (!indexed.containsKey(dependency)) throw invalid();
        var visited = new HashSet<String>();
        var visiting = new HashSet<String>();
        visit(resultNode, indexed, visiting, visited);
        // A result must depend (transitively) on every declared node. Unused work
        // cannot silently consume authority or budget outside the result graph.
        if (visited.size() != nodes.size()) throw invalid();
        if (businessReference == null) businessReference = JSON.objectNode();
        requireObject(businessReference);
        if (businessReference.size() > 8) throw invalid();
        for (var fields = businessReference.fields(); fields.hasNext(); ) {
            var entry = fields.next();
            if (!entry.getKey().matches("[A-Za-z0-9_.-]{1,64}")
                    || !entry.getValue().isTextual()
                    || entry.getValue().textValue().length() > 256) throw invalid();
        }
        if (bytes(businessReference) > 1024) throw invalid();
        businessReference = businessReference.deepCopy();
        if (batch != null
                && (!indexed.keySet().containsAll(batch.contexts().keySet())
                        || !indexed.keySet().containsAll(batch.reducers()))) throw invalid();
        var bounded =
                canonicalPlan(
                        nodes,
                        resultNode,
                        maxParallel,
                        maxTokens,
                        deadlineSeconds,
                        businessReference);
        if (batch != null) bounded.set("batch", new ObjectMapper().valueToTree(batch));
        if (bytes(bounded) > (batch == null ? 65536 : 1024 * 1024)) throw invalid();
    }

    @Override
    public JsonNode businessReference() {
        return businessReference.deepCopy();
    }

    public static WorkflowPlan parse(JsonNode body) {
        requireObject(body);
        requireJson(body, 0, 32);
        if (bytes(body) > 65536) throw invalid();
        fields(body, PLAN_FIELDS);
        var rawNodes = body.get("nodes");
        if (rawNodes == null || !rawNodes.isArray() || rawNodes.isEmpty() || rawNodes.size() > 8)
            throw invalid();
        var nodes = new ArrayList<Node>();
        for (var raw : rawNodes) {
            requireObject(raw);
            fields(raw, NODE_FIELDS);
            var dependencies = new ArrayList<String>();
            if (raw.has("depends_on")) {
                var values = raw.get("depends_on");
                if (!values.isArray() || values.size() > 8) throw invalid();
                for (var value : values) {
                    if (!value.isTextual()) throw invalid();
                    dependencies.add(value.textValue());
                }
            }
            var bindings = new ArrayList<Binding>();
            if (raw.has("bindings")) {
                var values = raw.get("bindings");
                if (!values.isArray() || values.size() > 16) throw invalid();
                for (var value : values) {
                    requireObject(value);
                    fields(value, BINDING_FIELDS);
                    bindings.add(
                            new Binding(
                                    text(value, "input_key"),
                                    text(value, "from_node"),
                                    value.has("result_pointer")
                                            ? text(value, "result_pointer")
                                            : ""));
                }
            }
            nodes.add(
                    new Node(
                            text(raw, "id"),
                            text(raw, "capability_id"),
                            text(raw, "capability_version"),
                            raw.get("input"),
                            dependencies,
                            bindings));
        }
        return new WorkflowPlan(
                nodes,
                text(body, "result_node"),
                integer(body, "max_parallel", 2, 1, 4),
                integer(body, "max_tokens", null, 1, 10000000),
                integer(body, "deadline_seconds", 120, 1, 300),
                body.has("business_reference")
                        ? object(body, "business_reference")
                        : JSON.objectNode());
    }

    public Set<String> dependencies(Node node) {
        if (node == null) throw invalid();
        return dependenciesOf(node);
    }

    public boolean extended() {
        return nodes.stream()
                .anyMatch(
                        node ->
                                node.subflow() != null
                                        || node.when() != null
                                        || node.humanInput() != null);
    }

    public String fingerprint(ObjectMapper mapper) {
        Objects.requireNonNull(mapper, "mapper");
        // JsonNode serialization is independent of caller mapper ordering/modules.
        var value =
                canonicalPlan(
                        nodes,
                        resultNode,
                        maxParallel,
                        maxTokens,
                        deadlineSeconds,
                        businessReference);
        if (batch != null) value.set("batch", canonical(mapper.valueToTree(batch)));
        return ApiAccess.hash(value.toString());
    }

    private static Set<String> dependenciesOf(Node node) {
        var result = new TreeSet<>(node.dependsOn());
        for (var binding : node.bindings()) result.add(binding.fromNode());
        return Collections.unmodifiableSet(result);
    }

    private static void visit(
            String id, Map<String, Node> nodes, Set<String> visiting, Set<String> visited) {
        if (visited.contains(id)) return;
        if (!visiting.add(id)) throw invalid();
        for (String dependency : dependenciesOf(nodes.get(id)))
            visit(dependency, nodes, visiting, visited);
        visiting.remove(id);
        visited.add(id);
    }

    private static ObjectNode canonicalPlan(
            List<Node> nodes,
            String result,
            int parallel,
            long tokens,
            int deadline,
            JsonNode reference) {
        var plan = JSON.objectNode();
        plan.set("business_reference", canonical(reference));
        plan.put("deadline_seconds", deadline);
        plan.put("max_parallel", parallel);
        plan.put("max_tokens", tokens);
        var values = plan.putArray("nodes");
        for (var node : nodes.stream().sorted(Comparator.comparing(Node::id)).toList()) {
            var value = JSON.objectNode();
            var bindings = value.putArray("bindings");
            for (var binding :
                    node.bindings().stream()
                            .sorted(Comparator.comparing(Binding::inputKey))
                            .toList()) {
                var field = JSON.objectNode();
                field.put("from_node", binding.fromNode());
                field.put("input_key", binding.inputKey());
                field.put("result_pointer", binding.resultPointer());
                bindings.add(field);
            }
            value.put("capability_id", node.capabilityId());
            value.put("capability_version", node.capabilityVersion());
            var dependencies = value.putArray("depends_on");
            dependenciesOf(node).forEach(dependencies::add);
            value.put("id", node.id());
            value.set("input", canonical(node.input()));
            values.add(value);
            if (node.subflow() != null)
                value.set(
                        "subflow",
                        JSON.objectNode()
                                .put("id", node.subflow().id())
                                .put("version", node.subflow().version()));
            if (node.humanInput() != null) {
                var human =
                        JSON.objectNode()
                                .put("title", node.humanInput().title())
                                .put("timeout_seconds", node.humanInput().timeoutSeconds());
                human.set("response_schema", canonical(node.humanInput().responseSchema()));
                value.set("human_input", human);
            }
            if (node.when() != null) {
                var condition =
                        JSON.objectNode()
                                .put("input_pointer", node.when().inputPointer())
                                .put("operator", node.when().operator().name());
                condition.set(
                        "value",
                        node.when().value() == null
                                ? JSON.nullNode()
                                : canonical(node.when().value()));
                value.set("when", condition);
                value.set("skipped_result", canonical(node.skippedResult()));
            }
        }
        plan.put("result_node", result);
        return plan;
    }

    private static JsonNode canonical(JsonNode value) {
        if (value.isObject()) {
            var result = JSON.objectNode();
            var names = new TreeSet<String>();
            value.fieldNames().forEachRemaining(names::add);
            for (String name : names) result.set(name, canonical(value.get(name)));
            return result;
        }
        if (value.isArray()) {
            var result = JSON.arrayNode();
            value.forEach(child -> result.add(canonical(child)));
            return result;
        }
        return value.deepCopy();
    }

    private static void fields(JsonNode node, Set<String> allowed) {
        node.fieldNames()
                .forEachRemaining(
                        name -> {
                            if (!allowed.contains(name)) throw invalid();
                        });
    }

    private static JsonNode object(JsonNode body, String field) {
        var value = body.get(field);
        requireObject(value);
        return value;
    }

    private static void requireObject(JsonNode value) {
        if (value == null || !value.isObject()) throw invalid();
    }

    private static String text(JsonNode body, String field) {
        var value = body.get(field);
        if (value == null || !value.isTextual()) throw invalid();
        return value.textValue();
    }

    private static int integer(
            JsonNode body, String field, Integer fallback, int minimum, int maximum) {
        if (!body.has(field)) {
            if (fallback == null) throw invalid();
            return fallback;
        }
        var value = body.get(field);
        if (!value.isIntegralNumber()
                || !value.canConvertToInt()
                || value.intValue() < minimum
                || value.intValue() > maximum) throw invalid();
        return value.intValue();
    }

    static void requireNodeId(String id) {
        if (id == null || !id.matches("[a-z][a-z0-9_-]{0,31}")) throw invalid();
    }

    private static int bytes(JsonNode node) {
        return node.toString().getBytes(StandardCharsets.UTF_8).length;
    }

    private static void requireJson(JsonNode node, int depth, int maximumDepth) {
        if (depth > maximumDepth
                || node.isMissingNode()
                || node.isPojo()
                || node.isBinary()
                || node.isFloatingPointNumber() && !Double.isFinite(node.doubleValue()))
            throw invalid();
        for (var child : node) requireJson(child, depth + 1, maximumDepth);
    }

    private static ApiProblem invalid() {
        return new ApiProblem(400, "INVALID_WORKFLOW");
    }
}
