package org.streamagent.domain.security;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.boot.context.properties.bind.DefaultValue;

@ConfigurationProperties("agent.tenant.administration")
public record TenantAdminAccountSettings(
        @DefaultValue("30") int credentialAttemptsPerAdmin,
        @DefaultValue("120") int credentialAttemptsPerTenant) {
    @org.springframework.boot.context.properties.bind.ConstructorBinding
    public TenantAdminAccountSettings {
        if (credentialAttemptsPerAdmin < 1
                || credentialAttemptsPerAdmin > 10000
                || credentialAttemptsPerTenant < 1
                || credentialAttemptsPerTenant > 10000)
            throw new IllegalArgumentException("invalid delegated credential admission limits");
    }

    public TenantAdminAccountSettings() {
        this(30, 120);
    }
}
