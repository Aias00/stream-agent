package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.grpc.stub.ServerCallStreamObserver;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;
import org.streamagent.runtime.RuntimeMaintenanceSettings;
import org.streamagent.runtime.SessionRuntime;

import java.util.*;
import java.util.concurrent.*;

class RuntimeHeartbeatBatchTest {
    @Test
    void deferredRenewalKeepsItsDueTimeAndRetriesWithBackoff() throws Exception {
        try (var s = new Setup(new RuntimeMaintenanceSettings(16, 1, 25, 1000))) {
            var connections =
                    (Collection<?>)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    s.runtime, "attached");
            var connection = connections.iterator().next();
            long old = System.nanoTime() - TimeUnit.SECONDS.toNanos(2);
            var calls = new CopyOnWriteArrayList<Long>();
            var deferred = new CountDownLatch(1);
            var renewed = new CountDownLatch(1);
            var seenStamp = new java.util.concurrent.atomic.AtomicLong();
            doAnswer(
                            call -> {
                                seenStamp.set(
                                        (long)
                                                org.springframework.test.util.ReflectionTestUtils
                                                        .getField(
                                                                connection, "connectionRenewedAt"));
                                deferred.countDown();
                                return null;
                            })
                    .when(s.telemetry)
                    .event("runtime.connection_renewal", "deferred");
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            call -> {
                                Collection<?> renewing = call.getArgument(1);
                                boolean confirmed = false;
                                if (!renewing.isEmpty()) {
                                    calls.add(System.nanoTime());
                                    confirmed = calls.size() > 1;
                                    if (confirmed) renewed.countDown();
                                }
                                return Map.of(
                                        s.binding,
                                        new DurableStore.ConnectionCheckpoint(
                                                0, Long.MAX_VALUE, System.nanoTime(), confirmed));
                            });
            org.springframework.test.util.ReflectionTestUtils.setField(
                    connection, "nextPollAt", System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
            org.springframework.test.util.ReflectionTestUtils.setField(
                    connection, "connectionRenewedAt", old);
            when(s.store.connectionRenewMs()).thenReturn(1000L);
            assertTrue(deferred.await(3, TimeUnit.SECONDS));
            assertEquals(old, seenStamp.get());
            assertTrue(renewed.await(3, TimeUnit.SECONDS));
            assertTrue(calls.get(1) - calls.get(0) >= TimeUnit.MILLISECONDS.toNanos(75));
            verify(s.response, never()).onError(any());
        }
    }

    @Test
    void staleHeartbeatWaitsForBatchWithoutPerConnectionAuthorizationQueries() throws Exception {
        try (var s = new Setup()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            c -> {
                                entered.countDown();
                                assertTrue(release.await(3, TimeUnit.SECONDS));
                                return Map.of(
                                        s.binding,
                                        new DurableStore.ConnectionCheckpoint(0, Long.MAX_VALUE));
                            });
            try {
                s.heartbeat("probe");
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                verify(s.store, never()).owns(s.binding);
                verify(s.response, never())
                        .onNext(argThat(e -> e.getType().equals("heartbeat.pong")));
            } finally {
                release.countDown();
            }
            s.awaitPong("probe");
            verify(s.store, never()).owns(s.binding);
            s.heartbeat("cached");
            s.awaitPong("cached");
            verify(s.store, never()).owns(s.binding);
            verify(s.telemetry).event("runtime.heartbeat", "checkpoint_miss");
            verify(s.telemetry).event("runtime.heartbeat", "checkpoint_hit");
        }
    }

    @Test
    void renewalDeadlineIsNotPostponedByOutputPollBackoff() throws Exception {
        try (var s = new Setup()) {
            s.input.onNext(
                    ClientEvent.newBuilder().setResume(ResumeRequest.getDefaultInstance()).build());
            verify(s.response, timeout(2000))
                    .onNext(
                            argThat(
                                    e ->
                                            e.getType().equals("command.nack")
                                                    && e.getText().equals("already_attached")));
            var connections =
                    (Collection<?>)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    s.runtime, "attached");
            var connection = connections.iterator().next();
            when(s.store.connectionRenewMs()).thenReturn(1000L);
            org.springframework.test.util.ReflectionTestUtils.setField(
                    connection,
                    "connectionRenewedAt",
                    System.nanoTime() - TimeUnit.SECONDS.toNanos(2));
            org.springframework.test.util.ReflectionTestUtils.setField(
                    connection, "nextPollAt", System.nanoTime() + TimeUnit.SECONDS.toNanos(20));
            var busy =
                    (java.util.concurrent.atomic.AtomicBoolean)
                            org.springframework.test.util.ReflectionTestUtils.getField(
                                    connection, "drainPending");
            busy.set(true);
            clearInvocations(s.store);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    s.runtime, "scheduleMaintenance");
            verify(s.store, never()).connectionCheckpoints(anyCollection(), anyCollection());
            busy.set(false);
            org.springframework.test.util.ReflectionTestUtils.invokeMethod(
                    s.runtime, "scheduleMaintenance");
            verify(s.store, timeout(2000))
                    .connectionCheckpoints(
                            argThat(c -> c.contains(s.binding)),
                            argThat(c -> c.contains(s.binding)));
        }
    }

    @Test
    void slowBackgroundBatchCannotOccupyTheHeartbeatReadLane() throws Exception {
        try (var s = new Setup(new RuntimeMaintenanceSettings(1, 1, 100, 1000))) {
            var other = new DurableStore.Binding("locked-renewal", 1, 1, 0, 0);
            when(s.store.connectionRenewMs()).thenReturn(100L);
            when(s.store.attach(eq(other.sessionId()), anyString(), anyString(), anyLong()))
                    .thenReturn(other);
            when(s.store.owns(other)).thenReturn(true);
            var blocked = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            c -> {
                                Collection<DurableStore.Binding> bindings = c.getArgument(0);
                                if (bindings.contains(other)) {
                                    blocked.countDown();
                                    assertTrue(release.await(6, TimeUnit.SECONDS));
                                }
                                var result =
                                        new HashMap<
                                                DurableStore.Binding,
                                                DurableStore.ConnectionCheckpoint>();
                                for (var binding : bindings)
                                    result.put(
                                            binding,
                                            new DurableStore.ConnectionCheckpoint(
                                                    0, Long.MAX_VALUE, System.nanoTime()));
                                return result;
                            });
            ServerCallStreamObserver<ServerEvent> otherResponse =
                    mock(ServerCallStreamObserver.class);
            when(otherResponse.isReady()).thenReturn(true);
            var input = s.runtime.connect(otherResponse);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId(other.sessionId())
                                            .setResumeToken("token")
                                            .setClientStreamId("browser"))
                            .build());
            try {
                assertTrue(blocked.await(3, TimeUnit.SECONDS));
                Thread.sleep(1100);
                clearInvocations(s.store);
                s.heartbeat("priority");
                s.awaitPong("priority");
                verify(s.store)
                        .connectionCheckpoints(
                                argThat(c -> c.equals(List.of(s.binding))),
                                argThat(Collection::isEmpty));
                verify(s.store, never()).owns(s.binding);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void quotaLockWaitBeforeMetadataReadDoesNotAgeAFreshCheckpoint() throws Exception {
        try (var s = new Setup()) {
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            c -> {
                                Thread.sleep(
                                        1200); // Time spent obtaining renewal locks, before reading
                                // authoritative metadata.
                                return Map.of(
                                        s.binding,
                                        new DurableStore.ConnectionCheckpoint(
                                                0, Long.MAX_VALUE, System.nanoTime()));
                            });
            s.heartbeat("after-lock-wait");
            s.awaitPong("after-lock-wait");
            verify(s.store, never()).owns(s.binding);
        }
    }

    @Test
    void genuinelySlowMetadataReadStillCannotAuthorizeHeartbeat() throws Exception {
        try (var s = new Setup()) {
            var calls = new java.util.concurrent.atomic.AtomicInteger();
            var allowFresh = new CountDownLatch(1);
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            c -> {
                                if (calls.incrementAndGet() == 1) {
                                    long started = System.nanoTime();
                                    Thread.sleep(1200);
                                    return Map.of(
                                            s.binding,
                                            new DurableStore.ConnectionCheckpoint(
                                                    0, Long.MAX_VALUE, started));
                                }
                                assertTrue(allowFresh.await(3, TimeUnit.SECONDS));
                                return Map.of(
                                        s.binding,
                                        new DurableStore.ConnectionCheckpoint(
                                                0, Long.MAX_VALUE, System.nanoTime()));
                            });
            try {
                s.heartbeat("old-read");
                verify(s.telemetry, timeout(2500)).event("runtime.connection_checkpoint", "stale");
                verify(s.response, never())
                        .onNext(argThat(e -> e.getType().equals("heartbeat.pong")));
            } finally {
                allowFresh.countDown();
            }
            s.awaitPong("old-read");
            verify(s.store, never()).owns(s.binding);
        }
    }

    @Test
    void overlappingHeartbeatsShareTheBatchInsteadOfFanOutQueries() throws Exception {
        try (var s = new Setup()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            c -> {
                                entered.countDown();
                                assertTrue(release.await(3, TimeUnit.SECONDS));
                                return Map.of(
                                        s.binding,
                                        new DurableStore.ConnectionCheckpoint(0, Long.MAX_VALUE));
                            });
            try {
                s.heartbeat("one");
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                s.heartbeat("two");
                s.heartbeat("three");
                s.heartbeat("four");
                verify(s.telemetry, timeout(2000).times(4))
                        .event("runtime.heartbeat", "checkpoint_miss");
                verify(s.store, never()).owns(s.binding);
            } finally {
                release.countDown();
            }
            for (var id : List.of("one", "two", "three", "four")) s.awaitPong(id);
            verify(s.store, never()).owns(s.binding);
        }
    }

    @Test
    void pendingHeartbeatQueueIsBounded() throws Exception {
        try (var s = new Setup()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            c -> {
                                entered.countDown();
                                assertTrue(release.await(3, TimeUnit.SECONDS));
                                return Map.of(
                                        s.binding,
                                        new DurableStore.ConnectionCheckpoint(0, Long.MAX_VALUE));
                            });
            try {
                s.heartbeat("0");
                assertTrue(entered.await(2, TimeUnit.SECONDS));
                for (int i = 1; i < 9; i++) s.heartbeat(Integer.toString(i));
                verify(s.response, timeout(2000)).onError(any());
                verify(s.store, never()).owns(s.binding);
            } finally {
                release.countDown();
            }
        }
    }

    @Test
    void blockedOutputDoesNotTurnHeartbeatsIntoFullAuthorizationReads() throws Exception {
        try (var s = new Setup()) {
            when(s.response.isReady()).thenReturn(false);
            s.heartbeat("blocked");
            verify(s.store, timeout(2000)).connectionCheckpoints(anyCollection(), anyCollection());
            verify(s.response, never()).onNext(argThat(e -> e.getType().equals("heartbeat.pong")));
            when(s.response.isReady()).thenReturn(true);
            s.heartbeat("ready");
            s.awaitPong("blocked");
            s.awaitPong("ready");
            verify(s.store, never()).owns(s.binding);
        }
    }

    @Test
    void revokedBindingCannotReplyToQueuedHeartbeat() throws Exception {
        try (var s = new Setup()) {
            when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenReturn(Map.of());
            s.heartbeat("revoked");
            verify(s.response, timeout(3000)).onError(any());
            verify(s.response, never()).onNext(argThat(e -> e.getType().equals("heartbeat.pong")));
            verify(s.store, never()).owns(s.binding);
        }
    }

    @Test
    void oversizedHeartbeatIsRejectedWithoutTouchingDatabase() throws Exception {
        try (var s = new Setup()) {
            s.heartbeat("x".repeat(65));
            verify(s.response, timeout(3000)).onError(any());
            verify(s.store, never()).owns(s.binding);
        }
    }

    private static class Setup implements AutoCloseable {
        final DurableStore store = mock(DurableStore.class);
        final DurableStore.Binding binding =
                new DurableStore.Binding("heartbeat-session", 1, 1, 0, 0);
        final ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);
        final SessionRuntime runtime;
        final io.grpc.stub.StreamObserver<ClientEvent> input;

        Setup() throws Exception {
            this(new RuntimeMaintenanceSettings(16, 1, 1000, 1000));
        }

        Setup(RuntimeMaintenanceSettings maintenance) throws Exception {
            var log = mock(OutputLog.class);
            var audio = mock(AudioStorage.class);
            when(store.attach(anyString(), anyString(), anyString(), anyLong()))
                    .thenReturn(binding);
            when(store.owns(binding)).thenReturn(true);
            when(store.connectionRenewMs()).thenReturn(Long.MAX_VALUE);
            when(store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenReturn(
                            Map.of(
                                    binding,
                                    new DurableStore.ConnectionCheckpoint(0, Long.MAX_VALUE)));
            when(log.read(anyString(), anyLong(), anyInt())).thenReturn(List.of());
            when(log.read(anyString(), anyLong(), anyInt(), anyLong())).thenReturn(List.of());
            when(response.isReady()).thenReturn(true);
            var ready = new CountDownLatch(1);
            doAnswer(
                            c -> {
                                if (((ServerEvent) c.getArgument(0))
                                        .getType()
                                        .equals("session.ready")) ready.countDown();
                                return null;
                            })
                    .when(response)
                    .onNext(any());
            runtime =
                    new SessionRuntime(
                            store,
                            log,
                            audio,
                            new TransportSettings(
                                    16, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000,
                                    2000, 30000, 10000),
                            telemetry,
                            null,
                            maintenance);
            input = runtime.connect(response);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId(binding.sessionId())
                                            .setResumeToken("token")
                                            .setClientStreamId("browser"))
                            .build());
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            clearInvocations(store);
        }

        void heartbeat(String id) {
            input.onNext(ClientEvent.newBuilder().setHeartbeat(id).build());
        }

        void awaitPong(String id) {
            verify(response, timeout(3000))
                    .onNext(
                            argThat(
                                    e ->
                                            e.getType().equals("heartbeat.pong")
                                                    && e.getRequestId().equals(id)));
        }

        public void close() {
            runtime.close();
        }
    }
}
