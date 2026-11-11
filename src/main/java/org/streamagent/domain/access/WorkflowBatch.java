package org.streamagent.domain.access;

import com.fasterxml.jackson.databind.*;

import java.util.*;

/** Bounded map/reduce compilation into the existing durable DAG; never a second executor. */
public final class WorkflowBatch {
    private static final ObjectMapper JSON = new ObjectMapper();
    public static final int MAX_ITEMS = 256, MAX_NODES = 512, MAX_SECONDS = 86400;

    public record Policy(
            Map<String, List<ContextResources.Ref>> contexts,
            List<String> reducers,
            int maxAttempts,
            int backoffSeconds) {
        public Policy {
            if (contexts == null
                    || reducers == null
                    || contexts.size() > MAX_NODES
                    || reducers.size() > MAX_NODES
                    || maxAttempts < 1
                    || maxAttempts > 5
                    || backoffSeconds < 1
                    || backoffSeconds > 300) throw invalid();
            var frozen = new TreeMap<String, List<ContextResources.Ref>>();
            contexts.forEach(
                    (id, refs) -> {
                        WorkflowPlan.requireNodeId(id);
                        frozen.put(id, ContextResources.refs(refs));
                    });
            contexts = Collections.unmodifiableMap(frozen);
            reducers = reducers.stream().sorted().distinct().toList();
            reducers.forEach(WorkflowPlan::requireNodeId);
        }
    }

    private WorkflowBatch() {}

    static ApiProblem invalid() {
        return new ApiProblem(400, "INVALID_BATCH_WORKFLOW");
    }

    private static void fields(JsonNode node, Set<String> allowed) {
        if (node == null || !node.isObject()) throw invalid();
        node.fieldNames()
                .forEachRemaining(
                        k -> {
                            if (!allowed.contains(k)) throw invalid();
                        });
    }

    private static String text(JsonNode node, String key) {
        if (!node.path(key).isTextual()) throw invalid();
        return node.path(key).textValue();
    }

    private static int integer(JsonNode node, String key, int fallback, int min, int max) {
        var n = node.get(key);
        if (n == null) return fallback;
        if (!n.isIntegralNumber()
                || !n.canConvertToInt()
                || n.intValue() < min
                || n.intValue() > max) throw invalid();
        return n.intValue();
    }

    public static WorkflowPlan compile(JsonNode body) {
        fields(
                body,
                Set.of(
                        "items",
                        "map",
                        "reduce",
                        "fan_in",
                        "max_parallel",
                        "max_tokens",
                        "deadline_seconds",
                        "retry",
                        "business_reference"));
        var items = body.path("items");
        if (!items.isArray()
                || items.isEmpty()
                || items.size() > MAX_ITEMS
                || body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length
                        > 1024 * 1024) throw invalid();
        var map = body.path("map");
        var reduce = body.path("reduce");
        fields(map, Set.of("capability_id", "capability_version"));
        fields(reduce, Set.of("capability_id", "capability_version", "input", "context_refs"));
        var retry = body.has("retry") ? body.get("retry") : JSON.createObjectNode();
        fields(retry, Set.of("max_attempts", "backoff_seconds"));
        int attempts = integer(retry, "max_attempts", 3, 1, 5),
                backoff = integer(retry, "backoff_seconds", 30, 1, 300),
                fan = integer(body, "fan_in", 4, 2, 8);
        var nodes = new ArrayList<WorkflowPlan.Node>();
        var contexts = new TreeMap<String, List<ContextResources.Ref>>();
        var reducers = new ArrayList<String>();
        var frontier = new ArrayList<String>();
        for (int i = 0; i < items.size(); i++) {
            var item = items.get(i);
            fields(item, Set.of("input", "context_refs"));
            String id = "item-" + i;
            nodes.add(
                    new WorkflowPlan.Node(
                            id,
                            text(map, "capability_id"),
                            text(map, "capability_version"),
                            item.get("input"),
                            List.of(),
                            List.of()));
            contexts.put(id, ContextResources.parseRefs(item));
            frontier.add(id);
        }
        var reduceRefs = ContextResources.parseRefs(reduce);
        if (reduceRefs.size() > ContextResources.MAX_REFS - 1)
            throw invalid(); // reserve one reference for validated dependency results
        int level = 0;
        do {
            var next = new ArrayList<String>();
            for (int i = 0; i < frontier.size(); i += fan) {
                String id = "reduce-" + level + "-" + (i / fan);
                var deps = List.copyOf(frontier.subList(i, Math.min(frontier.size(), i + fan)));
                nodes.add(
                        new WorkflowPlan.Node(
                                id,
                                text(reduce, "capability_id"),
                                text(reduce, "capability_version"),
                                reduce.get("input"),
                                deps,
                                List.of()));
                reducers.add(id);
                if (!reduceRefs.isEmpty()) contexts.put(id, reduceRefs);
                next.add(id);
            }
            frontier = next;
            level++;
        } while (frontier.size() > 1);
        var max = body.path("max_tokens");
        if (!max.isIntegralNumber() || !max.canConvertToLong()) throw invalid();
        return new WorkflowPlan(
                nodes,
                frontier.getFirst(),
                integer(body, "max_parallel", 2, 1, 4),
                max.longValue(),
                integer(body, "deadline_seconds", 3600, 1, MAX_SECONDS),
                body.get("business_reference"),
                new Policy(contexts, reducers, attempts, backoff));
    }
}
