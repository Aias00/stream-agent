package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;
import static org.mockito.Mockito.*;

import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.infrastructure.execution.WorkerNotifications;

import java.time.Duration;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

class WorkerNotificationsTest {
    @Test
    void onlyCommittedCreationAndRequeueSignalAndRollbackNeverDoes() throws Exception {
        try (var f = new DurableStoreTest.Fixture("h2");
                var notifications = new WorkerNotifications()) {
            var signals = new AtomicInteger();
            ReflectionTestUtils.setField(f.store, "workerNotifications", notifications);
            try (var listener = notifications.subscribe(signals::incrementAndGet)) {
                var binding = DurableStoreTest.bind(f.store);
                assertThrows(
                        IllegalStateException.class,
                        () ->
                                f.store.sessionTransaction(
                                        binding.sessionId(),
                                        () -> {
                                            f.store.accept(
                                                    binding,
                                                    DurableStoreTest.command(1, "rolled back"));
                                            assertEquals(0, signals.get());
                                            throw new IllegalStateException("rollback");
                                        }));
                assertEquals(0, signals.get());
                String id =
                        f.store.sessionTransaction(
                                binding.sessionId(),
                                () -> {
                                    var accepted =
                                            f.store.accept(
                                                    binding,
                                                    DurableStoreTest.command(1, "committed"));
                                    assertEquals(0, signals.get());
                                    return accepted.runId();
                                });
                assertEquals(1, signals.get());
                assertNotNull(f.store.claim(id, "worker", 10000));
                assertEquals(1, signals.get());
                f.db.update("UPDATE agent_run SET lease_until=1 WHERE run_id=?", id);
                assertEquals(1, f.store.recoverExpired(32, 250, 2));
                assertEquals(2, signals.get());
                assertEquals("CREATED", f.store.run(id).status());
                var resumed = f.store.claim(id, "worker", 10000);
                assertTrue(
                        f.store.output(
                                resumed,
                                org.streamagent.proto.ServerEvent.newBuilder()
                                        .setType("text.delta")
                                        .setText("preview")
                                        .build()));
                assertEquals(
                        2,
                        signals.get(),
                        "text fragments must not broadcast work-queue notifications");
            }
            notifications.committed();
            assertEquals(2, signals.get());
        }
    }

    @Test
    void blockedRedisCannotBlockCommitSignalsOrCreateAnUnboundedQueue() throws Exception {
        var redis = mock(StringRedisTemplate.class);
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var local = new AtomicInteger();
        when(redis.convertAndSend(anyString(), anyString()))
                .thenAnswer(
                        call -> {
                            entered.countDown();
                            release.await(5, TimeUnit.SECONDS);
                            return 0L;
                        });
        try (var notifications =
                        new WorkerNotifications(redis, true, "fixture:worker-ready", false, null);
                var listener = notifications.subscribe(local::incrementAndGet)) {
            notifications.start();
            notifications.committed();
            assertTrue(entered.await(1, TimeUnit.SECONDS));
            assertTimeout(
                    Duration.ofSeconds(1),
                    () -> {
                        for (int i = 0; i < 10000; i++) notifications.committed();
                    });
            assertEquals(10001, local.get());
            assertTrue(notifications.pendingPublication());
            assertThrows(IllegalStateException.class, () -> notifications.subscribe(() -> {}));
            release.countDown();
            verify(redis, timeout(2000).times(2)).convertAndSend("fixture:worker-ready", "ready");
            notifications.stop();
            notifications.committed();
            assertEquals(10001, local.get());
            notifications.close();
            notifications.committed();
            assertEquals(10001, local.get());
        } finally {
            release.countDown();
        }
    }
}
