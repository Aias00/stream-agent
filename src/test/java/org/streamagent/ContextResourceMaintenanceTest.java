package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.micrometer.core.instrument.MeterRegistry;
import io.micrometer.core.instrument.simple.SimpleMeterRegistry;

import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.streamagent.domain.access.ContextResourceRetention;
import org.streamagent.worker.execution.ContextResourceMaintenance;

import java.util.List;

class ContextResourceMaintenanceTest {
    @Test
    void gatewayRuntimeAndDisabledApiCannotInstallTheCleanupJob() {
        for (String role : List.of("gateway", "runtime")) {
            new ApplicationContextRunner()
                    .withUserConfiguration(ContextResourceMaintenance.class)
                    .withPropertyValues("agent.deployment.role=" + role, "agent.api.enabled=true")
                    .run(
                            context -> {
                                assertNull(context.getStartupFailure());
                                assertTrue(
                                        context.getBeansOfType(ContextResourceMaintenance.class)
                                                .isEmpty());
                            });
        }
        new ApplicationContextRunner()
                .withUserConfiguration(ContextResourceMaintenance.class)
                .withPropertyValues("agent.deployment.role=worker", "agent.api.enabled=false")
                .run(
                        context -> {
                            assertNull(context.getStartupFailure());
                            assertTrue(
                                    context.getBeansOfType(ContextResourceMaintenance.class)
                                            .isEmpty());
                        });
        for (String role : List.of("all", "worker")) {
            new ApplicationContextRunner()
                    .withUserConfiguration(ContextResourceMaintenance.class)
                    .withBean(
                            ContextResourceRetention.class,
                            () -> mock(ContextResourceRetention.class))
                    .withBean(MeterRegistry.class, SimpleMeterRegistry::new)
                    .withPropertyValues("agent.deployment.role=" + role, "agent.api.enabled=true")
                    .run(
                            context -> {
                                assertNull(context.getStartupFailure());
                                assertEquals(
                                        1,
                                        context.getBeansOfType(ContextResourceMaintenance.class)
                                                .size());
                            });
        }
    }

    @Test
    void disabledPolicyDoesNoScanAndDryRunNeverClaimsPurgedBytes() {
        var retention = mock(ContextResourceRetention.class);
        when(retention.dryRun()).thenReturn(true);
        var meters = new SimpleMeterRegistry();
        try {
            var maintenance = new ContextResourceMaintenance(retention, meters);
            maintenance.cleanup();
            verify(retention, never()).cleanup();
            when(retention.enabled()).thenReturn(true);
            when(retention.cleanup())
                    .thenReturn(new ContextResourceRetention.Result(4, 2, 0, 0, 2, 0));
            maintenance.cleanup();
            assertEquals(
                    2,
                    meters.get("agent.api.context.cleanup.eligible")
                            .tag("mode", "dry_run")
                            .counter()
                            .count());
            assertEquals(0, meters.get("agent.api.context.cleanup.purged.bytes").counter().count());
            assertTrue(meters.getMeters().stream().allMatch(m -> m.getId().getTags().size() == 1));
        } finally {
            meters.close();
        }
    }

    @Test
    void failedTransactionsCannotBecomeSuccessfulPurgeMetricsAndLaterScansContinue() {
        var retention = mock(ContextResourceRetention.class);
        when(retention.enabled()).thenReturn(true);
        when(retention.cleanup())
                .thenThrow(new IllegalStateException("synthetic rollback"))
                .thenReturn(new ContextResourceRetention.Result(3, 2, 2, 128, 0, 1));
        var meters = new SimpleMeterRegistry();
        try {
            var maintenance = new ContextResourceMaintenance(retention, meters);
            assertDoesNotThrow(maintenance::cleanup);
            assertEquals(1, meters.get("agent.api.context.cleanup.failed").counter().count());
            assertEquals(0, meters.get("agent.api.context.cleanup.purged").counter().count());
            maintenance.cleanup();
            assertEquals(2, meters.get("agent.api.context.cleanup.failed").counter().count());
            assertEquals(
                    2,
                    meters.get("agent.api.context.cleanup.purged")
                            .tag("mode", "apply")
                            .counter()
                            .count());
            assertEquals(
                    128, meters.get("agent.api.context.cleanup.purged.bytes").counter().count());
        } finally {
            meters.close();
        }
    }
}
