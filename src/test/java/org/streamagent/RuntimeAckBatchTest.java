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
import org.streamagent.runtime.SessionRuntime;

import java.util.*;
import java.util.concurrent.*;

class RuntimeAckBatchTest {
    @Test
    void queuedBurstUsesOneTransactionAtCountBound() throws Exception {
        try (var s = new Setup()) {
            var entered = new CountDownLatch(1);
            var release = new CountDownLatch(1);
            when(s.store.owns(s.binding))
                    .thenAnswer(
                            c -> {
                                entered.countDown();
                                assertTrue(release.await(3, TimeUnit.SECONDS));
                                return true;
                            });
            s.ack(1);
            assertTrue(entered.await(3, TimeUnit.SECONDS));
            try {
                for (int i = 2; i <= 16; i++) s.ack(i);
            } finally {
                release.countDown();
            }
            s.barrier();
            verify(s.store, times(1)).acknowledge(s.binding, 16, 20);
            verify(s.telemetry, times(1)).event("runtime.ack", "persisted");
        }
    }

    @Test
    void cumulativeAcknowledgementsPersistLatestAndSuppressDuplicates() throws Exception {
        try (var s = new Setup()) {
            for (int i = 1; i <= 10; i++) s.ack(i);
            verify(s.store, timeout(3000)).acknowledge(s.binding, 10, 20);
            for (int i = 0; i < 10; i++) s.ack(10);
            s.barrier();
            verify(s.store, never()).acknowledge(s.binding, 0, 20);
            verify(s.store, atMost(10)).acknowledge(eq(s.binding), anyLong(), eq(20L));
            verify(s.telemetry, times(20)).event("runtime.ack", "received");
        }
    }

    @Test
    void resumedCursorAckIsNotAssumedAlreadyDurable() throws Exception {
        try (var s = new Setup(20)) {
            s.ack(20);
            verify(s.store, timeout(3000)).acknowledge(s.binding, 20, 20);
        }
    }

    @Test
    void playbackFlushesAckBeforeCheckingCommittedReceipt() throws Exception {
        try (var s = new Setup()) {
            s.ack(5);
            s.input.onNext(
                    ClientEvent.newBuilder()
                            .setPlaybackAck(
                                    PlaybackAck.newBuilder().setGenerationId("run").setOutputSeq(1))
                            .build());
            verify(s.store, timeout(3000)).played(s.binding, "run", 1);
            var ordered = inOrder(s.store);
            ordered.verify(s.store).acknowledge(s.binding, 5, 20);
            ordered.verify(s.store).played(s.binding, "run", 1);
        }
    }

    @Test
    void ackBeyondSentCursorIsRejectedWithoutPersistence() throws Exception {
        try (var s = new Setup()) {
            s.ack(21);
            verify(s.response, timeout(3000))
                    .onNext(
                            argThat(
                                    e ->
                                            e.getType().equals("command.nack")
                                                    && e.getText().equals("invalid_event_ack")));
            verify(s.store, never()).acknowledge(any(), anyLong(), anyLong());
        }
    }

    private static class Setup implements AutoCloseable {
        final DurableStore store = mock(DurableStore.class);
        final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);
        final DurableStore.Binding binding = new DurableStore.Binding("ack-session", 1, 1, 20, 0);
        final ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        final SessionRuntime runtime;
        final io.grpc.stub.StreamObserver<ClientEvent> input;

        Setup() throws Exception {
            this(0);
        }

        Setup(long cursor) throws Exception {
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
                                    new DurableStore.ConnectionCheckpoint(20, Long.MAX_VALUE)));
            var events = new ArrayList<ServerEvent>();
            for (int i = 1; i <= 20; i++)
                events.add(
                        ServerEvent.newBuilder()
                                .setServerSeq(i)
                                .setType("text.delta")
                                .setText("x")
                                .build());
            when(log.read(anyString(), anyLong(), anyInt()))
                    .thenAnswer(c -> (long) c.getArgument(1) == 0 ? events : List.of());
            when(log.read(anyString(), anyLong(), anyInt(), anyLong())).thenReturn(List.of());
            when(audio.hydrate(any())).thenAnswer(c -> c.getArgument(0));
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
                            telemetry);
            input = runtime.connect(response);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId(binding.sessionId())
                                            .setResumeToken("token")
                                            .setClientStreamId("browser")
                                            .setLastServerSeq(cursor))
                            .build());
            assertTrue(ready.await(3, TimeUnit.SECONDS));
        }

        void ack(long seq) {
            input.onNext(
                    ClientEvent.newBuilder()
                            .setEventAck(EventAck.newBuilder().setServerSeq(seq))
                            .build());
        }

        void barrier() throws Exception {
            input.onNext(ClientEvent.newBuilder().setHeartbeat("barrier").build());
            verify(response, timeout(3000))
                    .onNext(
                            argThat(
                                    e ->
                                            e.getType().equals("heartbeat.pong")
                                                    && e.getRequestId().equals("barrier")));
        }

        public void close() {
            runtime.close();
        }
    }
}
