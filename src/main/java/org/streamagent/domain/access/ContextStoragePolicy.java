package org.streamagent.domain.access;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;

/** Online retained-body capacity, independent of historical immutable receipts. */
@Component
public final class ContextStoragePolicy {
    public final int clientBodies, clientBytes, scopeBodies, scopeBytes;

    public ContextStoragePolicy(
            @Value("${agent.api.context.storage.client-bodies:256}") int clientBodies,
            @Value("${agent.api.context.storage.client-bytes:16777216}") int clientBytes,
            @Value("${agent.api.context.storage.scope-bodies:64}") int scopeBodies,
            @Value("${agent.api.context.storage.scope-bytes:4194304}") int scopeBytes) {
        if (clientBodies < 1
                || clientBodies > 100000
                || scopeBodies < 1
                || scopeBodies > clientBodies
                || clientBytes < 1
                || scopeBytes < 1
                || scopeBytes > clientBytes)
            throw new IllegalArgumentException("invalid online context storage limits");
        this.clientBodies = clientBodies;
        this.clientBytes = clientBytes;
        this.scopeBodies = scopeBodies;
        this.scopeBytes = scopeBytes;
    }
}
