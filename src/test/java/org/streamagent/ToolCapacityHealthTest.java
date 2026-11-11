package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Status;
import org.streamagent.bootstrap.deployment.ToolCapacityHealth;
import org.streamagent.domain.tools.ToolFailure;
import org.streamagent.domain.tools.ToolSettings;
import org.streamagent.worker.tools.ToolConcurrency;

class ToolCapacityHealthTest {
    @Test
    @SuppressWarnings("unchecked")
    void disabledToolsDoNotSeedOrValidateTheSharedPolicy() {
        var provider = mock(ObjectProvider.class);
        var settings = mock(ToolSettings.class);
        assertEquals(Status.UP, new ToolCapacityHealth(provider, settings).health().getStatus());
        verifyNoInteractions(provider);
    }

    @Test
    @SuppressWarnings("unchecked")
    void driftBlocksReadinessWithoutExposingDatabaseOrConfiguration() {
        ObjectProvider<ToolConcurrency> provider = mock(ObjectProvider.class);
        var settings = mock(ToolSettings.class);
        var concurrency = mock(ToolConcurrency.class);
        when(provider.getIfAvailable()).thenReturn(concurrency);
        when(settings.enabled()).thenReturn(true);
        var indicator = new ToolCapacityHealth(provider, settings);
        assertEquals(Status.UP, indicator.health().getStatus());
        doThrow(new ToolFailure("tool_capacity_policy_mismatch", false))
                .when(concurrency)
                .checkConfiguration();
        var unhealthy = indicator.health();
        assertEquals(Status.DOWN, unhealthy.getStatus());
        assertEquals(
                java.util.Map.of("reason", "shared_policy_unavailable_or_mismatched"),
                unhealthy.getDetails());
    }
}
