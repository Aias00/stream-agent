package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.streamagent.domain.security.TenantAdminAccountSettings;
import org.streamagent.runtime.RuntimeMaintenanceSettings;
import org.streamagent.worker.tools.ToolConcurrencySettings;

class OperationalSettingsBindingTest {
    @Configuration(proxyBeanMethods = false)
    @EnableConfigurationProperties({
        RuntimeMaintenanceSettings.class,
        ToolConcurrencySettings.class,
        TenantAdminAccountSettings.class,
        org.streamagent.infrastructure.output.OutputMaintenanceSettings.class,
        org.streamagent.infrastructure.output.OutputResilienceSettings.class,
        org.streamagent.infrastructure.output.ProjectionRateSettings.class,
        org.streamagent.infrastructure.output.ActiveProjectionSettings.class,
        org.streamagent.infrastructure.output.RedisRecoverySettings.class
    })
    static class Settings {}

    final ApplicationContextRunner runner =
            new ApplicationContextRunner().withUserConfiguration(Settings.class);

    @Test
    void outputLeasePartialOverridesPreserveOtherDefaults() {
        runner.withPropertyValues(
                        "agent.output.maintenance.lease-ms=6000",
                        "agent.output.maintenance.work-budget-ms=1000")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    new org.streamagent.infrastructure.output
                                            .OutputMaintenanceSettings(
                                            6000, 1000, 1000, 1000, 30000),
                                    context.getBean(
                                            org.streamagent.infrastructure.output
                                                    .OutputMaintenanceSettings.class));
                        });
    }

    @Test
    void outputResilienceOverridesBindWithDefaults() {
        runner.withPropertyValues(
                        "agent.output.resilience.cache-failure-threshold=2",
                        "agent.output.resilience.fallback-reads-per-second=123")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    new org.streamagent.infrastructure.output
                                            .OutputResilienceSettings(
                                            2, 16, 1000, 30000, 8, 123, 64, 100),
                                    context.getBean(
                                            org.streamagent.infrastructure.output
                                                    .OutputResilienceSettings.class));
                        });
    }

    @Test
    void projectionRateOverridesBindWithDefaults() {
        runner.withPropertyValues("agent.output.projection-rate.events-per-second=17")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    new org.streamagent.infrastructure.output
                                            .ProjectionRateSettings(17, 256),
                                    context.getBean(
                                            org.streamagent.infrastructure.output
                                                    .ProjectionRateSettings.class));
                        });
    }

    @Test
    void activeRepairCadenceIsBound() {
        runner.withPropertyValues("agent.output.active.repair-every=3")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    new org.streamagent.infrastructure.output
                                            .ActiveProjectionSettings(3),
                                    context.getBean(
                                            org.streamagent.infrastructure.output
                                                    .ActiveProjectionSettings.class));
                        });
    }

    @Test
    void redisRecoveryBoundsAreBound() {
        runner.withPropertyValues("agent.redis.recovery.reconnect-max-ms=750")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    new org.streamagent.infrastructure.output.RedisRecoverySettings(
                                            100, 750),
                                    context.getBean(
                                            org.streamagent.infrastructure.output
                                                    .RedisRecoverySettings.class));
                        });
    }

    @Test
    void defaultsStillApplyWhenNoOverrideIsProvided() {
        runner.run(
                context -> {
                    assertNull(context.getStartupFailure());
                    assertEquals(
                            new RuntimeMaintenanceSettings(),
                            context.getBean(RuntimeMaintenanceSettings.class));
                    assertEquals(
                            new ToolConcurrencySettings(),
                            context.getBean(ToolConcurrencySettings.class));
                    assertEquals(
                            new TenantAdminAccountSettings(),
                            context.getBean(TenantAdminAccountSettings.class));
                });
    }

    @Test
    void nonDefaultOperationalLimitsAreBoundRatherThanIgnoredByTheNoArgumentConstructor() {
        runner.withPropertyValues(
                        "agent.runtime.maintenance.batch-size=17",
                        "agent.runtime.maintenance.concurrency=2",
                        "agent.runtime.maintenance.interval-ms=250",
                        "agent.runtime.maintenance.max-checkpoint-age-ms=1200",
                        "agent.tools.concurrency.max-concurrent=7",
                        "agent.tools.concurrency.max-tenant-concurrent=2",
                        "agent.tools.concurrency.max-tool-concurrent=3",
                        "agent.tools.concurrency.expiry-grace-ms=2000",
                        "agent.tenant.administration.credential-attempts-per-admin=5",
                        "agent.tenant.administration.credential-attempts-per-tenant=9")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertEquals(
                                    new RuntimeMaintenanceSettings(17, 2, 250, 1200),
                                    context.getBean(RuntimeMaintenanceSettings.class));
                            assertEquals(
                                    new ToolConcurrencySettings(7, 2, 3, 2000),
                                    context.getBean(ToolConcurrencySettings.class));
                            assertEquals(
                                    new TenantAdminAccountSettings(5, 9),
                                    context.getBean(TenantAdminAccountSettings.class));
                        });
    }

    @ParameterizedTest
    @ValueSource(
            strings = {
                "agent.redis.recovery.reconnect-max-ms=50",
                "agent.redis.recovery.reconnect-min-ms=0",
                "agent.output.active.repair-every=0",
                "agent.output.projection-rate.events-per-second=0",
                "agent.output.projection-rate.burst=100001",
                "agent.output.resilience.cache-max-concurrent=0",
                "agent.output.resilience.cache-max-open-ms=10",
                "agent.output.resilience.fallback-burst=0",
                "agent.output.maintenance.work-budget-ms=9000",
                "agent.runtime.maintenance.batch-size=0",
                "agent.tools.concurrency.max-concurrent=0",
                "agent.tenant.administration.credential-attempts-per-admin=0"
            })
    void invalidOverridesFailStartupRatherThanFallingBackToDefaults(String invalid) {
        runner.withPropertyValues(invalid)
                .run(
                        context -> {
                            assertNotNull(context.getStartupFailure());
                            Throwable cause = context.getStartupFailure();
                            while (cause.getCause() != null) cause = cause.getCause();
                            assertInstanceOf(IllegalArgumentException.class, cause);
                        });
    }
}
