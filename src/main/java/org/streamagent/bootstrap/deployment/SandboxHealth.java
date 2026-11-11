package org.streamagent.bootstrap.deployment;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Health;
import org.springframework.boot.actuate.health.HealthIndicator;
import org.springframework.stereotype.Component;
import org.streamagent.worker.tools.SandboxBackend;

/** All roles expose this contributor; only a Worker with Sandbox enabled requires Docker. */
@Component("sandbox")
public class SandboxHealth implements HealthIndicator {
    private final ObjectProvider<SandboxBackend> backends;

    public SandboxHealth(ObjectProvider<SandboxBackend> backends) {
        this.backends = backends;
    }

    @Override
    public Health health() {
        SandboxBackend backend = backends.getIfAvailable();
        if (backend == null || !backend.enabled()) return Health.up().build();
        var state = backend.snapshot();
        return (state.ready() ? Health.up() : Health.down())
                .withDetail("reason", state.reason())
                .build();
    }
}
