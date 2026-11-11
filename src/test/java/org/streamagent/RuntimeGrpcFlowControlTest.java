package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.protobuf.ByteString;

import io.grpc.Status;
import io.grpc.stub.ServerCallStreamObserver;
import io.grpc.stub.StreamObserver;

import org.junit.jupiter.api.Test;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.AudioStorage;
import org.streamagent.infrastructure.output.OutputLog;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;
import org.streamagent.runtime.*;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BooleanSupplier;

class RuntimeGrpcFlowControlTest {
    @Test
    void settingsRejectInvalidBudgets() {
        for (long ms : new long[] {0, 99, 300001})
            assertThrows(
                    IllegalArgumentException.class, () -> new GrpcFlowControlSettings(ms, 16384));
        for (int bytes : new int[] {0, 16383, 67108865})
            assertThrows(
                    IllegalArgumentException.class, () -> new GrpcFlowControlSettings(100, bytes));
        assertEquals(4194304, new GrpcFlowControlSettings().maxUnackedBytes());
    }

    @Test
    void unsentOutputUsesReadinessDeadlineNotAckDeadline() throws Exception {
        try (var f = new Fixture(List.of(text(1, "first")), 400, 100, 25)) {
            f.ready.set(false);
            f.connect(0);
            await(() -> f.readyHandler.get() != null && f.attached.get());
            Thread.sleep(200);
            assertTrue(f.events.isEmpty());
            assertNull(f.failure.get(), "queued data has not started the ACK deadline");
            await(() -> f.failure.get() != null);
            assertEquals(
                    "RPC response readiness timeout",
                    Status.fromThrowable(f.failure.get()).getDescription());
            verify(f.telemetry).event("runtime.grpc_backpressure", "ready_timeout");
            verify(f.store, timeout(2000)).detach(any());
        }
    }

    @Test
    void advisoryReadinessWakeupResumesBeforeTheLongFallbackAndRechecksAuthorization()
            throws Exception {
        try (var f = new Fixture(List.of(text(1, "first")), 2000, 5000, 1000)) {
            f.ready.set(false);
            f.connect(0);
            await(() -> f.attached.get());
            for (int i = 0; i < 500; i++) f.readyHandler.get().run();
            assertTrue(f.events.isEmpty(), "an advisory callback cannot bypass actual isReady");
            f.ready.set(true);
            f.readyHandler.get().run();
            await(() -> f.durable().equals(List.of(1L)), 500);
            verify(f.store, atLeastOnce()).connectionCheckpoints(anyCollection(), anyCollection());
            assertNull(f.failure.get());
        }
    }

    @Test
    void caughtUpIdleConnectionDoesNotStartAWriteDeadlineWithoutOutput() throws Exception {
        try (var f = new Fixture(List.of(), 100, 5000, 25)) {
            f.connect(0);
            await(() -> f.events.stream().anyMatch(e -> e.getType().equals("session.ready")));
            f.ready.set(false);
            Thread.sleep(300);
            assertNull(f.failure.get());
            verify(f.telemetry, never()).event("runtime.grpc_backpressure", "ready_timeout");
        }
    }

    @Test
    void byteCreditWaitsWithoutRereadingOrRehydratingAndRejectsAheadAck() throws Exception {
        var audio =
                ServerEvent.newBuilder()
                        .setType("audio.chunk")
                        .setServerSeq(2)
                        .setAudioRef("fixture")
                        .setAudioLength(4800)
                        .build();
        try (var f = new Fixture(List.of(text(1, "食".repeat(4000)), audio), 2000, 5000, 25)) {
            doAnswer(
                            c -> {
                                f.hydrated.incrementAndGet();
                                return audio.toBuilder()
                                        .setAudio(ByteString.copyFrom(new byte[4800]))
                                        .build();
                            })
                    .when(f.audio)
                    .hydrate(audio);
            f.connect(0);
            await(() -> f.durable().equals(List.of(1L)) && f.hydrated.get() == 2);
            int reads = f.reads.get();
            Thread.sleep(120);
            assertEquals(reads, f.reads.get());
            assertEquals(2, f.hydrated.get());
            verify(f.log, never()).read(anyString(), eq(2L), anyInt());
            verify(f.log, never()).read(anyString(), eq(2L), anyInt(), anyLong());
            f.ack(2);
            Thread.sleep(50);
            verify(f.store, never()).acknowledge(any(), eq(2L), anyLong());
            assertEquals(
                    List.of(1L), f.durable(), "read cursor is not permission to ACK unsent audio");
            f.ack(1);
            await(() -> f.durable().equals(List.of(1L, 2L)));
            assertEquals(2, f.hydrated.get(), "credit release reuses the pending hydrated event");
            await(
                    () ->
                            f.events.stream()
                                    .anyMatch(
                                            e ->
                                                    e.getType().equals("command.nack")
                                                            && e.getText()
                                                                    .equals("invalid_event_ack")));
            f.ack(2);
            verify(f.store, timeout(2000)).acknowledge(any(), eq(2L), eq(2L));
            assertNull(f.failure.get());
        }
    }

    @Test
    void oneEventLargerThanByteCreditClosesOnlyTheConnection() throws Exception {
        try (var f = new Fixture(List.of(text(1, "食".repeat(6000))), 2000, 5000, 25)) {
            f.connect(0);
            await(() -> f.failure.get() != null);
            assertTrue(f.durable().isEmpty());
            assertEquals(
                    "response event exceeds ACK byte window",
                    Status.fromThrowable(f.failure.get()).getDescription());
            verify(f.telemetry).event("runtime.grpc_backpressure", "event_too_large");
            verify(f.store, timeout(2000)).detach(any());
        }
    }

    @Test
    void snapshotBecomesAckableOnlyAfterItsControlIsSentAndThenNewOutputContinues()
            throws Exception {
        try (var f = new Fixture(List.of(text(101, "after snapshot")), 2000, 5000, 25)) {
            f.high.set(100);
            f.floor = 80;
            f.ready.set(false);
            when(f.store.snapshot("flow")).thenReturn(Map.of("server_seq", 100L));
            when(f.store.json(any())).thenReturn("{\"server_seq\":100}");
            f.connect(0);
            await(() -> f.attached.get());
            Thread.sleep(50);
            f.ack(100);
            Thread.sleep(50);
            verify(f.store, never()).acknowledge(any(), anyLong(), anyLong());
            f.ready.set(true);
            f.readyHandler.get().run();
            await(() -> f.events.stream().anyMatch(e -> e.getType().equals("recovery.gap")));
            f.ack(100);
            verify(f.store, timeout(2000)).acknowledge(any(), eq(100L), eq(100L));
            f.high.set(101);
            f.input.onNext(ClientEvent.newBuilder().setHeartbeat("next").build());
            await(() -> f.durable().equals(List.of(101L)));
            assertNull(f.failure.get());
        }
    }

    static ServerEvent text(long seq, String text) {
        return ServerEvent.newBuilder()
                .setType("text.delta")
                .setServerSeq(seq)
                .setText(text)
                .build();
    }

    static void await(BooleanSupplier done) throws Exception {
        await(done, 3000);
    }

    static void await(BooleanSupplier done, long ms) throws Exception {
        long end = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(ms);
        while (!done.getAsBoolean() && System.nanoTime() < end) Thread.sleep(5);
        assertTrue(done.getAsBoolean(), "condition did not become true");
    }

    static final class Fixture implements AutoCloseable {
        final DurableStore store = mock(DurableStore.class);
        final OutputLog log = mock(OutputLog.class);
        final AudioStorage audio = mock(AudioStorage.class);
        final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);
        final ServerCallStreamObserver<ServerEvent> response = mock(ServerCallStreamObserver.class);
        final AtomicBoolean ready = new AtomicBoolean(true), attached = new AtomicBoolean();
        final AtomicReference<Runnable> readyHandler = new AtomicReference<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final AtomicInteger reads = new AtomicInteger(), hydrated = new AtomicInteger();
        final AtomicLong high = new AtomicLong();
        final List<ServerEvent> events = new CopyOnWriteArrayList<>();
        final SessionRuntime runtime;
        long floor;
        StreamObserver<ClientEvent> input;

        Fixture(List<ServerEvent> source, long stall, long ack, long interval) {
            high.set(source.stream().mapToLong(ServerEvent::getServerSeq).max().orElse(0));
            when(store.attach(anyString(), anyString(), anyString(), anyLong()))
                    .thenAnswer(
                            c -> {
                                attached.set(true);
                                return new DurableStore.Binding("flow", 1, 1, high.get(), floor);
                            });
            when(store.owns(any())).thenReturn(true);
            when(store.connectionRenewMs()).thenReturn(Long.MAX_VALUE);
            when(store.connectionCheckpoints(anyCollection(), anyCollection()))
                    .thenAnswer(
                            c -> {
                                var result =
                                        new HashMap<
                                                DurableStore.Binding,
                                                DurableStore.ConnectionCheckpoint>();
                                for (var b : (Collection<DurableStore.Binding>) c.getArgument(0))
                                    result.put(
                                            b,
                                            new DurableStore.ConnectionCheckpoint(
                                                    high.get(), Long.MAX_VALUE));
                                return result;
                            });
            when(log.read(anyString(), anyLong(), anyInt()))
                    .thenAnswer(
                            c -> {
                                reads.incrementAndGet();
                                long after = c.getArgument(1);
                                int count = c.getArgument(2);
                                return source.stream()
                                        .filter(
                                                e ->
                                                        e.getServerSeq() > after
                                                                && e.getServerSeq() <= high.get())
                                        .limit(count)
                                        .toList();
                            });
            when(log.read(anyString(), anyLong(), anyInt(), anyLong()))
                    .thenAnswer(
                            c -> {
                                reads.incrementAndGet();
                                long after = c.getArgument(1), max = c.getArgument(3);
                                int count = c.getArgument(2);
                                return source.stream()
                                        .filter(
                                                e ->
                                                        e.getServerSeq() > after
                                                                && e.getServerSeq() <= max)
                                        .limit(count)
                                        .toList();
                            });
            when(audio.hydrate(any()))
                    .thenAnswer(
                            c -> {
                                hydrated.incrementAndGet();
                                return c.getArgument(0);
                            });
            when(response.isReady()).thenAnswer(c -> ready.get());
            doAnswer(
                            c -> {
                                readyHandler.set(c.getArgument(0));
                                return null;
                            })
                    .when(response)
                    .setOnReadyHandler(any());
            doAnswer(
                            c -> {
                                events.add(c.getArgument(0));
                                return null;
                            })
                    .when(response)
                    .onNext(any());
            doAnswer(
                            c -> {
                                failure.set(c.getArgument(0));
                                return null;
                            })
                    .when(response)
                    .onError(any());
            runtime =
                    new SessionRuntime(
                            store,
                            log,
                            audio,
                            new TransportSettings(
                                    16, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, ack, 2000,
                                    30000, 10000),
                            telemetry,
                            null,
                            new RuntimeMaintenanceSettings(16, 1, interval, 1000),
                            new GrpcFlowControlSettings(stall, 16384));
        }

        void connect(long after) {
            input = runtime.connect(response);
            input.onNext(
                    ClientEvent.newBuilder()
                            .setResume(
                                    ResumeRequest.newBuilder()
                                            .setSessionId("flow")
                                            .setResumeToken("fixture")
                                            .setClientStreamId("test")
                                            .setLastServerSeq(after))
                            .build());
        }

        void ack(long seq) {
            input.onNext(
                    ClientEvent.newBuilder()
                            .setEventAck(EventAck.newBuilder().setServerSeq(seq))
                            .build());
        }

        List<Long> durable() {
            return events.stream()
                    .filter(e -> e.getServerSeq() > 0)
                    .map(ServerEvent::getServerSeq)
                    .toList();
        }

        public void close() {
            runtime.close();
        }
    }
}
