package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.fasterxml.jackson.databind.node.ObjectNode;

import org.streamagent.infrastructure.validation.BoundedJsonSchema;

import java.nio.charset.StandardCharsets;
import java.util.*;
import java.util.function.Function;

/**
 * Bounded static expansion. Input contexts are pure JSON transformations, never executable tasks.
 */
public record CompiledWorkflow(
        WorkflowPlan flatPlan,
        List<InputContext> contexts,
        List<LeafInput> leafInputBindings,
        List<FrozenSubflow> frozenSubflows) {
    private static final String ROOT = "root";

    public record Parameter(String inputKey, String inputPointer) {
        public Parameter {
            var checked = new ExecutionDefinitions.InputBinding("node", inputKey, inputPointer);
            inputPointer = checked.inputPointer();
        }
    }

    public record InputContext(
            String id,
            String parentContext,
            JsonNode input,
            List<WorkflowPlan.Binding> bindings,
            List<Parameter> parameters,
            JsonNode schema) {
        public InputContext {
            if (id == null
                    || parentContext == null
                    || input == null
                    || !input.isObject()
                    || bindings == null
                    || parameters == null
                    || bindings.size() + parameters.size() > 16) throw invalid();
            input = input.deepCopy();
            bindings = List.copyOf(bindings);
            parameters = List.copyOf(parameters);
            // Optional JsonNode fields deserialize explicit JSON null as NullNode. Keep the
            // same Java value and serialized bytes used when this immutable snapshot was hashed.
            if (schema != null && schema.isNull()) schema = null;
            if (schema != null) {
                new BoundedJsonSchema(schema);
                schema = schema.deepCopy();
            }
        }

        @Override
        public JsonNode input() {
            return input.deepCopy();
        }

        @Override
        public JsonNode schema() {
            return schema == null ? null : schema.deepCopy();
        }
    }

    public record LeafInput(
            String nodeId, String sourcePath, InputContext input, boolean wholeContext) {
        public LeafInput {
            if (nodeId == null || sourcePath == null || sourcePath.length() > 512 || input == null)
                throw invalid();
        }
    }

    public record FrozenSubflow(
            ExecutionDefinitions.CapabilityRef ref, ExecutionDefinitions.Definition definition) {
        public FrozenSubflow {
            if (ref == null
                    || definition == null
                    || !ref.id().equals(definition.publication().id())
                    || !ref.version().equals(definition.publication().version())
                    || definition.publication().mode() == ExecutionDefinitions.Mode.MULTI_AGENT)
                throw invalid();
        }
    }

    public CompiledWorkflow {
        if (flatPlan == null
                || contexts == null
                || leafInputBindings == null
                || frozenSubflows == null
                || contexts.size() > 24
                || frozenSubflows.size() > 24
                || leafInputBindings.size() != flatPlan.nodes().size()
                || flatPlan.nodes().stream().anyMatch(node -> node.subflow() != null))
            throw invalid();
        contexts = List.copyOf(contexts);
        leafInputBindings = List.copyOf(leafInputBindings);
        frozenSubflows = List.copyOf(frozenSubflows);
        var ids = new HashSet<String>();
        ids.add(ROOT);
        for (var context : contexts)
            if (!ids.contains(context.parentContext()) || !ids.add(context.id())) throw invalid();
        var leaves = new HashSet<String>();
        for (var leaf : leafInputBindings)
            if (!ids.contains(leaf.input().parentContext()) || !leaves.add(leaf.nodeId()))
                throw invalid();
        if (!leaves.equals(
                new HashSet<>(flatPlan.nodes().stream().map(WorkflowPlan.Node::id).toList())))
            throw invalid();
        var refs = new HashSet<ExecutionDefinitions.CapabilityRef>();
        for (var frozen : frozenSubflows) if (!refs.add(frozen.ref())) throw invalid();
    }

    public String sourcePath(String nodeId) {
        return leaf(nodeId).sourcePath();
    }

    private LeafInput leaf(String id) {
        return leafInputBindings.stream()
                .filter(value -> value.nodeId().equals(id))
                .findFirst()
                .orElseThrow(CompiledWorkflow::invalid);
    }

    /** Preflight every input that needs neither a caller value nor an upstream result. */
    public void validateStaticInputs(Map<String, JsonNode> leafSchemas) {
        var known = new HashMap<String, JsonNode>();
        for (var frame : contexts) {
            var value = staticInput(frame, known);
            if (value != null) known.put(frame.id(), value);
        }
        for (var leaf : leafInputBindings) {
            var value =
                    leaf.wholeContext()
                            ? known.get(leaf.input().parentContext())
                            : staticInput(leaf.input(), known);
            // Human requests use only the shared bounded object contract; TASK leaves
            // still require their precise frozen input schema during static preflight.
            if (flatPlan.nodes().stream()
                    .anyMatch(node -> node.id().equals(leaf.nodeId()) && node.humanInput() != null))
                continue;
            if (value != null)
                try {
                    new BoundedJsonSchema(Objects.requireNonNull(leafSchemas.get(leaf.nodeId())))
                            .parse(value.toString(), 16000);
                } catch (IllegalArgumentException invalid) {
                    throw new ApiProblem(422, "INPUT_SCHEMA_INVALID");
                }
        }
    }

    private static JsonNode staticInput(InputContext frame, Map<String, JsonNode> known) {
        if (!frame.bindings().isEmpty()
                || !frame.parameters().isEmpty() && !known.containsKey(frame.parentContext()))
            return null;
        // A literal leaf does not consume its surrounding dynamic input context.
        return assemble(
                frame,
                known.getOrDefault(frame.parentContext(), JsonNodeFactory.instance.objectNode()),
                Map.of());
    }

    public JsonNode resolveInput(String nodeId, JsonNode rootInput, Map<String, JsonNode> outputs) {
        var leaf = leaf(nodeId);
        var values = new HashMap<String, JsonNode>();
        values.put(ROOT, checked(rootInput));
        var frames = new HashMap<String, InputContext>();
        for (var frame : contexts) frames.put(frame.id(), frame);
        var parent = context(leaf.input().parentContext(), frames, values, outputs, 0);
        return leaf.wholeContext() ? checked(parent) : assemble(leaf.input(), parent, outputs);
    }

    private static JsonNode context(
            String id,
            Map<String, InputContext> frames,
            Map<String, JsonNode> values,
            Map<String, JsonNode> outputs,
            int depth) {
        if (values.containsKey(id)) return values.get(id);
        if (depth > 3) throw invalid();
        var frame = frames.get(id);
        if (frame == null) throw invalid();
        var value =
                assemble(
                        frame,
                        context(frame.parentContext(), frames, values, outputs, depth + 1),
                        outputs);
        values.put(id, value);
        return value;
    }

    private static JsonNode assemble(
            InputContext frame, JsonNode parent, Map<String, JsonNode> outputs) {
        var value = (ObjectNode) frame.input();
        for (var parameter : frame.parameters())
            put(value, parameter.inputKey(), parent.at(parameter.inputPointer()));
        for (var binding : frame.bindings()) {
            var source = outputs.get(binding.fromNode());
            if (source == null) throw new ApiProblem(422, "WORKFLOW_BINDING_NOT_FOUND");
            put(value, binding.inputKey(), source.at(binding.resultPointer()));
        }
        var checked = checked(value);
        if (frame.schema() != null)
            try {
                new BoundedJsonSchema(frame.schema()).parse(checked.toString(), 16000);
            } catch (IllegalArgumentException invalid) {
                throw new ApiProblem(422, "SUBFLOW_INPUT_SCHEMA_INVALID");
            }
        return checked;
    }

    private static void put(ObjectNode value, String key, JsonNode selected) {
        if (selected.isMissingNode()) throw new ApiProblem(422, "WORKFLOW_BINDING_NOT_FOUND");
        if (value.has(key)) throw invalid();
        value.set(key, selected.deepCopy());
    }

    private static JsonNode checked(JsonNode value) {
        if (value == null
                || !value.isObject()
                || value.toString().length() > 4000
                || value.toString().getBytes(StandardCharsets.UTF_8).length > 16000)
            throw new ApiProblem(422, "WORKFLOW_INPUT_TOO_LARGE");
        return value.deepCopy();
    }

    static CompiledWorkflow compile(
            ExecutionDefinitions.Publication publication,
            Function<ExecutionDefinitions.CapabilityRef, ExecutionDefinitions.Definition> resolve) {
        return new Compiler(publication, resolve).compile();
    }

    private record PendingInput(
            String id,
            String parent,
            JsonNode input,
            List<PendingBinding> bindings,
            List<Parameter> parameters,
            JsonNode schema) {}

    private record PendingBinding(String inputKey, String sourcePath, String pointer) {}

    private record PendingLeaf(
            String path,
            WorkflowPlan.Node node,
            PendingInput input,
            boolean wholeContext,
            Set<String> dependencies) {}

    private static final class Compiler {
        final ExecutionDefinitions.Publication root;
        final Function<ExecutionDefinitions.CapabilityRef, ExecutionDefinitions.Definition> resolve;
        final List<PendingInput> contexts = new ArrayList<>();
        final List<PendingLeaf> leaves = new ArrayList<>();
        final Map<String, String> aliases = new HashMap<>();
        final Map<ExecutionDefinitions.CapabilityRef, ExecutionDefinitions.Definition> frozen =
                new LinkedHashMap<>();
        final Set<String> stack = new HashSet<>();

        Compiler(
                ExecutionDefinitions.Publication root,
                Function<ExecutionDefinitions.CapabilityRef, ExecutionDefinitions.Definition>
                        resolve) {
            this.root = root;
            this.resolve = resolve;
        }

        CompiledWorkflow compile() {
            String result = expand(root, "", ROOT, Set.of(), 0);
            var flat = new ArrayList<WorkflowPlan.Node>();
            var inputs = new ArrayList<LeafInput>();
            var used = new HashSet<String>();
            for (var leaf : leaves) {
                String id = id(leaf.path());
                if (!used.add(id)) throw invalid();
                var dependencies = new TreeSet<String>();
                for (String path : leaf.dependencies()) dependencies.add(id(resultPath(path)));
                var node = leaf.node();
                flat.add(
                        new WorkflowPlan.Node(
                                id,
                                node.capabilityId(),
                                node.capabilityVersion(),
                                node.input(),
                                List.copyOf(dependencies),
                                List.of(),
                                null,
                                node.when(),
                                node.skippedResult(),
                                node.humanInput()));
                inputs.add(
                        new LeafInput(id, leaf.path(), input(leaf.input()), leaf.wholeContext()));
            }
            var limits = root.limits();
            if (flat.size() > limits.maxSteps())
                throw new ApiProblem(422, "WORKFLOW_EXPANDED_STEP_LIMIT");
            var plan =
                    new WorkflowPlan(
                            flat,
                            id(result),
                            limits.maxParallel(),
                            limits.maxTokens(),
                            limits.deadlineSeconds(),
                            null);
            return new CompiledWorkflow(
                    plan,
                    contexts.stream().map(this::input).toList(),
                    inputs,
                    frozen.entrySet().stream()
                            .map(entry -> new FrozenSubflow(entry.getKey(), entry.getValue()))
                            .toList());
        }

        private InputContext input(PendingInput pending) {
            return new InputContext(
                    pending.id(),
                    pending.parent(),
                    pending.input(),
                    pending.bindings().stream()
                            .map(
                                    binding ->
                                            new WorkflowPlan.Binding(
                                                    binding.inputKey(),
                                                    id(resultPath(binding.sourcePath())),
                                                    binding.pointer()))
                            .toList(),
                    pending.parameters(),
                    pending.schema());
        }

        private String resultPath(String path) {
            var value = aliases.get(path);
            if (value == null) throw invalid();
            return value;
        }

        private static String id(String path) {
            return "n" + ApiAccess.hash(path).substring(0, 24);
        }

        private String expand(
                ExecutionDefinitions.Publication publication,
                String prefix,
                String context,
                Set<String> inherited,
                int depth) {
            if (depth > 3) throw new ApiProblem(422, "SUBFLOW_DEPTH_LIMIT");
            String key = publication.id() + "@" + publication.version();
            if (!stack.add(key)) throw new ApiProblem(422, "SUBFLOW_CYCLE");
            try {
                if (publication.mode() == ExecutionDefinitions.Mode.SINGLE_AGENT) {
                    var ref = publication.single().capability();
                    String path = prefix + "result";
                    var node =
                            new WorkflowPlan.Node(
                                    "result",
                                    ref.id(),
                                    ref.version(),
                                    JsonNodeFactory.instance.objectNode(),
                                    List.of(),
                                    List.of());
                    add(
                            path,
                            node,
                            new PendingInput(
                                    id(path), context, node.input(), List.of(), List.of(), null),
                            true,
                            inherited);
                    return path;
                }
                if (publication.mode() != ExecutionDefinitions.Mode.WORKFLOW)
                    throw new ApiProblem(422, "SUBFLOW_MODE_UNSUPPORTED");
                var workflow = publication.workflow();
                var plan = workflow.template();
                for (var node : plan.nodes()) {
                    String path = prefix + node.id();
                    var dependencies = new TreeSet<>(inherited);
                    for (String source : plan.dependencies(node)) dependencies.add(prefix + source);
                    var parameters =
                            workflow.inputBindings().stream()
                                    .filter(binding -> binding.nodeId().equals(node.id()))
                                    .map(
                                            binding ->
                                                    new Parameter(
                                                            binding.inputKey(),
                                                            binding.inputPointer()))
                                    .toList();
                    var bindings =
                            node.bindings().stream()
                                    .map(
                                            binding ->
                                                    new PendingBinding(
                                                            binding.inputKey(),
                                                            prefix + binding.fromNode(),
                                                            binding.resultPointer()))
                                    .toList();
                    if (node.subflow() == null)
                        add(
                                path,
                                node,
                                new PendingInput(
                                        id(path),
                                        context,
                                        node.input(),
                                        bindings,
                                        parameters,
                                        null),
                                false,
                                dependencies);
                    else {
                        if (node.when() != null)
                            throw new ApiProblem(422, "SUBFLOW_CONDITION_UNSUPPORTED");
                        var definition = resolve.apply(node.subflow());
                        var child = definition.publication();
                        if (child.mode() == ExecutionDefinitions.Mode.MULTI_AGENT)
                            throw new ApiProblem(422, "SUBFLOW_MODE_UNSUPPORTED");
                        if (root.limits().maxParallel() > child.limits().maxParallel()
                                || root.limits().deadlineSeconds()
                                        > child.limits().deadlineSeconds())
                            throw new ApiProblem(422, "SUBFLOW_LIMITS_EXCEEDED");
                        frozen.putIfAbsent(node.subflow(), definition);
                        String childContext = "c" + ApiAccess.hash(path).substring(0, 24);
                        contexts.add(
                                new PendingInput(
                                        childContext,
                                        context,
                                        node.input(),
                                        bindings,
                                        parameters,
                                        child.inputSchema()));
                        if (contexts.size() > 24)
                            throw new ApiProblem(422, "SUBFLOW_CONTEXT_LIMIT");
                        String result =
                                expand(child, path + "/", childContext, dependencies, depth + 1);
                        aliases.put(path, result);
                    }
                }
                return resultPath(prefix + plan.resultNode());
            } finally {
                stack.remove(key);
            }
        }

        private void add(
                String path,
                WorkflowPlan.Node node,
                PendingInput input,
                boolean whole,
                Set<String> dependencies) {
            if (leaves.size() >= 8) throw new ApiProblem(422, "WORKFLOW_EXPANDED_NODE_LIMIT");
            aliases.put(path, path);
            leaves.add(new PendingLeaf(path, node, input, whole, Set.copyOf(dependencies)));
        }
    }

    private static ApiProblem invalid() {
        return new ApiProblem(400, "INVALID_COMPILED_WORKFLOW");
    }
}
