package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import io.grpc.stub.ServerCallStreamObserver;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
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
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;

class RuntimeOutputNotificationTest {
    @SuppressWarnings("unchecked")
    @ParameterizedTest
    @ValueSource(booleans = {false, true})
    void coalescedWakeupsAndMissedNotificationsBothRecoverThroughAuthorizedSequences(boolean notify)
            throws Exception {
        var store = mock(DurableStore.class);
        var log = mock(OutputLog.class);
        var audio = mock(AudioStorage.class);
        var binding = new DurableStore.Binding("notified-session", 1, 1, 0, 0);
        var high = new AtomicLong();
        var callback = new AtomicReference<BiConsumer<String, Long>>();
        var unsubscribed = new AtomicBoolean();
        var blockCheck = new AtomicBoolean();
        var checking = new CountDownLatch(1);
        var resumeCheck = new CountDownLatch(1);
        when(log.subscribe(any()))
                .thenAnswer(
                        call -> {
                            callback.set(call.getArgument(0));
                            return (AutoCloseable) () -> unsubscribed.set(true);
                        });
        when(log.notificationsActive()).thenReturn(true);
        when(store.connectionRenewMs()).thenReturn(Long.MAX_VALUE);
        when(store.attach(anyString(), anyString(), anyString(), anyLong())).thenReturn(binding);
        when(store.owns(binding)).thenReturn(true);
        when(store.hasActiveRun(binding.sessionId())).thenReturn(true);
        when(store.connectionCheckpoints(anyCollection(), anyCollection()))
                .thenAnswer(
                        call -> {
                            long observed = high.get();
                            if (blockCheck.getAndSet(false)) {
                                checking.countDown();
                                assertTrue(resumeCheck.await(3, TimeUnit.SECONDS));
                            }
                            return Map.of(
                                    binding,
                                    new DurableStore.ConnectionCheckpoint(
                                            observed, Long.MAX_VALUE));
                        });
        when(log.read(anyString(), anyLong(), anyInt())).thenReturn(List.of());
        var event =
                ServerEvent.newBuilder()
                        .setSessionId(binding.sessionId())
                        .setServerSeq(1)
                        .setType("text.delta")
                        .setText("committed")
                        .build();
        when(log.read(anyString(), anyLong(), anyInt(), anyLong()))
                .thenAnswer(
                        call ->
                                (long) call.getArgument(1) == 0 && (long) call.getArgument(3) >= 1
                                        ? List.of(event)
                                        : List.of());
        when(audio.hydrate(any())).thenAnswer(call -> call.getArgument(0));
        ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        when(response.isReady()).thenReturn(true);
        var ready = new CountDownLatch(1);
        var delivered = new CountDownLatch(1);
        var sequences = new CopyOnWriteArrayList<Long>();
        doAnswer(
                        call -> {
                            var e = (ServerEvent) call.getArgument(0);
                            if (e.getType().equals("session.ready")) ready.countDown();
                            if (e.getServerSeq() > 0) {
                                sequences.add(e.getServerSeq());
                                delivered.countDown();
                            }
                            return null;
                        })
                .when(response)
                .onNext(any());
        var settings =
                new TransportSettings(
                        16, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 30000, 2000, 30000,
                        10000);
        try (var runtime =
                new SessionRuntime(
                        store,
                        log,
                        audio,
                        settings,
                        mock(ExecutionTelemetry.class),
                        null,
                        new RuntimeMaintenanceSettings(16, 1, 1000, 1000))) {
            var input = runtime.connect(response);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId(binding.sessionId())
                                            .setResumeToken("capability")
                                            .setClientStreamId("browser"))
                            .build());
            assertTrue(ready.await(3, TimeUnit.SECONDS));
            clearInvocations(store);
            Thread.sleep(250);
            verify(store, atMost(1)).connectionCheckpoints(anyCollection(), anyCollection());
            // Even a huge advisory sequence does not authorize content absent from the SQL
            // checkpoint.
            callback.get().accept(binding.sessionId(), Long.MAX_VALUE);
            Thread.sleep(150);
            assertTrue(sequences.isEmpty());
            if (notify) {
                blockCheck.set(true);
                callback.get().accept(binding.sessionId(), 1L);
                assertTrue(checking.await(3, TimeUnit.SECONDS));
                high.set(1);
                for (int i = 0; i < 1000; i++) callback.get().accept(binding.sessionId(), 1L);
                resumeCheck.countDown();
            } else high.set(1);
            assertTrue(delivered.await(notify ? 500 : 3000, TimeUnit.MILLISECONDS));
            assertEquals(List.of(1L), sequences);
            input.onError(new IllegalStateException("test disconnect"));
        } finally {
            resumeCheck.countDown();
        }
        assertTrue(unsubscribed.get());
    }
}
