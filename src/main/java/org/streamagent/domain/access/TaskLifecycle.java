package org.streamagent.domain.access;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.util.Map;

/** Read-only lifecycle projection; never grants authority or changes durable states. */
public final class TaskLifecycle {
    private TaskLifecycle() {}

    private static final Map<String, Map<String, Object>> STATES = load();

    private static Map<String, Map<String, Object>> load() {
        try (var in = TaskLifecycle.class.getResourceAsStream("/task-lifecycle.json")) {
            return new ObjectMapper().readValue(in, new TypeReference<>() {});
        } catch (Exception error) {
            throw new ExceptionInInitializerError(error);
        }
    }

    public static Map<String, Object> of(String phase) {
        return STATES.getOrDefault(
                phase == null ? "" : phase, Map.of("state", "UNKNOWN", "terminal", false));
    }
}
