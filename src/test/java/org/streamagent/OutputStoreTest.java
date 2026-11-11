package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.google.protobuf.ByteString;

import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.infrastructure.output.AudioBlobs;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.nio.file.*;
import java.util.stream.Stream;

class OutputStoreTest {
    @TempDir Path directory;

    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    @ParameterizedTest
    @MethodSource("databases")
    void persistsAllOutputsWithStableReferencesAndRejectsLateOwner(String backend)
            throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var b = DurableStoreTest.bind(f.store);
            String id = f.store.accept(b, DurableStoreTest.command(1, "output")).runId();
            var run = f.store.claim(id, "node", 10000);
            var blobs = new AudioBlobs(directory.toString());
            byte[] pcm = {1, 2, 3, 4};
            assertTrue(
                    f.store.output(
                            run,
                            ServerEvent.newBuilder().setType("text.delta").setText("第一段").build()));
            var audio =
                    blobs.externalize(
                            ServerEvent.newBuilder()
                                    .setType("audio.chunk")
                                    .setAudio(ByteString.copyFrom(pcm))
                                    .build());
            assertTrue(f.store.output(run, audio));
            f.store.complete(run, "第一段");
            assertFalse(
                    f.store.output(
                            run,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("late")
                                    .build()));
            var events = f.store.events(b.sessionId(), 0, 100);
            long seq = 1;
            for (var event : events) assertEquals(seq++, event.getServerSeq());
            var stored =
                    events.stream()
                            .filter(e -> e.getType().equals("audio.chunk"))
                            .findFirst()
                            .orElseThrow();
            assertEquals(2, stored.getOutputSeq());
            assertTrue(stored.getAudio().isEmpty());
            assertArrayEquals(pcm, blobs.hydrate(stored).getAudio().toByteArray());
            assertEquals(
                    4, f.db.queryForObject("SELECT COUNT(*) FROM agent_outbox", Integer.class));
            assertEquals(events, f.store.events(b.sessionId(), 0, 100));
            Files.write(directory.resolve(stored.getAudioRef()), new byte[] {9, 9});
            assertThrows(IllegalStateException.class, () -> blobs.hydrate(stored));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void retentionProtectsUnreceivedAndUnplayedOutputs(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var b = DurableStoreTest.bind(f.store);
            String id = f.store.accept(b, DurableStoreTest.command(1, "retention")).runId();
            var run = f.store.claim(id, "node", 10000);
            f.store.output(
                    run, ServerEvent.newBuilder().setType("text.delta").setText("text").build());
            f.store.output(
                    run,
                    new AudioBlobs(directory.toString())
                            .externalize(
                                    ServerEvent.newBuilder()
                                            .setType("audio.chunk")
                                            .setAudio(ByteString.copyFrom(new byte[] {1, 2}))
                                            .build()));
            f.store.complete(run, "text");
            long high = f.store.highWater(b.sessionId());
            f.db.update("UPDATE agent_event SET created_at=0");
            f.db.update("UPDATE agent_outbox SET published=1");
            assertEquals(0, f.store.trim(b.sessionId(), 1));
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.acknowledge(b, high + 1, high));
            assertThrows(DurableStore.ProtocolException.class, () -> f.store.played(b, id, 2));
            f.store.acknowledge(b, high, high);
            assertEquals(3, f.store.trim(b.sessionId(), 1));
            assertEquals(3, f.store.floor(b.sessionId()));
            assertThrows(DurableStore.ProtocolException.class, () -> f.store.played(b, id, 1));
            f.store.played(b, id, 2);
            assertEquals(3, f.store.trim(b.sessionId(), 1));
            assertEquals(high, f.store.floor(b.sessionId()));
            assertTrue(f.store.events(b.sessionId(), 0, 100).isEmpty());
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void explicitDiscardIsNotReportedAsPlayed(String backend) {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var b = DurableStoreTest.bind(f.store);
            String id = f.store.accept(b, DurableStoreTest.command(1, "discard")).runId();
            var run = f.store.claim(id, "node", 10000);
            f.store.output(
                    run,
                    new AudioBlobs(directory.toString())
                            .externalize(
                                    ServerEvent.newBuilder()
                                            .setType("audio.chunk")
                                            .setAudio(ByteString.copyFrom(new byte[] {1, 2}))
                                            .build()));
            f.store.complete(run, "done");
            long high = f.store.highWater(b.sessionId());
            f.store.acknowledge(b, high, high);
            f.db.update("UPDATE agent_event SET created_at=0");
            f.db.update("UPDATE agent_outbox SET published=1");
            assertEquals(2, f.store.trim(b.sessionId(), 1));
            f.store.discarded(b, id);
            assertEquals(3, f.store.trim(b.sessionId(), 1));
            assertEquals(
                    0,
                    f.db.queryForObject(
                            "SELECT played_output_seq FROM agent_run WHERE run_id=?",
                            Long.class,
                            id));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT playback_discarded FROM agent_run WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }
}
