package org.streamagent.worker.tools;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

/** Probe limits are separate from the budgets of an individual sandbox invocation. */
@ConfigurationProperties("agent.sandbox.backend")
public record SandboxBackendSettings(
        @DefaultValue("") String id,
        @DefaultValue("10000") long probeIntervalMs,
        @DefaultValue("3000") long probeTimeoutMs,
        @DefaultValue("30000") long staleAfterMs) {
    public SandboxBackendSettings {
        if (id == null
                || !id.isEmpty() && !id.matches("[A-Za-z0-9][A-Za-z0-9:_.-]{0,127}")
                || probeIntervalMs < 100
                || probeIntervalMs > 60000
                || probeTimeoutMs < 100
                || probeTimeoutMs > 10000
                || staleAfterMs < probeIntervalMs + probeTimeoutMs
                || staleAfterMs > 300000)
            throw new IllegalArgumentException("invalid sandbox backend configuration");
    }
}
