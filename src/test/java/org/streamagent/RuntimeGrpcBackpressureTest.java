package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import com.google.protobuf.ByteString;

import io.grpc.*;
import io.grpc.netty.shaded.io.grpc.netty.NettyChannelBuilder;
import io.grpc.netty.shaded.io.grpc.netty.NettyServerBuilder;
import io.grpc.stub.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.streamagent.infrastructure.observability.ExecutionTelemetry;
import org.streamagent.infrastructure.output.*;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.infrastructure.transport.TransportSettings;
import org.streamagent.proto.*;
import org.streamagent.runtime.*;

import java.net.InetSocketAddress;
import java.nio.file.Path;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Real HTTP/2 gRPC streams with manual client demand, backed by the durable H2 log. */
class RuntimeGrpcBackpressureTest {
    @TempDir Path audioDirectory;

    @Test
    void noDemandClosesOnlyItsStreamAndRunningWorkReplaysAfterReconnect() throws Exception {
        try (var f = new Fixture(500, audioDirectory)) {
            var slow = f.session(40, 4800);
            var fast = f.session(4, 32);
            try (var blocked = f.peer(slow, 0, false, 0);
                    var healthy = f.peer(fast, 0, true, 1)) {
                RuntimeGrpcFlowControlTest.await(
                        () -> healthy.sequences().size() == f.high(fast), 4000);
                verify(f.telemetry, timeout(4000))
                        .event("runtime.grpc_backpressure", "ready_timeout");
                assertNull(
                        healthy.failure.get(),
                        "a blocked HTTP/2 stream must not close its sibling");
                assertEquals(
                        "RUNNING",
                        f.db.store.run(slow.run.id()).status(),
                        "transport expiry must not cancel durable work");
                assertTrue(
                        f.db.store.output(
                                slow.run,
                                ServerEvent.newBuilder()
                                        .setType("text.delta")
                                        .setText("after disconnect")
                                        .build()));
                // A terminal gRPC status can wait behind undelivered client messages. Grant
                // demand only after server-side expiry to observe its eventual status.
                blocked.request(1000);
                RuntimeGrpcFlowControlTest.await(() -> blocked.failure.get() != null);
                assertEquals(
                        "RPC response readiness timeout",
                        Status.fromThrowable(blocked.failure.get()).getDescription());
                try (var replay = f.peer(slow, 0, true, 1)) {
                    RuntimeGrpcFlowControlTest.await(
                            () -> replay.sequences().size() == f.high(slow), 5000);
                    assertEquals(
                            java.util.stream.LongStream.rangeClosed(1, f.high(slow))
                                    .boxed()
                                    .toList(),
                            replay.sequences());
                    assertNull(replay.failure.get());
                }
                assertEquals("RUNNING", f.db.store.run(slow.run.id()).status());
            }
        }
    }

    @Test
    void demandCanResumeBeforeTheReadinessDeadlineWithoutGaps() throws Exception {
        try (var f = new Fixture(2000, audioDirectory)) {
            var session = f.session(40, 4800);
            try (var peer = f.peer(session, 0, true, 0)) {
                Thread.sleep(150);
                assertTrue(peer.sequences().isEmpty(), "zero manual demand must not invoke onNext");
                peer.request(1);
                RuntimeGrpcFlowControlTest.await(
                        () -> peer.sequences().size() == f.high(session), 5000);
                assertEquals(
                        java.util.stream.LongStream.rangeClosed(1, f.high(session))
                                .boxed()
                                .toList(),
                        peer.sequences());
                assertNull(peer.failure.get());
                verify(f.telemetry, never()).event("runtime.grpc_backpressure", "ready_timeout");
            }
        }
    }

    private record Session(DurableStore.Credentials credentials, DurableStore.Run run) {}

    private static final class Fixture implements AutoCloseable {
        final DurableStoreTest.Fixture db = new DurableStoreTest.Fixture("h2");
        final ExecutionTelemetry telemetry = mock(ExecutionTelemetry.class);
        final SessionRuntime runtime;
        final Server server;
        final ManagedChannel channel;
        final AudioBlobs audio;

        Fixture(long stall, Path audioDirectory) throws Exception {
            var output = mock(OutputLog.class);
            audio = new AudioBlobs(audioDirectory.toString());
            when(output.read(anyString(), anyLong(), anyInt()))
                    .thenAnswer(
                            c ->
                                    db.store.events(
                                            c.getArgument(0), c.getArgument(1), c.getArgument(2)));
            when(output.read(anyString(), anyLong(), anyInt(), anyLong()))
                    .thenAnswer(
                            c ->
                                    db.store.events(
                                            c.getArgument(0), c.getArgument(1), c.getArgument(2)));
            runtime =
                    new SessionRuntime(
                            db.store,
                            output,
                            audio,
                            new TransportSettings(
                                    16, 128, 4194304, 32768, 20, 40, 15000, 45000, 10000, 5000,
                                    2000, 30000, 10000),
                            telemetry,
                            null,
                            new RuntimeMaintenanceSettings(16, 2, 25, 1000),
                            new GrpcFlowControlSettings(stall, 4194304));
            server =
                    NettyServerBuilder.forAddress(new InetSocketAddress("127.0.0.1", 0))
                            .flowControlWindow(65535)
                            .addService(runtime)
                            .build()
                            .start();
            channel =
                    NettyChannelBuilder.forAddress("127.0.0.1", server.getPort())
                            .usePlaintext()
                            .flowControlWindow(65535)
                            .maxInboundMessageSize(4194304)
                            .build();
        }

        Session session(int count, int bytes) {
            var credentials = db.store.create(UUID.randomUUID().toString());
            var binding =
                    db.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var accepted =
                    db.store.accept(binding, DurableStoreTest.command(1, "durable native flow"));
            var run = db.store.claim(accepted.runId(), "fixture-worker", 60000);
            var payload = ByteString.copyFrom(new byte[bytes]);
            for (int i = 0; i < count; i++)
                assertTrue(
                        db.store.output(
                                run,
                                audio.externalize(
                                        ServerEvent.newBuilder()
                                                .setType("audio.chunk")
                                                .setAudio(payload)
                                                .build())));
            db.store.detach(binding);
            return new Session(credentials, run);
        }

        long high(Session session) {
            return db.store.highWater(session.credentials.session_id());
        }

        Peer peer(Session session, long after, boolean automatic, int demand) {
            return new Peer(channel, session.credentials, after, automatic, demand);
        }

        public void close() throws Exception {
            channel.shutdownNow();
            server.shutdownNow();
            channel.awaitTermination(3, TimeUnit.SECONDS);
            server.awaitTermination(3, TimeUnit.SECONDS);
            runtime.close();
            // Detach work is deliberately asynchronous and never interrupts an in-flight
            // durable operation. Let it finish before dropping this private test database.
            Thread.sleep(100);
            db.close();
        }
    }

    private static final class Peer
            implements ClientResponseObserver<ClientEvent, ServerEvent>, AutoCloseable {
        final List<ServerEvent> events = new CopyOnWriteArrayList<>();
        final AtomicReference<Throwable> failure = new AtomicReference<>();
        final boolean automatic;
        final int initialDemand;
        ClientCallStreamObserver<ClientEvent> call;

        Peer(
                ManagedChannel channel,
                DurableStore.Credentials c,
                long after,
                boolean automatic,
                int demand) {
            this.automatic = automatic;
            initialDemand = demand;
            SessionServiceGrpc.newStub(channel)
                    .connect(this)
                    .onNext(
                            ClientEvent.newBuilder()
                                    .setResume(
                                            ResumeRequest.newBuilder()
                                                    .setSessionId(c.session_id())
                                                    .setResumeToken(c.resume_token())
                                                    .setClientStreamId(c.client_stream_id())
                                                    .setLastServerSeq(after))
                                    .build());
        }

        public void beforeStart(ClientCallStreamObserver<ClientEvent> request) {
            call = request;
            request.disableAutoRequestWithInitial(initialDemand);
        }

        public void onNext(ServerEvent event) {
            events.add(event);
            if (automatic) {
                if (event.getServerSeq() > 0)
                    call.onNext(
                            ClientEvent.newBuilder()
                                    .setEventAck(
                                            EventAck.newBuilder()
                                                    .setServerSeq(event.getServerSeq()))
                                    .build());
                call.request(1);
            }
        }

        public void onError(Throwable error) {
            failure.set(error);
        }

        public void onCompleted() {}

        void request(int count) {
            call.request(count);
        }

        List<Long> sequences() {
            return events.stream()
                    .filter(e -> e.getServerSeq() > 0)
                    .map(ServerEvent::getServerSeq)
                    .toList();
        }

        public void close() {
            call.cancel("fixture complete", null);
        }
    }
}
