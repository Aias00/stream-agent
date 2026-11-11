package org.streamagent.runtime;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.concurrent.*;

class ConnectionReleasesTest {
    static DurableStore.Binding binding(int i) {
        return new DurableStore.Binding("session-" + i, 1, 1, 0, 0);
    }

    @Test
    void disconnectBurstHasBoundedWorkersAndQueueAndDoesNotRunOnCaller() throws Exception {
        var store = mock(DurableStore.class);
        var telemetry = mock(ExecutionTelemetry.class);
        var entered = new CountDownLatch(2);
        var release = new CountDownLatch(1);
        var done = new CountDownLatch(5);
        doAnswer(
                        call -> {
                            assertTrue(Thread.currentThread().isVirtual());
                            entered.countDown();
                            assertTrue(release.await(3, TimeUnit.SECONDS));
                            done.countDown();
                            return null;
                        })
                .when(store)
                .detach(any());
        try (var releases = new ConnectionReleases(store, telemetry, 3, 2)) {
            assertTrue(releases.release(binding(0)));
            assertTrue(releases.release(binding(1)));
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            for (int i = 2; i < 5; i++) assertTrue(releases.release(binding(i)));
            assertFalse(releases.release(binding(5)));
            verify(store, times(2)).detach(any());
            verify(telemetry).event("runtime.connection_release", "deferred");
            release.countDown();
            assertTrue(done.await(3, TimeUnit.SECONDS));
        } finally {
            release.countDown();
        }
        verify(store, never()).detach(binding(5));
    }

    @Test
    void failedReleaseDoesNotStopQueuedWorkAndShutdownUsesExpiryFallback() throws Exception {
        var store = mock(DurableStore.class);
        var telemetry = mock(ExecutionTelemetry.class);
        var done = new CountDownLatch(1);
        doThrow(new IllegalStateException("fixture database outage"))
                .when(store)
                .detach(binding(0));
        doAnswer(
                        call -> {
                            done.countDown();
                            return null;
                        })
                .when(store)
                .detach(binding(1));
        try (var releases = new ConnectionReleases(store, telemetry, 2, 1)) {
            assertTrue(releases.release(binding(0)));
            assertTrue(releases.release(binding(1)));
            assertTrue(done.await(3, TimeUnit.SECONDS));
            verify(telemetry).event("runtime.connection_release", "error");
            releases.close();
            assertFalse(releases.release(binding(2)));
        }
    }
}
