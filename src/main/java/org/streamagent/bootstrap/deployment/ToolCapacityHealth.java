package org.streamagent.bootstrap.deployment;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;
import org.streamagent.worker.tools.ToolConcurrency;

/** Exposes local quota drift without publishing configured limits or database errors. */
@Component("toolCapacity")
public final class ToolCapacityHealth implements HealthIndicator {
    private final ObjectProvider<ToolConcurrency> concurrency;
    private final org.streamagent.domain.tools.ToolSettings settings;

    public ToolCapacityHealth(
            ObjectProvider<ToolConcurrency> concurrency,
            org.streamagent.domain.tools.ToolSettings settings) {
        this.concurrency = concurrency;
        this.settings = settings;
    }

    @Override
    public Health health() {
        if (!settings.enabled()) return Health.up().build();
        var local = concurrency.getIfAvailable();
        if (local == null) return Health.up().build();
        try {
            local.checkConfiguration();
            return Health.up().build();
        } catch (RuntimeException failure) {
            return Health.down()
                    .withDetail("reason", "shared_policy_unavailable_or_mismatched")
                    .build();
        }
    }
}
