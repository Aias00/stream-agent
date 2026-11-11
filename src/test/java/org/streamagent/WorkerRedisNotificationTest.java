package org.streamagent;

import static org.junit.jupiter.api.Assertions.*;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.data.redis.connection.lettuce.LettuceConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.test.util.ReflectionTestUtils;
import org.streamagent.bootstrap.deployment.DeploymentSettings;
import org.streamagent.infrastructure.execution.WorkerNotifications;
import org.streamagent.infrastructure.output.RedisOutputCache;

import java.net.ServerSocket;
import java.nio.file.*;
import java.time.Duration;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** Separate commit publisher and Worker subscriber, real SQL/Redis, no HTTP or scheduled poll. */
class WorkerRedisNotificationTest {
    @TempDir Path directory;

    @Test
    void remoteCommitStartsWorkAndDisconnectedPubsubStillHasThePeriodicFallback() throws Exception {
        Process server = null;
        String supplied = System.getenv("REDIS_TEST_PORT");
        int port;
        if (supplied == null) {
            try (var socket = new ServerSocket(0)) {
                port = socket.getLocalPort();
            }
            String binary =
                    Files.isExecutable(Path.of("/opt/homebrew/bin/redis-server"))
                            ? "/opt/homebrew/bin/redis-server"
                            : "redis-server";
            server =
                    new ProcessBuilder(
                                    binary,
                                    "--bind",
                                    "127.0.0.1",
                                    "--port",
                                    Integer.toString(port),
                                    "--save",
                                    "",
                                    "--appendonly",
                                    "no",
                                    "--dir",
                                    directory.toString())
                            .redirectErrorStream(true)
                            .redirectOutput(directory.resolve("redis.log").toFile())
                            .start();
        } else port = Integer.parseInt(supplied);
        var connection = new LettuceConnectionFactory("127.0.0.1", port);
        connection.setTimeout(200);
        connection.afterPropertiesSet();
        connection.start();
        try {
            boolean ready = false;
            for (int i = 0; i < 30; i++)
                try (var redisConnection = connection.getConnection()) {
                    redisConnection.ping();
                    ready = true;
                    break;
                } catch (Exception failure) {
                    Thread.sleep(100);
                }
            assertTrue(ready, "Redis test server must be reachable");
            var redis = new StringRedisTemplate(connection);
            var cache =
                    new RedisOutputCache(
                            redis, true, "worker-ready-test-" + UUID.randomUUID(), 100, 3600);
            try (var publisher =
                            new WorkerNotifications(
                                    cache, redis, new DeploymentSettings("gateway"), null);
                    var subscriber =
                            new WorkerNotifications(
                                    cache, redis, new DeploymentSettings("worker"), null);
                    var idlePeer =
                            new WorkerNotifications(
                                    cache, redis, new DeploymentSettings("worker"), null);
                    var f = new WorkerWakeupTest.Fixture(1)) {
                publisher.start();
                subscriber.start();
                org.awaitility.Awaitility.await()
                        .atMost(Duration.ofSeconds(3))
                        .until(subscriber::redisSubscribed);
                assertFalse(publisher.redisSubscribed());
                ReflectionTestUtils.setField(f.store, "workerNotifications", publisher);
                ReflectionTestUtils.setField(f.worker, "workerNotifications", subscriber);
                f.worker.start();
                awaitIdle(f);
                String first = f.submit("cross-role-commit");
                f.started(first);
                // Subscribe this independent peer after creation was already published. The next
                // hint must come from completion.
                var peerSignals = new AtomicInteger();
                try (var listener = idlePeer.subscribe(peerSignals::incrementAndGet)) {
                    idlePeer.start();
                    org.awaitility.Awaitility.await()
                            .atMost(Duration.ofSeconds(3))
                            .until(() -> idlePeer.redisSubscribed() && peerSignals.get() > 0);
                    int before = peerSignals.get();
                    f.finish(first);
                    org.awaitility.Awaitility.await()
                            .atMost(Duration.ofSeconds(3))
                            .until(() -> peerSignals.get() > before);
                }
                awaitIdle(f);
                subscriber.stop();
                assertFalse(subscriber.redisSubscribed());
                String second = f.submit("disconnected");
                Thread.sleep(100);
                assertFalse(f.answers.containsKey(second));
                f.worker.poll();
                f.started(second);
                f.finish(second);
                assertEquals(
                        2,
                        f.base.db.queryForObject("SELECT COUNT(*) FROM agent_run", Integer.class));
            }
        } finally {
            connection.destroy();
            if (server != null && server.isAlive()) {
                server.destroyForcibly();
                server.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    private static void awaitIdle(WorkerWakeupTest.Fixture fixture) {
        org.awaitility.Awaitility.await()
                .during(Duration.ofMillis(50))
                .atMost(Duration.ofSeconds(3))
                .until(
                        () ->
                                !((AtomicBoolean)
                                                        ReflectionTestUtils.getField(
                                                                fixture.worker, "polling"))
                                                .get()
                                        && !((AtomicBoolean)
                                                        ReflectionTestUtils.getField(
                                                                fixture.worker, "pollScheduled"))
                                                .get());
    }
}
