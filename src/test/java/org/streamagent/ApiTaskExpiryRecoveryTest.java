package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.streamagent.domain.access.ApiAccess;
import org.streamagent.infrastructure.persistence.DurableStore;
import org.streamagent.proto.ServerEvent;

import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;

class ApiTaskExpiryRecoveryTest {
    static Stream<String> databases() {
        return DurableStoreTest.databases();
    }

    static Stream<Arguments> expiryOrders() {
        return databases()
                .flatMap(
                        backend ->
                                Stream.of(true, false)
                                        .flatMap(
                                                output ->
                                                        Stream.of(true, false)
                                                                .map(
                                                                        recoveryFirst ->
                                                                                Arguments.of(
                                                                                        backend,
                                                                                        output,
                                                                                        recoveryFirst))));
    }

    private record Task(String id, ApiAccess.Principal caller, DurableStore.Run worker) {}

    private static Task start(ApiPlatformTest.Fixture f) {
        f.client("alpha");
        var caller = f.access.authenticate(f.key("alpha").apiKey(), "tasks:create");
        String task = (String) f.tasks.submit(caller, "expiry-recovery", f.request()).get("id");
        String run =
                f.base.db.queryForObject(
                        "SELECT run_id FROM agent_api_task WHERE task_id=?", String.class, task);
        var worker = f.base.store.claim(run, "old-worker", 60000);
        assertNotNull(worker);
        return new Task(task, caller, worker);
    }

    private static void expireLease(ApiPlatformTest.Fixture f, Task task) {
        f.base.db.update("UPDATE agent_run SET lease_until=0 WHERE run_id=?", task.worker().id());
    }

    private static void expireTask(ApiPlatformTest.Fixture f, Task task) {
        f.base.db.update("UPDATE agent_api_task SET deadline=1 WHERE task_id=?", task.id());
    }

    private static void assertExpiredAndFenced(ApiPlatformTest.Fixture f, Task task) {
        var current = f.base.store.run(task.worker().id());
        assertEquals("CANCELLED", current.status());
        assertTrue(current.epoch() > task.worker().epoch());
        assertFalse(f.base.store.renew(task.worker(), 60000));
        assertFalse(
                f.base.store.output(
                        task.worker(),
                        ServerEvent.newBuilder().setType("text.delta").setText("stale").build()));
        f.base.store.complete(task.worker(), "{\"answer\":\"stale\"}");
        var view = f.tasks.view(task.caller(), task.id());
        assertEquals("EXPIRED", view.get("status"));
        assertEquals("TASK_DEADLINE_EXCEEDED", view.get("error"));
        assertEquals("PENDING", view.get("result_status"));
        var subscription = f.events.open(task.caller(), task.id(), null, true);
        try {
            var batch = f.events.read(subscription, 0);
            assertTrue(batch.terminal());
            var terminals =
                    batch.events().stream()
                            .filter(
                                    event ->
                                            List.of(
                                                            "task.expired",
                                                            "task.failed",
                                                            "task.completed",
                                                            "task.cancelled")
                                                    .contains(event.type()))
                            .toList();
            assertEquals(1, terminals.size());
            assertEquals("task.expired", terminals.getFirst().type());
            assertEquals("EXPIRED", terminals.getFirst().data().get("status"));
            assertEquals("TASK_DEADLINE_EXCEEDED", terminals.getFirst().data().get("error"));
            assertFalse(
                    batch.events().stream().anyMatch(event -> event.type().equals("task.queued")));
        } finally {
            f.events.close(subscription);
        }
    }

    @ParameterizedTest(name = "{0}, committedOutput={1}, recoveryFirst={2}")
    @MethodSource("expiryOrders")
    void expiredTaskHasOneExpiryTerminalRegardlessOfMaintenanceOrder(
            String backend, boolean committedOutput, boolean recoveryFirst) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var task = start(f);
            if (committedOutput)
                assertTrue(
                        f.base.store.output(
                                task.worker(),
                                ServerEvent.newBuilder()
                                        .setType("text.delta")
                                        .setText("{\"answer\":")
                                        .build()));
            else
                f.base.db.update(
                        "UPDATE agent_run SET recovery_attempts=2 WHERE run_id=?",
                        task.worker().id());
            expireLease(f, task);
            expireTask(f, task);
            if (recoveryFirst) {
                assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
                f.tasks.expire();
            } else {
                f.tasks.expire();
                assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
            }
            f.tasks.expire();
            assertEquals(0, f.base.store.recoverExpired(32, 250, 2));
            assertExpiredAndFenced(f, task);
            assertEquals(
                    committedOutput ? 0 : 2,
                    f.base.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            task.worker().id()));
            if (committedOutput)
                assertTrue(
                        f.base.store.events(task.worker().sessionId(), 0, 100).stream()
                                .anyMatch(
                                        event ->
                                                event.getType().equals("text.delta")
                                                        && event.getText().equals("{\"answer\":")));
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void concurrentExpiryAndRecoveryPublishOnlyOneExpiryTerminal(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend);
                var threads = Executors.newVirtualThreadPerTaskExecutor()) {
            var task = start(f);
            assertTrue(
                    f.base.store.output(
                            task.worker(),
                            ServerEvent.newBuilder()
                                    .setType("text.delta")
                                    .setText("partial")
                                    .build()));
            expireLease(f, task);
            expireTask(f, task);
            var start = new CountDownLatch(1);
            var recovery =
                    threads.submit(
                            () -> {
                                start.await();
                                return f.base.store.recoverExpired(32, 250, 2);
                            });
            var expiry =
                    threads.submit(
                            () -> {
                                start.await();
                                f.tasks.expire();
                                return null;
                            });
            start.countDown();
            recovery.get(10, TimeUnit.SECONDS);
            expiry.get(10, TimeUnit.SECONDS);
            assertExpiredAndFenced(f, task);
        }
    }

    @ParameterizedTest
    @MethodSource("databases")
    void leaseLossBeforeTaskDeadlineStillRestartsAndCompletes(String backend) throws Exception {
        try (var f = new ApiPlatformTest.Fixture(backend)) {
            var task = start(f);
            expireLease(f, task);
            f.tasks.expire();
            assertEquals(1, f.base.store.recoverExpired(32, 250, 2));
            assertEquals("QUEUED", f.tasks.view(task.caller(), task.id()).get("status"));
            assertFalse(f.base.store.renew(task.worker(), 60000));
            f.base.store.complete(task.worker(), "{\"answer\":\"stale\"}");
            assertEquals("CREATED", f.base.store.run(task.worker().id()).status());
            var replacement = f.base.store.claim(task.worker().id(), "replacement", 60000);
            assertNotNull(replacement);
            assertTrue(replacement.epoch() > task.worker().epoch());
            f.base.store.complete(replacement, "{\"answer\":\"recovered\"}");
            assertEquals("COMPLETED", f.tasks.view(task.caller(), task.id()).get("status"));
            assertEquals(
                    1,
                    f.base.db.queryForObject(
                            "SELECT recovery_attempts FROM agent_run WHERE run_id=?",
                            Integer.class,
                            task.worker().id()));
            assertEquals(
                    List.of(
                            "task.accepted",
                            "task.running",
                            "task.queued",
                            "task.running",
                            "task.completed"),
                    f.base.db.queryForList(
                            "SELECT event_type FROM agent_api_task_event WHERE task_id=? ORDER BY"
                                    + " event_seq",
                            String.class,
                            task.id()));
        }
    }
}
