package org.streamagent.runtime;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.runtime.maintenance")
public record RuntimeMaintenanceSettings(
        @DefaultValue("128") int batchSize,
        @DefaultValue("4") int concurrency,
        @DefaultValue("100") long intervalMs,
        @DefaultValue("1000") long maxCheckpointAgeMs) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public RuntimeMaintenanceSettings {
        if (batchSize < 1
                || batchSize > 512
                || concurrency < 1
                || concurrency > 16
                || intervalMs < 25
                || intervalMs > 1000
                || maxCheckpointAgeMs < intervalMs
                || maxCheckpointAgeMs > 5000)
            throw new IllegalArgumentException("invalid runtime maintenance limits");
    }

    public RuntimeMaintenanceSettings() {
        this(128, 4, 100, 1000);
    }
}
