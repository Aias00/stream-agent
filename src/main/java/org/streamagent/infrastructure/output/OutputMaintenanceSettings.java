package org.streamagent.infrastructure.output;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.ConstructorBinding;

@ConfigurationProperties(prefix = "agent.output.maintenance")
public record OutputMaintenanceSettings(
        @org.springframework.boot.context.properties.bind.DefaultValue("10000") long leaseMs,
        @org.springframework.boot.context.properties.bind.DefaultValue("2000") long workBudgetMs,
        @org.springframework.boot.context.properties.bind.DefaultValue("1000") long idleBackoffMs,
        @org.springframework.boot.context.properties.bind.DefaultValue("1000")
                long failureBackoffMs,
        @org.springframework.boot.context.properties.bind.DefaultValue("30000")
                long maxFailureBackoffMs) {
    public OutputMaintenanceSettings() {
        this(10000, 2000, 1000, 1000, 30000);
    }

    @ConstructorBinding
    public OutputMaintenanceSettings {
        if (leaseMs < 1000
                || leaseMs > 60000
                || workBudgetMs < 25
                || workBudgetMs > leaseMs / 2
                || idleBackoffMs < 25
                || idleBackoffMs > 60000
                || failureBackoffMs < 25
                || failureBackoffMs > 30000
                || maxFailureBackoffMs < failureBackoffMs
                || maxFailureBackoffMs > 300000)
            throw new IllegalArgumentException("invalid output maintenance lease or backoff");
    }
}
