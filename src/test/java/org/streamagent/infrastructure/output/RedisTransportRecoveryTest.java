package org.streamagent.infrastructure.output;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.lettuce.core.event.connection.ConnectionActivatedEvent;
import io.lettuce.core.resource.*;

import org.junit.jupiter.api.Test;

import java.net.InetSocketAddress;
import java.util.concurrent.*;

class RedisTransportRecoveryTest {
    @Test
    void eventSubscriptionWakesOnlyEnabledCacheAndIsDisposedOnClose() throws Exception {
        var resources =
                DefaultClientResources.builder()
                        .ioThreadPoolSize(2)
                        .computationThreadPoolSize(2)
                        .build();
        var access = mock(CacheAccess.class);
        var activated = new CountDownLatch(1);
        doAnswer(
                        invocation -> {
                            activated.countDown();
                            return null;
                        })
                .when(access)
                .transportReady();
        var event =
                new ConnectionActivatedEvent(
                        new InetSocketAddress("127.0.0.1", 1),
                        new InetSocketAddress("127.0.0.1", 2));
        try {
            var configuration = new RedisRecoveryConfiguration();
            try (var listener = configuration.outputTransportRecovery(resources, access, true)) {
                resources.eventBus().publish(event);
                // timeout().transportReady() holds the mock's synchronized method
                // monitor while waiting, preventing the event thread from entering it.
                assertTrue(
                        activated.await(3, TimeUnit.SECONDS),
                        "Lettuce activation must reach the recovery listener");
                verify(access).transportReady();
            }
            resources.eventBus().publish(event);
            drainEvents(resources);
            verify(access, times(1)).transportReady();
            try (var disabled = configuration.outputTransportRecovery(resources, access, false)) {
                resources.eventBus().publish(event);
                drainEvents(resources);
                verify(access, times(1)).transportReady();
            }
        } finally {
            resources.shutdown().get(5, TimeUnit.SECONDS);
        }
    }

    private static void drainEvents(ClientResources resources) throws Exception {
        // The default event bus uses this executor group. Await work already
        // scheduled by publish() instead of assuming a 100 ms sleep drained it.
        var barriers = new java.util.ArrayList<io.netty.util.concurrent.Future<?>>();
        for (var executor : resources.eventExecutorGroup()) barriers.add(executor.submit(() -> {}));
        for (var barrier : barriers) barrier.get(3, TimeUnit.SECONDS);
    }

    @Test
    void configuredWatchdogDelayStaysWithinBounds() throws Exception {
        var builder = ClientResources.builder();
        new RedisRecoveryConfiguration()
                .outputReconnectBounds(new RedisRecoverySettings(50, 750))
                .customize(builder);
        var resources = builder.build();
        try {
            for (long attempt : new long[] {0, 1, 5, 10, 30}) {
                long delay = resources.reconnectDelay().createDelay(attempt).toMillis();
                assertTrue(delay >= 50 && delay <= 750);
            }
        } finally {
            resources.shutdown().get(5, TimeUnit.SECONDS);
        }
    }
}
