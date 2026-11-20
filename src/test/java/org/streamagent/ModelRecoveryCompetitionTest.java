package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import com.fasterxml.jackson.databind.ObjectMapper;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionTemplate;
import org.streamagent.domain.tools.SandboxExecutions;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.*;
import java.util.concurrent.*;
import java.util.stream.Stream;

class ModelRecoveryCompetitionTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    DurableStore reopened(DurableStoreTest.Fixture f) {
        return new DurableStore(
                f.db,
                new TransactionTemplate(new DataSourceTransactionManager(f.db.getDataSource())),
                new ObjectMapper());
    }

    <T> List<T> race(Callable<T> first, Callable<T> second) throws Exception {
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            var ready = new CountDownLatch(2);
            var start = new CountDownLatch(1);
            var futures = new ArrayList<Future<T>>();
            for (var action : List.of(first, second))
                futures.add(
                        pool.submit(
                                () -> {
                                    ready.countDown();
                                    assertTrue(start.await(5, TimeUnit.SECONDS));
                                    return action.call();
                                }));
            assertTrue(ready.await(5, TimeUnit.SECONDS));
            start.countDown();
            var result = new ArrayList<T>();
            for (var future : futures) result.add(future.get(10, TimeUnit.SECONDS));
            return result;
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void competingRecoveryAndClaimHaveOneWinnerAndFenceOldOutput(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            String id =
                    f.store.accept(binding, DurableStoreTest.command(1, "recover once")).runId();
            var old = f.store.claim(id, "lost", 60000);
            assertTrue(f.store.beginExecution(old));
            assertTrue(f.store.allowModelOnlyReplay(old));
            new ModelOnlyRunRecoveryTest().usage(f, old);
            f.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", id);
            var one = reopened(f);
            var two = reopened(f);
            var recovered =
                    race(
                            () -> one.recoverExpired(32, 1000, 2),
                            () -> two.recoverExpired(32, 1000, 2));
            assertEquals(1, recovered.stream().mapToInt(Integer::intValue).sum());
            var claimed =
                    race(
                            () -> one.claim(id, "winner-one", 60000),
                            () -> two.claim(id, "winner-two", 60000));
            var winners = claimed.stream().filter(Objects::nonNull).toList();
            assertEquals(1, winners.size());
            assertFalse(f.store.renew(old, 60000));
            assertFalse(
                    f.store.output(
                            old,
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("stale")
                                    .build()));
            f.store.complete(old, "stale final");
            assertEquals("RUNNING", f.store.run(id).status());
            assertEquals("", f.store.run(id).output());
            assertTrue(winners.getFirst().epoch() > old.epoch());
            f.store.complete(winners.getFirst(), "winner final");
            assertEquals("winner final", f.store.run(id).output());
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            id));
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_model_usage WHERE run_id=?",
                            Integer.class,
                            id));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void sameEpochCannotRegisterTwoPhysicalEngineAttempts(String backend) throws Exception {
        try (var f = new DurableStoreTest.Fixture(backend)) {
            var binding = DurableStoreTest.bind(f.store);
            var run =
                    f.store.claim(
                            f.store
                                    .accept(binding, DurableStoreTest.command(1, "start once"))
                                    .runId(),
                            "owner",
                            60000);
            var one = new SandboxExecutions(f.db, reopened(f));
            var two = new SandboxExecutions(f.db, reopened(f));
            var results = race(() -> register(one, run), () -> register(two, run));
            assertEquals(1, results.stream().filter(Boolean::booleanValue).count());
            assertEquals(
                    1,
                    f.db.queryForObject(
                            "SELECT COUNT(*) FROM agent_sandbox_execution WHERE run_id=?",
                            Integer.class,
                            run.id()));
        }
    }

    boolean register(SandboxExecutions journal, DurableStore.Run run) {
        try {
            journal.beginEngine(
                    run, "same-daemon", System.nanoTime() + TimeUnit.SECONDS.toNanos(30));
            return true;
        } catch (IllegalStateException duplicate) {
            return false;
        }
    }
}
