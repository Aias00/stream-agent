package org.streamagent.domain.execution;

import org.streamagent.domain.access.ApiAccess;

/**
 * Local execution availability, separate from the durable application authority. Implementations
 * inspect configuration/registrations and cached health only: no network probes, database
 * mutations, or authorization side effects.
 */
@FunctionalInterface
public interface ExecutionCapabilities {
    boolean supports(ApiAccess.Definition frozen);

    /** A continuation needs a different node or configuration; it is not a revocation. */
    final class Unavailable extends RuntimeException {
        public Unavailable() {
            super("execution capability unavailable on this node");
        }
    }
}
