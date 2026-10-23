package org.streamagent;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@org.springframework.scheduling.annotation.EnableScheduling
@org.springframework.boot.context.properties.EnableConfigurationProperties({org.streamagent.output.AudioStorageSettings.class,TransportSettings.class,org.streamagent.output.OutputMaintenanceSettings.class,org.streamagent.output.OutputResilienceSettings.class,org.streamagent.output.ProjectionRateSettings.class,org.streamagent.output.ActiveProjectionSettings.class,org.streamagent.output.RedisRecoverySettings.class,RuntimeMaintenanceSettings.class,org.streamagent.tools.ToolSettings.class,org.streamagent.tools.ToolConcurrencySettings.class,org.streamagent.tools.SandboxSettings.class,org.streamagent.security.TenantResourceSettings.class,org.streamagent.security.TenantAdminAccountSettings.class,org.streamagent.security.UserLoginSettings.class,org.streamagent.security.OidcSettings.class,org.streamagent.security.ScimSettings.class,org.streamagent.deployment.DeploymentSettings.class,org.streamagent.deployment.GrpcSettings.class})
public class Application {
    @org.springframework.context.annotation.Bean
    org.springframework.boot.autoconfigure.flyway.FlywayMigrationStrategy recoveryMigrationStrategy() {
        return flyway->{org.streamagent.recovery.RecoveryState.requireMigrationAllowed(flyway.getConfiguration().getDataSource());flyway.migrate();org.streamagent.recovery.RecoveryState.requireReady(flyway.getConfiguration().getDataSource());};
    }
    public static void main(String[] args) { SpringApplication.run(Application.class, args); }
}
