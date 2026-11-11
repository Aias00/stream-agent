package org.streamagent.domain.access;

import java.util.*;

/** Allowlisted UI projection; wire event names/cursors and execution authority remain unchanged. */
public final class ProcessingMessages {
    private ProcessingMessages() {}

    private static final Set<String> FINISHED =
            Set.of("COMPLETED", "FAILED", "CANCELLED", "EXPIRED", "SKIPPED", "UNKNOWN");

    public static Map<String, Object> component(
            String type, String id, String parent, String name, String state) {
        var result = new LinkedHashMap<String, Object>();
        result.put("type", "PROCESSING");
        result.put("component_type", type);
        result.put("component_id", id);
        result.put("parent_id", parent);
        result.put("name", name);
        result.put("state", state);
        result.put(
                "status",
                FINISHED.contains(state)
                        ? "FINISHED"
                        : Set.of("RUNNING", "STARTED", "DISPATCHED").contains(state)
                                ? "EXECUTING"
                                : "PENDING");
        return result;
    }

    public static Map<String, Object> plan(
            String task, String state, List<Map<String, Object>> nodes) {
        var result = new LinkedHashMap<>(component("Plan", task, null, "执行计划", state));
        result.put(
                "completed",
                nodes.stream().filter(n -> "COMPLETED".equals(n.get("status"))).count());
        result.put(
                "settled", nodes.stream().filter(n -> FINISHED.contains(n.get("status"))).count());
        result.put("total", nodes.size());
        result.put(
                "tasks",
                nodes.stream()
                        .map(
                                n ->
                                        Map.of(
                                                "id",
                                                n.get("id"),
                                                "name",
                                                n.get("name") == null ? n.get("id") : n.get("name"),
                                                "state",
                                                n.get("status")))
                        .toList());
        return result;
    }
}
