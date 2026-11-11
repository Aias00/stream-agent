package org.streamagent.domain.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.tenant.resources")
public record TenantResourceSettings(
        @DefaultValue("256") int maxConnections,
        @DefaultValue("4") int maxRunningRuns,
        @DefaultValue("30000") long connectionLeaseMs) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public TenantResourceSettings {
        if (maxConnections < 1
                || maxConnections > 100000
                || maxRunningRuns < 1
                || maxRunningRuns > 10000
                || connectionLeaseMs < 3000
                || connectionLeaseMs > 300000)
            throw new IllegalArgumentException("invalid tenant resource limits");
    }

    public TenantResourceSettings() {
        this(256, 4, 30000);
    }
}
