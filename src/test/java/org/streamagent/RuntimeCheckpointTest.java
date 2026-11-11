package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.grpc.stub.ServerCallStreamObserver;

import org.junit.jupiter.api.Test;
import org.streamagent.domain.security.SessionSecurity;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.output.OutputReadAdmission;
import org.streamagent.infrastructure.output.OutputResilienceSettings;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;
import org.streamagent.runtime.RuntimeMaintenanceSettings;
import org.streamagent.runtime.SessionRuntime;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

class RuntimeCheckpointTest {
    @Test
    void caughtUpResumeSkipsOutputReadButLaterCheckpointDeliversNewOutput() throws Exception {
        var s = new Setup();
        var allowOutput = new AtomicBoolean();
        var ready = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            Collection<DurableStore.Binding> bindings = call.getArgument(0);
                            var result =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var b : bindings)
                                result.put(
                                        b,
                                        new DurableStore.ConnectionCheckpoint(
                                                allowOutput.get() ? 1 : 0, Long.MAX_VALUE));
                            return result;
                        });
        var event =
                ServerEvent.newBuilder()
                        .setSessionId("empty-resume")
                        .setServerSeq(1)
                        .setType("text.delta")
                        .setText("new output")
                        .build();
        when(s.output.read("empty-resume", 0, 32, 1)).thenReturn(List.of(event));
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(true);
        doAnswer(
                        call -> {
                            ServerEvent e = call.getArgument(0);
                            if (e.getType().equals("session.ready")) ready.countDown();
                            if (e.getServerSeq() == 1) delivered.countDown();
                            return null;
                        })
                .when(response)
                .onNext(any());
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 25, 1000))) {
            runtime.connect(response)
                    .onNext(
                            ClientEvent.newBuilder()
                                    .setResume(
                                            ResumeRequest.newBuilder()
                                                    .setSessionId("empty-resume")
                                                    .setResumeToken("capability")
                                                    .setClientStreamId("stream")
                                                    .setIdentityToken("verified"))
                                    .build());
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            verify(s.output, never()).read(anyString(), anyLong(), anyInt());
            verify(s.output, never()).read(anyString(), anyLong(), anyInt(), anyLong());
            allowOutput.set(true);
            assertTrue(delivered.await(3, TimeUnit.SECONDS));
            verify(response, never()).onError(any());
        }
    }

    @SuppressWarnings("unchecked")
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void slowResumeHydrationCannotBeFlushedByTheFollowingReadyControl(boolean revoke)
            throws Exception {
        var s = new Setup();
        var reading = new CountDownLatch(1);
        var resumeRead = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var revoked = new AtomicBoolean();
        var hydrations = new AtomicInteger();
        when(s.store.owns(any())).thenAnswer(call -> !revoked.get());
        when(s.store.attach(anyString(), anyString(), anyString(), anyLong()))
                .thenReturn(new DurableStore.Binding("slow-resume", 1, 1, 1, 0));
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            if (revoked.get()) return Map.of();
                            var result =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var binding :
                                    (Collection<DurableStore.Binding>) call.getArgument(0))
                                result.put(
                                        binding,
                                        new DurableStore.ConnectionCheckpoint(1, Long.MAX_VALUE));
                            return result;
                        });
        when(s.output.read(anyString(), anyLong(), anyInt()))
                .thenAnswer(
                        call ->
                                (long) call.getArgument(1) == 0
                                        ? List.of(
                                                ServerEvent.newBuilder()
                                                        .setSessionId("slow-resume")
                                                        .setServerSeq(1)
                                                        .setType("audio.chunk")
                                                        .build())
                                        : List.of());
        when(s.output.read(anyString(), anyLong(), anyInt(), anyLong())).thenReturn(List.of());
        when(s.audio.hydrate(any()))
                .thenAnswer(
                        call -> {
                            hydrations.incrementAndGet();
                            reading.countDown();
                            assertTrue(resumeRead.await(3, TimeUnit.SECONDS));
                            Thread.sleep(150);
                            return ((ServerEvent) call.getArgument(0))
                                    .toBuilder()
                                            .setAudio(
                                                    com.google.protobuf.ByteString.copyFrom(
                                                            new byte[] {1, 2}))
                                            .build();
                        });
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(true);
        doAnswer(
                        call -> {
                            if (((ServerEvent) call.getArgument(0)).getType().equals("audio.chunk"))
                                delivered.countDown();
                            return null;
                        })
                .when(response)
                .onNext(any());
        doAnswer(
                        call -> {
                            closed.countDown();
                            return null;
                        })
                .when(response)
                .onError(any());
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(100),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 25, 100))) {
            runtime.connect(response)
                    .onNext(
                            ClientEvent.newBuilder()
                                    .setResume(
                                            ResumeRequest.newBuilder()
                                                    .setSessionId("slow-resume")
                                                    .setResumeToken("capability")
                                                    .setClientStreamId("stream")
                                                    .setIdentityToken("verified"))
                                    .build());
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            revoked.set(revoke);
            resumeRead.countDown();
            if (revoke) {
                assertTrue(closed.await(3, TimeUnit.SECONDS));
                assertEquals(1, delivered.getCount());
            } else assertTrue(delivered.await(3, TimeUnit.SECONDS));
            assertEquals(1, hydrations.get());
        } finally {
            resumeRead.countDown();
        }
    }

    @SuppressWarnings("unchecked")
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void slowHydrationWaitsForFreshAuthorizationWithoutDownloadingAgain(boolean revoke)
            throws Exception {
        var s = new Setup();
        var reading = new CountDownLatch(1);
        var resumeRead = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var revoked = new AtomicBoolean();
        var hydrations = new AtomicInteger();
        when(s.output.read(anyString(), anyLong(), anyInt())).thenReturn(List.of());
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            if (revoked.get()) return Map.of();
                            var result =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var binding :
                                    (Collection<DurableStore.Binding>) call.getArgument(0))
                                result.put(
                                        binding,
                                        new DurableStore.ConnectionCheckpoint(1, Long.MAX_VALUE));
                            return result;
                        });
        when(s.output.read(anyString(), anyLong(), anyInt(), anyLong()))
                .thenAnswer(
                        call ->
                                (long) call.getArgument(1) == 0
                                        ? List.of(
                                                ServerEvent.newBuilder()
                                                        .setSessionId("slow-object")
                                                        .setServerSeq(1)
                                                        .setType("audio.chunk")
                                                        .build())
                                        : List.of());
        when(s.audio.hydrate(any()))
                .thenAnswer(
                        call -> {
                            hydrations.incrementAndGet();
                            reading.countDown();
                            assertTrue(resumeRead.await(3, TimeUnit.SECONDS));
                            Thread.sleep(150);
                            return ((ServerEvent) call.getArgument(0))
                                    .toBuilder()
                                            .setAudio(
                                                    com.google.protobuf.ByteString.copyFrom(
                                                            new byte[] {1, 2}))
                                            .build();
                        });
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(true);
        doAnswer(
                        call -> {
                            if (((ServerEvent) call.getArgument(0)).getType().equals("audio.chunk"))
                                delivered.countDown();
                            return null;
                        })
                .when(response)
                .onNext(any());
        doAnswer(
                        call -> {
                            closed.countDown();
                            return null;
                        })
                .when(response)
                .onError(any());
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(100),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 25, 100))) {
            runtime.connect(response)
                    .onNext(
                            ClientEvent.newBuilder()
                                    .setResume(
                                            ResumeRequest.newBuilder()
                                                    .setSessionId("slow-object")
                                                    .setResumeToken("capability")
                                                    .setClientStreamId("stream")
                                                    .setIdentityToken("verified"))
                                    .build());
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            revoked.set(revoke);
            resumeRead.countDown();
            if (revoke) {
                assertTrue(closed.await(3, TimeUnit.SECONDS));
                assertEquals(1, delivered.getCount());
            } else
                assertTrue(
                        delivered.await(3, TimeUnit.SECONDS),
                        "downloaded audio must progress after a fresh checkpoint");
            assertEquals(
                    1, hydrations.get(), "fresh authorization must reuse already downloaded bytes");
        } finally {
            resumeRead.countDown();
        }
    }

    static final class Setup {
        final DurableStore store = mock(DurableStore.class);
        final OutputLog output = mock(OutputLog.class);
        final AudioStorage audio = mock(AudioStorage.class);
        final SessionSecurity security = mock(SessionSecurity.class);
        final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);
        final SessionSecurity.Identity identity =
                new SessionSecurity.Identity(
                        "team",
                        "alice",
                        Set.of("runs:read", "runs:execute"),
                        Map.of(),
                        System.currentTimeMillis() + 60000);

        Setup() {
            when(security.enabled()).thenReturn(true);
            when(security.currentCaller(anyString(), anyString(), anyString(), anyBoolean()))
                    .thenReturn(identity);
            when(store.owns(any())).thenReturn(true);
            when(store.connectionRenewMs()).thenReturn(Long.MAX_VALUE);
            when(store.attach(anyString(), anyString(), anyString(), anyLong()))
                    .thenAnswer(call -> new DurableStore.Binding(call.getArgument(0), 1, 1, 0, 0));
            when(audio.hydrate(any())).thenAnswer(call -> call.getArgument(0));
        }

        TransportSettings settings() {
            return settings(30000);
        }

        TransportSettings settings(long ackTimeout) {
            return new TransportSettings(
                    256,
                    128,
                    4194304,
                    32768,
                    20,
                    40,
                    15000,
                    45000,
                    10000,
                    ackTimeout,
                    2000,
                    30000,
                    10000);
        }
    }

    @SuppressWarnings("unchecked")
    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(booleans = {false, true})
    void deferredReadKeepsConnectionAndCursorUntilContinuousReplayCanProceed(boolean revoke)
            throws Exception {
        var s = new Setup();
        var limits = new OutputResilienceSettings(1, 1, 100, 100, 1, 1, 1, 25);
        var admission = new OutputReadAdmission(limits);
        admission.read(() -> null);
        var deferred =
                assertThrows(OutputReadAdmission.Deferred.class, () -> admission.read(() -> null));
        var permitted = new AtomicBoolean();
        var rejected = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var errors = new AtomicInteger();
        var closed = new CountDownLatch(1);
        var revoked = new AtomicBoolean();
        var sequences = new CopyOnWriteArrayList<Long>();
        when(s.output.read(anyString(), anyLong(), anyInt()))
                .thenAnswer(
                        call -> {
                            rejected.countDown();
                            throw deferred;
                        });
        when(s.output.read(anyString(), anyLong(), anyInt(), anyLong()))
                .thenAnswer(
                        call -> {
                            if (!permitted.get()) {
                                rejected.countDown();
                                throw deferred;
                            }
                            long after = call.getArgument(1);
                            assertEquals(0, after);
                            return List.of(
                                    ServerEvent.newBuilder()
                                            .setServerSeq(1)
                                            .setSessionId("deferred")
                                            .setType("text.delta")
                                            .setText("continuous")
                                            .build());
                        });
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            if (revoked.get()) return Map.of();
                            var rows =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var b : (Collection<DurableStore.Binding>) call.getArgument(0))
                                rows.put(
                                        b,
                                        new DurableStore.ConnectionCheckpoint(1, Long.MAX_VALUE));
                            return rows;
                        });
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(true);
        doAnswer(
                        call -> {
                            ServerEvent event = call.getArgument(0);
                            if (event.getServerSeq() > 0) {
                                sequences.add(event.getServerSeq());
                                delivered.countDown();
                            }
                            return null;
                        })
                .when(response)
                .onNext(any());
        doAnswer(
                        call -> {
                            errors.incrementAndGet();
                            closed.countDown();
                            return null;
                        })
                .when(response)
                .onError(any());
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 25, 1000))) {
            runtime.connect(response)
                    .onNext(
                            ClientEvent.newBuilder()
                                    .setResume(
                                            ResumeRequest.newBuilder()
                                                    .setSessionId("deferred")
                                                    .setResumeToken("capability")
                                                    .setClientStreamId("stream")
                                                    .setIdentityToken("verified"))
                                    .build());
            assertTrue(rejected.await(3, TimeUnit.SECONDS));
            assertTrue(sequences.isEmpty());
            assertEquals(0, errors.get());
            if (revoke) {
                revoked.set(true);
                assertTrue(closed.await(3, TimeUnit.SECONDS));
                assertTrue(sequences.isEmpty());
            } else {
                permitted.set(true);
                assertTrue(delivered.await(3, TimeUnit.SECONDS));
                assertEquals(List.of(1L), sequences);
                assertEquals(0, errors.get());
            }
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void idleConnectionsShareBoundedBatchesWithoutRepeatingPolicyOrOutputReads() throws Exception {
        var s = new Setup();
        int count = 100;
        var ready = new CountDownLatch(count);
        var checked = new CountDownLatch(count);
        var measured = new AtomicBoolean();
        var seen = ConcurrentHashMap.<String>newKeySet();
        var active = new AtomicInteger();
        var maximum = new AtomicInteger();
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            int concurrent = active.incrementAndGet();
                            maximum.accumulateAndGet(concurrent, Math::max);
                            try {
                                Collection<DurableStore.Binding> bindings = call.getArgument(0);
                                assertTrue(bindings.size() <= 16);
                                var result =
                                        new HashMap<
                                                DurableStore.Binding,
                                                DurableStore.ConnectionCheckpoint>();
                                for (var b : bindings) {
                                    result.put(
                                            b,
                                            new DurableStore.ConnectionCheckpoint(
                                                    0, Long.MAX_VALUE));
                                    if (measured.get() && seen.add(b.sessionId()))
                                        checked.countDown();
                                }
                                return result;
                            } finally {
                                active.decrementAndGet();
                            }
                        });
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 1000, 1000))) {
            for (int i = 0; i < count; i++) {
                ServerCallStreamObserver<ServerEvent> response =
                        mock(ServerCallStreamObserver.class);
                when(response.isReady()).thenReturn(true);
                doAnswer(
                                call -> {
                                    ServerEvent e = call.getArgument(0);
                                    if (e.getType().equals("session.ready")) ready.countDown();
                                    return null;
                                })
                        .when(response)
                        .onNext(any());
                runtime.connect(response)
                        .onNext(
                                ClientEvent.newBuilder()
                                        .setResume(
                                                ResumeRequest.newBuilder()
                                                        .setSessionId("s" + i)
                                                        .setResumeToken("capability")
                                                        .setClientStreamId("stream")
                                                        .setIdentityToken("verified"))
                                        .build());
            }
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            clearInvocations(s.store, s.output, s.security);
            measured.set(true);
            assertTrue(checked.await(3, TimeUnit.SECONDS));
            assertTrue(maximum.get() <= 1);
            verify(s.store, never()).owns(any());
            verify(s.store, never()).highWater(anyString());
            verify(s.security, never())
                    .requireCaller(anyString(), any(), anyString(), anyBoolean());
            verify(s.output, never()).read(anyString(), anyLong(), anyInt());
            verify(s.output, never()).read(anyString(), anyLong(), anyInt(), anyLong());
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void blockedConsumerDoesNotSpinTheWorkConservingMaintenanceLoop() throws Exception {
        var s = new Setup();
        var first = new CountDownLatch(1);
        var reads = new AtomicInteger();
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            reads.incrementAndGet();
                            first.countDown();
                            Collection<DurableStore.Binding> bindings = call.getArgument(0);
                            var result =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var b : bindings)
                                result.put(
                                        b,
                                        new DurableStore.ConnectionCheckpoint(0, Long.MAX_VALUE));
                            return result;
                        });
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(false);
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 100, 1000))) {
            runtime.connect(response)
                    .onNext(
                            ClientEvent.newBuilder()
                                    .setResume(
                                            ResumeRequest.newBuilder()
                                                    .setSessionId("blocked")
                                                    .setResumeToken("capability")
                                                    .setClientStreamId("stream")
                                                    .setIdentityToken("verified"))
                                    .build());
            assertTrue(first.await(3, TimeUnit.SECONDS));
            Thread.sleep(250);
            assertTrue(reads.get() <= 4, "maintenance must remain paced under backpressure");
            verify(response, never()).onNext(any());
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void recentCheckpointAnswersPureHeartbeatsWithoutPolicyQueries() throws Exception {
        var s = new Setup();
        var draining = new CountDownLatch(1);
        var pongs = new CountDownLatch(100);
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            Collection<DurableStore.Binding> bindings = call.getArgument(0);
                            var result =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var b : bindings)
                                result.put(
                                        b,
                                        new DurableStore.ConnectionCheckpoint(1, Long.MAX_VALUE));
                            return result;
                        });
        when(s.output.read(anyString(), anyLong(), anyInt(), anyLong()))
                .thenAnswer(
                        call -> {
                            draining.countDown();
                            return List.of();
                        });
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(true);
        doAnswer(
                        call -> {
                            ServerEvent e = call.getArgument(0);
                            if (e.getType().equals("heartbeat.pong")) pongs.countDown();
                            return null;
                        })
                .when(response)
                .onNext(any());
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 25, 1000))) {
            var input = runtime.connect(response);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId("pongs")
                                            .setResumeToken("capability")
                                            .setClientStreamId("stream")
                                            .setIdentityToken("verified"))
                            .build());
            assertTrue(draining.await(3, TimeUnit.SECONDS));
            clearInvocations(s.store, s.security);
            for (int i = 0; i < 100; i++)
                input.onNext(ClientEvent.newBuilder().setHeartbeat("heartbeat-" + i).build());
            assertTrue(pongs.await(3, TimeUnit.SECONDS));
            verify(s.store, never()).owns(any());
            verify(s.security, never())
                    .requireCaller(anyString(), any(), anyString(), anyBoolean());
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void heartbeatCannotFlushQueuedResourceOutputAfterItsConnectionWasFenced() throws Exception {
        var s = new Setup();
        var queued = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var writable = new AtomicBoolean(true);
        var revoked = new AtomicBoolean();
        var events = new CopyOnWriteArrayList<ServerEvent>();
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            if (revoked.get()) return Map.of();
                            Collection<DurableStore.Binding> bindings = call.getArgument(0);
                            var result =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var b : bindings)
                                result.put(
                                        b,
                                        new DurableStore.ConnectionCheckpoint(1, Long.MAX_VALUE));
                            return result;
                        });
        when(s.output.read(anyString(), anyLong(), anyInt(), anyLong()))
                .thenReturn(
                        List.of(
                                ServerEvent.newBuilder()
                                        .setSessionId("queued")
                                        .setServerSeq(1)
                                        .setText("queued private output")
                                        .build()));
        when(s.audio.hydrate(any()))
                .thenAnswer(
                        call -> {
                            writable.set(false);
                            return call.getArgument(0);
                        });
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady())
                .thenAnswer(
                        call -> {
                            boolean value = writable.get();
                            if (!value) queued.countDown();
                            return value;
                        });
        doAnswer(
                        call -> {
                            events.add(call.getArgument(0));
                            return null;
                        })
                .when(response)
                .onNext(any());
        doAnswer(
                        call -> {
                            closed.countDown();
                            return null;
                        })
                .when(response)
                .onError(any());
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 25, 1000))) {
            var input = runtime.connect(response);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId("queued")
                                            .setResumeToken("capability")
                                            .setClientStreamId("stream")
                                            .setIdentityToken("verified"))
                            .build());
            assertTrue(queued.await(3, TimeUnit.SECONDS));
            when(s.store.owns(any())).thenReturn(false);
            revoked.set(true);
            writable.set(true);
            input.onNext(
                    ClientEvent.newBuilder().setHeartbeat("must not flush old output").build());
            assertTrue(closed.await(3, TimeUnit.SECONDS));
            assertTrue(
                    events.stream()
                            .noneMatch(
                                    e ->
                                            e.getServerSeq() > 0
                                                    || e.getType().equals("heartbeat.pong")));
        }
    }

    @SuppressWarnings("unchecked")
    @Test
    void delayedStorageCannotPublishOutputUsingAnExpiredCheckpoint() throws Exception {
        var s = new Setup();
        var reading = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var revoked = new AtomicBoolean();
        var events = new CopyOnWriteArrayList<ServerEvent>();
        when(s.store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            if (revoked.get()) return Map.of();
                            Collection<DurableStore.Binding> bindings = call.getArgument(0);
                            var result =
                                    new HashMap<
                                            DurableStore.Binding,
                                            DurableStore.ConnectionCheckpoint>();
                            for (var b : bindings)
                                result.put(
                                        b,
                                        new DurableStore.ConnectionCheckpoint(1, Long.MAX_VALUE));
                            return result;
                        });
        when(s.output.read(anyString(), anyLong(), anyInt(), anyLong()))
                .thenAnswer(
                        call -> {
                            reading.countDown();
                            Thread.sleep(250);
                            return List.of(
                                    ServerEvent.newBuilder()
                                            .setSessionId("delayed")
                                            .setServerSeq(1)
                                            .setText("must not leak")
                                            .build());
                        });
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(true);
        doAnswer(
                        call -> {
                            events.add(call.getArgument(0));
                            return null;
                        })
                .when(response)
                .onNext(any());
        doAnswer(
                        call -> {
                            closed.countDown();
                            return null;
                        })
                .when(response)
                .onError(any());
        try (var runtime =
                new SessionRuntime(
                        s.store,
                        s.output,
                        s.audio,
                        s.settings(),
                        s.telemetry,
                        s.security,
                        new RuntimeMaintenanceSettings(16, 1, 25, 100))) {
            runtime.connect(response)
                    .onNext(
                            ClientEvent.newBuilder()
                                    .setResume(
                                            ResumeRequest.newBuilder()
                                                    .setSessionId("delayed")
                                                    .setResumeToken("capability")
                                                    .setClientStreamId("stream")
                                                    .setIdentityToken("verified"))
                                    .build());
            assertTrue(reading.await(3, TimeUnit.SECONDS));
            revoked.set(true);
            assertTrue(closed.await(3, TimeUnit.SECONDS));
            assertTrue(
                    events.stream()
                            .noneMatch(
                                    e ->
                                            e.getServerSeq() > 0
                                                    || e.getText().contains("must not leak")));
        }
    }
}
