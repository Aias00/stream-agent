package org.streamagent.domain.review;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.*;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;

/** Explicit historical native allowlist/floor remains a review compatibility policy. */
@Component
@ConditionalOnProperty(name = "agent.api.enabled", havingValue = "true")
public final class ReviewContextRetentionPolicy implements ContextRetentionPolicy.Provider {
    private final List<ContextRetentionPolicy> policies;

    public ReviewContextRetentionPolicy(
            DurableStore store,
            @Value("${agent.local-execution.enabled:false}") boolean local,
            @Value("${agent.api.context.local-native-clients:}") String clients,
            @Value("${agent.api.context.unused-retention-ms:0}") long unused,
            @Value("${agent.api.context.terminal-retention-ms:0}") long terminal) {
        var values = clients.isBlank() ? List.<String>of() : List.of(clients.split(",", -1));
        if (values.size() > 16 || values.stream().anyMatch(c -> !c.matches("[a-z][a-z0-9-]{0,63}")))
            throw new IllegalArgumentException("invalid local context retention clients");
        policies =
                local && store.executionFloor() > 0
                        ? values.stream()
                                .map(
                                        c ->
                                                new ContextRetentionPolicy(
                                                        c,
                                                        store.executionFloor(),
                                                        unused,
                                                        terminal,
                                                        terminal,
                                                        terminal,
                                                        Set.of("review.context")))
                                .toList()
                        : List.of();
    }

    public Collection<ContextRetentionPolicy> policies() {
        return policies;
    }
}
