package org.streamagent.bootstrap.deployment;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;
import org.streamagent.worker.model.ModelCapacity;

/**
 * Disabled Workers still check persisted policy, so changing a local flag cannot bypass the
 * cluster.
 */
@Component("modelCapacity")
public final class ModelCapacityHealth implements HealthIndicator {
    private final ObjectProvider<ModelCapacity> capacity;

    public ModelCapacityHealth(ObjectProvider<ModelCapacity> capacity) {
        this.capacity = capacity;
    }

    @Override
    public Health health() {
        var local = capacity.getIfAvailable();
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
