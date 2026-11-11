package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.actuate.health.Status;
import org.streamagent.bootstrap.deployment.ModelCapacityHealth;
import org.streamagent.worker.model.ModelCapacity;

class ModelCapacityHealthTest {
    @Test
    @SuppressWarnings("unchecked")
    void rolesWithoutModelCapacityStayHealthy() {
        ObjectProvider<ModelCapacity> provider = mock(ObjectProvider.class);
        assertEquals(Status.UP, new ModelCapacityHealth(provider).health().getStatus());
        verify(provider).getIfAvailable();
    }

    @Test
    @SuppressWarnings("unchecked")
    void delegatesDisabledPolicyChecksAndNeverPublishesPrivateFailureDetails() {
        ObjectProvider<ModelCapacity> provider = mock(ObjectProvider.class);
        var capacity = mock(ModelCapacity.class);
        when(provider.getIfAvailable()).thenReturn(capacity);
        var health = new ModelCapacityHealth(provider);
        assertEquals(Status.UP, health.health().getStatus());
        verify(capacity).checkConfiguration();
        doThrow(
                        new IllegalStateException(
                                "PRIVATE_PROVIDER_KEY at https://private-provider.example/v1"))
                .when(capacity)
                .checkConfiguration();
        var unhealthy = health.health();
        assertEquals(Status.DOWN, unhealthy.getStatus());
        assertEquals(
                java.util.Map.of("reason", "shared_policy_unavailable_or_mismatched"),
                unhealthy.getDetails());
    }
}
