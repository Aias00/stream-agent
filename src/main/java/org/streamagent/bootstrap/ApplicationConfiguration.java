package org.streamagent.bootstrap;

import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.runtime.RuntimeMaintenanceSettings;

@org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
@org.springframework.scheduling.annotation.EnableScheduling
@org.springframework.boot.context.properties.EnableConfigurationProperties({
    org.streamagent.infrastructure.output.AudioStorageSettings.class,
    TransportSettings.class,
    org.streamagent.infrastructure.output.OutputMaintenanceSettings.class,
    org.streamagent.infrastructure.output.OutputResilienceSettings.class,
    org.streamagent.infrastructure.output.ProjectionRateSettings.class,
    org.streamagent.infrastructure.output.ActiveProjectionSettings.class,
    org.streamagent.infrastructure.output.RedisRecoverySettings.class,
    RuntimeMaintenanceSettings.class,
    org.streamagent.domain.tools.ToolSettings.class,
    org.streamagent.worker.tools.ToolConcurrencySettings.class,
    org.streamagent.worker.tools.SandboxSettings.class,
    org.streamagent.domain.security.TenantResourceSettings.class,
    org.streamagent.domain.security.TenantAdminAccountSettings.class,
    org.streamagent.domain.security.UserLoginSettings.class,
    org.streamagent.domain.security.OidcSettings.class,
    org.streamagent.domain.security.ScimSettings.class,
    org.streamagent.bootstrap.deployment.DeploymentSettings.class,
    org.streamagent.bootstrap.deployment.GrpcSettings.class
})
public class ApplicationConfiguration {
    @org.springframework.context.annotation.Bean
    org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy
            recoveryMigrationStrategy() {
        return flyway -> {
            org.streamagent.infrastructure.recovery.RecoveryState.requireMigrationAllowed(
                    flyway.getConfiguration().getDataSource());
            flyway.migrate();
            org.streamagent.infrastructure.recovery.RecoveryState.requireReady(
                    flyway.getConfiguration().getDataSource());
        };
    }
}
