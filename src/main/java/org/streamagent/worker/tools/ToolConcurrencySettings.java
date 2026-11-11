package org.streamagent.worker.tools;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.tools.concurrency")
public record ToolConcurrencySettings(
        @DefaultValue("32") int maxConcurrent,
        @DefaultValue("4") int maxTenantConcurrent,
        @DefaultValue("8") int maxToolConcurrent,
        @DefaultValue("5000") long expiryGraceMs) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public ToolConcurrencySettings {
        if (maxConcurrent < 1
                || maxConcurrent > 1024
                || maxTenantConcurrent < 1
                || maxTenantConcurrent > 1024
                || maxToolConcurrent < 1
                || maxToolConcurrent > 1024
                || expiryGraceMs < 1000
                || expiryGraceMs > 30000)
            throw new IllegalArgumentException("invalid shared tool concurrency limits");
    }

    public ToolConcurrencySettings() {
        this(32, 4, 8, 5000);
    }
}
