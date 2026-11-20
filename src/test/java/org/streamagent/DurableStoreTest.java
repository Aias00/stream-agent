package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.flywaydb.core.Flyway;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.*;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.infrastructure.persistence.DurableStore;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class DurableStoreTest {
    static Stream<String> databases() {
        String mysql = System.getenv("MYSQL_TEST_URL");
        return mysql == null ? Stream.of("h2") : Stream.of("h2", mysql);
    }

    static final class Fixture implements AutoCloseable {
        final JdbcTemplate db;
        final DurableStore store;
        final String mysqlName;

        Fixture(String backend) {
            var source = new DriverManagerDataSource();
            if (backend.equals("h2")) {
                mysqlName = null;
                source.setUrl("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=MySQL;DB_CLOSE_DELAY=-1");
                source.setUsername("sa");
            } else {
                mysqlName = "agent_test_" + UUID.randomUUID().toString().replace("-", "");
                var admin = new DriverManagerDataSource(backend, "root", "test-password");
                new JdbcTemplate(admin).execute("CREATE DATABASE " + mysqlName);
                int query = backend.indexOf('?');
                String baseUrl = query < 0 ? backend : backend.substring(0, query);
                String options = query < 0 ? "" : backend.substring(query);
                int slash = baseUrl.lastIndexOf('/');
                source.setUrl(baseUrl.substring(0, slash + 1) + mysqlName + options);
                source.setUsername("root");
                source.setPassword("test-password");
            }
            Flyway.configure().dataSource(source).load().migrate();
            db = new JdbcTemplate(source);
            store =
                    new FixtureStore(
                            db,
                            new TransactionTemplate(new DataSourceTransactionManager(source)),
                            new ObjectMapper());
        }

        void legacyOutput(boolean legacy) {
            ((FixtureStore) store).legacy = legacy;
        }

        public void close() {
            if (mysqlName != null) db.execute("DROP DATABASE " + mysqlName);
            else db.execute("DROP ALL OBJECTS");
        }
    }

    /**
     * Only migration fixtures emulate the pre-V23 writer; production always uses transactional
     * hints.
     */
    static final class FixtureStore extends DurableStore {
        final JdbcTemplate legacyDb;
        boolean legacy;

        FixtureStore(JdbcTemplate db, TransactionTemplate tx, ObjectMapper json) {
            super(db, tx, json);
            this.legacyDb = db;
        }

        @Override
        public org.streamagent.proto.ServerEvent append(
                String session, org.streamagent.proto.ServerEvent.Builder event) {
            if (!legacy) return super.append(session, event);
            // Caller holds session row lock and transaction; sequence rolls back with the event.
            long seq =
                    legacyDb.queryForObject(
                                    "SELECT server_seq FROM agent_session WHERE session_id=?",
                                    Long.class,
                                    session)
                            + 1;
            String id = UUID.randomUUID().toString();
            if (!Set.of("text.delta", "audio.chunk").contains(event.getType())) {
                long business =
                        legacyDb.queryForObject(
                                        "SELECT business_seq FROM agent_session WHERE session_id=?",
                                        Long.class,
                                        session)
                                + 1;
                legacyDb.update(
                        "UPDATE agent_session SET business_seq=? WHERE session_id=?",
                        business,
                        session);
                event.setBusinessSeq(business);
            }
            org.streamagent.proto.ServerEvent built =
                    event.setSessionId(session).setServerSeq(seq).setEventId(id).build();
            legacyDb.update(
                    "UPDATE agent_session SET server_seq=? WHERE session_id=?", seq, session);
            long emittedAt = now();
            legacyDb.update(
                    "INSERT INTO"
                        + " agent_event(event_id,session_id,server_seq,event_payload,created_at,run_id,output_seq)"
                        + " VALUES(?,?,?,?,?,?,?)",
                    id,
                    session,
                    seq,
                    built.toByteArray(),
                    emittedAt,
                    built.getGenerationId(),
                    built.getOutputSeq());
            if (!Set.of("text.delta", "audio.chunk").contains(built.getType()))
                legacyDb.update(
                        "INSERT INTO agent_outbox(event_id,session_id,server_seq) VALUES(?,?,?)",
                        id,
                        session,
                        seq);
            return built;
        }
    }

    /** Seed a historical accepted run without invoking commands that require the current schema. */
    static String legacyRun(Fixture f, DurableStore.Binding binding, String text) {
        return f.store.sessionTransaction(
                binding.sessionId(),
                () -> {
                    String run = UUID.randomUUID().toString(),
                            command = UUID.randomUUID().toString();
                    long at = f.store.now();
                    f.db.update(
                            "INSERT INTO"
                                + " agent_run(run_id,session_id,command_id,status,input_text,output_text,created_at,updated_at)"
                                + " VALUES(?,?,?,'CREATED',?,'',?,?)",
                            run,
                            binding.sessionId(),
                            command,
                            text,
                            at,
                            at);
                    f.store.append(
                            binding.sessionId(),
                            org.streamagent.proto.ServerEvent.newBuilder()
                                    .setType("run.created")
                                    .setGenerationId(run)
                                    .setCommandId(command)
                                    .setText(text));
                    return run;
                });
    }

    static DurableStore.Command command(long seq, String text) {
        return new DurableStore.Command(
                UUID.randomUUID().toString(), seq, "text.submit", text, "", null);
    }

    static DurableStore.Binding bind(DurableStore store) {
        var c = store.create(UUID.randomUUID().toString());
        return store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
    }

    @ParameterizedTest
    @MethodSource("databases")
    void rejectionProofExcludesConsumedSequencesIdsAndStaleConnections(String backend) {
        try (var f = new Fixture(backend)) {
            var credentials = f.store.create("rejection_proof");
            var binding =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            var rejected = command(1, "   ");
            assertEquals(
                    "empty_input",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () -> f.store.accept(binding, rejected))
                            .code);
            assertEquals(1, f.store.unacceptedSequence(binding, rejected));
            var accepted = command(1, "accepted");
            f.store.accept(binding, accepted);
            assertEquals(0, f.store.unacceptedSequence(binding, rejected));
            assertEquals(0, f.store.unacceptedSequence(binding, accepted));
            var next = command(2, "not accepted yet");
            assertEquals(2, f.store.unacceptedSequence(binding, next));
            var current =
                    f.store.attach(
                            credentials.session_id(),
                            credentials.resume_token(),
                            credentials.client_stream_id(),
                            0);
            assertEquals(0, f.store.unacceptedSequence(binding, next));
            assertEquals(2, f.store.unacceptedSequence(current, next));
            var other = bind(f.store);
            assertEquals(
                    0,
                    f.store.unacceptedSequence(
                            other,
                            new DurableStore.Command(
                                    accepted.id(), 1, "text.submit", "other session", "", null)));
            f.store.revoke(credentials.session_id());
            assertEquals(0, f.store.unacceptedSequence(current, next));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void ordersDeduplicatesAndRollsBackAtomically(String backend) {
        try (var f = new Fixture(backend)) {
            var b = bind(f.store);
            var c = command(1, "hello");
            var gap =
                    assertThrows(
                            DurableStore.ProtocolException.class,
                            () -> f.store.accept(b, command(2, "gap")));
            assertEquals("sequence_gap", gap.code);
            assertEquals(1, gap.expected);
            assertThrows(
                    IllegalStateException.class,
                    () ->
                            f.store.transaction(
                                    () -> {
                                        f.store.accept(b, c);
                                        throw new IllegalStateException("crash before commit");
                                    }));
            assertTrue(f.store.events(b.sessionId(), 0, 100).isEmpty());
            assertEquals(
                    0, f.db.queryForObject("SELECT COUNT(*) FROM agent_outbox", Integer.class));
            var accepted = f.store.accept(b, c);
            assertEquals(2, accepted.expected());
            var duplicate = f.store.accept(b, c);
            assertTrue(duplicate.duplicate());
            assertEquals(accepted.runId(), duplicate.runId());
            assertEquals(1, f.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            assertEquals(
                    "command_conflict",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () ->
                                            f.store.accept(
                                                    b,
                                                    new DurableStore.Command(
                                                            c.id(),
                                                            1,
                                                            "text.submit",
                                                            "changed",
                                                            "",
                                                            null)))
                            .code);
            assertEquals(
                    "sequence_conflict",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () -> f.store.accept(b, command(1, "other")))
                            .code);
            assertEquals(1, f.store.events(b.sessionId(), 0, 100).getFirst().getServerSeq());
            assertEquals(
                    1, f.db.queryForObject("SELECT COUNT(*) FROM agent_outbox", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentAcceptanceAndClaimHaveOneWinner(String backend) throws Exception {
        try (var f = new Fixture(backend);
                var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var b = bind(f.store);
            var c = command(1, "same");
            var gate = new CountDownLatch(1);
            var tasks = new ArrayList<Future<DurableStore.Accepted>>();
            for (int i = 0; i < 12; i++)
                tasks.add(
                        pool.submit(
                                () -> {
                                    gate.await();
                                    return f.store.accept(b, c);
                                }));
            gate.countDown();
            var ids = new HashSet<String>();
            for (var task : tasks) ids.add(task.get(10, TimeUnit.SECONDS).runId());
            assertEquals(1, ids.size());
            var claims = new ArrayList<Future<DurableStore.Run>>();
            String id = ids.iterator().next();
            for (int i = 0; i < 8; i++)
                claims.add(
                        pool.submit(() -> f.store.claim(id, UUID.randomUUID().toString(), 10000)));
            int winners = 0;
            for (var task : claims) if (task.get(10, TimeUnit.SECONDS) != null) winners++;
            assertEquals(1, winners);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void expiredOwnersCannotCommitAndRetryUsesNewGeneration(String backend) {
        try (var f = new Fixture(backend)) {
            var b = bind(f.store);
            String id = f.store.accept(b, command(1, "restart")).runId();
            var run = f.store.claim(id, "node-a", 10000);
            f.store.step(run, "LLM", "RUNNING");
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            f.store.recoverExpired();
            assertEquals("RECOVERY_REQUIRED", f.store.run(id).status());
            assertFalse(f.store.renew(run, 10000));
            f.store.complete(run, "stale result");
            assertEquals("", f.store.run(id).output());
            var retry =
                    f.store.accept(
                            b,
                            new DurableStore.Command(
                                    UUID.randomUUID().toString(), 2, "run.retry", "", id, null));
            assertNotEquals(id, retry.runId());
            var next = f.store.claim(retry.runId(), "node-b", 10000);
            f.store.complete(next, "final");
            assertEquals("COMPLETED", f.store.run(next.id()).status());
            assertEquals(2, f.store.history(b.sessionId()).size());
            var events = f.store.events(b.sessionId(), 0, 100);
            for (int i = 0; i < events.size(); i++)
                assertEquals(i + 1, events.get(i).getServerSeq());
            assertEquals(
                    events.size(),
                    f.db.queryForObject("SELECT COUNT(*) FROM agent_outbox", Integer.class));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void reconnectFencesOldWriterAndFailedAuthDoesNotTakeOver(String backend) {
        try (var f = new Fixture(backend)) {
            var c = f.store.create("browser");
            var first = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () -> f.store.attach(c.session_id(), "wrong", c.client_stream_id(), 0));
            assertTrue(f.store.owns(first));
            var next = f.store.attach(c.session_id(), c.resume_token(), c.client_stream_id(), 0);
            assertTrue(f.store.owns(next));
            assertFalse(f.store.owns(first));
            assertEquals(
                    "stale_connection",
                    assertThrows(
                                    DurableStore.ProtocolException.class,
                                    () -> f.store.accept(first, command(1, "stale")))
                            .code);
            assertThrows(
                    DurableStore.ProtocolException.class,
                    () ->
                            f.store.attach(
                                    c.session_id(), c.resume_token(), c.client_stream_id(), 99));
            assertTrue(f.store.owns(next));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void audioIsDurableAndPayloadChangesConflict(String backend) {
        try (var f = new Fixture(backend)) {
            var b = bind(f.store);
            String id = UUID.randomUUID().toString();
            byte[] pcm = new byte[640];
            var c = new DurableStore.Command(id, 1, "audio.end", "", "", pcm);
            String run = f.store.accept(b, c).runId();
            assertArrayEquals(pcm, f.store.run(run).audio());
            assertTrue(f.store.accept(b, c).duplicate());
            pcm = pcm.clone();
            pcm[0] = 1;
            var changed = new DurableStore.Command(id, 1, "audio.end", "", "", pcm);
            assertThrows(DurableStore.ProtocolException.class, () -> f.store.accept(b, changed));
        }
    }
}
