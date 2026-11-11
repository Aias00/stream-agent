package org.streamagent.domain.tools;

import java.util.*;

/** Agent authority, independent of invocation timing and execution adapter. */
public record AgentToolBinding(
        String name,
        String version,
        boolean enabled,
        Set<String> operations,
        Set<String> resources,
        Set<String> clients) {
    public AgentToolBinding {
        if (name == null
                || !name.matches("[A-Za-z0-9_-]{1,64}")
                || version == null
                || !version.matches("[A-Za-z0-9_.-]{1,32}"))
            throw new IllegalArgumentException("invalid tool binding");
        operations = sorted(operations);
        resources = sorted(resources);
        clients = sorted(clients);
        if (operations.size() > 16
                || resources.size() > 64
                || clients.size() > 64
                || operations.stream().anyMatch(v -> !v.matches("[A-Za-z0-9_.-]{1,64}"))
                || resources.stream()
                        .anyMatch(v -> !v.matches("[A-Za-z0-9][A-Za-z0-9_.:/-]{0,255}"))
                || clients.stream().anyMatch(v -> !v.matches("[A-Za-z0-9_-]{1,64}")))
            throw new IllegalArgumentException("invalid tool authority");
    }

    private static Set<String> sorted(Set<String> values) {
        return values == null ? Set.of() : Collections.unmodifiableSet(new TreeSet<>(values));
    }

    public static AgentToolBinding model(String name) {
        return new AgentToolBinding(name, "1", true, Set.of("INVOKE"), Set.of(), Set.of());
    }

    /** Legacy model projection; the installed catalog independently validates this shape. */
    public boolean modelAuthority() {
        return operations.equals(Set.of("INVOKE")) && resources.isEmpty() && clients.isEmpty();
    }
}
