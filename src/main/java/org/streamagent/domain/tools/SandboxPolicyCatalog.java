package org.streamagent.domain.tools;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import org.streamagent.domain.access.AgentTaskPolicy;
import org.streamagent.domain.access.ApiProblem;

import java.util.List;

/**
 * Deployment-owned, explicitly enabled application sandbox contract; no credentials or daemon
 * address.
 */
@Component
public class SandboxPolicyCatalog {
    private final boolean enabled;
    private final SandboxPolicy current;

    public SandboxPolicyCatalog(
            @Value("${agent.sandbox.enabled:false}") boolean sandboxEnabled,
            @Value("${agent.sandbox.application-enabled:false}") boolean applicationEnabled,
            @Value("${agent.sandbox.policy-id:python}") String id,
            @Value("${agent.sandbox.policy-version:1}") String version,
            @Value("${agent.sandbox.image:python:3.12-alpine}") String image,
            @Value("${agent.sandbox.runtime:}") String runtime,
            @Value("${agent.sandbox.timeout-ms:3000}") long timeoutMs,
            @Value("${agent.sandbox.max-output-bytes:8192}") int maxOutputBytes) {
        enabled = sandboxEnabled && applicationEnabled;
        // A mistakenly enabled application contract must fail startup, even when the general switch
        // is temporarily off.
        current =
                applicationEnabled
                        ? new SandboxPolicy(id, version, image, runtime, timeoutMs, maxOutputBytes)
                        : null;
    }

    public List<SandboxPolicy> policies() {
        return enabled ? List.of(current) : List.of();
    }

    public void require(SandboxPolicy policy) {
        if (!enabled || policy == null || !policy.equals(current))
            throw new ApiProblem(403, "SANDBOX_POLICY_UNAVAILABLE");
    }

    public AgentTaskPolicy.ToolContract contract(SandboxPolicy policy) {
        require(policy);
        return new AgentTaskPolicy.ToolContract(
                "sandbox_execute",
                "1",
                SandboxPolicy.inputSchema(),
                SandboxPolicy.resultSchema(policy.maxOutputBytes()),
                null,
                policy);
    }
}
