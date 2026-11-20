package org.streamagent.domain.execution;

/**
 * Deployment-owned admission SPI. No HTTP route, class loader, script or caller grants providers.
 */
public interface BusinessExecutionAdmission {
    String id();

    /** Called inside the existing tenant transaction, BEFORE the session lock. */
    void requireClaim(ExecutionAdmissions.Binding binding);

    /** Read-only revalidation; may run with a session lock, so must not acquire business locks. */
    void requireActive(ExecutionAdmissions.Binding binding);
}
