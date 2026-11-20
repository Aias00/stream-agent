package org.streamagent.domain.execution;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

import java.util.Collection;
import java.util.Locale;
import java.util.Objects;

/**
 * Deployment-owned policy governing which registered read-only tools an external execution engine
 * may call over the Worker tool bridge. Never permits write-capable tools under any mode.
 */
@Component
public final class EngineToolPolicy {
    public enum Mode {
        RESOURCE_ONLY,
        READ_ONLY_REGISTERED
    }

    private static final String TOOL_NAME_PATTERN = "[a-z][a-z0-9_]{0,63}";
    private static final EngineToolPolicy DEFAULT_RESOURCE_ONLY =
            new EngineToolPolicy(Mode.RESOURCE_ONLY);
    private static final EngineToolPolicy READ_ONLY_REGISTERED =
            new EngineToolPolicy(Mode.READ_ONLY_REGISTERED);

    private final Mode mode;

    @Autowired
    public EngineToolPolicy(
            @Value("${agent.execution.engines.tool-mode:resource-only}") String mode) {
        this(parseMode(mode));
    }

    public EngineToolPolicy(Mode mode) {
        this.mode = Objects.requireNonNull(mode, "mode");
    }

    public static EngineToolPolicy resourceOnly() {
        return DEFAULT_RESOURCE_ONLY;
    }

    public static EngineToolPolicy readOnlyRegistered() {
        return READ_ONLY_REGISTERED;
    }

    public static Mode parseMode(String value) {
        if (value == null)
            throw new IllegalArgumentException("invalid agent.execution.engines.tool-mode");
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "resource-only" -> Mode.RESOURCE_ONLY;
            case "read-only-registered" -> Mode.READ_ONLY_REGISTERED;
            default ->
                    throw new IllegalArgumentException(
                            "invalid agent.execution.engines.tool-mode: " + value);
        };
    }

    public Mode mode() {
        return mode;
    }

    public boolean allowsToolName(String name) {
        if (name == null || !name.matches(TOOL_NAME_PATTERN)) return false;
        return switch (mode) {
            case RESOURCE_ONLY -> EngineToolCalls.RESOURCE_READS.contains(name);
            case READ_ONLY_REGISTERED -> true;
        };
    }

    public boolean allowsAllNames(Collection<String> names) {
        return names != null && names.stream().allMatch(this::allowsToolName);
    }

    public boolean allowsDefinition(String name, boolean writes) {
        return !writes && allowsToolName(name);
    }
}
